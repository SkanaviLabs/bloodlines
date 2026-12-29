// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilder.Marker
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * Operators, operands and postfix chains.
 *
 * `literals` tells whether a `{` after a name may open a struct literal or a
 * trailing closure. It is false in the header of `if`, `while`, `for` and
 * `match` and in a contract, where the first such brace is the body.
 *
 * A dotted path is one flat [T.PATH_EXPR] (or the head of a
 * [T.CONSTRUCT_EXPR]); member access on anything else is a [T.FIELD_EXPR].
 */
internal abstract class BloodExpressionParser(b: PsiBuilder) : BloodPatternParser(b) {

    /** Parses an expression that starts with a keyword, a contextual head or a delimiter. */
    protected abstract fun parseControlForm(literals: Boolean)

    /** Whether the word at the cursor starts a form of [parseControlForm] rather than naming a value. */
    protected abstract fun isControlForm(literals: Boolean): Boolean

    protected abstract fun parseBlock()

    protected abstract fun parseBraceClosure()

    protected abstract fun parseTrailingBlockClosure()

    protected abstract fun parsePipeClosure(literals: Boolean)

    protected abstract fun parseCatchArms()

    // ---------------------------------------------------------------------
    // Expressions and operators
    // ---------------------------------------------------------------------

    /**
     * Parses one expression. With [range] false an `a..b` is left to the enclosing `for`,
     * comprehension or index, which gives it a meaning of its own.
     *
     * Returns false, with an error reported and nothing consumed, when no expression starts here.
     */
    protected fun parseExpression(literals: Boolean = true, range: Boolean = true): Boolean = nested("expression") {
        val m = mark()
        val start = pos
        lastRangeStart = -1
        if (!parseRange(literals, range)) {
            m?.drop()
            return@nested false
        }
        // A range is no place to assign to.
        val tokens = if (lastRangeStart == start) 0 else assignmentTokens()
        if (tokens == 0) {
            m?.drop()
            return@nested true
        }
        if (!at(T.EQ) && computedStart == start && computedEnd == pos) {
            error("a compound assignment needs a local, a field or an element on its left; name the result with `let` first")
        }
        advanceAs(if (tokens == 3) T.SHR_EQ else if (tokens == 2) T.PIPE_EQ else T.EQ, tokens)
        parseInCondition(literals, range)
        m?.done(T.ASSIGN_EXPR)
        true
    }

    /** Number of touching tokens that spell the assignment operator at the cursor, or 0. */
    private fun assignmentTokens(): Int = when (kind(pos)) {
        T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.CARET_EQ, T.SHL_EQ -> 1
        T.PIPE -> if (kind(pos + 1) === T.EQ && touchesNext(pos)) 2 else 0
        T.GT -> if (kind(pos + 1) === T.GT && kind(pos + 2) === T.EQ && touchesNext(pos) && touchesNext(pos + 1)) 3 else 0
        else -> 0
    }

    /** Parses an operand that is still part of the `if` condition around it. */
    protected fun parseInCondition(literals: Boolean, range: Boolean = true): Boolean {
        val outer = ifConditionDepth
        if (!literals && directlyInIfCondition()) ifConditionDepth = depth + 1
        val outerHeaderDepth = headerDepth
        if (!literals && headerDepth == depth) headerDepth = depth + 1
        try {
            return parseExpression(literals, range)
        } finally {
            ifConditionDepth = outer
            headerDepth = outerHeaderDepth
        }
    }

    /** Parses an expression inside delimiters or a body, where nothing of an enclosing header applies. */
    protected fun parseBodyExpression(): Boolean {
        val outer = bindsInBody
        bindsInBody = false
        try {
            return parseExpression()
        } finally {
            bindsInBody = outer
        }
    }

    /** Range of the last postfix chain through a call, a slice or another value nothing can be assigned to. */
    private var computedStart: Int = -1
    private var computedEnd: Int = -1

    /** Start of the last range [parseRange] built. */
    private var lastRangeStart: Int = -1

    private fun parseRange(literals: Boolean, range: Boolean): Boolean {
        val m = mark()
        val start = pos
        if (!parseCoalesce(literals)) {
            m?.drop()
            return false
        }
        if (!range || newlineBefore() || !atRangeOperator()) {
            m?.drop()
            return true
        }
        val operator = tokenText(pos)
        advance()
        if (operandIsMissing()) error("expected right operand after `$operator`") else parseCoalesce(literals)
        m?.done(T.RANGE_EXPR)
        while (!newlineBefore() && atRangeOperator()) {
            error("range operators cannot be chained; parenthesize one side")
            advance()
            if (!operandIsMissing()) parseCoalesce(literals)
        }
        lastRangeStart = start
        return true
    }

    protected fun atRangeOperator(): Boolean = at(T.DOTDOT) || at(T.DOTDOT_EQ)

