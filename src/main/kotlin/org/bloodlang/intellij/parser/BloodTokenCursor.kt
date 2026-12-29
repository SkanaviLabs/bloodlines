// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilder.Marker
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * Token access, lookahead, error reporting and recovery shared by all parts of
 * the Blood grammar.
 *
 * All significant tokens are indexed once, so looking at any token and finding
 * the closer of any delimiter takes constant time. Grammar code reads the index
 * only; [PsiBuilder] is touched by [mark], [advance] and [error] alone. That
 * makes every grammar function usable as pure lookahead: inside [probe] nothing
 * reaches the builder and the first error ends the attempt.
 *
 * A string literal spans several tokens (its text, escapes and holes), so
 * lookahead steps with [next] rather than by adding one.
 */
internal abstract class BloodTokenCursor(private val b: PsiBuilder) {

    private val types: Array<IElementType?>
    private val words: Array<String?>
    private val starts: IntArray
    private val ends: IntArray
    private val following: IntArray
    private val closers: IntArray
    private val lineBreaks: BooleanArray
    private val count: Int

    /** Index of the current token. */
    protected var pos: Int = 0
        private set

    /** Nesting of recursive expressions, types, patterns and strings, bounded by [MAX_DEPTH]. */
    protected var depth: Int = 0

    /** Number of enclosing `quote` templates; `$` splices inside them and opens a hole elsewhere. */
    protected var quoteDepth: Int = 0

    /** The expression depth of the `if` condition being parsed, 0 outside of one. */
    protected var ifConditionDepth: Int = 0

    /** Whether that condition's first `{` is a struct literal tested by `is`, not the branch. */
    protected var ifConditionReadsLiterals: Boolean = false

    /** The `for`/`if`/`while` whose header is being parsed, and the expression depth of that header. */
    protected var header: Header = Header.NONE
    protected var headerDepth: Int = 0

    /** Whether a `match` scrutinee is being parsed. */
    protected var inScrutinee: Boolean = false

    /** Whether binders of an `is` pattern are visible in the body of an `if` or `while`. */
    protected var bindsInBody: Boolean = false

    private var dry: Boolean = false
    private var lastErrorPos: Int = -1

    protected enum class Header { NONE, IF, WHILE, FOR }

    init {
        val text = b.originalText
        var raw = 0
        var total = 0
        while (true) {
            val type = b.rawLookup(raw++) ?: break
            if (!isTrivia(type)) total++
        }
        count = total
        types = arrayOfNulls(total + 1)
        words = arrayOfNulls(total + 1)
        starts = IntArray(total + 1)
        ends = IntArray(total + 1)
        following = IntArray(total + 1)
        closers = IntArray(total + 1) { -1 }
        lineBreaks = BooleanArray(total + 1)

        val canonicalWords = HashMap<String, String>()
        var index = 0
        var lineBreak = false
        for (i in 0 until raw - 1) {
            if (i and 0x3FF == 0) ProgressManager.checkCanceled()
            val type = b.rawLookup(i) ?: break
            val start = b.rawTokenTypeStart(i)
            val end = b.rawTokenTypeStart(i + 1)
            if (isTrivia(type)) {
                if (!lineBreak) lineBreak = (start until end).any { text[it] == '\n' || text[it] == '\r' }
                continue
            }
            types[index] = type
            starts[index] = start
            ends[index] = end
            following[index] = index + 1
            lineBreaks[index] = lineBreak
            if (type === T.IDENTIFIER || type === T.KEYWORD) {
                val word = text.subSequence(start, end).toString()
                words[index] = canonicalWords.getOrPut(word) { word }
            }
            lineBreak = false
            index++
        }
        starts[total] = text.length
        ends[total] = text.length
        following[total] = total
        lineBreaks[total] = lineBreak
        linkDelimiters(text)
    }

    private fun isTrivia(type: IElementType): Boolean = type in T.WHITESPACE_SET || type in T.COMMENT_SET

