// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import org.bloodlang.intellij.BloodTypes as T

/**
 * The pattern grammar.
 *
 * Patterns stay flat inside the node that owns them (`let`, `for`, an arm, an
 * `is` test, a [T.PATTERN]): paths are [T.REFERENCE_EXPR], new names are
 * [T.BINDER], labels and punctuation are leaves.
 */
internal abstract class BloodPatternParser(b: PsiBuilder) : BloodLookahead(b) {

    protected abstract fun parseStringLiteral()

    protected abstract fun parseLiteralToken()

    /**
     * Parses `A | B | ..`.
     *
     * In a [matching] pattern a capitalized bare name is a variant or constant to compare with; in a
     * binding one every bare name binds, except between the `|` of alternatives. Without [braces] a `{` after the pattern may open a body, so
     * it reads as fields only where the compiler reads it so. Without [alternatives] a `|` ends the
     * pattern.
     */
    protected fun parsePattern(
        matching: Boolean,
        braces: Boolean = true,
        alternatives: Boolean = true,
    ): Boolean = nested("pattern") {
        val first = matching || alternatives && kind(pos + 1) === T.PIPE
        if (!parseSinglePattern(first, braces)) return@nested false
        while (alternatives && at(T.PIPE)) {
            advance()
            if (!parseSinglePattern(matching = true, braces)) return@nested false
        }
        true
    }

    private fun parseSinglePattern(matching: Boolean, braces: Boolean): Boolean {
        if (atKeyword("mut")) {
            error("pattern bindings cannot be marked `mut`; omit `mut` to bind a local copy")
            advance()
        }
        when {
            atKeyword("_") -> advance()
            at(T.LPAREN) -> return parsePatternItems(matching)
            at(T.LBRACKET) -> {
                error("Blood has no slice patterns (`[a, ..rest]`): use an if check with len()/indexing")
                skipTokenTree()
            }
            at(T.MINUS) -> {
                advance()
                if (!at(T.INTEGER) && !at(T.FLOAT)) {
                    error("expected a number after `-`")
                    return false
                }
                advance()
                refuseRangePattern()
            }
            at(T.INTEGER) || at(T.FLOAT) -> {
                advance()
                refuseRangePattern()
            }
            at(T.CHAR) -> {
                parseLiteralToken()
                refuseRangePattern()
            }
            at(T.STRING_START) -> parseStringLiteral()
            at(T.RAW_STRING) -> parseLiteralToken()
            atKeyword("true") || atKeyword("false") -> advance()
            atSpliceStart() -> parseSplicePattern(matching, braces)
            at(T.DOT) || atKeyword("Self") || atName() -> parsePathPattern(matching, braces)
            else -> {
                error("expected a pattern, found ${foundText()}")
                return false
            }
        }
        return true
    }

    private fun refuseRangePattern() {
        if (!at(T.DOTDOT) && !at(T.DOTDOT_EQ)) return
        error("Blood has no range patterns (`a..b`, `a..=b`): use an if guard: x if x >= a && x <= b")
        advance()
        if (at(T.MINUS)) advance()
        if (at(T.INTEGER) || at(T.FLOAT) || at(T.CHAR)) advance()
    }

    /** `(a, b)`: a group, a tuple or the positional fields of a variant. */
    private fun parsePatternItems(matching: Boolean): Boolean {
        val close = closerOf(pos)
        advance() // (
        while (!eat(T.RPAREN)) {
            if (at(T.DOTDOT)) {
                error("a positional pattern names every field: write `_` for one you skip")
                advance()
            } else if (!parsePattern(matching)) {
                return recoverPatternItems(close)
            }
            if (!eat(T.COMMA) && !at(T.RPAREN) && !newlineBefore()) {
                error("expected `,` or `)`")
                return recoverPatternItems(close)
            }
        }
        return true
    }

    private fun recoverPatternItems(close: Int): Boolean {
        while (pos <= close) skipTokenTree()
        return close >= 0
    }

    /** `Path`, `.Variant`, `Path { fields }`, `Path(items)` or a plain name. */
    private fun parsePathPattern(matching: Boolean, braces: Boolean) {
        val first = pos
        val nameIsAlone = !at(T.DOT) && !atKeyword("Self") && !(kind(pos + 1) === T.DOT && touchesNext(pos))
        val fieldsFollow = when (kind(first + 1)) {
            T.LPAREN -> !newlineBefore(first + 1)
            T.LBRACE -> braces || patternFieldsFollow(first + 1)
            else -> false
        }
        if (nameIsAlone && !fieldsFollow) {
            if (matching && startsUppercase(first)) wrapReference() else declareBinder()
            return
        }
        if (atKeyword("Self")) {
            advance()
        } else {
            if (eat(T.DOT) && !isMemberName(pos)) {
                error("expected a variant name after `.`")
                return
            }
            wrapReference()
        }
        while (at(T.DOT) && touchesPrevious()) {
            advance()
            if (!parseMemberName()) return
        }
        parseVariantFields(matching, braces)
    }