    /** Whether the token at the cursor cannot start the operand that an operator needs. */
    private fun operandIsMissing(): Boolean = atEnd() || when (kind(pos)) {
        T.RPAREN, T.RBRACE, T.RBRACKET, T.SEMICOLON, T.COMMA -> true
        else -> declarationWord() != null
    }

    /** `a ?? b ?? c`, which groups to the right. */
    private fun parseCoalesce(literals: Boolean): Boolean {
        var m = mark()
        if (!parseCatchOperand(literals)) {
            m?.drop()
            return false
        }
        val open = ArrayList<Marker?>()
        while (at(T.QQ)) {
            if (open.size < MAX_CHAIN) open.add(m) else m?.drop()
            advance()
            m = mark()
            if (operandIsMissing()) {
                error("`??` needs a fallback after it: write (f()?)? to unwrap both fails and Option")
                break
            }
            if (!parseCatchOperand(literals)) break
        }
        m?.drop()
        for (i in open.indices.reversed()) open[i]?.done(T.BINARY_EXPR)
        return true
    }

    /** End of the last `catch { .. }` read as a suffix, which no binary operator may follow. */
    protected var lastCatchEnd: Int = -1
        private set

    private fun parseCatchOperand(literals: Boolean): Boolean {
        var m = mark()
        if (!parseOperators(literals, 0)) {
            m?.drop()
            return false
        }
        while (atContextual("catch") && !newlineBefore() && kind(pos + 1) === T.LBRACE) {
            val outer = m?.precede()
            wrapContextual()
            parseCatchArms()
            m?.done(T.CATCH_EXPR)
            m = outer
            lastCatchEnd = pos
        }
        m?.drop()
        return true
    }

    private class Infix(val level: Int, val type: IElementType, val tokens: Int = 1)

    /** Parses operands joined by operators that bind at least as tightly as [minLevel]. */
    protected fun parseOperators(literals: Boolean, minLevel: Int): Boolean {
        var m = mark()
        if (!parsePrefixed(literals)) {
            m?.drop()
            return false
        }
        var links = 0
        var flat = false
        while (true) {
            val test = isTestWord(pos)
            val infix = if (test) null else infixOperator()
            val level = if (test) IS_LEVEL else infix?.level ?: break
            if (level < minLevel) break
            flat = links == MAX_CHAIN
            val outer = if (flat) null else m?.precede()
            if (infix != null) parseInfix(infix, literals) else parseIsTest(literals)
            if (flat) continue
            m?.done(if (test) T.IS_EXPR else T.BINARY_EXPR)
            m = outer
            links++
        }
        if (flat) m?.done(T.BINARY_EXPR) else m?.drop()
        return true
    }

    private fun parseInfix(infix: Infix, literals: Boolean) {
        val spelling = tokenText(pos) + if (infix.tokens == 2) tokenText(pos + 1) else ""
        advanceAs(infix.type, infix.tokens)
        if (operandIsMissing()) error("expected right operand after `$spelling`") else parseOperators(literals, infix.level + 1)
    }

    /** End of the last `is` test, which a line-less next arm may follow. */
    protected var lastTestEnd: Int = -1
        private set

    private fun parseIsTest(literals: Boolean) {
        wrapContextual() // is
        if (bindsInBody) {
            parsePattern(matching = true, braces = literals)
        } else {
            val pattern = mark()
            val start = pos
            parsePattern(matching = true, braces = literals)
            if (pos > start) pattern?.done(T.PATTERN) else pattern?.drop()
        }
        lastTestEnd = pos
    }

    /** The binary operator at the cursor, unless it assigns or starts the next line's statement. */
    private fun infixOperator(): Infix? {
        val type = kind(pos)
        val simple = INFIX_OPERATORS[type]
        if (simple != null) {
            if ((type === T.PIPE || type === T.MINUS) && isLinePrefix()) return null
            if (type === T.PIPE && assignmentTokens() != 0) return null
            return simple
        }
        if (type !== T.GT) return null
        if (!touchesNext(pos)) return GREATER
        return when (kind(pos + 1)) {
            T.EQ -> GREATER_EQUAL
            T.GT -> if (assignmentTokens() != 0) null else SHIFT_RIGHT
            else -> GREATER
        }
    }

    private fun parsePrefixed(literals: Boolean): Boolean {
        val open = ArrayList<Marker?>()
        while (at(T.BANG) || at(T.TILDE) || at(T.MINUS) && !isSignedNumber()) {
            if (open.size == MAX_CHAIN) {
                error("expression nesting exceeds maximum parser depth")
                while (at(T.BANG) || at(T.TILDE) || at(T.MINUS)) advance()
                break
            }
            open.add(mark())
            advance()
        }
        val parsed = when {
            open.isNotEmpty() && operandIsMissing() -> {
                error("expected operand after `${tokenText(pos - 1)}`")
                false
            }
            else -> parsePostfix(literals)
        }
        for (i in open.indices.reversed()) open[i]?.done(T.UNARY_EXPR)
        return parsed || open.isNotEmpty()
    }

