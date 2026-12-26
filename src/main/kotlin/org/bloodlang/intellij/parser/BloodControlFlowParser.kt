// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilder.Marker
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/** Blocks and statements, closures, control flow, and the expression forms that contextual words start. */
internal abstract class BloodControlFlowParser(b: PsiBuilder) : BloodExpressionParser(b) {

    // ---------------------------------------------------------------------
    // Blocks and statements
    // ---------------------------------------------------------------------

    override fun parseBlock() {
        if (!at(T.LBRACE)) {
            error("expected `{`, found ${foundText()}")
            return
        }
        val m = mark()
        advance()
        parseStatements()
        m?.done(T.BLOCK)
    }

    /** What the last statement was, when neither a `;` nor an `else` block ended it. */
    private enum class Previous { NONE, EXPRESSION, CATCH }

    /** Parses statements up to and including the `}` that ends them. */
    private fun parseStatements() {
        var previous = Previous.NONE
        while (!eat(T.RBRACE)) {
            ProgressManager.checkCanceled()
            if (atEnd() || declarationWord() != null || at(T.AT) && newlineBefore()) {
                error("unclosed delimiter (missing `}`)")
                return
            }
            val start = pos
            var open = true
            when {
                atKeyword("let") -> open = parseLet()
                isCleanup() -> {
                    parseCleanup()
                    open = false
                }
                at(T.DOTDOT) && atSpliceStart(pos + 1) -> {
                    advance()
                    advance()
                    parseSpliceOperand()
                    open = false
                    if (at(T.RBRACE) && !newlineBefore()) error("expected a newline or ';'")
                }
                else -> {
                    refuseDroppedMinus(previous)
                    if (!parseBodyExpression()) {
                        if (pos == start) skipTokenTree()
                        recoverToLineEnd()
                        previous = Previous.NONE
                        continue
                    }
                }
            }
            if (eat(T.SEMICOLON)) {
                previous = Previous.NONE
                continue
            }
            previous = if (!open) Previous.NONE else if (lastCatchEnd == pos) Previous.CATCH else Previous.EXPRESSION
            if (!at(T.RBRACE) && !newlineBefore() && !atEnd()) {
                error("expected a newline or ';'")
                recoverToLineEnd()
            }
        }
    }

    /**
     * A line-leading `-` that touches its operand starts a statement of its own. Unless that is the
     * block's value, it was most likely meant to go on with the line before it, and is refused.
     */
    private fun refuseDroppedMinus(previous: Previous) {
        if (previous == Previous.NONE || !at(T.MINUS) || !newlineBefore()) return
        if (previous == Previous.EXPRESSION && !isLinePrefix()) return
        val end = probe {
            parseBodyExpression()
            eat(T.SEMICOLON)
            pos
        } ?: return
        if (kind(end) === T.RBRACE || isEnd(end)) return
        error(
            if (previous == Previous.CATCH) {
                "a line-leading `-` after postfix `catch { ... }` starts a new statement whose value is dropped; parenthesize the `catch` expression to subtract"
            } else {
                "a line-leading `-` with no space starts a new statement whose value is dropped; add a space after `-` to subtract from the previous line"
            },
        )
    }

    /** `let`; returns false when an `else` block ended it. */
    private fun parseLet(): Boolean {
        val m = mark()
        advance() // let
        val asserted = atContextual("assert") && when (kind(pos + 1)) {
            null, T.EQ, T.COLON, T.SEMICOLON, T.RBRACE -> false
            else -> true
        }
        if (asserted) wrapContextual()
        if (atKeyword("mut")) {
            error(
                if (asserted) "`let assert mut` was removed; write `let assert` instead (locals are mutable until borrowed)"
                else "`let mut` was removed; write `let` instead (locals are mutable until borrowed)",
            )
            advance()
        }
        val refutable = asserted || isLetPattern()
        when {
            refutable -> parsePattern(matching = false)
            atName() -> declareBinder()
            else -> error("expected a binding pattern after `let`")
        }
        if (eat(T.COLON)) parseType()
        var ended = false
        if (eat(T.EQ)) {
            parseBodyExpression()
            if (atKeyword("else")) {
                if (asserted) error("cannot combine `let assert` with `else`; drop `assert` when writing an `else` branch")
                else if (!refutable) error("expected a newline or ';': only a pattern that can miss takes an `else` block")
                advance()
                parseBlock()
                ended = true
            }
        } else {
            error("expected `=` in `let` declaration")
            recoverToLineEnd()
        }
        m?.done(T.LET_DECL)
        return !ended
    }

