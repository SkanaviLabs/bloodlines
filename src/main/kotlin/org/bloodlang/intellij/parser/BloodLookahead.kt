// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import org.bloodlang.intellij.BloodTypes as T

/**
 * The questions the expression grammar answers by reading ahead: whether a `<`
 * opens type arguments, whether a `{` is a closure, a struct literal or a body,
 * and whether a line-leading `|` starts a closure.
 *
 * Each answer follows the compiler's parser (`compiler/syntax/parse` of Blood
 * 0.0.29), because the same tokens have more than one plausible reading.
 */
internal abstract class BloodLookahead(b: PsiBuilder) : BloodTypeParser(b) {

    // ---------------------------------------------------------------------
    // Closure headers
    // ---------------------------------------------------------------------

    /** How the tokens after a `{` read as the header of a brace closure. */
    protected enum class ClosureHeader {
        /** An ordinary block or a struct literal. */
        NONE,

        /** `{ => `, `{ x, y: T => `. */
        BINDERS,

        /** `{ (x: T, y) -> R => `. */
        PARENTHESIZED,

        /** `{ (x) => `, which the compiler refuses: parentheses need a return type. */
        MISSING_RETURN_TYPE,

        /** `{ x -> R => `, which the compiler refuses: a return type needs parentheses. */
        MISSING_PARENTHESES,
    }

    private enum class BinderList { UNPARENTHESIZED, PARENTHESIZED, PIPES }

    protected fun closureHeader(open: Int = pos): ClosureHeader {
        if (kind(open) !== T.LBRACE) return ClosureHeader.NONE
        val first = open + 1
        return when {
            kind(first) === T.FAT_ARROW -> ClosureHeader.BINDERS
            kind(first) === T.LPAREN -> parenthesizedClosureHeader(first + 1)
            isKeyword(first, "mut") || isKeyword(first, "move") || isParameterName(first) -> plainClosureHeader(first)
            else -> ClosureHeader.NONE
        }
    }

    private fun plainClosureHeader(start: Int): ClosureHeader {
        var i = start
        while (true) {
            val separator = skipBinder(i, BinderList.UNPARENTHESIZED)
            when (kind(separator)) {
                T.FAT_ARROW -> return ClosureHeader.BINDERS
                T.COMMA -> {
                    if (kind(separator + 1) === T.FAT_ARROW) return ClosureHeader.BINDERS
                    i = separator + 1
                }
                T.ARROW -> return if (kind(skipType(separator + 1)) === T.FAT_ARROW) {
                    ClosureHeader.MISSING_PARENTHESES
                } else {
                    ClosureHeader.NONE
                }
                else -> return ClosureHeader.NONE
            }
        }
    }

    private fun parenthesizedClosureHeader(start: Int): ClosureHeader {
        var i = start
        while (kind(i) !== T.RPAREN) {
            val separator = skipBinder(i, BinderList.PARENTHESIZED)
            i = when {
                isEnd(separator) -> return ClosureHeader.NONE
                kind(separator) === T.COMMA -> separator + 1
                kind(separator) === T.RPAREN || newlineBefore(separator) -> separator
                else -> return ClosureHeader.NONE
            }
        }
        return when (kind(i + 1)) {
            T.FAT_ARROW -> ClosureHeader.MISSING_RETURN_TYPE
            T.ARROW -> if (kind(skipType(i + 2)) === T.FAT_ARROW) {
                ClosureHeader.PARENTHESIZED
            } else {
                ClosureHeader.NONE
            }
            else -> ClosureHeader.NONE
        }
    }