    private fun isSignedNumber(): Boolean = at(T.MINUS) && (kind(pos + 1) === T.INTEGER || kind(pos + 1) === T.FLOAT)

    // ---------------------------------------------------------------------
    // Operands
    // ---------------------------------------------------------------------

    /** What a parsed operand was, as far as the tokens after it depend on it. */
    private enum class Shape {
        /** A bare name. */
        NAME,

        /** A name after a dot. */
        MEMBER,

        /** `.Variant`. */
        VARIANT,

        /** `Name<T>` or `a.name<T>` without a call. */
        APPLIED,
        CALL,

        /** `f?` or `(f?)`, which must not be called. */
        PROPAGATED,
        SPLICE,

        /** `name@#hash`. */
        PINNED,
        OTHER,
    }

    private enum class BraceSuffix { NONE, LITERAL, CLOSURE }

    /** An operand with its postfix chain; a leading `move` covers the whole chain. */
    private fun parsePostfix(literals: Boolean): Boolean {
        if (!atKeyword("move")) return parsePostfixChain(literals)
        val m = mark()
        advance()
        if (operandIsMissing()) error("expected an operand after `move`") else parsePostfixChain(literals)
        m?.done(T.MOVE_EXPR)
        return true
    }

    private fun parsePostfixChain(literals: Boolean): Boolean {
        var m = mark()
        val start = pos
        var computed = false
        // `all { .. }` read as a name keeps its brace for the enclosing header.
        val headBeforeBrace = isExpressionHead(pos) && !atContextual("assert") && kind(pos + 1) === T.LBRACE
        val taggable = atName()
        val primary = parsePrimary(literals, headBeforeBrace)
        if (primary == null) {
            m?.drop()
            return false
        }
        var shape: Shape = primary
        var first = true
        while (true) {
            val nameBefore = shape == Shape.NAME || shape == Shape.MEMBER
            val outer: Marker?
            when {
                at(T.DOT) && !isLeadingDotLiteral() -> {
                    outer = m?.precede()
                    advance()
                    if (at(T.DOLLAR) && quoteDepth > 0) {
                        advance()
                        parseSpliceOperand()
                    } else {
                        parseMemberName()
                    }
                    m?.done(T.FIELD_EXPR)
                    shape = Shape.MEMBER
                }
                at(T.STRING_START) && first && taggable && nameBefore && kind(pos - 1) !== T.INTEGER && touchesPrevious() -> {
                    outer = m?.precede()
                    parseStringLiteral()
                    m?.done(T.TAGGED_STRING_EXPR)
                    shape = Shape.OTHER
                }
                at(T.LPAREN) && !newlineBefore() -> {
                    if (shape == Shape.PROPAGATED) error("put '?' after the call: f(x)?")
                    outer = m?.precede()
                    parseCallSuffix(literals)
                    m?.done(T.CALL_EXPR)
                    shape = Shape.CALL
                    computed = true
                }
                at(T.LBRACKET) && !newlineBefore() -> {
                    outer = m?.precede()
                    if (parseIndexSuffix()) computed = true
                    m?.done(T.INDEX_EXPR)
                    shape = Shape.OTHER
                }
                at(T.QUESTION) -> {
                    outer = m?.precede()
                    advance()
                    m?.done(T.PROPAGATE_EXPR)
                    shape = Shape.PROPAGATED
                    computed = true
                }
                (nameBefore || shape == Shape.PINNED || shape == Shape.SPLICE && quoteDepth > 0) && isTypeArgumentStart() -> {
                    outer = m?.precede()
                    parseTypeArgumentList()
                    shape = parseAppliedSuffix(literals)
                    m?.done(if (shape == Shape.CALL) T.CALL_EXPR else T.TYPE_APPLICATION_EXPR)
                }
                isTurbofish() -> {
                    outer = m?.precede()
                    if (quoteDepth == 0) error("type arguments follow the name directly: `id<u64>()`")
                    advance()
                    advance()
                    parseTypeArgumentList()
                    parseCallSuffix(literals)
                    m?.done(T.CALL_EXPR)
                    shape = Shape.CALL
                }
                at(T.LBRACE) -> when (braceSuffix(shape, literals, headBeforeBrace && first)) {
                    BraceSuffix.NONE -> break
                    BraceSuffix.CLOSURE -> {
                        outer = m?.precede()
                        parseClosureSuffix()
                        m?.done(T.CALL_EXPR)
                        shape = Shape.OTHER
                    }
                    BraceSuffix.LITERAL -> {
                        outer = m?.precede()
                        parseStructLiteral()
                        m?.done(T.CONSTRUCT_EXPR)
                        shape = Shape.OTHER
                    }
                }
                atContextual("as") && isCastTarget(pos + 1) -> {
                    outer = m?.precede()
                    error("Blood has no `as` cast; call an explicit conversion method such as `.to_u64()` instead")
                    advance() // a plain leaf: `as` is no keyword here
                    parsePrimary(literals, false)
                    m?.done(T.OLD_SYNTAX_EXPR)
                    shape = Shape.OTHER
                }
                else -> break
            }
            m = outer
            first = false
        }
        m?.drop()
        if (computed) {
            computedStart = start
            computedEnd = pos
        }
        return true
    }