    /** Whether the binding after `let` is a pattern; a bare name is one name whatever it spells. */
    private fun isLetPattern(): Boolean = when (kind(pos)) {
        T.DOT, T.LPAREN, T.LBRACKET, T.INTEGER, T.FLOAT, T.CHAR, T.STRING_START, T.RAW_STRING -> true
        T.MINUS -> kind(pos + 1) === T.INTEGER || kind(pos + 1) === T.FLOAT
        T.KEYWORD -> atKeyword("_") || atKeyword("true") || atKeyword("false") ||
            (atKeyword("Self") || atKeyword("view")) && opensLetPattern(pos + 1)
        else -> atName() && opensLetPattern(pos + 1)
    }

    private fun opensLetPattern(i: Int): Boolean = opensPattern(i) || kind(i) === T.PIPE

    private fun opensPattern(i: Int): Boolean = kind(i) === T.DOT || kind(i) === T.LBRACE || kind(i) === T.LPAREN

    /** `defer action` or `errdefer action`, as opposed to a value of that name. */
    private fun isCleanup(): Boolean {
        if (!atContextual("defer") && !atContextual("errdefer") || newlineBefore(pos + 1)) return false
        return when (kind(pos + 1)) {
            null, T.EQ, T.DOT, T.COLON, T.RBRACE, T.SEMICOLON -> false
            else -> true
        }
    }

    protected fun parseCleanup() {
        val m = mark()
        val type = if (atContextual("defer")) T.DEFER_EXPR else T.ERRDEFER_EXPR
        wrapContextual()
        parseBodyExpression()
        m?.done(type)
    }

    // ---------------------------------------------------------------------
    // Closures
    // ---------------------------------------------------------------------

    /** `{ x, y: T => statements }` or `{ (x: T) -> R => statements }`. */
    override fun parseBraceClosure() {
        val m = mark()
        when (closureHeader()) {
            ClosureHeader.MISSING_RETURN_TYPE ->
                error("parenthesized brace-closure parameters require an explicit return type `-> R`; write `{ x, y => ... }`")
            ClosureHeader.MISSING_PARENTHESES ->
                error("brace-closure return type `-> R` requires parenthesized parameters; write `{ (x) -> R => ... }`")
            else -> {}
        }
        advance() // {
        if (at(T.LPAREN)) {
            val close = closerOf(pos)
            advance()
            parseItems(T.RPAREN, ")", close) { parseClosureParameter() }
        } else {
            while (!at(T.FAT_ARROW) && !at(T.ARROW)) {
                if (!parseClosureParameter() || !eat(T.COMMA)) break
            }
        }
        if (eat(T.ARROW)) parseType()
        expect(T.FAT_ARROW, "=>")
        parseStatements()
        m?.done(T.CLOSURE)
    }

    /** The block after a call's arguments: a closure without parameters. */
    override fun parseTrailingBlockClosure() {
        val m = mark()
        advance() // {
        parseStatements()
        m?.done(T.CLOSURE)
    }

    override fun parsePipeClosure(literals: Boolean) {
        val m = mark()
        if (at(T.PIPE_PIPE)) {
            advance()
        } else {
            advance() // |
            parseItems(T.PIPE, "|", close = -1) { parseClosureParameter() }
        }
        if (eat(T.ARROW)) parseType()
        parseInCondition(literals)
        m?.done(T.CLOSURE)
    }