    /** Index after `mut? name (: Type)?` at [start], or [NOWHERE] when that is not a binder of [list]. */
    private fun skipBinder(start: Int, list: BinderList): Int {
        var i = start
        if (isKeyword(i, "mut") || isKeyword(i, "move")) i++
        else if (isKeyword(i, "view") && !newlineBefore(i + 1) && isParameterName(i + 1)) i++
        if (!isParameterName(i)) return NOWHERE
        val after = i + 1
        if (kind(after) !== T.COLON) return if (isAfterBinder(after, list)) after else NOWHERE
        val end = skipType(after + 1)
        if (end == NOWHERE) return NOWHERE
        val ends = when (list) {
            BinderList.UNPARENTHESIZED -> kind(end) === T.COMMA || kind(end) === T.FAT_ARROW
            BinderList.PARENTHESIZED -> kind(end) === T.COMMA || kind(end) === T.RPAREN || newlineBefore(end)
            BinderList.PIPES -> kind(end) === T.COMMA || kind(end) === T.PIPE || newlineBefore(end)
        }
        return if (ends) end else NOWHERE
    }

    private fun isAfterBinder(i: Int, list: BinderList): Boolean = when (kind(i)) {
        T.COMMA, T.FAT_ARROW, T.RPAREN, T.ARROW -> true
        T.PIPE -> list == BinderList.PIPES
        else -> list != BinderList.UNPARENTHESIZED && newlineBefore(i)
    }

    /** Index after the type at [start], or [NOWHERE] when no type can be read there. */
    private fun skipType(start: Int): Int = probe(start) {
        if (parseType()) pos else NOWHERE
    } ?: NOWHERE

    /** Whether the `|` at [open], first on its line, opens a closure instead of continuing with a bitwise or. */
    protected fun isPipeClosureHeader(open: Int): Boolean {
        if (kind(open) !== T.PIPE) return false
        var i = open + 1
        var binders = 0
        var annotated = false
        while (true) {
            var separator = skipBinder(i, BinderList.PIPES)
            if (isEnd(separator)) return false
            binders++
            if (separator > i + 1) annotated = true
            if (kind(separator) === T.COMMA) {
                if (kind(separator + 1) !== T.PIPE) {
                    i = separator + 1
                    continue
                }
                separator++
            }
            if (kind(separator) === T.PIPE) {
                if (kind(separator + 1) === T.EQ && touchesNext(separator)) return false
                // `a\n|b\n|c` stays two bitwise ors.
                return !newlineBefore(separator) || annotated || binders > 1
            }
            if (!newlineBefore(separator)) return false
            i = separator
        }
    }

    /** Whether a same-line `|` after a call opens a trailing closure: only a typed first parameter tells it from a bitwise or. */
    protected fun isTrailingPipeClosure(): Boolean {
        if (!at(T.PIPE) || newlineBefore() || newlineBefore(pos + 1)) return false
        var name = pos + 1
        if (isKeyword(name, "mut") || isKeyword(name, "move") || isKeyword(name, "view") && kind(name + 1) !== T.COLON) name++
        return isParameterName(name) && !newlineBefore(name) && kind(name + 1) === T.COLON && !newlineBefore(name + 1)
    }

    // ---------------------------------------------------------------------
    // Type arguments
    // ---------------------------------------------------------------------

    /**
     * Whether the `<` at the cursor opens the type arguments of the name before it. `f<T>(x)` and
     * `Vec<u8>.new` do; `a < b || c > (d)` compares.
     */
    protected fun isTypeArgumentStart(): Boolean {
        if (!at(T.LT) || newlineBefore() || !isTypeStart(pos + 1)) return false
        val end = probe { if (parseGuardedTypeArguments()) pos else NOWHERE } ?: NOWHERE
        if (end == NOWHERE) return false
        return when (kind(end)) {
            T.LPAREN, T.LBRACE, T.DOT, T.RPAREN, T.RBRACKET, T.RBRACE, T.COMMA, T.SEMICOLON -> true
            else -> isEnd(end) || newlineBefore(end)
        }
    }