    /** `::<`, which only a quote may write before type arguments. */
    private fun isTurbofish(): Boolean = at(T.COLON) && kind(pos + 1) === T.COLON && kind(pos + 2) === T.LT

    private fun isCastTarget(i: Int): Boolean = !newlineBefore() && !newlineBefore(i) &&
        (isPlainWord(i) && !word(i)!!.startsWith("r#") || isTypeHead(i) || isKeyword(i, "Self"))

    /**
     * What the `{` at the cursor means after an operand of [shape]. In a header it opens the body,
     * except where the compiler can tell that the header goes on after the closing brace.
     */
    private fun braceSuffix(shape: Shape, literals: Boolean, headBeforeBrace: Boolean): BraceSuffix {
        if (!at(T.LBRACE) || newlineBefore()) return BraceSuffix.NONE
        val nameBefore = shape == Shape.NAME || shape == Shape.MEMBER
        if (literals) {
            return when {
                nameBefore && closureHeader() != ClosureHeader.NONE -> BraceSuffix.CLOSURE
                nameBefore || shape == Shape.VARIANT || shape == Shape.APPLIED -> BraceSuffix.LITERAL
                shape == Shape.SPLICE && quoteDepth > 0 -> BraceSuffix.LITERAL
                else -> BraceSuffix.NONE
            }
        }
        if (headBeforeBrace) return BraceSuffix.NONE
        val literalHead = nameBefore || shape == Shape.VARIANT || shape == Shape.APPLIED || shape == Shape.SPLICE
        if (literalHead && directlyInIfCondition()) {
            val opensLiteral = when (braceShape()) {
                BraceShape.FIELDS -> ifConditionReadsLiterals || isTestedByIs(pos)
                BraceShape.SHORTHAND -> ifConditionReadsLiterals && isTestedByIs(pos)
                // `if $T { ..$fields } is p`; `..$stmts;` would splice statements.
                BraceShape.OTHER -> kind(pos + 1) === T.DOTDOT && isTestedByIs(pos) && kind(pos + 4) !== T.SEMICOLON
            }
            if (opensLiteral) return BraceSuffix.LITERAL
        }
        if (header == Header.NONE || depth != headerDepth) return BraceSuffix.NONE
        if (literalHead && isBeforeBody(pos) && braceShape() == BraceShape.FIELDS) {
            error("a struct literal cannot be written unparenthesized in this header; write `(T { ... })`")
            return BraceSuffix.LITERAL
        }
        if (nameBefore || shape == Shape.APPLIED) if (refuseHeaderClosure()) return BraceSuffix.CLOSURE
        return BraceSuffix.NONE
    }

    /** Whether another brace follows the one at [open] on the same line, which leaves that one no body. */
    private fun isBeforeBody(open: Int): Boolean {
        val after = afterBraces(open)
        return kind(after) === T.LBRACE && !newlineBefore(after)
    }

    /** Reports a closure where only a header's body can start; it is still parsed as a closure. */
    private fun refuseHeaderClosure(): Boolean {
        if (header == Header.NONE || depth != headerDepth) return false
        if (closureHeader() == ClosureHeader.NONE && !isBeforeBody(pos)) return false
        error(
            when (header) {
                Header.FOR ->
                    "trailing brace closure cannot be written unparenthesized in a `for` header; write `f({ x => ... })` or `(f { x => ... })`"
                Header.WHILE ->
                    "trailing brace closure cannot be written unparenthesized in a condition; write `while f({ x => ... }) { ... }` or `while (f { x => ... }) { ... }`"
                else ->
                    "trailing brace closure cannot be written unparenthesized in a condition; write `if f({ x => ... }) { ... }` or `if (f { x => ... }) { ... }`"
            },
        )
        return true
    }

    /** The call or closure after `Name<T>`. */
    private fun parseAppliedSuffix(literals: Boolean): Shape {
        if (at(T.LPAREN) && !newlineBefore()) {
            parseCallSuffix(literals)
            return Shape.CALL
        }
        if (literals && at(T.LBRACE) && !newlineBefore() && closureHeader() != ClosureHeader.NONE) {
            parseBraceClosure()
            return Shape.CALL
        }
        return Shape.APPLIED
    }

    /** `(arguments)` and the closure written after them on the same line. */
    private fun parseCallSuffix(literals: Boolean) {
        if (!at(T.LPAREN)) {
            error("expected `(`, found ${foundText()}")
            return
        }
        parseArgumentList()
        if (newlineBefore()) return
        if (at(T.LBRACE)) {
            if (literals || refuseHeaderClosure()) parseClosureSuffix()
        } else if ((literals || directlyInIfCondition() && ifConditionReadsLiterals) && isTrailingPipeClosure()) {
            parsePipeClosure(literals)
        }
    }