    /**
     * Pairs every delimiter with its closer and every string start with the token after the literal.
     * A closer that skips over openers of another kind leaves those unclosed; the pieces of a string
     * and of its holes never pair with anything outside of them.
     */
    private fun linkDelimiters(text: CharSequence) {
        val open = IntArray(count + 1)
        var size = 0
        var rawStart = 0
        for (i in 0 until count) {
            when (val type = types[i]) {
                T.LPAREN, T.LBRACKET, T.LBRACE, T.STRING_START, T.STRING_INTERP_START -> open[size++] = i
                T.RPAREN, T.RBRACKET, T.RBRACE, T.STRING_END, T.STRING_INTERP_END -> {
                    val opener = openerOf(type)
                    var k = size - 1
                    while (k >= 0) {
                        val candidate = types[open[k]]
                        if (candidate === opener) break
                        if (candidate === T.STRING_INTERP_START || candidate === T.STRING_START) k = 0
                        k--
                    }
                    if (k >= 0) {
                        closers[open[k]] = i
                        if (type === T.STRING_END) following[open[k]] = i + 1
                        size = k
                    }
                }
                T.RAW_STRING -> {
                    // A raw string is lexed line by line.
                    val continues = i > 0 && types[i - 1] === T.RAW_STRING && endsWithLineBreak(text, i - 1)
                    if (!continues) rawStart = i
                    following[rawStart] = i + 1
                }
                else -> {}
            }
        }
        while (size > 0) {
            val unclosed = open[--size]
            if (types[unclosed] === T.STRING_START) following[unclosed] = count
        }
    }

    private fun endsWithLineBreak(text: CharSequence, index: Int): Boolean {
        val last = text[ends[index] - 1]
        return last == '\n' || last == '\r'
    }

    private fun openerOf(closer: IElementType?): IElementType = when (closer) {
        T.RPAREN -> T.LPAREN
        T.RBRACKET -> T.LBRACKET
        T.RBRACE -> T.LBRACE
        T.STRING_END -> T.STRING_START
        else -> T.STRING_INTERP_START
    }

    // ---------------------------------------------------------------------
    // Looking at tokens
    // ---------------------------------------------------------------------

    protected fun kind(i: Int): IElementType? = if (i < count) types[i] else null

    protected fun word(i: Int): String? = if (i < count) words[i] else null

    protected fun tokenText(i: Int): String = b.originalText.subSequence(starts[i], ends[i]).toString()

    /** Index of the token after the one at [i], stepping over a whole string literal. */
    protected fun next(i: Int): Int = following[i.coerceAtMost(count)]

    /** Index of the closer that matches the delimiter at [i], or -1 when it is never closed. */
    protected fun closerOf(i: Int): Int = closers[i]

    /** Whether a line break separates the token at [i] from the one before it. */
    protected fun newlineBefore(i: Int = pos): Boolean = lineBreaks[i.coerceAtMost(count)]

    /** Whether nothing separates the token at [i] from the token after it. */
    protected fun touchesNext(i: Int): Boolean = i + 1 < count && ends[i] == starts[i + 1]

    /** Whether nothing separates the current token from the one before it. */
    protected fun touchesPrevious(): Boolean = pos > 0 && touchesNext(pos - 1)

    /** End of the file, or of the interpolation hole that is being parsed. */
    protected fun isEnd(i: Int): Boolean = i >= count || types[i] === T.STRING_INTERP_END

    protected fun atEnd(): Boolean = isEnd(pos)

    protected fun atFileEnd(): Boolean = pos >= count

    protected fun at(type: IElementType): Boolean = kind(pos) === type

    protected fun isKeyword(i: Int, word: String): Boolean = kind(i) === T.KEYWORD && word(i) == word

    protected fun atKeyword(word: String): Boolean = isKeyword(pos, word)

    /** Whether the token at [i] is the word [word], which is reserved only where the grammar asks for it. */
    protected fun isContextual(i: Int, word: String): Boolean = kind(i) === T.IDENTIFIER && word(i) == word

    protected fun atContextual(word: String): Boolean = isContextual(pos, word)

    // ---------------------------------------------------------------------
    // Names
    // ---------------------------------------------------------------------