    private fun parseClosureParameter(): Boolean {
        parseParameterModifier()
        when {
            atKeyword("_") -> advance()
            isParameterPattern() -> {
                parseParameterPattern()
                return true
            }
            atName() -> declareBinder()
            else -> {
                error("expected a closure parameter")
                return false
            }
        }
        return !eat(T.COLON) || parseType()
    }

    protected fun parseParameterModifier() {
        if (atKeyword("move") || atKeyword("mut")) {
            advance()
        } else if (atKeyword("view") && !newlineBefore(pos + 1) && isParameterName(pos + 1)) {
            error("`view` goes on the type, not the parameter: write `x: T` (parameters borrow by default) or `x: view T`")
            advance()
        }
    }

    /** Whether a pattern stands where a parameter needs a name. */
    protected fun isParameterPattern(): Boolean = when (kind(pos)) {
        T.LPAREN, T.LBRACKET, T.DOT -> true
        T.IDENTIFIER -> opensPattern(pos + 1) && !newlineBefore(pos + 1)
        else -> false
    }

    /**
     * Blood has no destructuring parameters. The pattern is refused, but read as a [T.PARAM] so that
     * its names still resolve while the code is being rewritten.
     */
    protected fun parseParameterPattern() {
        val m = mark()
        error("a parameter is a single name; destructure it with `let` in the body")
        parsePattern(matching = false, alternatives = false)
        if (eat(T.COLON)) parseType()
        m?.done(T.PARAM)
    }

    // ---------------------------------------------------------------------
    // Dispatch
    // ---------------------------------------------------------------------

    override fun isControlForm(literals: Boolean): Boolean {
        val word = word(pos)
        if (at(T.KEYWORD)) return word in CONTROL_KEYWORDS
        if (!isExpressionHead(pos)) return false
        val after = kind(pos + 1)
        return when (word) {
            "provide" -> after === T.LBRACE && (literals || isProvideBeforeBody())
            "assert" -> assertTakesOperand()
            "fail", "try" -> !headIsName()
            "quote" -> after === T.LBRACE && (literals || isHeadBeforeIs())
            "with_timeout" -> quoteDepth == 0 && after === T.LPAREN && (literals || isHeadBeforeIs())
            "scope" -> quoteDepth == 0 && (after === T.LBRACE || after === T.LPAREN) && (literals || isHeadBeforeIs())
            else -> quoteDepth == 0 && after === T.LBRACE && (literals || isHeadBeforeIs())
        }
    }

    /** `f(assert)` passes a value; `assert x`, on whatever line, asserts. */
    private fun assertTakesOperand(): Boolean = when (kind(pos + 1)) {
        T.IDENTIFIER, T.PIN, T.INTEGER, T.FLOAT, T.CHAR, T.STRING_START, T.RAW_STRING, T.BYTE_STRING, T.C_STRING,
        T.BANG, T.MINUS, T.TILDE, T.LPAREN, T.LBRACKET, T.DOLLAR, T.QUESTION -> true
        T.KEYWORD -> word(pos + 1) in KEYWORDS_AFTER_ASSERT
        T.DOT -> !newlineBefore(pos + 1) && !touchesNext(pos)
        else -> false
    }

    /** Whether nothing that the `fail` or `try` at the cursor could take follows it, so that it names a value. */
    private fun headIsName(): Boolean {
        val after = pos + 1
        if (newlineBefore(after) || isEnd(after) || kind(after) in TOKENS_AFTER_HEAD_NAME) return true
        return when (kind(after)) {
            T.DOT -> touchesNext(pos)
            T.QUESTION -> touchesNext(pos) && (kind(after + 1) !== T.INTEGER || newlineBefore(after + 1))
            T.PIPE_PIPE -> kind(after + 1) !== T.ARROW // `|| -> R body` is a closure
            T.PIPE -> kind(after + 1) === T.EQ && touchesNext(after)
            T.KEYWORD -> word(after) == "else" || word(after) == "requires" || word(after) == "ensures"
            else -> isContextual(after, "is")
        }
    }