    private fun parseClosureSuffix() {
        if (closureHeader() == ClosureHeader.NONE) parseTrailingBlockClosure() else parseBraceClosure()
    }

    /** Parses an operand without its postfix chain; returns null when none starts here. */
    private fun parsePrimary(literals: Boolean, headBeforeBrace: Boolean): Shape? {
        when (kind(pos)) {
            T.STRING_START, T.RAW_STRING, T.BYTE_STRING, T.C_STRING, T.CHAR, T.INTEGER, T.FLOAT -> parseLiteral()
            T.MINUS -> {
                val m = mark()
                advance()
                if (at(T.INTEGER) || at(T.FLOAT)) parseLiteral() else error("expected a number after `-`")
                m?.done(T.UNARY_EXPR)
            }
            T.LPAREN -> return parseParenthesized()
            T.LBRACKET -> parseList()
            T.LBRACE -> if (closureHeader() != ClosureHeader.NONE) parseBraceClosure() else parseBlock()
            T.PIPE, T.PIPE_PIPE -> parsePipeClosure(literals)
            T.DOLLAR -> {
                parseDollar()
                return Shape.SPLICE
            }
            T.QUESTION -> if (kind(pos + 1) === T.INTEGER) parseNumberedHole() else return unexpected()
            T.DOT -> return parseDotPrimary(literals)
            T.IDENTIFIER, T.KEYWORD -> when {
                isControlForm(literals) -> parseControlForm(literals)
                atKeyword("true") || atKeyword("false") -> parseLiteral()
                atName() || atKeyword("self") -> return parsePath(literals, headBeforeBrace)
                atKeyword("Self") -> {
                    if (kind(pos + 1) !== T.DOT) error("`Self` is no value here; name the type to build it")
                    return parsePath(literals, headBeforeBrace)
                }
                else -> return unexpected()
            }
            else -> return unexpected()
        }
        return Shape.OTHER
    }

    private fun unexpected(): Shape? {
        error("expected expression, found ${foundText()}")
        return null
    }

    /** `a.b.c`, with the struct literal that may follow it: `m.Point { x: 1 }`. */
    private fun parsePath(literals: Boolean, headBeforeBrace: Boolean): Shape {
        val m = mark()
        if (literals && isExpressionHead(pos) && !atContextual("assert") && kind(pos + 1) === T.LBRACE) {
            error("`${word(pos)}` names no value before a `{`")
        }
        if (atKeyword("self") || atKeyword("Self")) advance() else wrapReference()
        if (at(T.PIN) && touchesPrevious()) {
            m?.done(T.PATH_EXPR)
            val pinned = m?.precede()
            advance()
            pinned?.done(T.PINNED_EXPR)
            return Shape.PINNED
        }
        return finishPath(m, Shape.NAME, literals, headBeforeBrace)
    }

    private fun finishPath(m: Marker?, head: Shape, literals: Boolean, headBeforeBrace: Boolean): Shape {
        var shape = head
        while (at(T.DOT) && isMemberName(pos + 1) && !isLeadingDotLiteral()) {
            advance()
            parseMemberName()
            shape = Shape.MEMBER
        }
        if (braceSuffix(shape, literals, headBeforeBrace && shape == head) == BraceSuffix.LITERAL) {
            parseStructLiteral()
            m?.done(T.CONSTRUCT_EXPR)
            return Shape.OTHER
        }
        m?.done(T.PATH_EXPR)
        return shape
    }

    /** `.Variant`, `.Variant { .. }` or the inferred literal `.{ .. }`. */
    private fun parseDotPrimary(literals: Boolean): Shape {
        val m = mark()
        advance() // .
        if (at(T.LBRACE)) {
            parseStructLiteral()
            m?.done(T.CONSTRUCT_EXPR)
            return Shape.OTHER
        }
        if (!isMemberName(pos)) {
            error("expected a variant name or `{` after `.`")
            m?.done(T.ERROR_EXPR)
            return Shape.OTHER
        }
        parseMemberName()
        return finishPath(m, Shape.VARIANT, literals, headBeforeBrace = false)
    }

    // ---------------------------------------------------------------------
    // Literals
    // ---------------------------------------------------------------------

    protected fun parseLiteral() {
        val m = mark()
        if (at(T.STRING_START)) parseStringLiteral() else parseLiteralToken()
        m?.done(T.LITERAL_EXPR)
    }

    /** Consumes a literal other than an interpolated string, and reports it when it is not finished. */
    override fun parseLiteralToken() {
        val type = kind(pos)
        val end = next(pos)
        val head = tokenText(pos)
        val split = pos + 1 < end
        while (pos + 1 < end) advance()
        val tail = tokenText(pos)
        advance()
        when (type) {
            T.RAW_STRING -> {
                val hashes = head.drop(1).takeWhile { it == '#' }
                val closed = tail.endsWith("\"" + hashes) && (split || head.length >= 3 + 2 * hashes.length)
                if (!closed) error("unterminated raw string literal")
            }
            T.BYTE_STRING, T.C_STRING -> if (head.length < 3 || !head.endsWith("\"")) error("unterminated string literal")
            T.CHAR -> when {
                head.length < 2 || !head.endsWith("'") -> error("unterminated character literal")
                !isSingleCharacter(head) -> error("expected one character in quotes")
            }
        }
    }