    /**
     * Whether the token at [i] is an infix `is`. A line-leading `is(` calls a function of that name and
     * `is:` is a label; `is (a, b)` and `is .Some` go on with the line before.
     */
    protected fun isTestWord(i: Int): Boolean =
        isContextual(i, "is") && !(newlineBefore(i) && (kind(i + 1) === T.COLON || kind(i + 1) === T.LPAREN && touchesNext(i)))

    protected fun isTypeHead(i: Int): Boolean = kind(i) === T.IDENTIFIER && word(i) in T.TYPE_HEAD_WORDS

    protected fun isExpressionHead(i: Int): Boolean = kind(i) === T.IDENTIFIER && word(i) in EXPRESSION_HEADS

    protected fun isContextWord(i: Int): Boolean = kind(i) === T.IDENTIFIER && word(i) in T.CONTEXTUAL_WORDS

    /** An identifier with no role in any position. */
    protected fun isPlainWord(i: Int): Boolean =
        kind(i) === T.IDENTIFIER && !isContextWord(i) && !isExpressionHead(i) && !isTypeHead(i)

    /** Whether the token at [i] can name a declaration, a binding, a field or a label. */
    protected fun isName(i: Int): Boolean = kind(i) === T.IDENTIFIER || isKeyword(i, "view")

    /** Whether the token at [i] can start the path of a type or trait: not a built-in type form such as `buf<..>`. */
    protected fun isTypeName(i: Int): Boolean = isName(i) && when {
        !isTypeHead(i) -> true
        isContextual(i, "buf") || isContextual(i, "simd") -> kind(i + 1) !== T.LT
        else -> false
    }

    protected fun atName(): Boolean = isName(pos)

    /** Whether the token at [i] can follow a `.`: any name, a keyword or a tuple index. */
    protected fun isMemberName(i: Int): Boolean = when (kind(i)) {
        T.IDENTIFIER -> true
        T.KEYWORD -> word(i) != "mut" && word(i) != "move"
        T.INTEGER -> tokenText(i).all { it in '0'..'9' }
        else -> false
    }

    /** Whether the token at [i] can name a parameter, or is the `_` that ignores one. */
    protected fun isParameterName(i: Int): Boolean = isName(i) || isKeyword(i, "_")

    // ---------------------------------------------------------------------
    // Consuming tokens
    // ---------------------------------------------------------------------

    protected fun mark(): Marker? = if (dry) null else b.mark()

    protected fun advance() {
        if (pos >= count) return
        if (!dry) b.advanceLexer()
        pos++
    }

    /** Consumes [tokens] touching tokens as the one operator leaf they spell. */
    protected fun advanceAs(type: IElementType, tokens: Int) {
        if (tokens == 1) {
            advance()
            return
        }
        val m = mark()
        repeat(tokens) { advance() }
        m?.collapse(type)
    }

    /** Consumes one operator as [org.bloodlang.intellij.BloodLexer] spells it, or any other single token. */
    private fun advanceOperator() {
        val second = if (touchesNext(pos)) kind(pos + 1) else null
        when {
            at(T.PIPE) && second === T.EQ -> advanceAs(T.PIPE_EQ, 2)
            at(T.GT) && second === T.EQ -> advanceAs(T.GE, 2)
            at(T.GT) && second === T.GT ->
                if (kind(pos + 2) === T.EQ && touchesNext(pos + 1)) advanceAs(T.SHR_EQ, 3) else advanceAs(T.SHR, 2)
            else -> advance()
        }
    }

    /**
     * Consumes the tokens before index [end] as plain leaves, apart from string literals, and reports
     * [problem] where it was found.
     */
    protected fun advanceOpaque(end: Int, problem: Problem?) {
        while (pos < end) {
            if (problem != null && problem.at in pos until next(pos)) error(problem.message)
            if (at(T.STRING_START)) skipString() else advanceOperator()
        }
        if (problem != null && problem.at >= pos) error(problem.message)
    }

    protected fun eat(type: IElementType): Boolean {
        if (!at(type)) return false
        advance()
        return true
    }

