// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * The type grammar and the attributes, bounds and rows built from types.
 *
 * A type has no node of its own: its names are [T.REFERENCE_EXPR] children of
 * the declaration that owns it, next to plain punctuation leaves. Inside the
 * type arguments of an expression the names stay plain leaves, so that they are
 * never looked up as values.
 */
internal abstract class BloodTypeParser(b: PsiBuilder) : BloodTokenCursor(b) {

    /** What a parsed type was, as far as the grammar around it depends on it. */
    protected enum class TypeShape { NONE, PATH, TUPLE, CLOSURE, FORWARDING_CLOSURE, OTHER }

    /** Shape of the last type [parseType] read. */
    protected var typeShape: TypeShape = TypeShape.NONE
        private set

    private var plainTypeNames: Boolean = false

    /** Whether the tokens before the cursor leave no other reading than a type: `view T`, `fn(T)`, `A -> T`. */
    private var onlyType: Boolean = false

    /** Whether a `dyn is` was read where it could also test a value named `dyn`. */
    protected var sawDynTest: Boolean = false

    /** Parses the operand of a `$` splice: a name or a parenthesized expression. */
    protected abstract fun parseSpliceOperand(): Boolean

    protected fun atSpliceStart(i: Int = pos): Boolean = quoteDepth > 0 && kind(i) === T.DOLLAR

    /** Parses one type. It ends before a `=>`, which starts the body of a brace closure. */
    protected fun parseType(): Boolean {
        val outer = onlyType
        try {
            return nested("type") {
                val callable = isCallableTypeStart()
                if (!parseTypeHead()) return@nested false
                if (!callable && at(T.ARROW)) {
                    // `A -> B` is a closure type with one parameter.
                    if (!parseTypeResult()) return@nested false
                    typeShape = parseClosureTypeTail()
                }
                true
            }
        } finally {
            onlyType = outer
        }
    }

    /** `-> R` */
    private fun parseTypeResult(): Boolean {
        advance() // ->
        onlyType = true
        return parseType()
    }

    /** Whether the type at the cursor, after any `view`, brings its own `->`. */
    private fun isCallableTypeStart(): Boolean {
        var i = pos
        while (isViewType(i)) i++
        return isKeyword(i, "fn") || kind(i) === T.PIPE || kind(i) === T.PIPE_PIPE || isArrowAfterParens(i)
    }

    private fun isArrowAfterParens(i: Int): Boolean {
        if (kind(i) !== T.LPAREN) return false
        val close = closerOf(i)
        return close >= 0 && kind(close + 1) === T.ARROW
    }

    private fun parseTypeHead(): Boolean {
        while (isViewType(pos)) {
            if (!isAfterViewValue(pos + 1)) onlyType = true
            advance()
        }
        when {
            isArrowAfterParens(pos) -> {
                advance()
                if (!parseTypeInputs(T.RPAREN, ")")) return false
                if (!parseTypeResult()) return false
                typeShape = parseClosureTypeTail()
            }
            atKeyword("fn") -> {
                advance()
                onlyType = true
                if (!expect(T.LPAREN, "(") || !parseTypeInputs(T.RPAREN, ")")) return false
                if (at(T.ARROW) && !parseTypeResult()) return false
                typeShape = TypeShape.OTHER
            }
            at(T.PIPE) || at(T.PIPE_PIPE) -> {
                val hasInputs = at(T.PIPE)
                advance()
                if (hasInputs && !parseTypeInputs(T.PIPE, "|")) return false
                if (at(T.ARROW) && !parseTypeResult()) return false
                typeShape = parseClosureTypeTail()
            }
            else -> return parseTypeAtom()
        }
        return true
    }

    /**
     * Whether `view` at [i] makes a view type rather than naming a type: only right before a type on
     * the same line.
     */
    protected fun isViewType(i: Int): Boolean {
        if (!isKeyword(i, "view") || newlineBefore(i + 1)) return false
        if (kind(i + 1) === T.IDENTIFIER && word(i + 1) in WORDS_AFTER_VIEW_NAME) return false
        return isTypeStart(i + 1)
    }

    /** Whether the token at [i] could also go on with a value named `view`: `view(x)`, `view[0]`, `view | x`. */
    protected fun isAfterViewValue(i: Int): Boolean = when (kind(i)) {
        T.LPAREN, T.LBRACKET, T.PIPE, T.PIPE_PIPE -> true
        else -> false
    }

    /** Whether the token at [i] can begin a type. */
    protected fun isTypeStart(i: Int): Boolean = when (kind(i)) {
        T.IDENTIFIER, T.LPAREN, T.LBRACKET, T.PIPE, T.PIPE_PIPE -> true
        T.KEYWORD -> word(i) == "view" || word(i) == "Self" || word(i) == "fn"
        else -> atSpliceStart(i)
    }

    /** `A, mut B` up to and including [close]; the opener is already consumed. */
    private fun parseTypeInputs(close: IElementType, spelling: String): Boolean {
        while (!eat(close)) {
            if (atKeyword("move") || atKeyword("mut")) advance()
            if (!parseType()) return false
            if (!eat(T.COMMA) && !at(close)) {
                error("expected `,` or `$spelling`")
                return false
            }
        }
        return true
    }

    /** The optional `from { a, b }` and `fails E` after a closure type's result. */
    private fun parseClosureTypeTail(): TypeShape {
        if (atContextual("from") && kind(pos + 1) === T.LBRACE) {
            wrapContextual()
            parseNameList()
        }
        if (!atContextual("fails")) return TypeShape.CLOSURE
        wrapContextual()
        if (!atContextual("E")) {
            error("a closure type forwards `fails E`")
            return TypeShape.CLOSURE
        }
        parseTypeName()
        return TypeShape.FORWARDING_CLOSURE
    }