    private fun startsUppercase(i: Int): Boolean = word(i)!!.first().isUpperCase()

    private fun parseVariantFields(matching: Boolean, braces: Boolean) {
        if (at(T.LBRACE) && (braces || patternFieldsFollow(pos))) {
            parsePatternFields(matching)
        } else if (at(T.LPAREN) && !newlineBefore()) {
            if (kind(pos + 1) === T.RPAREN) error("a variant without fields is matched without parentheses")
            parsePatternItems(matching)
        }
    }

    /**
     * Whether the brace at [open], after a pattern path in a header, holds the pattern's fields. The
     * header's body starts at the next brace then. Before a brace on a new line, `{ a }` holds fields
     * only on the line of its variant; `{}` is a body there, and the next brace a statement.
     */
    private fun patternFieldsFollow(open: Int): Boolean {
        val after = afterBraces(open)
        when (kind(after)) {
            T.AMPAMP, T.PIPE_PIPE -> return true
            T.LBRACE -> return !newlineBefore(after) || when (braceShape(open)) {
                BraceShape.FIELDS -> true
                BraceShape.SHORTHAND -> !newlineBefore(open) && kind(open + 1) !== T.RBRACE
                BraceShape.OTHER -> false
            }
            null -> return false
            else -> {}
        }
        val alternative = kind(after) === T.PIPE
        val inIf = directlyInIfPattern()
        if (!inIf && !alternative) return false
        val tested = inIf && isTestWord(after)
        val readsLiterals = inIf && ifConditionReadsLiterals
        return when (braceShape(open)) {
            BraceShape.FIELDS -> tested || alternative || readsLiterals
            BraceShape.SHORTHAND -> tested && readsLiterals || alternative && !isLinePrefix(after)
            BraceShape.OTHER -> false
        }
    }

    /** `{ name: pattern, short, .. }`; in a quote also a `..$fields` splice. */
    private fun parsePatternFields(matching: Boolean) {
        val close = closerOf(pos)
        advance() // {
        while (!eat(T.RBRACE)) {
            if (at(T.DOTDOT)) {
                advance()
                if (atSpliceStart()) {
                    advance() // $
                    parseSpliceOperand()
                }
                eat(T.COMMA)
                if (!at(T.RBRACE)) error("`..` ends a pattern's fields")
                continue
            }
            if (atKeyword("mut") && kind(pos + 1) !== T.COLON) {
                error("pattern bindings cannot be marked `mut`; omit `mut` to bind a local copy")
                advance()
            }
            val parsed = when {
                !atName() -> {
                    error(if (atEnd()) "unclosed delimiter (missing `}`)" else "expected a pattern field")
                    false
                }
                kind(pos + 1) === T.COLON -> {
                    advanceLabel()
                    advance() // :
                    parsePattern(matching)
                }
                else -> {
                    // Always a new name, even when a constant is called the same.
                    declareBinder()
                    if (!at(T.COMMA) && !at(T.RBRACE)) markMissingComma()
                    true
                }
            }
            if (parsed && (eat(T.COMMA) || at(T.RBRACE) || newlineBefore())) continue
            if (parsed) error("expected `,` or `}`")
            if (close < 0) return
            recoverTo(T.COMMA)
            eat(T.COMMA)
            if (at(T.RPAREN) || at(T.RBRACKET)) advance()
        }
    }

    /**
     * Puts an empty [T.COMMA] after a shorthand field that a line break separates from the next one,
     * so that both spellings look the same to field references.
     */
    protected fun markMissingComma() {
        val separator = mark()
        mark()?.done(T.COMMA)
        separator?.done(T.COMMA)
    }

    /** `$p`, `$t { .. }`, `$t.$v` or `$t.V`, the last two with fields in braces or parentheses, inside a quote. */
    private fun parseSplicePattern(matching: Boolean, braces: Boolean) {
        advance() // $
        if (!parseSpliceOperand()) return
        if (at(T.DOT) && touchesPrevious()) {
            advance()
            if (at(T.DOLLAR)) {
                advance()
                if (!parseSpliceOperand()) return
            } else if (!parseMemberName()) {
                return
            }
            parseVariantFields(matching, braces)
            return
        }
        if (at(T.LBRACE) && (braces || patternFieldsFollow(pos))) parsePatternFields(matching)
    }
}