    /**
     * Whether the `provide` at the cursor of a header has layers and a body of its own before the
     * header's body or arms: `if provide { L } { ok } { .. }`, but not `if provide { .. }`.
     */
    private fun isProvideBeforeBody(): Boolean {
        val layers = pos + 1
        val body = afterBraces(layers)
        if (kind(body) !== T.LBRACE || newlineBefore(body) || body == layers + 2) return false
        if (startsWithSplice(layers) || holdsArrow(layers) || holdsArrow(body)) return false
        return !startsWithSplice(body) || !isSplicedArmList(body + 2)
    }

    private fun startsWithSplice(open: Int): Boolean = kind(open + 1) === T.DOTDOT && atSpliceStart(open + 2)

    /** Whether the splice at [dollar] ends as only a list of arms may: statements need a `;` or a line break after it. */
    private fun isSplicedArmList(dollar: Int): Boolean {
        val after = if (kind(dollar + 1) === T.LPAREN) closerOf(dollar + 1) + 1 else dollar + 2
        return kind(after) === T.COMMA || kind(after) !== T.SEMICOLON && !newlineBefore(after)
    }

    /**
     * Whether `all { .. }`, `scope(..) { .. }` and the like head a value in an `if` condition: only
     * when an `is` or the branch follows the closing brace.
     */
    private fun isHeadBeforeIs(): Boolean {
        if (!directlyInIfCondition()) return false
        val open = pos + 1
        if (kind(open) === T.LBRACE) {
            if (ifConditionReadsLiterals && isTestedByIsOrBranch(open)) return true
            val hasArms = atContextual("all") || atContextual("race") || atContextual("race_ok")
            return hasArms && (ifConditionReadsLiterals || isTestedByIs(open)) &&
                isName(open + 1) && kind(open + 2) === T.COMMA
        }
        return ifConditionReadsLiterals && closerOf(open) >= 0 && isTestedByIsOrBranch(closerOf(open) + 1)
    }

    override fun parseControlForm(literals: Boolean) {
        when (word(pos)) {
            "if" -> parseIf()
            "match" -> parseMatch()
            "while" -> parseWhile()
            "for" -> parseFor()
            "loop" -> parseLoop()
            "return" -> parseJump(T.RETURN_EXPR, literals)
            "break" -> parseJump(T.BREAK_EXPR, literals)
            "continue" -> {
                val m = mark()
                advance()
                if (at(T.LPAREN)) parseArgumentList()
                m?.done(T.CONTINUE_EXPR)
            }
            "recur" -> {
                val m = mark()
                error("`recur` was removed; write `continue(args)` instead")
                advance()
                if (at(T.LPAREN)) parseArgumentList()
                m?.done(T.OLD_SYNTAX_EXPR)
            }
            "region" -> {
                val m = mark()
                error("`region { .. }` was removed; write `provide { std.mem.Arena } { .. }` instead")
                advance()
                if (at(T.LBRACE)) parseBlock()
                m?.done(T.OLD_SYNTAX_EXPR)
            }
            "assert" -> parseHeadWithOperand(T.ASSERT_EXPR, literals)
            "fail" -> parseHeadWithOperand(T.FAIL_EXPR, literals)
            "try" -> parseTry(literals)
            "provide" -> parseProvide()
            "scope" -> parseScope()
            "with_timeout" -> parseWithTimeout()
            "fork" -> {
                val m = mark()
                wrapContextual()
                parseBlock()
                m?.done(T.FORK_EXPR)
            }
            "all" -> parseArmsForm(T.ALL_EXPR, minimum = 2)
            "race" -> parseArmsForm(T.RACE_EXPR, minimum = 2)
            "race_ok" -> parseArmsForm(T.RACE_OK_EXPR, minimum = 1)
            "quote" -> parseQuote()
        }
    }

    private fun parseHeadWithOperand(type: IElementType, literals: Boolean) {
        val m = mark()
        wrapContextual()
        parseInCondition(literals)
        m?.done(type)
    }