    /** Whether one character or one escape stands between the quotes; the escape itself is not checked here. */
    private fun isSingleCharacter(literal: String): Boolean {
        val content = literal.substring(1, literal.length - 1)
        return ESCAPE.matches(content) || content != "\\" && content.codePointCount(0, content.length) == 1
    }

    /**
     * Parses an interpolated string as a [T.STRING_LITERAL]. Its pieces stay leaves; `$name` and
     * `${expression}` become a [T.STRING_HOLE] each.
     */
    override fun parseStringLiteral() = parseString(interpolated = true)

    /** With [interpolated] false, as in the title of a test, a `$` is text like any other. */
    protected fun parseString(interpolated: Boolean) {
        val literal = mark()
        val end = next(pos)
        if (depth >= MAX_DEPTH) {
            error("string interpolation nesting exceeds maximum parser depth")
            while (pos < end) advance()
            literal?.done(T.STRING_LITERAL)
            return
        }
        depth++
        val closed = closerOf(pos) >= 0
        advance()
        while (pos < end) {
            val type = kind(pos)
            when {
                type === T.STRING_NAME_START && interpolated -> parseNameHole()
                type === T.STRING_INTERP_START && interpolated -> parseExpressionHole(end)
                else -> advance()
            }
        }
        depth--
        if (!closed) error("unterminated string literal")
        literal?.done(T.STRING_LITERAL)
    }

    override fun skipString() = parseStringLiteral()

    private fun parseNameHole() {
        val hole = mark()
        advance() // $
        if (at(T.IDENTIFIER)) {
            val name = word(pos)
            if (name in T.HARD_KEYWORDS && name != "self" && name != "view") {
                error("bare `$$name` is a keyword, not a variable name: write `\${r#$name}` to interpolate an escaped binding")
            }
            wrapReference()
        }
        hole?.done(T.STRING_HOLE)
    }

    private fun parseExpressionHole(end: Int) {
        val hole = mark()
        val close = closerOf(pos)
        advance() // ${
        when {
            at(T.BAD_CHARACTER) -> error("string interpolation nesting exceeds maximum parser depth")
            atEnd() -> error("empty interpolation hole")
            // A plain name stays directly in its hole, like `$name`.
            at(T.IDENTIFIER) && isEnd(pos + 1) && !isControlForm(true) -> wrapReference()
            else -> {
                val outerCondition = ifConditionDepth
                val outerHeader = header
                val outerScrutinee = inScrutinee
                ifConditionDepth = 0
                header = Header.NONE
                inScrutinee = false
                parseBodyExpression()
                ifConditionDepth = outerCondition
                header = outerHeader
                inScrutinee = outerScrutinee
                if (!atEnd()) error("expected one expression in interpolation hole")
            }
        }
        val holeEnd = if (close < 0) end else close
        while (pos < holeEnd) if (at(T.IDENTIFIER)) wrapReference() else skipTokenTree()
        if (pos == close) advance()
        hole?.done(T.STRING_HOLE)
    }

    // ---------------------------------------------------------------------
    // Delimited expressions
    // ---------------------------------------------------------------------

    private fun parseParenthesized(): Shape {
        val close = closerOf(pos)
        val m = mark()
        advance() // (
        if (eat(T.RPAREN)) {
            m?.done(T.TUPLE_EXPR)
            return Shape.OTHER
        }
        parseExpression()
        val propagates = kind(pos - 1) === T.QUESTION
        val tuple = at(T.COMMA)
        if (tuple) {
            advance()
            parseItems(T.RPAREN, ")", close) { parseExpression() }
        } else if (!eat(T.RPAREN)) {
            error("expected `)`, found ${foundText()}")
            skipToCloser(close)
        }
        m?.done(if (tuple) T.TUPLE_EXPR else T.PAREN_EXPR)
        return if (propagates && !tuple) Shape.PROPAGATED else Shape.OTHER
    }

    /** Leaves a broken group: skips to its closer at [close], or stays put when it has none. */
    private fun skipToCloser(close: Int) {
        while (pos <= close) skipTokenTree()
    }

    /**
     * Parses items up to and including [closer], separated by commas or line breaks. The opener is
     * already consumed; [close] is where it is closed, or -1. Recovery never leaves the group, and
     * gives an unclosed one up at its first problem.
     */
    protected fun parseItems(closer: IElementType, spelling: String, close: Int, parseItem: () -> Boolean) {
        while (!eat(closer)) {
            if (atEnd() || close < 0 && (declarationWord() != null || at(T.RBRACE))) {
                error("unclosed delimiter (missing `$spelling`)")
                return
            }
            val start = pos
            val parsed = parseItem()
            if (parsed && (eat(T.COMMA) || at(closer) || newlineBefore() && pos > start)) continue
            if (parsed) error("expected `,` or `$spelling`")
            if (close < 0) {
                error("expected `$spelling`")
                return
            }
            recoverTo(T.COMMA)
            if (!eat(T.COMMA) && !at(closer) && pos == start) skipTokenTree()
        }
    }