    /**
     * Reads `<A, B>` as [parseTypeArguments] does, but refuses the readings that a comparison with a
     * closure, a splice or a test next to it would also have: `g(a < b, |x| from { x }, d > (0))`,
     * `a < x\n||\nb > (d)` and `g(a < x, dyn is .None, b > (d))`.
     */
    private fun parseGuardedTypeArguments(): Boolean {
        advance() // <
        var separated = false
        while (true) {
            if (atSpliceStart() && !isTypeLikeSplice(pos)) return false
            val item = pos
            val pipe = at(T.PIPE) || at(T.PIPE_PIPE)
            sawDynTest = false
            if (!parseType() || sawDynTest) return false
            if (pipe && separated && endsWithCeiling(item)) return false
            val comma = eat(T.COMMA)
            if (at(T.GT)) {
                advance()
                return true
            }
            if (!comma) {
                if (!newlineBefore()) return false
                val guarded = pipe && separated
                if (guarded && !at(T.PIPE) && !at(T.PIPE_PIPE) && !isTypeOnlyStart()) return false
            }
            separated = true
        }
    }

    /** Whether the type from [start] to the cursor ends with a closure's `from { .. }`. */
    private fun endsWithCeiling(start: Int): Boolean {
        if (kind(pos - 1) !== T.RBRACE) return false
        return (start until pos).any { isContextual(it, "from") && closerOf(it + 1) == pos - 1 }
    }

    /** Whether the cursor is at a type that no expression could start with. */
    private fun isTypeOnlyStart(): Boolean = when {
        atKeyword("fn") || atKeyword("Self") -> true
        atContextual("dyn") -> !newlineBefore(pos + 1) && (isTypeName(pos + 1) || isKeyword(pos + 1, "Self")) &&
            !isContextual(pos + 1, "is") && !isContextual(pos + 1, "as") && !isContextual(pos + 1, "catch")
        atKeyword("view") -> isViewType(pos) && !isAfterViewValue(pos + 1)
        else -> false
    }

    /** `$(mk(i))` can stand for a type argument; `$(mk(i + 1))` is an operand of a comparison. */
    private fun isTypeLikeSplice(dollar: Int): Boolean {
        if (kind(dollar + 1) !== T.LPAREN) return true
        val close = closerOf(dollar + 1)
        if (close <= dollar + 2) return false
        return (dollar + 2 until close).all {
            when (kind(it)) {
                T.IDENTIFIER, T.KEYWORD, T.INTEGER, T.FLOAT, T.COMMA, T.DOT, T.ARROW, T.DOLLAR, T.SEMICOLON,
                T.LT, T.GT, T.LPAREN, T.RPAREN, T.LBRACKET, T.RBRACKET -> true
                else -> false
            }
        }
    }

    // ---------------------------------------------------------------------
    // Braces in conditions
    // ---------------------------------------------------------------------

    /** How the start of a brace reads as struct fields. */
    protected enum class BraceShape { FIELDS, SHORTHAND, OTHER }

    /** Classifies the brace at [open] by its first field marker, without reading field values. */
    protected fun braceShape(open: Int = pos): BraceShape {
        var i = open + 1
        while (true) {
            if (kind(i) === T.RBRACE) return BraceShape.SHORTHAND
            if (kind(i) === T.DOTDOT) {
                // `..$stmts;` splices statements: only a block separates its entries with `;`.
                val statements = atSpliceStart(i + 1) && (i == open + 1 || kind(i + 3) === T.SEMICOLON)
                return if (statements) BraceShape.OTHER else BraceShape.FIELDS
            }
            if (!isName(i)) return BraceShape.OTHER
            when (kind(i + 1)) {
                T.COMMA -> return BraceShape.FIELDS
                T.COLON -> return if (kind(i + 2) === T.COLON) BraceShape.OTHER else BraceShape.FIELDS
                T.RBRACE -> return BraceShape.SHORTHAND
                else -> if (!newlineBefore(i + 1)) return BraceShape.OTHER
            }
            i++
        }
    }

    /** Index after the brace group at [open], or [NOWHERE] when it is not closed. */
    protected fun afterBraces(open: Int): Int {
        if (kind(open) !== T.LBRACE) return NOWHERE
        val close = closerOf(open)
        return if (close < 0) NOWHERE else close + 1
    }

    /** Whether the brace at [open] closes right before an `is` test. */
    protected fun isTestedByIs(open: Int): Boolean = isTestWord(afterBraces(open))

    protected fun isTestedByIsOrBranch(open: Int): Boolean {
        val after = afterBraces(open)
        return isTestWord(after) || kind(after) === T.LBRACE && !newlineBefore(after)
    }