    protected fun eatKeyword(word: String): Boolean {
        if (!atKeyword(word)) return false
        advance()
        return true
    }

    protected fun expect(type: IElementType, spelling: String): Boolean {
        if (eat(type)) return true
        error("expected `$spelling`, found ${foundText()}")
        return false
    }

    /** Consumes the current word as a [T.CONTEXTUAL_KEYWORD]. */
    protected fun wrapContextual() {
        val m = mark()
        advance()
        m?.done(T.CONTEXTUAL_KEYWORD)
    }

    /** `view` and member names spelled like keywords are identifiers where they are names. */
    private fun advanceName() {
        if (!dry && at(T.KEYWORD)) b.remapCurrentToken(T.IDENTIFIER)
        advance()
    }

    /** Consumes a field or argument label: a plain leaf, never a reference. */
    protected fun advanceLabel() = advanceName()

    protected fun wrapReference() {
        val m = mark()
        advanceName()
        m?.done(T.REFERENCE_EXPR)
    }

    protected fun wrapName() {
        val m = mark()
        advanceName()
        m?.done(T.NAME)
    }

    protected fun declareBinder() {
        val m = mark()
        wrapName()
        m?.done(T.BINDER)
    }

    /** Consumes the name after a `.`; a tuple index stays a plain leaf. */
    protected fun parseMemberName(): Boolean {
        if (!isMemberName(pos)) {
            error("expected a member name after `.`")
            return false
        }
        if (at(T.INTEGER)) advance() else wrapReference()
        return true
    }

    // ---------------------------------------------------------------------
    // Errors
    // ---------------------------------------------------------------------

    /** The first error of a [probe]. */
    private class ProbeFailure(val at: Int, val description: String) : RuntimeException(description, null, false, false)

    /** An error the parser would report at the token [at]. */
    protected class Problem(val at: Int, val message: String)

    /** Reports [message] at the current token, at most once per token. */
    protected fun error(message: String) {
        if (dry) throw ProbeFailure(pos, message)
        if (pos == lastErrorPos) return
        lastErrorPos = pos
        b.error(message)
    }

    protected fun foundText(): String = if (atEnd()) "end of file" else "`${tokenText(pos)}`"

    /**
     * Runs [parse] from the token [start] without building anything and returns its result, or null
     * as soon as it reports an error. The cursor and all parser state are restored either way.
     */
    protected fun <R : Any> probe(start: Int = pos, parse: () -> R): R? = dryRun(start, parse) { null }

    /** The first error [parse] would report from the current token, or null when there is none. */
    protected fun firstProblem(parse: () -> Unit): Problem? =
        dryRun<Problem?>(pos, { parse(); null }) { Problem(it.at, it.description) }

    private fun <R> dryRun(start: Int, parse: () -> R, failed: (ProbeFailure) -> R): R {
        val savedPos = pos
        val savedDry = dry
        val savedDepth = depth
        val savedQuoteDepth = quoteDepth
        val savedIfConditionDepth = ifConditionDepth
        val savedReadsLiterals = ifConditionReadsLiterals
        val savedHeader = header
        val savedHeaderDepth = headerDepth
        val savedInScrutinee = inScrutinee
        val savedBindsInBody = bindsInBody
        pos = start
        dry = true
        try {
            return parse()
        } catch (failure: ProbeFailure) {
            return failed(failure)
        } finally {
            pos = savedPos
            dry = savedDry
            depth = savedDepth
            quoteDepth = savedQuoteDepth
            ifConditionDepth = savedIfConditionDepth
            ifConditionReadsLiterals = savedReadsLiterals
            header = savedHeader
            headerDepth = savedHeaderDepth
            inScrutinee = savedInScrutinee
            bindsInBody = savedBindsInBody
        }
    }

    /** Whether the parser is only looking ahead. */
    protected val probing: Boolean get() = dry

    /** Runs [parse] one level deeper, or reports [what] as too deeply nested and skips it. */
    protected inline fun nested(what: String, parse: () -> Boolean): Boolean {
        if (depth >= MAX_DEPTH) {
            error("$what nesting exceeds maximum parser depth")
            if (!atEnd()) skipTokenTree()
            return true
        }
        depth++
        try {
            return parse()
        } finally {
            depth--
        }
    }