    protected fun parseList() {
        val close = closerOf(pos)
        val m = mark()
        advance() // [
        if (eat(T.RBRACKET)) {
            m?.done(T.LIST_EXPR)
            return
        }
        val parsed = parseListItem()
        if (parsed && atKeyword("for")) {
            parseComprehension()
            if (!eat(T.RBRACKET)) {
                error("expected `]`, found ${foundText()}")
                skipToCloser(close)
            }
            m?.done(T.COMPREHENSION_EXPR)
            return
        }
        if (parsed && at(T.SEMICOLON)) {
            advance()
            parseTypeSize()
            if (!eat(T.RBRACKET)) {
                error("expected `]`, found ${foundText()}")
                skipToCloser(close)
            }
        } else {
            if (!at(T.RBRACKET) && !eat(T.COMMA) && !newlineBefore()) {
                error("expected `,` or `]`")
                recoverTo(T.COMMA)
                eat(T.COMMA)
            }
            parseItems(T.RBRACKET, "]", close, ::parseListItem)
        }
        m?.done(T.LIST_EXPR)
    }

    /** An item of a list or an argument; in a quote also a whole `..$list` splice. */
    private fun parseListItem(): Boolean {
        if (!at(T.DOTDOT) || !atSpliceStart(pos + 1)) return parseExpression()
        advance()
        advance()
        return parseSpliceOperand()
    }

    /** `for pattern in move? source if filter`, a [T.FOR_EXPR] whose binders the whole list sees. */
    private fun parseComprehension() {
        val m = mark()
        advance() // for
        parsePattern(matching = false)
        if (eat(T.COLON)) parseType()
        if (atContextual("in")) {
            wrapContextual()
            if (atKeyword("move")) advance()
            parseIterable(literals = true)
        } else {
            error("expected `in` in comprehension")
        }
        if (eatKeyword("if")) parseExpression()
        m?.done(T.FOR_EXPR)
    }

    /** `source` or `start..end`, where the bounds belong to the loop and form no range value. */
    protected fun parseIterable(literals: Boolean): Boolean {
        val m = mark()
        if (!parseExpression(literals, range = false)) {
            m?.drop()
            return false
        }
        if (!atRangeOperator()) {
            m?.drop()
            return true
        }
        advance()
        parseExpression(literals, range = false)
        m?.done(T.RANGE_EXPR)
        return true
    }

    /**
     * `(a, b, label: c, ..base)`. The labels fill one struct parameter, and the [T.SPREAD_FIELD] after
     * them gives its other fields. Without a label before it, `..` can only splice.
     */
    protected fun parseArgumentList() {
        val close = closerOf(pos)
        val list = mark()
        advance() // (
        var labeled = false
        parseItems(T.RPAREN, ")", close) {
            val argument = mark()
            if (atName() && kind(pos + 1) === T.COLON) {
                labeled = true
                advanceLabel()
                advance() // :
                val parsed = parseExpression()
                argument?.done(T.NAMED_ARGUMENT)
                parsed
            } else if (labeled && at(T.DOTDOT)) {
                argument?.drop()
                parseUpdate(T.RPAREN, "a call's labels")
            } else {
                if (labeled && !at(T.COMMA)) {
                    error("a positional argument cannot follow a label: write positional arguments first, or label this argument")
                }
                if (atKeyword("mut") || atKeyword("move")) advance() else refuseViewModifier(pos + 1)
                val parsed = parseListItem()
                if (parsed) argument?.done(T.ARGUMENT) else argument?.drop()
                parsed
            }
        }
        list?.done(T.ARGUMENT_LIST)
    }

    /** `f(view x)`: arguments borrow without a word for it. */
    private fun refuseViewModifier(operand: Int) {
        if (!atKeyword("view") || newlineBefore(operand)) return
        val startsOperand = when (kind(operand)) {
            T.IDENTIFIER -> !isContextual(operand, "is") && !isContextual(operand, "as")
            T.INTEGER, T.FLOAT, T.CHAR, T.RAW_STRING, T.BYTE_STRING, T.C_STRING -> true
            T.STRING_START -> !touchesNext(pos) // `view"v"` is a tagged string
            T.KEYWORD -> word(operand) in KEYWORDS_STARTING_OPERANDS
            else -> false
        }
        if (!startsOperand) return
        error("`view` is not a call-argument modifier: pass the value directly (arguments borrow by default)")
        advance()
    }