    /** `return value` or `break value`; the value is absent at the end of the statement. */
    private fun parseJump(type: IElementType, literals: Boolean) {
        val m = mark()
        advance()
        val hasValue = !newlineBefore() && !atEnd() && when (kind(pos)) {
            T.RBRACE, T.SEMICOLON, T.COMMA, T.RPAREN -> false
            else -> true
        }
        if (hasValue) parseInCondition(literals)
        m?.done(type)
    }

    // ---------------------------------------------------------------------
    // Conditions and loops
    // ---------------------------------------------------------------------

    /** Parses what stands between a keyword and its body, where a `{` normally opens that body. */
    private fun parseHeader(kind: Header, parse: () -> Unit) {
        val outerHeader = header
        val outerHeaderDepth = headerDepth
        val outerBinds = bindsInBody
        header = kind
        headerDepth = depth + 1
        bindsInBody = kind == Header.IF || kind == Header.WHILE
        try {
            parse()
        } finally {
            header = outerHeader
            headerDepth = outerHeaderDepth
            bindsInBody = outerBinds
        }
    }

    /** Whether the brace at the cursor is the body itself, so that the header before it is missing. */
    private fun atBodyWithoutHeader(): Boolean {
        if (!at(T.LBRACE)) return atEnd() || at(T.RBRACE)
        val after = afterBraces(pos)
        return newlineBefore(after) && kind(after) !== T.LBRACE || isEnd(after) || kind(after) === T.RBRACE || isKeyword(after, "else")
    }

    private fun parseIfCondition() {
        if (atBodyWithoutHeader()) {
            error("expected an `if` condition")
            return
        }
        val outerDepth = ifConditionDepth
        val outerReadsLiterals = ifConditionReadsLiterals
        ifConditionDepth = depth + 1
        ifConditionReadsLiterals = conditionReadsLiterals()
        parseHeader(Header.IF) { parseExpression(literals = false) }
        ifConditionDepth = outerDepth
        ifConditionReadsLiterals = outerReadsLiterals
    }

    /** `if`, with its `else if` links nested in one another but read in a loop. */
    private fun parseIf() {
        val open = ArrayList<Marker?>()
        while (true) {
            if (open.size < MAX_CHAIN) open.add(mark())
            advance() // if
            parseIfCondition()
            parseBlock()
            if (!eatKeyword("else")) break
            if (atKeyword("if")) continue
            val missingBlock = !at(T.LBRACE)
            parseBlock()
            if (missingBlock && !newlineBefore() && !atEnd() && !at(T.RBRACE)) parseBodyExpression()
            break
        }
        for (m in open.asReversed()) m?.done(T.IF_EXPR)
    }

    private fun parseWhile() {
        val m = mark()
        advance()
        if (atBodyWithoutHeader()) error("expected a `while` condition")
        else parseHeader(Header.WHILE) { parseExpression(literals = false) }
        parseBlock()
        m?.done(T.WHILE_EXPR)
    }

    private fun parseFor() {
        val m = mark()
        advance()
        parsePattern(matching = false)
        if (eat(T.COLON)) parseType()
        if (atContextual("in")) wrapContextual() else error("expected `in` in `for` loop")
        if (atKeyword("move") || atKeyword("mut")) advance()
        if (atBodyWithoutHeader()) error("expected an iterable expression after `in`")
        else parseHeader(Header.FOR) { parseIterable(literals = false) }
        parseBlock()
        if (eatKeyword("else")) parseBlock()
        m?.done(T.FOR_EXPR)
    }

    /** `loop { .. }` or `loop (i: u64 = 0, acc = 0) { .. }`. */
    private fun parseLoop() {
        val m = mark()
        advance()
        if (at(T.LPAREN)) {
            val close = closerOf(pos)
            advance()
            parseItems(T.RPAREN, ")", close) {
                if (!atName()) {
                    error("expected loop state binder")
                    false
                } else {
                    declareBinder()
                    (!eat(T.COLON) || parseType()) && expect(T.EQ, "=") && parseBodyExpression()
                }
            }
        }
        parseBlock()
        m?.done(T.LOOP_EXPR)
    }