    private fun parseTypeAtom(): Boolean {
        when {
            at(T.LBRACKET) -> {
                advance()
                if (!parseType()) return false
                if (eat(T.SEMICOLON) && !parseTypeSize()) return false
                if (!expect(T.RBRACKET, "]")) return false
                typeShape = TypeShape.OTHER
            }
            at(T.LPAREN) -> return parseParenthesizedType()
            atSpliceStart() -> {
                advance()
                if (!parseSpliceOperand()) return false
                typeShape = TypeShape.OTHER
            }
            atKeyword("Self") -> {
                advance()
                typeShape = TypeShape.PATH
            }
            atKeyword("mut") -> {
                error("mutability goes before the parameter name: write `mut x: T` instead of `x: mut T`")
                advance()
                return parseTypeAtom()
            }
            atContextual("dyn") -> {
                wrapContextual()
                if (!isTypeName(pos) && !atKeyword("Self")) {
                    error("`dyn` names a trait, as in `dyn Shape`")
                    return false
                }
                if (!onlyType && atContextual("is")) sawDynTest = true
                if (!parseTypeAtom()) return false
                typeShape = TypeShape.OTHER
            }
            atContextual("simd") && kind(pos + 1) === T.LT -> return parseSimdType()
            atContextual("buf") && kind(pos + 1) === T.LT -> {
                wrapContextual()
                if (!expect(T.LT, "<") || !parseType() || !expect(T.GT, ">")) return false
                typeShape = TypeShape.OTHER
            }
            atContextual("String") || atContextual("Substring") -> {
                error("`${word(pos)}` is not a type; write `str`")
                wrapContextual()
                typeShape = TypeShape.OTHER
            }
            atName() -> {
                parseTypePath()
                if (at(T.LT) && !parseTypeArguments()) return false
                typeShape = TypeShape.PATH
            }
            else -> {
                error("expected a type, found ${foundText()}")
                return false
            }
        }
        return true
    }

    private fun parseParenthesizedType(): Boolean {
        advance() // (
        if (eat(T.RPAREN)) {
            typeShape = TypeShape.OTHER
            return true
        }
        if (!parseType()) return false
        if (eat(T.RPAREN)) return true
        while (!eat(T.RPAREN)) {
            if (!eat(T.COMMA) && !newlineBefore()) {
                error("expected `,` or `)`")
                return false
            }
            if (!at(T.RPAREN) && !parseType()) return false
        }
        typeShape = TypeShape.TUPLE
        return true
    }

    private fun parseSimdType(): Boolean {
        wrapContextual()
        advance() // <
        if (!atName()) {
            error("expected numeric or bool SIMD lane type")
            return false
        }
        parseTypeName()
        if (!expect(T.COMMA, ",") || !parseTypeSize() || !expect(T.GT, ">")) return false
        typeShape = TypeShape.OTHER
        return true
    }

    /** A literal size without a suffix, or with one that holds at least 32 unsigned bits. */
    protected fun parseTypeSize(): Boolean {
        val valid = at(T.INTEGER) && SMALL_OR_SIGNED_SUFFIX.none { tokenText(pos).endsWith(it) }
        if (!valid) {
            error("expected literal type size")
            return false
        }
        advance()
        return true
    }

    private fun parseTypeName() {
        if (plainTypeNames) advance() else wrapReference()
    }

    /** `a.b.C`: the first segment is already known to be a name. */
    protected fun parseTypePath() {
        parseTypeName()
        while (eat(T.DOT)) {
            if (!isMemberName(pos)) {
                error("expected a name after `.`")
                return
            }
            parseTypeName()
        }
    }

    /** `<A, B>`; items may also be separated by line breaks. */
    protected fun parseTypeArguments(): Boolean {
        advance() // <
        while (true) {
            if (!parseType()) return false
            val comma = eat(T.COMMA)
            if (eat(T.GT)) return true
            if (!comma && !newlineBefore()) {
                error("expected `,` or `>` in type arguments")
                return false
            }
        }
    }

    /** The type arguments of an expression: a [T.TYPE_ARGUMENT_LIST] of plain leaves. */
    protected fun parseTypeArgumentList(): Boolean {
        val list = mark()
        val outer = plainTypeNames
        plainTypeNames = true
        try {
            return parseTypeArguments()
        } finally {
            plainTypeNames = outer
            list?.done(T.TYPE_ARGUMENT_LIST)
        }
    }

    /** `{ a, b }`: names separated by commas or line breaks. */
    protected fun parseNameList() {
        advance() // {
        while (!eat(T.RBRACE)) {
            if (atName()) {
                parseTypeName()
            } else {
                error("expected a name or `}`")
                recoverTo(T.COMMA)
                if (atEnd() || at(T.RPAREN) || at(T.RBRACKET) || declarationWord() != null) return
            }
            if (!eat(T.COMMA) && !at(T.RBRACE) && !newlineBefore()) error("expected `,` or `}` in name list")
        }
    }

    private companion object {
        /** After these words a type cannot start, so a `view` before them names a type. */
        val WORDS_AFTER_VIEW_NAME = setOf("from", "needs", "fails", "where", "in", "is", "as", "catch")

        val SMALL_OR_SIGNED_SUFFIX = listOf("u8", "u16", "i8", "i16", "i32", "i64")
    }
}