    /** Parses `[index]`, or `[from..to]`, for which it returns true. */
    private fun parseIndexSuffix(): Boolean {
        val close = closerOf(pos)
        advance() // [
        val m = mark()
        if (!atRangeOperator() && !parseExpression(range = false)) {
            m?.drop()
            skipToCloser(close)
            return false
        }
        val slice = atRangeOperator()
        if (slice) {
            val inclusive = at(T.DOTDOT_EQ)
            advance()
            if (!at(T.RBRACKET)) parseExpression(range = false)
            else if (inclusive) error("expected right operand after `..=`")
            m?.done(T.RANGE_EXPR)
        } else {
            m?.drop()
        }
        if (!eat(T.RBRACKET)) {
            error("expected `]`, found ${foundText()}")
            skipToCloser(close)
        }
        return slice
    }

    /**
     * Parses `{ label: value, short, ..base }` as a [T.STRUCT_LITERAL]. Labels are leaves and
     * shorthand fields are direct [T.REFERENCE_EXPR] children, which is how field references find
     * them.
     */
    protected fun parseStructLiteral() {
        val close = closerOf(pos)
        val m = mark()
        advance() // {
        parseItems(T.RBRACE, "}", close) {
            when {
                at(T.DOTDOT) -> parseUpdate(T.RBRACE, "a struct literal's fields")
                !atName() -> {
                    error("expected a field label or `..`")
                    false
                }
                kind(pos + 1) === T.COLON -> {
                    advanceLabel()
                    advance() // :
                    parseBodyExpression()
                }
                else -> {
                    wrapReference()
                    if (!at(T.COMMA) && !at(T.RBRACE) && newlineBefore()) markMissingComma()
                    true
                }
            }
        }
        m?.done(T.STRUCT_LITERAL)
    }

    /** `..base`, which must be the last entry before [closer]; in a quote also a `..$fields` splice. */
    private fun parseUpdate(closer: IElementType, entries: String): Boolean {
        val spread = mark()
        advance() // ..
        val parsed = parseBodyExpression()
        spread?.done(T.SPREAD_FIELD)
        if (parsed && !at(closer) && !(at(T.COMMA) && kind(pos + 1) === closer)) {
            error("`..` ends $entries")
        }
        return parsed
    }

    // ---------------------------------------------------------------------
    // Holes and splices
    // ---------------------------------------------------------------------

    /** `$x: T` is a typed hole; `$x` and `$(expression)` splice into the enclosing quote. */
    private fun parseDollar() {
        val m = mark()
        advance() // $
        if (quoteDepth == 0 && at(T.LPAREN)) error("expected a hole name after `$`")
        parseSpliceOperand()
        if (quoteDepth == 0 && at(T.COLON) && !isTurbofish()) {
            advance()
            parseHoleType()
            m?.done(T.HOLE_EXPR)
        } else {
            m?.done(T.SPLICE_EXPR)
        }
    }

    override fun parseSpliceOperand(): Boolean {
        if (at(T.LPAREN)) {
            val outer = quoteDepth
            quoteDepth = 0
            parseParenthesized()
            quoteDepth = outer
            return true
        }
        if (!atName()) {
            error("expected a name or `(` after `$`")
            return false
        }
        val m = mark()
        wrapReference()
        m?.done(T.PATH_EXPR)
        return true
    }

    /** `?1: T`. */
    private fun parseNumberedHole() {
        val m = mark()
        advance() // ?
        advance()
        if (expect(T.COLON, ":")) parseHoleType()
        m?.done(T.HOLE_EXPR)
    }

    private fun parseHoleType() {
        val type = mark()
        val start = pos
        parseType()
        if (pos > start) type?.done(T.TYPE_EXPR) else type?.drop()
    }

    private companion object {
        /** One escape, valid or not: `\n`, `\x41` or `\u{1F600}`. */
        val ESCAPE = Regex("""\\(?:x[^\\]{0,2}|u\{[^}]*\}?|.)""")

        /** `is` binds between `&&` and `==`. */
        const val IS_LEVEL = 3

        val GREATER = Infix(5, T.GT)
        val GREATER_EQUAL = Infix(5, T.GE, tokens = 2)
        val SHIFT_RIGHT = Infix(9, T.SHR, tokens = 2)

        /** Every binary operator that the parsing lexer leaves whole. */
        val INFIX_OPERATORS: Map<IElementType?, Infix> = listOf(
            Infix(1, T.PIPE_PIPE), Infix(2, T.AMPAMP), Infix(4, T.EQEQ), Infix(4, T.NEQ), Infix(5, T.LT), Infix(5, T.LE),
            Infix(6, T.PIPE), Infix(7, T.CARET), Infix(8, T.AMP), Infix(9, T.SHL), Infix(10, T.PLUS), Infix(10, T.MINUS),
            Infix(11, T.STAR), Infix(11, T.SLASH), Infix(11, T.PERCENT),
        ).associateBy { it.type }

        val KEYWORDS_STARTING_OPERANDS = setOf(
            "view", "self", "Self", "true", "false", "if", "match", "for", "loop", "while", "region",
        )
    }
}