    // ---------------------------------------------------------------------
    // Arms
    // ---------------------------------------------------------------------

    private fun parseMatch() {
        val m = mark()
        advance()
        if (atBodyWithoutHeader()) {
            error("expected a `match` scrutinee")
        } else {
            val outer = inScrutinee
            inScrutinee = true
            parseHeader(Header.NONE) { parseExpression(literals = false) }
            inScrutinee = outer
        }
        if (isClosureAfterScrutinee()) {
            error("trailing brace closure cannot be written unparenthesized in a `match` header; write `match f({ x => ... }) { ... }` or `match (f { x => ... }) { ... }`")
            if (closureHeader() != ClosureHeader.NONE) parseBraceClosure() else parseTrailingBlockClosure()
        }
        parseArms(T.MATCH_ARM)
        m?.done(T.MATCH_EXPR)
    }

    /**
     * Whether the brace after a scrutinee is a closure, because a second one with arms follows it.
     * Inside another scrutinee that second brace belongs to the outer `match`.
     */
    private fun isClosureAfterScrutinee(): Boolean {
        if (inScrutinee || !at(T.LBRACE) || newlineBefore() || !opensArms(afterBraces(pos))) return false
        val afterCallOrName = kind(pos - 1) === T.IDENTIFIER || kind(pos - 1) === T.RPAREN || kind(pos - 1) === T.GT
        return afterCallOrName && (closureHeader() != ClosureHeader.NONE || braceShape() != BraceShape.OTHER)
    }

    override fun parseCatchArms() = parseArms(T.CATCH_ARM)

    /** `{ pattern if guard => body, .. }`; the arms are direct children of the enclosing node. */
    private fun parseArms(type: IElementType) {
        if (!at(T.LBRACE)) {
            error("expected `{`, found ${foundText()}")
            return
        }
        val close = closerOf(pos)
        advance()
        if (at(T.RBRACE)) error("expected a match arm")
        while (!eat(T.RBRACE)) {
            ProgressManager.checkCanceled()
            if (atEnd() || close < 0 && declarationWord() != null) {
                error("unclosed delimiter (missing `}`)")
                return
            }
            val start = pos
            if (at(T.DOTDOT) && atSpliceStart(pos + 1)) {
                advance()
                advance()
                parseSpliceOperand()
            } else {
                parseArm(type)
            }
            // `x is .Some .None => ..`: a variant may start the next arm right after a test.
            if (eat(T.COMMA) || at(T.RBRACE) || newlineBefore() && pos > start || at(T.DOT) && lastTestEnd == pos) continue
            error("expected `,` or `}`")
            recoverTo(T.COMMA)
            if (!eat(T.COMMA) && pos == start) skipTokenTree()
        }
    }

    private fun parseArm(type: IElementType) {
        val arm = mark()
        val start = pos
        val wildcard = atKeyword("_") && kind(pos + 1) === T.FAT_ARROW
        if (!parsePattern(matching = true)) recoverTo(T.FAT_ARROW, T.COMMA)
        if (eatKeyword("if")) parseBodyExpression()
        if (!eat(T.FAT_ARROW)) {
            error("expected `=>` after pattern")
            recoverTo(T.COMMA)
        } else if (type === T.CATCH_ARM && at(T.QUESTION) && kind(pos + 1) !== T.INTEGER) {
            // `_ => ?` passes every other error on.
            val last = kind(pos + 1) === T.RBRACE || kind(pos + 1) === T.COMMA && kind(pos + 2) === T.RBRACE
            if (!wildcard || !last) error("only a last arm `_ => ?` passes errors on")
            advance()
        } else if (!parseBodyExpression()) {
            recoverTo(T.COMMA)
        }
        if (pos > start) arm?.done(type) else arm?.drop()
    }