    // ---------------------------------------------------------------------
    // Recovery
    // ---------------------------------------------------------------------

    /** Skips one token, or a whole delimited group when the current opener is closed. */
    protected fun skipTokenTree() {
        val target = when (kind(pos)) {
            T.LPAREN, T.LBRACKET, T.LBRACE -> closerOf(pos)
            else -> -1
        }
        do {
            if (at(T.STRING_START)) skipString() else advance()
        } while (pos <= target)
    }

    /** Skips one token tree inside an error node that says [message]. */
    protected fun skipAsError(message: String) {
        if (dry) error(message)
        val m = mark()
        skipTokenTree()
        m?.error(message)
    }

    /** Consumes a string literal while recovering or inside an opaque token run. */
    protected abstract fun skipString()

    /**
     * Skips to where the enclosing list or block can continue: a line break, one of [stops], a closer,
     * or the end. Consumes at least one token only when the current token is none of these.
     */
    protected fun recoverTo(vararg stops: IElementType) {
        var first = true
        while (!atEnd()) {
            val type = kind(pos)
            if (type === T.RBRACE || type === T.RPAREN || type === T.RBRACKET || type in stops) return
            if (!first && newlineBefore()) return
            skipTokenTree()
            first = false
        }
    }

    protected fun recoverToLineEnd() {
        while (!atEnd() && !at(T.RBRACE) && !newlineBefore()) {
            if (eat(T.SEMICOLON)) return
            skipTokenTree()
        }
    }

    /**
     * The word that makes the token at [i] the start of a declaration, or null when it starts
     * something else. Only a line's first token counts, and only where no statement, field or
     * member could be meant, so an unclosed body ends there instead of swallowing the file.
     */
    protected fun declarationWord(i: Int = pos): String? {
        if (!newlineBefore(i) || isEnd(i)) return null
        var at = i
        while (isDeclarationModifier(at) && !newlineBefore(at + 1) && word(at + 1) != null) at++
        val word = word(at) ?: return null
        val starts = when {
            kind(at) === T.KEYWORD -> when (word) {
                "fn", "struct", "enum", "const", "namespace" -> true
                "test" -> kind(at + 1) === T.STRING_START
                else -> false
            }
            newlineBefore(at + 1) -> false
            else -> when (word) {
                "type", "bundle", "trait", "service", "layer" -> isName(at + 1) && !isInfixWord(at + 1)
                "impl" -> kind(at + 1) === T.LT || isName(at + 1) && !isInfixWord(at + 1)
                // `prop"text"` without a body is a tagged string.
                "prop" -> kind(at + 1) === T.STRING_START &&
                    (!touchesNext(at) || kind(next(at + 1)) === T.LBRACE || kind(next(at + 1)) === T.LPAREN)
                else -> false
            }
        }
        return if (starts) word else null
    }

    private fun isDeclarationModifier(i: Int): Boolean =
        isKeyword(i, "priv") || kind(i) === T.IDENTIFIER && word(i) in DECLARATION_MODIFIERS

    private fun isInfixWord(i: Int): Boolean = isContextual(i, "is") || isContextual(i, "as") || isContextual(i, "catch")

    protected companion object {
        /** The compiler's own bound on nested expressions, types and patterns. */
        const val MAX_DEPTH = 128

        /**
         * Longest chain (`a ?? b ?? ..`, `else if`, `a + b + ..`) built as nested nodes. The compiler
         * reads chains of any length; links past this one stay flat in the innermost node, which
         * keeps the tree shallow enough for recursive visitors.
         */
        const val MAX_CHAIN = 500

        val DECLARATION_MODIFIERS: Set<String> = setOf("pub", "extern", "linear", "shareable", "copy")

        /** Words that start an expression form when their operand or body follows. */
        val EXPRESSION_HEADS: Set<String> = setOf(
            "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok", "with_timeout",
        )
    }
}