    /** Whether the cursor sits directly in an `if` condition, not in a nested operand or block. */
    protected fun directlyInIfCondition(): Boolean = ifConditionDepth != 0 && depth == ifConditionDepth

    /** Whether the cursor sits in a pattern that an `is` directly in an `if` condition tests. */
    protected fun directlyInIfPattern(): Boolean = ifConditionDepth != 0 && depth == ifConditionDepth + 1

    /**
     * Whether the first `{` of the condition at the cursor is a struct literal: `if P { a: 1 } is ..`.
     * Otherwise that brace is the branch.
     */
    protected fun conditionReadsLiterals(): Boolean {
        var i = pos
        while (!isEnd(i)) {
            when (kind(i)) {
                T.SEMICOLON, T.RPAREN, T.RBRACKET, T.RBRACE -> return false
                T.LBRACE -> return i != pos && !cannotHeadLiteral(i - 1) && isTestedByIs(i)
                T.LPAREN, T.LBRACKET -> {
                    val close = closerOf(i)
                    if (close < 0) return false
                    i = close + 1
                }
                else -> {
                    // `a.is` names a member.
                    if (isContextual(i, "is") && (i == pos || kind(i - 1) !== T.DOT)) return false
                    i = next(i)
                }
            }
        }
        return false
    }

    private fun cannotHeadLiteral(i: Int): Boolean = when (kind(i)) {
        T.STRING_END, T.RAW_STRING, T.BYTE_STRING, T.C_STRING, T.CHAR, T.RBRACKET, T.QUESTION -> true
        T.INTEGER, T.FLOAT -> kind(i - 1) !== T.DOT
        T.KEYWORD -> (word(i) == "true" || word(i) == "false") && kind(i - 1) !== T.DOT
        else -> false
    }

    /** Whether the braces at [open] hold a `=>` outside of nested delimiters, as arms and closures do. */
    protected fun holdsArrow(open: Int): Boolean {
        val close = closerOf(open)
        var i = open + 1
        while (i < close) {
            i = when (kind(i)) {
                T.FAT_ARROW -> return true
                T.LPAREN, T.LBRACKET, T.LBRACE -> closerOf(i).takeIf { it >= 0 }?.plus(1) ?: return false
                else -> next(i)
            }
        }
        return false
    }

    /** Whether the same-line brace at [open] lists `match` arms. */
    protected fun opensArms(open: Int): Boolean {
        if (kind(open) !== T.LBRACE || newlineBefore(open)) return false
        var i = open + 1
        while (!isEnd(i)) {
            when (kind(i)) {
                T.FAT_ARROW -> return true
                T.COLON, T.ARROW, T.LT, T.EQ, T.SEMICOLON, T.RPAREN, T.RBRACKET, T.RBRACE -> return false
                T.LPAREN, T.LBRACKET, T.LBRACE -> {
                    val close = closerOf(i)
                    if (close < 0) return false
                    i = close + 1
                }
                else -> i = next(i)
            }
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Line starts
    // ---------------------------------------------------------------------

    /**
     * Whether the token at [i] leads its line and touches what follows as a sign or a closure's `|`
     * does. It then starts a new statement or item instead of continuing the expression before it.
     */
    protected fun isLinePrefix(i: Int = pos): Boolean {
        if (!newlineBefore(i) || !touchesNext(i)) return false
        return kind(i) === T.MINUS || kind(i) === T.PIPE && isPipeClosureHeader(i)
    }

    /** Whether the line-leading `.` at the cursor starts a variant or an inferred literal, not a member access. */
    protected fun isLeadingDotLiteral(): Boolean {
        if (!newlineBefore()) return false
        if (kind(pos + 1) === T.LBRACE) return true
        if (kind(pos + 1) !== T.IDENTIFIER) return false
        val name = word(pos + 1)!!
        return name[0] in 'A'..'Z'
    }

    protected companion object {
        /** An index past every token, with room to add small offsets: reads as the end of the file. */
        const val NOWHERE = Int.MAX_VALUE / 2
    }
}