    /** `try { .. } catch { .. }`, or `try operand` for the operand's outcome as a value. */
    private fun parseTry(literals: Boolean) {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) {
            parseBlock()
            if (atContextual("catch") && kind(pos + 1) === T.LBRACE) {
                wrapContextual()
                parseCatchArms()
            }
        } else {
            val outer = ifConditionDepth
            if (!literals && directlyInIfCondition()) ifConditionDepth = depth + 1
            nested("expression") { parseOperators(literals, 0) }
            ifConditionDepth = outer
        }
        m?.done(T.TRY_EXPR)
    }

    // ---------------------------------------------------------------------
    // Capabilities and concurrency
    // ---------------------------------------------------------------------

    /** `provide { layers } { body }`. */
    protected fun parseProvide() {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) {
            val close = closerOf(pos)
            advance()
            if (at(T.RBRACE)) error("expected a provided item")
            parseItems(T.RBRACE, "}", close) {
                if (atKeyword("move") || atKeyword("mut")) advance()
                parseBodyExpression()
            }
            parseBlock()
        } else {
            error("expected `{ ... }` after `provide`")
        }
        m?.done(T.PROVIDE_EXPR)
    }

    /** `scope { .. }` or `scope(max_concurrency = 4) { .. }`. */
    private fun parseScope() {
        val m = mark()
        wrapContextual()
        if (at(T.LPAREN)) {
            val close = closerOf(pos)
            val list = mark()
            advance()
            val limit = mark()
            if (atContextual("max_concurrency") && kind(pos + 1) === T.EQ && kind(pos + 2) === T.INTEGER) {
                advanceLabel()
                advance() // =
                parseLiteral()
                limit?.done(T.NAMED_ARGUMENT)
            } else {
                error("expected `max_concurrency = N`")
                limit?.drop()
            }
            if (!eat(T.RPAREN)) {
                error("expected `)`, found ${foundText()}")
                while (pos <= close) skipTokenTree()
            }
            list?.done(T.ARGUMENT_LIST)
        }
        parseBlock()
        m?.done(T.SCOPE_EXPR)
    }

    private fun parseWithTimeout() {
        val m = mark()
        wrapContextual()
        parseArgumentList()
        parseBlock()
        m?.done(T.WITH_TIMEOUT_EXPR)
    }

    /** `all { a(), b() }`: the arms are expressions directly inside a [T.STRUCT_LITERAL]. */
    private fun parseArmsForm(type: IElementType, minimum: Int) {
        val m = mark()
        val head = word(pos)
        wrapContextual()
        val arms = mark()
        val close = closerOf(pos)
        advance() // {
        var count = 0
        parseItems(T.RBRACE, "}", close) {
            count++
            parseBodyExpression()
        }
        if (count < minimum) error("`$head` needs at least $minimum concurrent ${if (minimum == 1) "arm" else "arms"}")
        arms?.done(T.STRUCT_LITERAL)
        m?.done(type)
    }

    /**
     * `quote { .. }`. A template names nothing in the scope around it, so its tokens stay plain
     * leaves; the grammar is only checked.
     */
    private fun parseQuote() {
        val m = mark()
        wrapContextual()
        quoteDepth++
        val close = closerOf(pos)
        if (probing || close < 0) parseBlock() else advanceOpaque(close + 1, firstProblem { parseBlock() })
        quoteDepth--
        m?.done(T.QUOTE_EXPR)
    }

    private companion object {
        val CONTROL_KEYWORDS = setOf(
            "if", "match", "for", "loop", "while", "continue", "break", "return", "recur", "region",
        )

        val KEYWORDS_AFTER_ASSERT = setOf("view", "self", "Self", "true", "false", "if", "match", "loop", "region")

        val TOKENS_AFTER_HEAD_NAME = setOf<IElementType?>(
            T.COMMA, T.FAT_ARROW, T.MINUS_EQ, T.RBRACKET, T.RPAREN, T.RBRACE, T.SEMICOLON, T.EQEQ, T.NEQ, T.LT, T.GT, T.LE, T.AMPAMP,
            T.QQ, T.DOTDOT, T.DOTDOT_EQ, T.EQ, T.PLUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.CARET, T.SHL,
            T.PLUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.CARET_EQ, T.SHL_EQ,
        )
    }
}
