package org.bloodlang.intellij.parser

import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilder.Marker
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * Tolerant, hand-written Blood parser.
 *
 * It does not try to build a full expression AST or type-check anything. Its
 * job is to produce a PSI tree that:
 *
 *  * always consumes the whole file without reporting syntax errors,
 *  * wraps top-level declarations, signatures, fields and variants in named
 *    composite nodes,
 *  * creates named elements for functions/types/consts/traits/services/layers/
 *    bundles, struct fields, enum variants, trait/service/layer/impl
 *    operations, parameters, type parameters and pattern binders (`let`, `for`,
 *    `loop`, match/catch arms, `if`/`while ... is`, destructuring parameters and
 *    closure parameters),
 *  * wraps every identifier usage in a `REFERENCE_EXPR` node except member
 *    names without a type-resolved receiver, field/argument labels, attribute
 *    arguments and contextual keywords,
 *  * wraps contextual keywords in `CONTEXTUAL_KEYWORD` nodes only in the
 *    positions where they act as keywords.
 *
 * The parser never calls [PsiBuilder.error]; unrecognised input is consumed one
 * token at a time.
 */
class BloodParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        return BloodParserImpl(builder).parseFile(root)
    }
}

private class BloodParserImpl(private val b: PsiBuilder) {

    // ---------------------------------------------------------------------
    // Parser state
    // ---------------------------------------------------------------------

    private var lastConsumedEnd: Int = 0
    private var prevType: IElementType? = null
    private var prevText: String = ""
    private var prevWasPathLike: Boolean = false
    private var listClosedByShr: Boolean = false
    private var advanceCount: Int = 0
    private var recursionDepth: Int = 0
    private var lastErrorOffset: Int = -1
    private var errorCount: Int = 0

    private val originalText: CharSequence get() = b.originalText

    private fun report(message: String) {
        val offset = b.currentOffset
        if (offset == lastErrorOffset) return
        lastErrorOffset = offset
        errorCount++
        b.error(message)
    }

    private fun reportOnce(offset: Int, message: String) {
        if (offset == lastErrorOffset) return
        lastErrorOffset = offset
        errorCount++
        b.error(message)
    }

    private inline fun <T> withDepthLimit(fallback: T, block: () -> T): T {
        if (recursionDepth >= 128) {
            report("expression nesting exceeds maximum parser depth")
            return fallback
        }
        recursionDepth++
        try {
            return block()
        } finally {
            recursionDepth--
        }
    }

    private fun noWhitespaceBeforeCurrent(): Boolean = lastConsumedEnd > 0 && b.currentOffset == lastConsumedEnd

    /** Skips whitespace/comments from [offset] and returns the next source character and whether a newline was crossed. */
    private fun nextNonTriviaChar(offset: Int): Pair<Char, Boolean> {
        val source = originalText
        var i = offset.coerceAtLeast(0)
        var newline = false
        var guard = 0
        while (i < source.length && guard++ < 100_000) {
            val c = source[i]
            when {
                c == ' ' || c == '\t' || c == '\r' || c == '\u000C' -> i++
                c == '\n' -> { newline = true; i++ }
                c == '/' && i + 1 < source.length && source[i + 1] == '/' -> {
                    while (i < source.length && source[i] != '\n' && source[i] != '\r') i++
                }
                else -> return c to newline
            }
        }
        return '\u0000' to newline
    }

    /** Word of the next non-trivia token after the current token, or "" when it is not a word. */
    private fun nextWordAfterCurrent(): String {
        val currentText = b.tokenText ?: return ""
        val source = originalText
        var i = (b.currentOffset + currentText.length).coerceAtLeast(0)
        var guard = 0
        while (i < source.length && guard++ < 10_000) {
            val c = source[i]
            when {
                c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000C' -> i++
                c == '/' && i + 1 < source.length && source[i + 1] == '/' -> {
                    while (i < source.length && source[i] != '\n' && source[i] != '\r') i++
                }
                else -> break
            }
        }
        if (i >= source.length) return ""
        val start = i
        if (!(source[i].isLetter() || source[i] == '_' || (source[i] == 'r' && i + 1 < source.length && source[i + 1] == '#'))) return ""
        if (source[i] == 'r' && i + 1 < source.length && source[i + 1] == '#') i += 2
        while (i < source.length && (source[i].isLetterOrDigit() || source[i] == '_')) i++
        return source.subSequence(start, i).toString()
    }

    /** Conservative lookahead for a declaration keyword at the start of a source line. */
    private fun isTopLevelDeclarationStart(): Boolean {
        val type = tt() ?: return false
        if (type === T.KEYWORD) {
            val word = text()
            if (word === "priv") {
                return nextWordAfterCurrent() in setOf(
                    "fn", "struct", "enum", "const", "test", "type", "trait", "service",
                    "layer", "bundle", "impl", "extern", "linear", "shareable", "copy",
                )
            }
            return word in setOf("fn", "struct", "enum", "const", "test", "namespace")
        }
        if (type === T.IDENTIFIER) {
            val word = text()
            val next = nextWordAfterCurrent()
            return when (word) {
                "pub", "extern", "linear", "shareable", "copy" -> next in setOf(
                    "fn", "struct", "enum", "const", "test", "type", "trait", "service",
                    "layer", "bundle", "impl", "extern", "linear", "shareable", "copy",
                )
                "type", "trait", "service", "layer", "bundle", "impl" -> next.isNotEmpty()
                else -> false
            }
        }
        return false
    }

    private fun newlineImmediatelyAfterCurrent(): Boolean {
        val currentText = b.tokenText ?: return false
        return nextNonTriviaChar(b.currentOffset + currentText.length).second
    }

    private fun eof(): Boolean = b.eof()

    private fun tt(): IElementType? = b.tokenType

    private fun text(): String = b.tokenText ?: ""

    private fun at(type: IElementType): Boolean = b.tokenType === type

    private fun atKeyword(word: String): Boolean = b.tokenType === T.KEYWORD && b.tokenText == word

    private fun atContextual(word: String): Boolean = b.tokenType === T.IDENTIFIER && b.tokenText == word

    private fun atIdent(): Boolean = b.tokenType === T.IDENTIFIER

    /** Identifier or contextual/hard word usable as a name outside type position (`view`). */
    private fun atNameToken(): Boolean = atIdent() || atKeyword("view")

    private fun look(k: Int): IElementType? = b.lookAhead(k)

    private fun lookAt(k: Int): IElementType? = if (k == 0) tt() else look(k)

    /**
     * Skips one interpolated string literal starting at lookahead index
     * [startIndex] (`T.STRING_START`) and returns the index just after its
     * matching `STRING_END`. Nested strings inside holes raise/lower a depth
     * counter. Returns null when EOF is reached before the literal closes, so
     * callers can conservatively reject a heuristic rather than read tokens
     * inside a hole as syntax.
     */
    private fun skipStringLiteralAhead(startIndex: Int): Int? {
        if (lookAt(startIndex) !== T.STRING_START) return null
        var depth = 0
        var k = startIndex
        var guard = 0
        while (guard++ < 1_000_000) {
            val type = lookAt(k) ?: return null
            when (type) {
                T.STRING_START -> depth++
                T.STRING_END -> {
                    depth--
                    if (depth == 0) return k + 1
                }
                else -> {}
            }
            k++
        }
        return null
    }

    private fun mark(): Marker = b.mark()

    private fun advance() {
        val type = b.tokenType
        val healthyText = b.tokenText ?: ""
        val start = b.currentOffset
        lastConsumedEnd = start + healthyText.length
        prevType = type
        prevText = healthyText
        prevWasPathLike = false
        advanceCount++
        b.advanceLexer()
    }

    /**
     * `view` is lexed as a hard keyword for type prefixes (`view str`) but is a
     * valid identifier in name/reference positions. Remap it to IDENTIFIER only
     * when consumed as a name/reference so highlighter, references and rename see
     * an ordinary identifier leaf without changing the lexer.
     */
    private fun remapViewNameToken() {
        if (atKeyword("view")) b.remapCurrentToken(T.IDENTIFIER)
    }

    /** Consumes the current token as a [T.CONTEXTUAL_KEYWORD] composite. */
    private fun wrapContextual() {
        val m = mark()
        advance()
        m.done(T.CONTEXTUAL_KEYWORD)
    }

    /**
     * Consumes the current token, stepping over an entire interpolated string
     * (including any nested strings/holes inside its `${...}` holes) when the
     * current token starts one. Generic token-consuming loops use this so hole
     * code tokens never leak into unrelated parser states.
     */
    private fun advanceOrString() {
        if (at(T.STRING_START)) parseStringLiteral() else advance()
    }

    /**
     * Parses one interpolated ordinary/block string as a [T.STRING_LITERAL]
     * composite. String pieces stay leaves; every hole becomes a [T.STRING_HOLE]:
     *
     *  * `$name`: `STRING_NAME_START` (`$`) followed by a [T.REFERENCE_EXPR]
     *    whose only leaf is the `IDENTIFIER` (so rename/reference ranges exclude `$`);
     *  * `${expr}`: `STRING_INTERP_START`, the normal expression parsed by
     *    [scanExpr] (with nested strings/holes, scopes, patterns and closures),
     *    then `STRING_INTERP_END`.
     *
     * Raw, byte and C strings are single opaque tokens and never reach this
     * method. `STRING_TEXT`, `STRING_ESCAPE` (`\...`, `$$`) and the delimiters
     * themselves create no references. The parser tolerates unterminated strings
     * and unterminated holes: markers are always closed and the loop always
     * makes progress.
     */
    private fun parseStringLiteral() {
        if (!at(T.STRING_START)) return
        if (recursionDepth >= 128) {
            report("string nesting exceeds maximum parser depth")
            skipStringLiteralIterative()
            return
        }
        recursionDepth++
        try {
            parseStringLiteralBody()
        } finally {
            recursionDepth--
        }
    }

    private fun skipStringLiteralIterative() {
        if (!at(T.STRING_START)) return
        var depth = 0
        var guard = 0
        while (!eof() && guard++ < 5_000_000) {
            when (tt()) {
                T.STRING_START -> { depth++; advance() }
                T.STRING_END -> {
                    depth--
                    advance()
                    if (depth <= 0) return
                }
                else -> advance()
            }
        }
    }

    private fun parseStringLiteralBody() {
        if (!at(T.STRING_START)) return
        val literal = mark()
        advance() // STRING_START (" or """)
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 1_000_000) {
            when (tt()) {
                T.STRING_TEXT, T.STRING_ESCAPE -> advance()
                T.STRING_NAME_START -> {
                    val hole = mark()
                    advance() // $
                    if (at(T.IDENTIFIER)) {
                        wrapReference()
                    }
                    hole.done(T.STRING_HOLE)
                }
                T.STRING_INTERP_START -> {
                    val hole = mark()
                    advance() // ${
                    if (at(T.BAD_CHARACTER)) {
                        // Lexer frame-stack overflow in deeply nested interpolation
                        // holes degrades delimiters to BAD_CHARACTER; report the
                        // depth bound with the diagnostic expected by nesting guards.
                        report("string interpolation nesting exceeds maximum parser depth")
                    }
                    if (!eof() && !at(T.STRING_INTERP_END)) {
                        if (at(T.IDENTIFIER) && look(1) === T.STRING_INTERP_END) {
                            // A simple `${name}` hole keeps its reference directly under
                            // STRING_HOLE (no PATH_EXPR wrapper), preserving interpolation AST shape.
                            wrapReference()
                        } else {
                            scanExpr(
                                Stop(
                                    newline = false,
                                    comma = false,
                                    brace = false,
                                    letElse = false,
                                    semicolon = false,
                                    rparen = false,
                                    rbracket = false,
                                    rbrace = false,
                                ),
                            )
                        }
                    }
                    // Tolerant recovery: consume any leftover tokens up to the
                    // matching hole end without leaking them to the host string.
                    // Identifiers stay references so malformed-but-recognised hole
                    // content (e.g. `${a => b}`) still navigates.
                    var tailGuard = 0
                    while (!eof() && !at(T.STRING_INTERP_END) && tailGuard++ < 1_000_000) {
                        if (at(T.IDENTIFIER)) wrapReference() else advanceOrString()
                    }
                    if (at(T.STRING_INTERP_END)) advance()
                    hole.done(T.STRING_HOLE)
                }
                T.STRING_END -> {
                    advance()
                    closed = true
                    break
                }
                T.STRING_START -> {
                    // Defensive: a nested START here is malformed input; consume
                    // it as its own literal rather than leaking its pieces.
                    parseStringLiteral()
                }
                else -> advanceOrString()
            }
        }
        if (!closed) report("unterminated string literal")
        literal.done(T.STRING_LITERAL)
    }

    /**
     * Consumes the current identifier as a [T.REFERENCE_EXPR] composite. Also
     * used for `$name` interpolation identifiers, so the reference text is just
     * the name and never includes the `$` token.
     */
    private fun wrapReference() {
        remapViewNameToken()
        val m = mark()
        advance()
        prevWasPathLike = true
        m.done(T.REFERENCE_EXPR)
    }

    /** Consumes the current identifier as the declared name ([T.NAME]) of an already open marker. */
    private fun wrapName() {
        remapViewNameToken()
        val n = mark()
        advance()
        n.done(T.NAME)
    }

    /** Consumes the current identifier as a new [T.BINDER] named element. */
    private fun declareBinder() {
        remapViewNameToken()
        val bm = mark()
        val n = mark()
        advance()
        n.done(T.NAME)
        bm.done(T.BINDER)
    }

    private fun newlineBeforeCurrent(): Boolean {
        if (lastConsumedEnd <= 0) return false
        val start = b.currentOffset
        if (start <= lastConsumedEnd) return false
        val source = originalText
        val limit = start.coerceAtMost(source.length)
        var i = lastConsumedEnd.coerceAtLeast(0)
        while (i < limit) {
            if (source[i] == '\n') return true
            i++
        }
        return false
    }

    /** True when [prefix] appears immediately after the current token (no whitespace). */
    private fun charsAfterCurrentTokenAre(prefix: String): Boolean {
        val t = b.tokenText ?: return false
        val idx = b.currentOffset + t.length
        if (idx < 0 || idx + prefix.length > originalText.length) return false
        for (i in prefix.indices) {
            if (originalText[idx + i] != prefix[i]) return false
        }
        return true
    }

    // ---------------------------------------------------------------------
    // File and top level
    // ---------------------------------------------------------------------

    fun parseFile(root: IElementType): ASTNode {
        val rootMarker = mark()
        var guard = 0
        while (!eof() && guard++ < 5_000_000) {
            val before = b.currentOffset
            when {
                at(T.AT) -> parseAttribute()
                at(T.SEMICOLON) -> advance()
                at(T.KEYWORD) || at(T.IDENTIFIER) -> parseTopLevelItem()
                at(T.STRING_INTERP_END) -> advance()
                else -> {
                    val bad = mark()
                    advanceOrString()
                    bad.error("expected a declaration")
                    recoverTopLevel()
                }
            }
            if (b.currentOffset == before && !eof()) advanceOrString()
        }
        rootMarker.done(root)
        return b.treeBuilt
    }

    private fun parseTopLevelItem() {
        // `namespace a.b.c`
        if (atKeyword("namespace")) {
            val m = mark()
            parseNamespaceInto()
            m.done(T.NAMESPACE_DECL)
            return
        }

        val m = mark()
        // Leading modifiers: pub / priv / extern / linear / shareable / copy.
        // `pub` and the others are contextual identifiers, but `priv` is lexed as a
        // hard keyword; both must be wrapped as a direct contextual child of the
        // declaration so visibility checks (BloodFileModel) can see `priv`.
        while (!eof()) {
            if (atIdent() && text() in T.TOP_LEVEL_MODIFIERS) {
                // A contextual modifier is only a modifier when a declaration follows it
                // (or another modifier); otherwise fall through and treat as stray token.
                wrapContextual()
            } else if (atKeyword("priv")) {
                wrapContextual()
            } else {
                break
            }
        }

        when {
            atKeyword("fn") -> {
                parseFnInto()
                m.done(T.FN_DECL)
            }
            atKeyword("struct") -> {
                parseStructInto()
                m.done(T.STRUCT_DECL)
            }
            atKeyword("enum") -> {
                parseEnumInto()
                m.done(T.ENUM_DECL)
            }
            atKeyword("const") -> {
                parseConstInto()
                m.done(T.CONST_DECL)
            }
            atContextual("type") -> {
                wrapContextual()
                parseTypeAliasRest()
                m.done(T.TYPE_ALIAS_DECL)
            }
            atContextual("trait") -> {
                wrapContextual()
                parseTraitRest()
                m.done(T.TRAIT_DECL)
            }
            atContextual("service") -> {
                wrapContextual()
                parseServiceRest()
                m.done(T.SERVICE_DECL)
            }
            atContextual("layer") -> {
                wrapContextual()
                parseLayerRest()
                m.done(T.LAYER_DECL)
            }
            atContextual("bundle") -> {
                wrapContextual()
                parseBundleRest()
                m.done(T.BUNDLE_DECL)
            }
            atContextual("impl") -> {
                wrapContextual()
                parseImplRest()
                m.done(T.IMPL_DECL)
            }
            atKeyword("test") -> {
                parseTestRest()
                m.done(T.TEST_DECL)
            }
            atContextual("prop") && look(1) == T.STRING_START -> {
                wrapContextual()
                parseTestRest()
                m.done(T.TEST_DECL)
            }
            else -> {
                // Not a declaration after all. Drop any leading modifier leaves and
                // report a bounded declaration error rather than silently ignoring it.
                m.drop()
                if (!eof() && !at(T.STRING_INTERP_END)) {
                    val bad = mark()
                    advanceOrString()
                    bad.error("expected a declaration")
                    recoverTopLevel()
                }
            }
        }
    }

    private fun recoverTopLevel() {
        var guard = 0
        while (!eof() && guard++ < 500_000) {
            if (at(T.STRING_INTERP_END) || at(T.RBRACE)) return
            if (at(T.SEMICOLON)) {
                advance()
                return
            }
            if (newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    private fun parseNamespaceInto() {
        advance() // namespace
        var segments = 0
        var expectSegment = true
        while (!eof()) {
            if (atNameToken()) {
                advance()
                segments++
                expectSegment = false
                if (at(T.DOT)) {
                    advance()
                    expectSegment = true
                    continue
                }
                break
            }
            break
        }
        if (segments == 0) report("expected a namespace name after `namespace`")
        else if (expectSegment) report("expected a namespace segment after `.`")
    }

    private fun parseAttribute() {
        if (!at(T.AT)) return
        val m = mark()
        advance() // @
        var sawName = false
        var expectName = true
        while (!eof()) {
            if (atNameToken()) {
                sawName = true
                expectName = false
                advance()
                if (at(T.DOT)) {
                    advance()
                    expectName = true
                    continue
                }
            }
            break
        }
        if (!sawName) report("expected an attribute name after `@`")
        else if (expectName) report("expected an attribute name after `.`")
        if (at(T.LPAREN)) skipBalanced(T.LPAREN, T.RPAREN)
        m.done(T.ATTRIBUTE)
    }

    private fun skipBalanced(open: IElementType, close: IElementType) {
        if (!at(open)) return
        var depth = 0
        var closed = false
        while (!eof()) {
            val type = tt()
            if (type === T.STRING_INTERP_END) break
            if (type === open) {
                depth++
                advance()
            } else if (type === close) {
                depth--
                advance()
                if (depth <= 0) {
                    closed = true
                    break
                }
            } else if (type === T.STRING_START) {
                parseStringLiteral()
            } else {
                advance()
            }
        }
        if (!closed) report("unclosed delimiter (missing `${if (close === T.RPAREN) ")" else "}"}`)")
    }

    // ---------------------------------------------------------------------
    // Names, signatures, params, types
    // ---------------------------------------------------------------------

    /**
     * Consumes a declaration name path. Intermediate segments (`Line` in
     * `fn Line.total`, `std.arena` in `fn std.arena.Arena.new`) become
     * references; the last segment becomes the [T.NAME] of the declaration.
     */
    private fun parseDeclNamePath() {
        while (!eof() && atNameToken() && look(1) === T.DOT && (look(2) === T.IDENTIFIER || look(2) === T.KEYWORD)) {
            wrapReference()
            advance() // .
        }
        if (atNameToken()) wrapName()
        else report("expected a declaration name")
    }

    private fun parseFnInto() {
        advance() // fn
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        if (at(T.LPAREN)) parseParamList()
        parseSignatureTail()
        if (at(T.LBRACE)) parseBlock() else if (at(T.SEMICOLON)) advance()
    }

    /** Trait/service/layer/impl operation declaration: a named member element. */
    private fun parseOpInto() {
        advance() // fn
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        if (at(T.LPAREN)) parseParamList()
        parseSignatureTail()
        if (at(T.LBRACE)) parseBlock() else if (at(T.SEMICOLON)) advance()
    }

    private val clauseWords = setOf("needs", "fails", "where", "from")

    private fun parseSignatureTail() {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            val type = tt() ?: return
            if (type === T.LBRACE || type === T.SEMICOLON || type === T.RBRACE) return
            val nl = newlineBeforeCurrent()
            when {
                type === T.ARROW -> {
                    advance()
                    scanType(
                        stopAtClauses = true, stopAtBrace = true, stopAtNewline = true,
                        stopAtComma = false, stopAtAssign = false,
                    )
                }
                type === T.IDENTIFIER && text() == "needs" -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                }
                type === T.IDENTIFIER && text() == "fails" -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                        else scanType(stopAtClauses = true, stopAtBrace = true, stopAtNewline = true, stopAtComma = false)
                }
                type === T.KEYWORD && text() == "requires" -> {
                    advance()
                    scanExpr(
                        Stop(newline = true, comma = false, brace = true, letElse = true, semicolon = true),
                    )
                }
                type === T.KEYWORD && text() == "ensures" -> {
                    advance()
                    if (at(T.LBRACE)) parseBraceInExpr()
                    else scanExpr(Stop(newline = true, comma = false, brace = true, letElse = false, semicolon = true))
                }
                type === T.IDENTIFIER && text() == "from" -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                    else if (atIdent()) wrapReference()
                }
                type === T.IDENTIFIER && text() == "where" -> {
                    wrapContextual()
                    scanExpr(Stop(newline = true, comma = false, brace = true, letElse = false, semicolon = true))
                }
                type === T.AT -> parseAttribute()
                type === T.LPAREN -> {
                    // Stray parenthesised type or tuple in a signature.
                    scanParenTypeContent()
                }
                nl && !prevTokenRequiresContinuation() &&
                    !(type === T.IDENTIFIER && text() in clauseWords) &&
                    type !== T.ARROW -> return
                else -> advanceOrString()
            }
        }
    }

    private fun parseParamList() {
        val list = mark()
        advance() // (
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent() && isTopLevelDeclarationStart()) break
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (at(T.RBRACE)) break
            if (at(T.COMMA)) {
                report("expected a parameter before `,`")
                advance()
                continue
            }
            val before = b.currentOffset
            parseSingleParam()
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (eof() || at(T.RBRACE) || at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent()) continue
            report("expected `,` or `)`")
            recoverParamList()
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RPAREN)) advanceOrString()
        }
        if (!closed) report("expected `)` at end of parameter list")
        list.done(T.PARAM_LIST)
    }

    private fun recoverParamList() {
        var guard = 0
        while (!eof() && guard++ < 50_000) {
            if (at(T.STRING_INTERP_END) || at(T.RBRACE) || at(T.RPAREN) || at(T.COMMA)) return
            if (newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    /**
     * True when the tokens at the current position start a destructuring
     * parameter pattern rather than a plain parameter name:
     * `(a, b)`, `[a, b]`, `{ x, y }`, `Point { x, y }`, `Some(v)`,
     * `Option.Some(v)`, `.Some(v)` or an alternative pattern.
     */
    private fun atParameterPatternStart(): Boolean {
        if (at(T.LPAREN) || at(T.LBRACE) || at(T.LBRACKET)) return true
        if (at(T.DOT) && look(1) == T.IDENTIFIER) return true
        if (!atIdent()) return false
        return when (look(1)) {
            T.LBRACE, T.LPAREN -> true
            T.DOT -> look(2) == T.IDENTIFIER
            else -> false
        }
    }

    /**
     * Parses a destructuring parameter pattern and its optional `: Type`
     * annotation into an unnamed [T.PARAM] wrapper. The wrapper is not a named
     * element itself; each identifier binder inside the pattern is a [T.BINDER]
     * named element scoped to the owning declaration (or closure).
     */
    private fun parseDestructuringParam(stopAtFatArrow: Boolean, stopAtPipe: Boolean = false) {
        val p = mark()
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always, stopAtPipe = stopAtPipe)
        if (at(T.COLON)) {
            advance()
            scanType(
                stopAtComma = true,
                stopAtRparen = true,
                stopAtFatArrow = stopAtFatArrow,
                stopAtClauses = false,
                stopAtNewline = false,
                stopAtAssign = true,
                stopAtBrace = stopAtFatArrow.not(),
                stopAtParamStart = true,
                stopAtPipe = stopAtPipe,
            )
        }
        p.done(T.PARAM)
    }

    private fun parseSingleParam() {
        if (at(T.AT)) parseAttribute()
        while (atKeyword("mut") || atKeyword("move")) advance()
        when {
            atKeyword("self") -> {
                advance()
                if (at(T.COLON)) {
                    advance()
                    scanType(stopAtComma = true, stopAtRparen = true, stopAtClauses = false, stopAtNewline = false, stopAtParamStart = true)
                }
            }
            atParameterPatternStart() -> {
                parseDestructuringParam(stopAtFatArrow = false)
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                }
            }
            atNameToken() -> {
                val p = mark()
                wrapName()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtRparen = true, stopAtClauses = false,
                        stopAtNewline = false, stopAtAssign = true, stopAtBrace = true,
                        stopAtParamStart = true,
                    )
                }
                p.done(T.PARAM)
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                }
            }
            atKeyword("_") -> {
                advance()
                if (at(T.COLON)) {
                    advance()
                    scanType(stopAtComma = true, stopAtRparen = true, stopAtClauses = false, stopAtNewline = false, stopAtParamStart = true)
                }
            }
            else -> {
                report("expected a parameter")
                if (!at(T.RPAREN) && !at(T.RBRACE) && !at(T.COMMA) && !eof()) advanceOrString()
            }
        }
    }

    private fun parseTypeParamList() {
        val list = mark()
        advance() // <
        var expectName = true
        var closed = false
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            val type = tt() ?: break
            when {
                type === T.GT -> {
                    advance()
                    closed = true
                    break
                }
                type === T.SHR -> {
                    advance()
                    closed = true
                    break
                }
                type === T.COMMA -> {
                    advance()
                    expectName = true
                }
                type === T.IDENTIFIER && expectName -> {
                    val p = mark()
                    wrapName()
                    p.done(T.TYPE_PARAM)
                    expectName = false
                }
                type === T.COLON -> {
                    advance()
                    listClosedByShr = false
                    scanType(
                        stopAtComma = true, stopAtGt = true, stopAtNewline = false,
                        stopAtClauses = true, stopAtBrace = true, stopAtSemicolon = true,
                        stopAtRbrace = true, stopAtRparen = true, stopAtRbracket = true,
                    )
                    if (listClosedByShr) {
                        closed = true
                        break
                    }
                }
                type === T.IDENTIFIER -> {
                    report("expected `,` or `>` in type parameter list")
                    wrapReference()
                }
                type === T.RBRACE -> break
                type === T.STRING_INTERP_END -> break
                type === T.KEYWORD -> advance()
                type === T.LPAREN -> scanParenTypeContent()
                else -> {
                    if (!expectName && type !== T.LT) {
                        report("expected `,` or `>` in type parameter list")
                        advanceOrString()
                    } else {
                        advanceOrString()
                    }
                }
            }
        }
        if (!closed) report("expected `>` at end of type parameter list")
        list.done(T.TYPE_PARAM_LIST)
    }

    /**
     * Scans a type expression, wrapping every identifier (except built-in type
     * heads such as `dyn`, `buf`, `simd`) in a reference. Stops at depth zero
     * on the configured delimiters and leaves the delimiter unconsumed.
     */
    private fun scanType(
        stopAtComma: Boolean = false,
        stopAtAssign: Boolean = false,
        stopAtRbrace: Boolean = true,
        stopAtRparen: Boolean = true,
        stopAtRbracket: Boolean = true,
        stopAtBrace: Boolean = true,
        stopAtSemicolon: Boolean = true,
        stopAtFatArrow: Boolean = false,
        stopAtNewline: Boolean = true,
        stopAtGt: Boolean = false,
        stopAtClauses: Boolean = true,
        stopAtParamStart: Boolean = false,
        stopAtPipe: Boolean = false,
    ) {
        var first = true
        var angleDepth = 0
        // Type-head recognition is local to this scan: the shared prevType/prevText
        // are stale inside nested type positions (`Box<dyn Shape>`, `Vec<buf<u8>>`,
        // `[simd<u8x32>; 4]`) and inside recursive type scans.
        var lastType: IElementType? = null
        var lastText = ""
        var guard = 0
        while (!eof() && guard++ < 1_000_000) {
            val type = tt() ?: return
            // Never scan across the end of an enclosing `${...}` hole.
            if (type === T.STRING_INTERP_END) return
            if (angleDepth == 0) {
                if (stopAtParamStart && !first && type === T.IDENTIFIER && look(1) === T.COLON) return
                if (stopAtPipe && type === T.PIPE) return
                if (type === T.COMMA && stopAtComma) return
                if (type === T.EQ && stopAtAssign) return
                if (type === T.RBRACE && stopAtRbrace) return
                if (type === T.RPAREN && stopAtRparen) return
                if (type === T.RBRACKET && stopAtRbracket) return
                if (type === T.LBRACE && stopAtBrace) return
                if (type === T.SEMICOLON && stopAtSemicolon) return
                if (type === T.FAT_ARROW && stopAtFatArrow) return
                if (type === T.GT && stopAtGt) return
                if (type === T.SHR && stopAtGt) return
                if (stopAtClauses && type === T.IDENTIFIER && text() in clauseWords) return
                if (stopAtNewline && !first && newlineBeforeCurrent() &&
                    !typePrevRequiresContinuation(lastType, lastText) && !typeLineContinuationAhead()
                ) return
            }
            when {
                type === T.STRING_START -> {
                    parseStringLiteral()
                    lastType = T.STRING_END
                    lastText = ""
                    first = false
                }
                type === T.LPAREN -> {
                    scanParenTypeContent()
                    lastType = T.RPAREN
                    lastText = ")"
                    first = false
                }
                type === T.LBRACKET -> {
                    scanBracketTypeContent()
                    lastType = T.RBRACKET
                    lastText = "]"
                    first = false
                }
                type === T.LBRACE -> {
                    // Type-level clause braces (`from { a }`, `needs { S }`).
                    parseBraceListWithReferences()
                    lastType = T.RBRACE
                    lastText = "}"
                    first = false
                }
                type === T.LT -> {
                    angleDepth++
                    advance()
                    lastType = T.LT
                    lastText = "<"
                    first = false
                }
                type === T.GT -> {
                    if (angleDepth > 0) angleDepth--
                    advance()
                    lastType = T.GT
                    lastText = ">"
                    first = false
                }
                type === T.SHR -> {
                    if (angleDepth >= 2) {
                        angleDepth -= 2
                        advance()
                    } else {
                        // `>>` closes this generic argument list (and, for a type-parameter
                        // bound such as `<T: Into<U>>`, the enclosing parameter list too).
                        angleDepth = 0
                        advance()
                        if (stopAtGt) {
                            listClosedByShr = true
                            return
                        }
                    }
                    lastType = T.SHR
                    lastText = ">>"
                    first = false
                }
                type === T.IDENTIFIER -> {
                    val name = text()
                    if (name in T.TYPE_HEAD_WORDS && isTypeAtomStart(lastType, lastText)) {
                        wrapContextual()
                    } else if (name == "where" || (stopAtClauses && name in clauseWords)) {
                        // `where` is only a scanner stop when clauses stop; otherwise it is a clause head.
                        if (name == "where" && !stopAtClauses) wrapContextual() else return
                    } else if (!stopAtClauses && (name == "from" || name == "fails" || name == "needs")) {
                        wrapContextual()
                        if (at(T.LBRACE)) parseBraceListWithReferences()
                    } else {
                        wrapReference()
                    }
                    lastType = T.IDENTIFIER
                    lastText = name
                    first = false
                }
                type === T.KEYWORD -> {
                    val word = text()
                    advance()
                    lastType = T.KEYWORD
                    lastText = word
                    first = false
                }
                else -> {
                    lastType = type
                    lastText = text()
                    advance()
                    first = false
                }
            }
        }
    }

    private fun isTypeAtomStart(prevKind: IElementType?, prevWord: String): Boolean = when (prevKind) {
        null -> true
        T.LT, T.COMMA, T.COLON, T.ARROW, T.LPAREN, T.LBRACKET, T.PLUS, T.PIPE, T.AMP, T.QUESTION, T.EQ -> true
        T.KEYWORD -> prevWord in setOf("view", "mut", "move", "fn")
        T.IDENTIFIER -> prevWord == "from" || prevWord == "fails" || prevWord == "needs"
        else -> prevKind === T.FAT_ARROW || prevKind === T.DOT
    }

    private fun typePrevRequiresContinuation(prevKind: IElementType?, prevWord: String): Boolean = when (prevKind) {
        T.ARROW, T.COMMA, T.COLON, T.PLUS, T.PIPE, T.AMP, T.LT, T.QUESTION, T.DOT -> true
        T.KEYWORD -> prevWord in setOf("view", "mut", "move", "fn")
        else -> prevKind === T.IDENTIFIER && prevWord in T.TYPE_HEAD_WORDS
    }

    private fun typeLineContinuationAhead(): Boolean {
        val type = tt() ?: return false
        return when (type) {
            T.ARROW, T.PLUS, T.PIPE, T.AMP, T.GT, T.SHR, T.RPAREN, T.RBRACKET, T.COMMA -> true
            else -> false
        }
    }

    /** Parses `( ... )` inside a type: tuple elements, function-type parameters, `(mut T) -> R`. */
    private fun scanParenTypeContent() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE) || at(T.RBRACKET)) return
            val before = b.currentOffset
            scanType(
                stopAtComma = true, stopAtRparen = true, stopAtNewline = false,
                stopAtClauses = false, stopAtBrace = false, stopAtSemicolon = false,
                stopAtAssign = false, stopAtRbracket = true, stopAtRbrace = true,
            )
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (b.currentOffset == before) return
        }
    }

    /** Parses `[ ... ]` inside a type: `[T]`, `[T; N]`, `[u8; 4]`. */
    private fun scanBracketTypeContent() {
        if (!at(T.LBRACKET)) return
        advance() // [
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RBRACKET)) {
                advance()
                return
            }
            if (at(T.RBRACE)) return
            val before = b.currentOffset
            scanType(
                stopAtComma = true, stopAtRbracket = true, stopAtNewline = false,
                stopAtClauses = false, stopAtBrace = false, stopAtSemicolon = false,
                stopAtRparen = true, stopAtRbrace = true, stopAtAssign = false,
            )
            when {
                at(T.SEMICOLON) -> advance()
                at(T.COMMA) -> advance()
                at(T.RBRACKET) -> {
                    advance()
                    return
                }
                b.currentOffset == before -> return
            }
        }
    }

    /** `{ A, B.C, Svc<T> }` — service/layer/from/bundle lists; identifiers become references. */
    private fun parseBraceListWithReferences() {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.RBRACE) -> {
                    advance()
                    closed = true
                    break
                }
                at(T.STRING_INTERP_END) -> break
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
        if (!closed) report("expected `}` at end of name list")
    }

    // ---------------------------------------------------------------------
    // Declarations: struct, enum, const, type, trait, service, layer, bundle, impl, test
    // ---------------------------------------------------------------------

    private fun parseStructInto() {
        advance() // struct
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.LBRACE) -> {
                    parseStructFields()
                    return
                }
                at(T.SEMICOLON) -> {
                    advance()
                    return
                }
                at(T.LPAREN) -> {
                    scanTuplePayload()
                }
                atContextual("where") -> {
                    wrapContextual()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false, stopAtSemicolon = true,
                    )
                }
                atContextual("needs") || atContextual("fails") -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                }
                at(T.RBRACE) -> return
                newlineBeforeCurrent() && !at(T.LBRACE) -> {
                    report("expected `{` for struct body")
                    return
                }
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
        if (!eof() && !at(T.RBRACE)) report("expected `{` for struct body")
    }

    private fun scanTuplePayload() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (at(T.RBRACE) || at(T.STRING_INTERP_END)) break
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            scanType(
                stopAtComma = true, stopAtRparen = true, stopAtNewline = false,
                stopAtClauses = false, stopAtBrace = true, stopAtSemicolon = false,
                stopAtRbrace = true, stopAtAssign = false,
            )
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
        }
        if (!closed) report("expected `)` at end of tuple payload")
    }

    private fun parseStructFields() {
        if (!at(T.LBRACE)) return
        val list = mark()
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent() && isTopLevelDeclarationStart()) break
            if (at(T.RBRACE)) {
                advance()
                closed = true
                break
            }
            if (at(T.COMMA)) {
                report("expected a field before `,`")
                advance()
                continue
            }
            if (at(T.AT)) {
                parseAttribute()
                continue
            }
            val before = b.currentOffset
            val f = mark()
            while (atContextual("pub") || atContextual("priv") || atKeyword("priv")) wrapContextual()
            if (atNameToken()) {
                wrapName()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtRbrace = true, stopAtNewline = true,
                        stopAtAssign = true, stopAtClauses = false, stopAtBrace = true,
                    )
                } else if (!at(T.EQ) && !at(T.RBRACE) && !at(T.COMMA) && !newlineBeforeCurrent()) {
                    report("expected `:` after field name")
                }
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false))
                }
                f.done(T.FIELD_DECL)
            } else {
                f.drop()
                report("expected a field declaration")
                if (!at(T.RBRACE) && !at(T.RPAREN)) recoverField()
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RBRACE)) continue
            if (eof() || at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent()) continue
            report("expected `,`, a newline or `}` between fields")
            recoverField()
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        if (!closed) report("expected `}` at end of field list")
        list.done(T.FIELD_LIST)
    }

    private fun recoverField() {
        var guard = 0
        while (!eof() && guard++ < 50_000) {
            if (at(T.STRING_INTERP_END) || at(T.RBRACE) || at(T.COMMA)) return
            if (newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    private fun parseEnumInto() {
        advance() // enum
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        // Optional clauses before the body.
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.LBRACE) -> {
                    parseEnumBody()
                    return
                }
                atContextual("where") -> {
                    wrapContextual()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                at(T.RBRACE) -> return
                newlineBeforeCurrent() -> {
                    report("expected `{` for enum body")
                    return
                }
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
        if (!eof() && !at(T.RBRACE)) report("expected `{` for enum body")
    }

    private fun parseEnumBody() {
        advance() // {
        val list = mark()
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent() && isTopLevelDeclarationStart()) break
            if (at(T.RBRACE)) {
                advance()
                closed = true
                break
            }
            if (at(T.COMMA)) {
                report("expected an enum variant before `,`")
                advance()
                continue
            }
            if (at(T.AT)) {
                parseAttribute()
                continue
            }
            val before = b.currentOffset
            if (atNameToken()) {
                val v = mark()
                wrapName()
                when {
                    at(T.LPAREN) -> scanTuplePayload()
                    at(T.LBRACE) -> parseStructFields()
                    at(T.EQ) -> {
                        advance()
                        scanExpr(Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false))
                    }
                }
                v.done(T.VARIANT_DECL)
            } else {
                report("expected an enum variant")
                if (!at(T.RBRACE)) recoverField()
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RBRACE)) continue
            if (eof() || at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent()) continue
            report("expected `,`, a newline or `}` between variants")
            recoverField()
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        if (!closed) report("expected `}` at end of enum body")
        list.done(T.VARIANT_LIST)
    }

    private fun parseConstInto() {
        advance() // const
        parseDeclNamePath()
        if (at(T.COLON)) {
            advance()
            scanType(
                stopAtAssign = true, stopAtNewline = true, stopAtRbrace = true,
                stopAtComma = false, stopAtClauses = false, stopAtBrace = true,
            )
        }
        if (at(T.EQ)) {
            advance()
            scanExpr(Stop(newline = true, comma = false, brace = false, letElse = true, semicolon = true))
        } else {
            report("expected `=` in constant declaration")
        }
        if (at(T.SEMICOLON)) advance()
    }

    private fun parseTypeAliasRest() {
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        if (at(T.EQ)) {
            advance()
            scanType(
                stopAtComma = false, stopAtAssign = false, stopAtNewline = true,
                stopAtRbrace = true, stopAtClauses = true, stopAtBrace = true,
            )
        }
        else {
            report("expected `=` in type declaration")
            if (!newlineBeforeCurrent()) recoverToLineEnd()
        }
        if (atContextual("where")) {
            wrapContextual()
            scanExpr(Stop(newline = true, comma = false, brace = true, letElse = false, semicolon = true))
        }
    }

    private fun parseTraitRest() {
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.LBRACE) -> {
                    parseItemBody()
                    return
                }
                at(T.RBRACE) -> return
                at(T.COLON) -> {
                    advance()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                atContextual("where") -> {
                    wrapContextual()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                at(T.SEMICOLON) -> {
                    advance()
                    return
                }
                newlineBeforeCurrent() -> {
                    report("expected `{` for trait body")
                    return
                }
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    private fun parseServiceRest() {
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.LBRACE) -> {
                    parseItemBody()
                    return
                }
                at(T.RBRACE) -> return
                atContextual("default") -> {
                    wrapContextual()
                    while (!eof() && atIdent()) {
                        wrapReference()
                        if (at(T.DOT)) advance() else break
                    }
                }
                atContextual("where") -> {
                    wrapContextual()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                at(T.COLON) -> {
                    advance()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                at(T.SEMICOLON) -> {
                    advance()
                    return
                }
                newlineBeforeCurrent() -> {
                    report("expected `{` for service body")
                    return
                }
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    private fun parseLayerRest() {
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.LBRACE) -> {
                    parseItemBody()
                    return
                }
                at(T.RBRACE) -> return
                at(T.COLON) -> {
                    advance()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                at(T.LPAREN) -> parseParamList()
                atContextual("needs") || atContextual("fails") -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                }
                atContextual("where") -> {
                    wrapContextual()
                    scanType(
                        stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                        stopAtClauses = true, stopAtAssign = false,
                    )
                }
                atContextual("default") -> {
                    wrapContextual()
                    while (!eof() && atIdent()) {
                        wrapReference()
                        if (at(T.DOT)) advance() else break
                    }
                }
                at(T.SEMICOLON) -> {
                    advance()
                    return
                }
                newlineBeforeCurrent() -> {
                    report("expected `{` for layer body")
                    return
                }
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    private fun parseBundleRest() {
        parseDeclNamePath()
        if (at(T.LT)) parseTypeParamList()
        if (at(T.EQ)) {
            advance()
            if (at(T.LBRACE)) {
                parseBraceListWithReferences()
            } else {
                report("expected `{ ... }` for bundle members")
                while (!eof() && !at(T.RBRACE) && !newlineBeforeCurrent()) {
                    if (atIdent()) wrapReference() else advanceOrString()
                }
            }
        } else {
            report("expected `=` in bundle declaration")
        }
    }

    private fun parseImplRest() {
        if (at(T.LT)) parseTypeParamList()
        scanType(
            stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
            stopAtClauses = true, stopAtAssign = false, stopAtRparen = true,
        )
        if (atContextual("where")) {
            wrapContextual()
            scanType(
                stopAtComma = false, stopAtBrace = true, stopAtNewline = true,
                stopAtClauses = true, stopAtAssign = false,
            )
        }
        if (at(T.LBRACE)) parseItemBody()
        else if (!eof() && !newlineBeforeCurrent() && !at(T.RBRACE) && !at(T.SEMICOLON)) {
            report("expected `{` for impl body")
        }
    }

    private fun parseTestRest() {
        if (atKeyword("test")) advance() else if (atContextual("prop")) wrapContextual()
        // Title string(s): interpolated ordinary/block strings are parsed as
        // STRING_LITERAL (holes included); raw/byte/C titles stay opaque tokens.
        var sawTitle = false
        while (!eof()) {
            when {
                at(T.STRING_START) -> { parseStringLiteral(); sawTitle = true }
                at(T.RAW_STRING) || at(T.BYTE_STRING) || at(T.C_STRING) -> { advance(); sawTitle = true }
                else -> break
            }
        }
        if (!sawTitle) report("expected a quoted test title")
        // Anything before the body (for example `needs { ... }`) is scanned lightly.
        var guard = 0
        while (!eof() && guard++ < 10_000) {
            when {
                at(T.LBRACE) -> {
                    parseBlock()
                    return
                }
                at(T.RBRACE) || at(T.SEMICOLON) -> {
                    report("expected `{` for test body")
                    return
                }
                atContextual("needs") || atContextual("fails") -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                }
                at(T.LPAREN) -> parseParamList()
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
        if (!eof() && !at(T.RBRACE)) report("expected `{` for test body")
    }

    /** Body of a `trait`, `service`, `layer` or `impl`: contains operation signatures/bodies. */
    private fun parseItemBody() {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 1_000_000) {
            if (at(T.STRING_INTERP_END)) break
            when {
                at(T.RBRACE) -> {
                    advance()
                    closed = true
                    return
                }
                at(T.SEMICOLON) -> advance()
                at(T.DOTDOT) -> advance() // forwarding layer: `..`
                at(T.AT) -> parseAttribute()
                atKeyword("fn") -> {
                    val m = mark()
                    parseOpInto()
                    m.done(T.OP_DECL)
                }
                atContextual("pub") || atContextual("priv") || atKeyword("priv") -> {
                    // Modifiers belong to the operation when an `fn` follows.
                    val m = mark()
                    while (atContextual("pub") || atContextual("priv") || atKeyword("priv")) {
                        wrapContextual()
                    }
                    if (atKeyword("fn")) {
                        parseOpInto()
                        m.done(T.OP_DECL)
                    } else {
                        m.drop()
                        report("expected `fn` after member visibility modifier")
                        recoverToLineEnd()
                    }
                }
                atContextual("type") || atKeyword("const") -> {
                    wrapContextualOrKeyword()
                    while (!eof() && !at(T.RBRACE) && !at(T.SEMICOLON) && !newlineBeforeCurrent()) {
                        if (atIdent()) wrapReference() else advanceOrString()
                    }
                    if (at(T.SEMICOLON)) advance()
                }
                atKeyword("let") || atKeyword("defer") || atContextual("defer") || atContextual("errdefer") -> {
                    // Layer state / cleanup steps are tolerated as opaque member lines.
                    val before = b.currentOffset
                    while (!eof() && !at(T.RBRACE) && !at(T.SEMICOLON) && !newlineBeforeCurrent()) advanceOrString()
                    if (at(T.SEMICOLON)) advance()
                    if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
                }
                else -> {
                    report("expected a member declaration")
                    recoverToLineEnd()
                    if (inExpressionNullaryPosition() && !at(T.RBRACE)) advanceOrString()
                }
            }
        }
        if (!closed) report("expected `}` at end of member body")
    }

    private fun wrapContextualOrKeyword() {
        if (at(T.KEYWORD)) advance() else wrapContextual()
    }

    // ---------------------------------------------------------------------
    // Blocks and statements
    // ---------------------------------------------------------------------

    private fun parseBraceInExpr(namedArgumentBlock: Boolean = false) {
        if (!at(T.LBRACE)) return
        if (hasTopLevelFatArrowInCurrentBrace()) {
            parseClosure()
            return
        }
        if (namedArgumentBlock || looksLikeStructLiteral()) {
            parseStructLiteral()
            return
        }
        parseBlock()
    }

    private fun prevTokenRequiresContinuation(): Boolean = when (val p = prevType) {
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ,
        T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ, T.DOT, T.DOTDOT,
        T.DOTDOT_EQ, T.COMMA, T.COLON, T.ARROW, T.FAT_ARROW, T.QQ, T.QUESTION, T.TILDE, T.BANG -> true
        T.IDENTIFIER -> prevText == "is" || prevText == "as" || prevText == "catch"
        else -> false
    }

    private fun parseBlock() {
        if (!at(T.LBRACE)) return
        val m = mark()
        advance() // {
        var closed = false
        var guard = 0
        while (!eof() && guard++ < 1_000_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RBRACE)) {
                advance()
                closed = true
                break
            }
            if (newlineBeforeCurrent() && isTopLevelDeclarationStart()) break
            if (at(T.SEMICOLON)) {
                advance()
                continue
            }
            val before = b.currentOffset
            when {
                atKeyword("let") -> {
                    parseLetDecl()
                    if (!at(T.RBRACE) && !at(T.SEMICOLON) && !newlineBeforeCurrent() && !eof() && !at(T.STRING_INTERP_END)) {
                        report("expected a newline or `;`")
                        recoverToLineEnd()
                    }
                }
                at(T.RPAREN) || at(T.RBRACKET) || at(T.COMMA) || at(T.FAT_ARROW) -> {
                    report("expected a statement")
                    advanceOrString()
                }
                else -> {
                    val stmtCtx = ExprCtx(
                        Stop(newline = true, comma = false, brace = false, letElse = true, semicolon = true),
                        exprStartAdvance = advanceCount,
                    )
                    if (inExpressionNullaryPosition()) {
                        report("expected a statement")
                        advanceOrString()
                    } else {
                        val ok = parseExpression(stmtCtx)
                        if (!ok) {
                            report("expected a statement")
                            recoverToLineEnd()
                        } else if (!at(T.RBRACE) && !at(T.SEMICOLON) && !newlineBeforeCurrent() && !eof() && !at(T.STRING_INTERP_END)) {
                            report("expected a newline or ';'")
                            recoverToLineEnd()
                        }
                    }
                }
            }
            if (b.currentOffset == before && !eof() && !at(T.RBRACE) && !at(T.STRING_INTERP_END)) {
                report("expected a statement")
                advanceOrString()
            }
        }
        if (!closed) report("unclosed delimiter (missing '}')")
        m.done(T.BLOCK)
    }

    private fun inExpressionNullaryPosition(): Boolean {
        val t = tt() ?: return true
        return when (t) {
            T.RBRACE, T.RPAREN, T.RBRACKET, T.COMMA, T.SEMICOLON, T.FAT_ARROW, T.STRING_INTERP_END -> true
            else -> false
        }
    }

    private fun recoverToLineEnd() {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END) || at(T.RBRACE)) return
            if (at(T.SEMICOLON)) {
                advance()
                return
            }
            if (newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    private fun recoverToDelimiter(vararg types: IElementType) {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RBRACE)) return
            if (types.any { at(it) }) return
            if (newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    private fun parseLetDecl() {
        val m = mark()
        advance() // let
        if (atKeyword("mut")) {
            report("`let mut` was removed; write `let` instead (locals are mutable until borrowed)")
            advance()
        } else if (atIdent() && text() == "assert" && nextWordAfterCurrent() == "mut") {
            // `let assert mut` old marker: report once and consume both markers.
            report("`let assert mut` was removed; write `let assert` instead")
            advance() // assert
            if (atKeyword("mut")) advance()
        }
        val beforePattern = b.currentOffset
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
        if (b.currentOffset == beforePattern && !at(T.COLON) && !at(T.EQ)) {
            report("expected a binding pattern after `let`")
        }
        if (at(T.COLON)) {
            advance()
            scanType(
                stopAtAssign = true, stopAtNewline = true, stopAtRbrace = true,
                stopAtComma = false, stopAtClauses = false, stopAtBrace = true,
            )
        }
        if (at(T.EQ)) {
            advance()
            val initCtx = ExprCtx(
                Stop(newline = true, comma = false, brace = false, letElse = true, semicolon = true),
                exprStartAdvance = advanceCount,
            )
            if (inExpressionNullaryPosition()) {
                report("expected an initializer expression after `=`")
            } else if (!parseExpression(initCtx)) {
                report("expected an initializer expression after `=`")
            }
        } else {
            report("expected `=` in `let` declaration")
            if (!newlineBeforeCurrent()) recoverToDelimiter(T.SEMICOLON)
        }
        if (atKeyword("else")) {
            advance()
            if (at(T.LBRACE)) parseBlock()
            else {
                val elseCtx = ExprCtx(
                    Stop(newline = true, comma = false, brace = false, letElse = false, semicolon = true),
                    exprStartAdvance = advanceCount,
                )
                if (!parseExpression(elseCtx)) report("expected an `else` block or expression")
            }
        }
        m.done(T.LET_DECL)
    }

    // ---------------------------------------------------------------------
    // Expressions: recursive-descent Pratt / precedence parser
    // ---------------------------------------------------------------------

    private class Stop(
        val newline: Boolean = false,
        val comma: Boolean = false,
        val brace: Boolean = false,
        val letElse: Boolean = true,
        val semicolon: Boolean = true,
        val fatArrow: Boolean = false,
        val assign: Boolean = false,
        val colon: Boolean = false,
        val rbrace: Boolean = true,
        val rparen: Boolean = true,
        val rbracket: Boolean = true,
    )

    private enum class HeaderKind { None, IfCondition, WhileCondition, ForIterable, MatchScrutinee }

    private class ExprCtx(
        val stop: Stop,
        val conditionMode: Boolean = false,
        val argumentContext: Boolean = false,
        val matchScrutinee: Boolean = false,
        val header: HeaderKind = HeaderKind.None,
        val parenDepth: Int = 0,
        val rangeOpenEndAllowed: Boolean = false,
        val exprStartAdvance: Int = 0,
    )

    private fun nestedExprCtx(
        ctx: ExprCtx,
        stop: Stop,
        conditionMode: Boolean = ctx.conditionMode,
        argumentContext: Boolean = ctx.argumentContext,
        matchScrutinee: Boolean = ctx.matchScrutinee,
        parenDepth: Int = ctx.parenDepth,
        rangeOpenEndAllowed: Boolean = ctx.rangeOpenEndAllowed,
    ): ExprCtx = ExprCtx(
        stop = stop,
        conditionMode = conditionMode,
        argumentContext = argumentContext,
        matchScrutinee = matchScrutinee,
        header = ctx.header,
        parenDepth = parenDepth,
        rangeOpenEndAllowed = rangeOpenEndAllowed,
        exprStartAdvance = advanceCount,
    )

    private fun innerParenCtx(ctx: ExprCtx, stop: Stop = innerStop()): ExprCtx = nestedExprCtx(
        ctx,
        stop = stop,
        argumentContext = false,
        parenDepth = ctx.parenDepth + 1,
    )

    private fun innerStop(
        comma: Boolean = false,
        rparen: Boolean = true,
        rbracket: Boolean = true,
        rbrace: Boolean = true,
        newline: Boolean = false,
        fatArrow: Boolean = false,
        semicolon: Boolean = false,
        letElse: Boolean = false,
        colon: Boolean = false,
    ): Stop = Stop(
        newline = newline, comma = comma, brace = false, letElse = letElse,
        semicolon = semicolon, fatArrow = fatArrow, assign = false, colon = colon,
        rbrace = rbrace, rparen = rparen, rbracket = rbracket,
    )

    /** Compatibility adapter used by the declaration/signature/string scanners. */
    private fun scanExpr(
        stop: Stop,
        conditionMode: Boolean = false,
        argumentContext: Boolean = false,
        matchScrutinee: Boolean = false,
    ) {
        val ctx = ExprCtx(
            stop = stop,
            conditionMode = conditionMode,
            argumentContext = argumentContext,
            matchScrutinee = matchScrutinee,
            exprStartAdvance = advanceCount,
        )
        if (atHardStop(ctx)) return
        if (!parseExpression(ctx)) {
            if (!atHardStop(ctx) && !newlineStops(ctx)) {
                report("expected expression")
                recoverToStop(stop)
            }
        }
    }

    private fun recoverToStop(stop: Stop) {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RBRACE) && stop.rbrace) return
            if (at(T.RPAREN) && stop.rparen) return
            if (at(T.RBRACKET) && stop.rbracket) return
            if (at(T.COMMA) && stop.comma) return
            if (at(T.SEMICOLON) && stop.semicolon) return
            if (at(T.FAT_ARROW) && stop.fatArrow) return
            if (at(T.EQ) && stop.assign) return
            if (at(T.COLON) && stop.colon) return
            if (stop.newline && newlineBeforeCurrent()) return
            advanceOrString()
        }
    }

    private fun atHardStop(ctx: ExprCtx): Boolean {
        val type = tt() ?: return true
        if (type === T.STRING_INTERP_END) return true
        val s = ctx.stop
        if (type === T.RBRACE && s.rbrace) return true
        if (type === T.RPAREN && s.rparen) return true
        if (type === T.RBRACKET && s.rbracket) return true
        if (type === T.COMMA && s.comma) return true
        if (type === T.SEMICOLON && s.semicolon) return true
        if (type === T.FAT_ARROW && s.fatArrow) return true
        if (type === T.EQ && s.assign) return true
        if (type === T.COLON && s.colon) return true
        if (type === T.KEYWORD && text() == "else" && s.letElse) return true
        if (type === T.LBRACE && s.brace) {
            val immediate = (advanceCount - ctx.exprStartAdvance >= 2) && prevType === T.IDENTIFIER && prevWasPathLike
            if (!headerBraceIsExpression(ctx.matchScrutinee, immediate)) return true
        }
        return false
    }

    private fun leadingDotLiteralAhead(): Boolean {
        // Current token is `.`.
        if (look(1) === T.LBRACE) return true
        val next = nextWordAfterCurrent()
        return next.isNotEmpty() && next[0].isUpperCase()
    }

    private fun charAfterCurrentToken(): Char? {
        val t = b.tokenText ?: return null
        val idx = b.currentOffset + t.length
        return if (idx in 0 until originalText.length) originalText[idx] else null
    }

    private fun tokenContinuesExpressionAtLineStart(): Boolean {
        val type = tt() ?: return false
        return when (type) {
            T.DOT -> !leadingDotLiteralAhead()
            T.QUESTION, T.QQ, T.EQ,
            T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ,
            T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ -> true
            T.PLUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE_PIPE, T.CARET,
            T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE -> true
            T.MINUS, T.PIPE -> {
                val next = charAfterCurrentToken()
                next == ' ' || next == '\t'
            }
            else -> false
        }
    }

    private fun newlineStops(ctx: ExprCtx): Boolean =
        ctx.stop.newline && newlineBeforeCurrent() && !tokenContinuesExpressionAtLineStart()

    private fun parseExpression(ctx: ExprCtx): Boolean {
        if (atHardStop(ctx)) return false
        return withDepthLimit(false) { parseAssignment(ctx) }
    }

    private fun isAssignmentOp(type: IElementType?): Boolean = when (type) {
        T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ,
        T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ -> true
        else -> false
    }

    private fun parseAssignment(ctx: ExprCtx): Boolean {
        var m = mark()
        if (!parseRange(ctx)) {
            m.drop()
            return false
        }
        if (!atHardStop(ctx) && !newlineStops(ctx) && isAssignmentOp(tt())) {
            val opText = text()
            val outer = m.precede()
            advance()
            if (atHardStop(ctx) || eof()) {
                report("expected right operand after `$opText`")
            } else if (!withDepthLimit(false) { parseAssignment(ctx) }) {
                report("expected right operand after `$opText`")
            }
            m.done(T.ASSIGN_EXPR)
            m = outer
        }
        m.drop()
        return true
    }

    private fun parseRange(ctx: ExprCtx): Boolean {
        var m = mark()
        if (!parseCoalesce(ctx)) {
            m.drop()
            return false
        }
        if (!atHardStop(ctx) && !newlineBeforeCurrent() && (at(T.DOTDOT) || at(T.DOTDOT_EQ))) {
            val outer = m.precede()
            val opText = text()
            advance()
            var hasEnd = false
            if (!atHardStop(ctx) && !newlineStops(ctx)) {
                hasEnd = parseCoalesce(ctx)
            }
            if (!hasEnd && !ctx.rangeOpenEndAllowed) {
                report("expected right operand after `$opText`")
            }
            if (!newlineBeforeCurrent() && (at(T.DOTDOT) || at(T.DOTDOT_EQ))) {
                report("range operators cannot be chained; parenthesize one side")
            }
            m.done(T.RANGE_EXPR)
            m = outer
        }
        m.drop()
        return true
    }

    private fun parseCoalesce(ctx: ExprCtx): Boolean {
        var m = mark()
        if (!parseCatchSuffixOperand(ctx)) {
            m.drop()
            return false
        }
        if (!atHardStop(ctx) && !newlineStops(ctx) && at(T.QQ)) {
            val outer = m.precede()
            advance()
            if (atHardStop(ctx) || eof()) {
                report("`??` needs a fallback after it: write (f()?)? to unwrap both fails and Option")
            } else if (!withDepthLimit(false) { parseCoalesce(ctx) }) {
                report("`??` needs a fallback after it: write (f()?)? to unwrap both fails and Option")
            }
            m.done(T.BINARY_EXPR)
            m = outer
        }
        m.drop()
        return true
    }

    private fun parseCatchSuffixOperand(ctx: ExprCtx): Boolean {
        var m = mark()
        if (!parseOr(ctx)) {
            m.drop()
            return false
        }
        while (!atHardStop(ctx) && !newlineBeforeCurrent() && atIdent() && text() == "catch" && look(1) === T.LBRACE) {
            val outer = m.precede()
            wrapContextual() // catch
            if (at(T.LBRACE)) parseBracedArms(T.CATCH_ARM)
            else report("expected `{` after `catch`")
            m.done(T.CATCH_EXPR)
            m = outer
        }
        m.drop()
        return true
    }

    private fun parseLeftAssoc(
        ctx: ExprCtx,
        next: (ExprCtx) -> Boolean,
        nodeType: IElementType = T.BINARY_EXPR,
        isOp: () -> Boolean,
    ): Boolean {
        var m = mark()
        if (!next(ctx)) {
            m.drop()
            return false
        }
        var guard = 0
        while (!atHardStop(ctx) && !newlineStops(ctx) && isOp() && guard++ < 1_000_000) {
            val opText = text()
            val outer = m.precede()
            advance()
            if (atHardStop(ctx) || eof()) {
                report("expected right operand after `$opText`")
                m.done(nodeType)
                m = outer
                break
            }
            if (!next(ctx)) {
                report("expected right operand after `$opText`")
                m.done(nodeType)
                m = outer
                break
            }
            m.done(nodeType)
            m = outer
        }
        m.drop()
        return true
    }

    private fun parseOr(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseAnd) { tt() === T.PIPE_PIPE }

    private fun parseAnd(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseIs) { tt() === T.AMPAMP }

    private fun isTighterThanIsOperator(type: IElementType?): Boolean = when (type) {
        T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.PIPE, T.CARET, T.AMP,
        T.SHL, T.SHR, T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT -> true
        else -> false
    }

    /** RHS precedence for an operator that follows an is-pattern test (compiler Pratt chaining). */
    private fun parseRhsOfOperatorTighterThanIs(ctx: ExprCtx, type: IElementType?): Boolean = when (type) {
        T.EQEQ, T.NEQ -> parseRelational(ctx)
        T.LT, T.LE, T.GT, T.GE -> parseBitOr(ctx)
        T.PIPE -> parseBitXor(ctx)
        T.CARET -> parseBitAnd(ctx)
        T.AMP -> parseShift(ctx)
        T.SHL, T.SHR -> parseAdd(ctx)
        T.PLUS, T.MINUS -> parseMul(ctx)
        T.STAR, T.SLASH, T.PERCENT -> parseUnary(ctx)
        else -> false
    }

    private fun parseIs(ctx: ExprCtx): Boolean {
        var m = mark()
        if (!parseEquality(ctx)) {
            m.drop()
            return false
        }
        var guard = 0
        while (!atHardStop(ctx) && !newlineStops(ctx) && guard++ < 100_000) {
            val type = tt()
            if (atIdent() && text() == "is") {
                val outer = m.precede()
                wrapContextual() // is
                if (atHardStop(ctx) || eof()) {
                    report("expected pattern after `is`")
                } else {
                    val before = b.currentOffset
                    if (ctx.conditionMode) {
                        parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Hesitant)
                    } else {
                        parsePatternNoScope()
                    }
                    if (b.currentOffset == before) report("expected pattern after `is`")
                }
                m.done(T.IS_EXPR)
                m = outer
            } else if (isTighterThanIsOperator(type)) {
                val opText = text()
                val outer = m.precede()
                advance()
                if (atHardStop(ctx) || eof() || !parseRhsOfOperatorTighterThanIs(ctx, type)) {
                    report("expected right operand after `$opText`")
                }
                m.done(T.BINARY_EXPR)
                m = outer
            } else {
                break
            }
        }
        m.drop()
        return true
    }

    private fun parseEquality(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseRelational) { tt() === T.EQEQ || tt() === T.NEQ }

    private fun parseRelational(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseBitOr) { tt() === T.LT || tt() === T.LE || tt() === T.GT || tt() === T.GE }

    private fun parseBitOr(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseBitXor) { tt() === T.PIPE }

    private fun parseBitXor(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseBitAnd) { tt() === T.CARET }

    private fun parseBitAnd(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseShift) { tt() === T.AMP }

    private fun parseShift(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseAdd) { tt() === T.SHL || tt() === T.SHR }

    private fun parseAdd(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseMul) { tt() === T.PLUS || tt() === T.MINUS }

    private fun parseMul(ctx: ExprCtx): Boolean =
        parseLeftAssoc(ctx, ::parseUnary) { tt() === T.STAR || tt() === T.SLASH || tt() === T.PERCENT }

    private fun isPrefixOperandStart(type: IElementType?): Boolean = when (type) {
        T.IDENTIFIER, T.INTEGER, T.FLOAT, T.CHAR, T.STRING_START, T.RAW_STRING, T.BYTE_STRING, T.C_STRING,
        T.LPAREN, T.LBRACKET, T.LBRACE, T.DOLLAR, T.QUESTION, T.PIN, T.BANG, T.MINUS, T.TILDE, T.AT -> true
        T.KEYWORD -> text() in setOf("self", "Self", "true", "false", "if", "match", "while", "for", "loop", "let", "return", "break", "continue", "_", "region")
        else -> false
    }

    private fun isOperandStartType(type: IElementType?): Boolean = when (type) {
        T.IDENTIFIER, T.INTEGER, T.FLOAT, T.CHAR, T.STRING_START, T.RAW_STRING, T.BYTE_STRING, T.C_STRING,
        T.LPAREN, T.LBRACKET, T.DOLLAR, T.QUESTION, T.PIN, T.BANG, T.MINUS, T.TILDE -> true
        T.KEYWORD -> true
        else -> false
    }

    private fun parseUnary(ctx: ExprCtx): Boolean {
        val type = tt()
        when (type) {
            T.MINUS, T.BANG, T.TILDE -> {
                val m = mark()
                val opText = text()
                advance()
                if (atHardStop(ctx) || eof()) {
                    report("expected operand after `$opText`")
                } else if (!withDepthLimit(false) { parseUnary(ctx) }) {
                    report("expected operand after `$opText`")
                }
                m.done(T.UNARY_EXPR)
                return true
            }
            T.PLUS -> {
                val m = mark()
                report("unary `+` is not a Blood operator")
                advance()
                if (!atHardStop(ctx) && !eof()) parseUnary(ctx)
                m.done(T.OLD_SYNTAX_EXPR)
                return true
            }
            T.PIPE -> {
                return parsePipeClosure(ctx)
            }
            T.PIPE_PIPE -> {
                return parseZeroArgPipeClosure(ctx)
            }
            else -> return parsePostfix(ctx)
        }
    }

    private fun parsePostfix(ctx: ExprCtx): Boolean {
        var cur = mark()
        if (!parsePrimaryInto(ctx)) {
            cur.drop()
            return false
        }
        var guard = 0
        while (!eof() && guard++ < 1_000_000) {
            if (atHardStop(ctx)) break
            if (newlineStops(ctx)) break
            val type = tt()
            when {
                (type === T.STRING_START || type === T.RAW_STRING || type === T.BYTE_STRING || type === T.C_STRING) &&
                    !newlineBeforeCurrent() && prevWasPathLike -> {
                    val outer = cur.precede()
                    parseTaggedStringLiteral()
                    cur.done(T.TAGGED_STRING_EXPR)
                    cur = outer
                }
                type === T.LPAREN && !newlineBeforeCurrent() -> {
                    val outer = cur.precede()
                    parseArgumentList(ctx)
                    if (!newlineBeforeCurrent() && at(T.LBRACE) && !atHardStop(ctx)) {
                        maybeTrailingCallClosure(ctx)
                    }
                    cur.done(T.CALL_EXPR)
                    cur = outer
                }
                type === T.LBRACKET && !newlineBeforeCurrent() -> {
                    val outer = cur.precede()
                    parseIndexSuffix(ctx)
                    cur.done(T.INDEX_EXPR)
                    cur = outer
                }
                type === T.DOT && (!newlineBeforeCurrent() || !leadingDotLiteralAhead()) -> {
                    val outer = cur.precede()
                    advance() // .
                    if (atIdent()) {
                        wrapReference()
                    } else if (at(T.INTEGER)) {
                        advance()
                    } else {
                        report("expected a member name after `.`")
                    }
                    cur.done(T.FIELD_EXPR)
                    cur = outer
                }
                type === T.QUESTION -> {
                    val outer = cur.precede()
                    advance() // ?
                    cur.done(T.PROPAGATE_EXPR)
                    cur = outer
                }
                type === T.PIN && noWhitespaceBeforeCurrent() -> {
                    val outer = cur.precede()
                    advance() // @#hex
                    cur.done(T.PINNED_EXPR)
                    cur = outer
                }
                type === T.LT && noWhitespaceBeforeCurrent() &&
                    hasTypeArgumentListBeforeParen(0, allowDot = true, allowBrace = true) -> {
                    val outer = cur.precede()
                    parseTypeArgumentList()
                    cur = finishTypeArgumentApplication(ctx, cur, outer)
                }
                type === T.COLON && noWhitespaceBeforeCurrent() && look(1) === T.COLON && look(2) === T.LT &&
                    charsAfterCurrentTokenAre(":<") &&
                    hasTypeArgumentListBeforeParen(2, allowDot = true, allowBrace = true) -> {
                    val outer = cur.precede()
                    advance() // :
                    advance() // :
                    parseTypeArgumentList()
                    cur = finishTypeArgumentApplication(ctx, cur, outer)
                }
                type === T.LBRACE && !newlineBeforeCurrent() -> {
                    val fatArrow = hasTopLevelFatArrowInCurrentBrace()
                    val structLiteral = !fatArrow && looksLikeStructLiteral()
                    if (fatArrow) {
                        if (isDirectHeaderClosure(ctx)) reportHeaderClosure(ctx)
                        val outer = cur.precede()
                        parseClosure()
                        cur.done(T.CALL_EXPR)
                        cur = outer
                    } else if (structLiteral && prevWasPathLike) {
                        val outer = cur.precede()
                        parseStructLiteralBracesIntoCurrent()
                        cur.done(T.STRUCT_LITERAL)
                        cur = outer
                    } else {
                        break
                    }
                }
                type === T.IDENTIFIER && text() == "as" && !newlineBeforeCurrent() -> {
                    val outer = cur.precede()
                    report("Blood has no `as` cast; call an explicit conversion method such as `.to_u64()` instead")
                    advance() // plain leaf: invalid cast is not a contextual-keyword highlight
                    if (!atHardStop(ctx) && !eof() && !at(T.SEMICOLON) && !at(T.COMMA) && !at(T.RPAREN)) {
                        parseUnary(ctx)
                    }
                    cur.done(T.OLD_SYNTAX_EXPR)
                    cur = outer
                }
                else -> break
            }
        }
        cur.drop()
        return true
    }

    private fun finishTypeArgumentApplication(ctx: ExprCtx, cur: Marker, outer: Marker): Marker {
        if (!newlineBeforeCurrent() && at(T.LPAREN)) {
            parseArgumentList(ctx)
            if (!newlineBeforeCurrent() && at(T.LBRACE) && !atHardStop(ctx)) {
                maybeTrailingCallClosure(ctx)
            }
            cur.done(T.CALL_EXPR)
            return outer
        }
        if (!newlineBeforeCurrent() && at(T.LBRACE) && looksLikeStructLiteral() && typeAppBraceAllowed(ctx)) {
            cur.done(T.TYPE_APPLICATION_EXPR)
            val nextOuter = outer.precede()
            val literal = mark()
            parseStructLiteralBracesIntoCurrent()
            literal.done(T.STRUCT_LITERAL)
            outer.done(T.CONSTRUCT_EXPR)
            return nextOuter
        }
        cur.done(T.TYPE_APPLICATION_EXPR)
        return outer
    }

    private fun typeAppBraceAllowed(ctx: ExprCtx): Boolean {
        if (!ctx.stop.brace) return true
        return headerBraceIsExpression(ctx.matchScrutinee, false)
    }

    private fun isDirectHeaderClosure(ctx: ExprCtx): Boolean =
        ctx.parenDepth == 0 && (ctx.header === HeaderKind.IfCondition || ctx.header === HeaderKind.WhileCondition || ctx.header === HeaderKind.ForIterable)

    private fun reportHeaderClosure(ctx: ExprCtx) {
        val message = when (ctx.header) {
            HeaderKind.ForIterable ->
                "trailing brace closure cannot be written unparenthesized in a `for` header; write `f({ x => ... })` or `(f { x => ... })`"
            HeaderKind.WhileCondition ->
                "trailing brace closure cannot be written unparenthesized in a condition; write `while f({ x => ... }) { ... }` or `while (f { x => ... }) { ... }`"
            else ->
                "trailing brace closure cannot be written unparenthesized in a condition; write `if f({ x => ... }) { ... }` or `if (f { x => ... }) { ... }`"
        }
        report(message)
    }

    private fun maybeTrailingCallClosure(ctx: ExprCtx) {
        if (!at(T.LBRACE) || newlineBeforeCurrent()) return
        val fatArrow = hasTopLevelFatArrowInCurrentBrace()
        if (ctx.stop.brace) {
            val immediate = (advanceCount - ctx.exprStartAdvance >= 2) && prevType === T.IDENTIFIER && prevWasPathLike
            if (!headerBraceIsExpression(ctx.matchScrutinee, immediate)) return
        }
        if (fatArrow && isDirectHeaderClosure(ctx)) reportHeaderClosure(ctx)
        if (fatArrow) parseClosure() else parseZeroArgTrailingClosure()
    }

    private fun parseZeroArgTrailingClosure() {
        if (!at(T.LBRACE)) return
        val c = mark()
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            if (at(T.RBRACE)) {
                advance()
                break
            }
            if (at(T.STRING_INTERP_END)) break
            val before = b.currentOffset
            val stmtCtx = ExprCtx(
                Stop(newline = true, comma = false, brace = false, letElse = true, semicolon = true),
                exprStartAdvance = advanceCount,
            )
            if (!parseExpression(stmtCtx)) {
                if (at(T.SEMICOLON)) advance() else advanceOrString()
            }
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        c.done(T.CLOSURE)
    }

    private fun parsePrimaryInto(ctx: ExprCtx): Boolean {
        val type = tt() ?: return false
        return when (type) {
            T.STRING_START, T.RAW_STRING, T.BYTE_STRING, T.C_STRING, T.CHAR,
            T.INTEGER, T.FLOAT -> parseLiteralPrimary()
            T.LPAREN -> parseParenOrTuple(ctx)
            T.LBRACKET -> parseListPrimary(ctx)
            T.LBRACE -> parseBracePrimary(ctx)
            T.DOT -> parseLeadingDotPrimary(ctx)
            T.DOLLAR -> parseSplicePrimary(ctx)
            T.QUESTION -> parseTypedHoleOrError(ctx)
            T.IDENTIFIER -> parseContextualHeadOrPath(ctx)
            T.KEYWORD -> parseKeywordPrimary(ctx)
            else -> parseUnexpectedPrimary(ctx)
        }
    }

    private fun parseUnexpectedPrimary(ctx: ExprCtx): Boolean {
        val what = text()
        report("expected expression, found `${if (what.isEmpty()) "end of file" else what}`")
        if (at(T.STRING_INTERP_END) || at(T.RBRACE) || at(T.RPAREN) || at(T.RBRACKET) ||
            at(T.COMMA) || at(T.SEMICOLON) || at(T.FAT_ARROW) || eof()
        ) return false
        val m = mark()
        advanceOrString()
        m.done(T.ERROR_EXPR)
        return true
    }

    /**
     * Same-line adjacent tagged string (`sql"... $id"`, `std.sys.ShBuilder"..."`).
     * Ordinary/block strings keep their STRING_LITERAL/interpolation AST; raw, byte
     * and C strings stay opaque leaves. The caller wraps path + literal in
     * TAGGED_STRING_EXPR and postfix chains continue normally.
     */
    private fun parseTaggedStringLiteral() {
        when (tt()) {
            T.STRING_START -> parseStringLiteral()
            T.RAW_STRING -> {
                val raw = b.tokenText ?: ""
                if (!rawStringClosed(raw)) report("unterminated raw string literal")
                advance()
            }
            T.BYTE_STRING, T.C_STRING -> {
                val raw = b.tokenText ?: ""
                if (!raw.endsWith("\"")) report("unterminated string literal")
                advance()
            }
            T.CHAR -> {
                val raw = b.tokenText ?: ""
                if (raw.length < 3 || !raw.endsWith("'")) report("unterminated character literal")
                advance()
            }
            else -> advance()
        }
    }

    private fun parseLiteralPrimary(): Boolean {
        if (!at(T.STRING_START) && !at(T.RAW_STRING) && !at(T.BYTE_STRING) && !at(T.C_STRING) &&
            !at(T.CHAR) && !at(T.INTEGER) && !at(T.FLOAT)
        ) return false
        val m = mark()
        when (tt()) {
            T.STRING_START -> parseStringLiteral()
            T.RAW_STRING -> {
                val raw = b.tokenText ?: ""
                if (!rawStringClosed(raw)) report("unterminated raw string literal")
                advance()
            }
            T.BYTE_STRING, T.C_STRING -> {
                val raw = b.tokenText ?: ""
                if (!raw.endsWith("\"")) report("unterminated string literal")
                advance()
            }
            T.CHAR -> {
                val raw = b.tokenText ?: ""
                if (raw.length < 3 || !raw.endsWith("'")) report("unterminated character literal")
                advance()
            }
            else -> advance()
        }
        m.done(T.LITERAL_EXPR)
        return true
    }

    private fun rawStringClosed(text: String): Boolean {
        if (!text.startsWith("r")) return false
        var i = 1
        var hashes = 0
        while (i < text.length && text[i] == '#') {
            hashes++
            i++
        }
        if (i >= text.length || text[i] != '"') return false
        if (text.length < i + 2) return false
        val suffix = "\"" + "#".repeat(hashes)
        return text.endsWith(suffix) && text.length >= i + 1 + suffix.length
    }

    private fun parseParenOrTuple(ctx: ExprCtx): Boolean {
        if (!at(T.LPAREN)) return false
        val m = mark()
        advance() // (
        if (at(T.RPAREN)) {
            advance()
            m.done(T.TUPLE_EXPR)
            return true
        }
        val child = innerParenCtx(ctx, innerStop(comma = true, rparen = true))
        if (inExpressionNullaryPosition()) {
            report("expected expression")
        } else if (!parseExpression(child)) {
            report("expected expression")
        }
        if (at(T.COMMA)) {
            var guard = 0
            while (at(T.COMMA) && guard++ < 100_000) {
                advance()
                if (at(T.RPAREN)) break
                if (!parseExpression(child)) {
                    report("expected expression after `,`")
                    if (!at(T.RPAREN) && !at(T.COMMA)) advanceOrString()
                }
            }
            if (at(T.RPAREN)) advance() else report("expected `)`")
            m.done(T.TUPLE_EXPR)
        } else {
            if (at(T.RPAREN)) advance() else report("expected `)`")
            m.done(T.PAREN_EXPR)
        }
        return true
    }

    private fun parseListPrimary(ctx: ExprCtx): Boolean {
        if (!at(T.LBRACKET)) return false
        val m = mark()
        advance() // [
        if (at(T.RBRACKET)) {
            advance()
            m.done(T.LIST_EXPR)
            return true
        }
        val item = innerParenCtx(ctx, innerStop(comma = true, rbracket = true, rparen = false))
        if (!parseExpression(item)) {
            report("expected expression in list literal")
        }
        if (atKeyword("for")) {
            // Comprehension binder lives in a FOR_EXPR child so BloodFileModel's
            // comprehensionBinderRange scopes it to the enclosing `[ ... ]`.
            val forNode = mark()
            advance() // for
            parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
            if (atContextual("in")) wrapContextual() else report("expected `in` in comprehension")
            if (!parseExpression(item)) report("expected comprehension iterable after `in`")
            if (atKeyword("if")) {
                advance()
                if (!parseExpression(item)) report("expected comprehension guard after `if`")
            }
            forNode.done(T.FOR_EXPR)
            if (at(T.RBRACKET)) advance() else report("expected `]`")
            m.done(T.COMPREHENSION_EXPR)
            return true
        }
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END) || at(T.RBRACE) || at(T.RPAREN)) break
            if (at(T.RBRACKET)) {
                advance()
                closed = true
                break
            }
            if (at(T.COMMA)) {
                advance()
                if (at(T.RBRACKET)) {
                    advance()
                    closed = true
                    break
                }
                if (!parseExpression(item)) {
                    report("expected expression after `,`")
                    if (!at(T.RBRACKET) && !at(T.COMMA)) advanceOrString()
                }
                continue
            }
            if (newlineBeforeCurrent()) {
                if (!parseExpression(item)) {
                    report("expected expression")
                    if (!at(T.RBRACKET) && !at(T.RBRACE) && !at(T.STRING_INTERP_END)) advanceOrString()
                }
                continue
            }
            report("expected `,` or `]`")
            recoverToDelimiter(T.RBRACKET, T.COMMA)
            if (at(T.RBRACKET)) {
                advance()
                closed = true
                break
            }
            if (at(T.RBRACE) || at(T.RPAREN) || at(T.STRING_INTERP_END)) break
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (!parseExpression(item)) {
                report("expected expression")
                if (!at(T.RBRACKET) && !at(T.COMMA)) advanceOrString()
            }
        }
        if (!closed && at(T.RBRACKET)) {
            advance()
            closed = true
        }
        if (!closed) report("expected `]` at end of list literal")
        m.done(T.LIST_EXPR)
        return true
    }

    private fun parseBracePrimary(ctx: ExprCtx): Boolean {
        if (!at(T.LBRACE)) return false
        return when {
            hasTopLevelFatArrowInCurrentBrace() -> {
                parseClosure()
                true
            }
            looksLikeStructLiteral() -> {
                parseStructLiteral()
                true
            }
            else -> {
                parseBlock()
                true
            }
        }
    }

    private fun parseLeadingDotPrimary(ctx: ExprCtx): Boolean {
        if (!at(T.DOT)) return false
        if (look(1) === T.LBRACE) {
            val m = mark()
            advance() // .
            val lit = mark()
            parseStructLiteralBracesIntoCurrent()
            lit.done(T.STRUCT_LITERAL)
            m.done(T.CONSTRUCT_EXPR)
            return true
        }
        if (look(1) === T.IDENTIFIER) {
            return parsePathPrimary(ctx)
        }
        val m = mark()
        report("expected a variant name or `{` after `.`")
        advance()
        m.done(T.ERROR_EXPR)
        return true
    }

    private fun parseSplicePrimary(ctx: ExprCtx): Boolean {
        if (!at(T.DOLLAR)) return false
        val m = mark()
        advance() // $
        when {
            at(T.LPAREN) -> parseParenOrTuple(innerParenCtx(ctx, innerStop()))
            at(T.IDENTIFIER) || at(T.KEYWORD) -> parsePathPrimary(ctx)
            at(T.LBRACE) -> parseBracePrimary(ctx)
            else -> report("expected a splice operand after `$`")
        }
        m.done(T.SPLICE_EXPR)
        return true
    }

    private fun parseTypedHoleOrError(ctx: ExprCtx): Boolean {
        if (!at(T.QUESTION)) return false
        if (look(1) === T.INTEGER && look(2) === T.COLON) {
            val m = mark()
            advance() // ?
            advance() // number
            advance() // :
            val ty = mark()
            scanType(
                stopAtComma = true, stopAtRparen = true, stopAtRbracket = true, stopAtRbrace = true,
                stopAtBrace = true, stopAtSemicolon = true, stopAtNewline = false, stopAtClauses = false,
                stopAtAssign = false,
            )
            ty.done(T.TYPE_EXPR)
            m.done(T.HOLE_EXPR)
            return true
        }
        return parseUnexpectedPrimary(ctx)
    }

    private fun parseContextualHeadOrPath(ctx: ExprCtx): Boolean {
        val name = text()
        return when {
            name == "assert" && assertTakesOperand() -> parseAssertPrimary(ctx)
            name == "fail" && failTakesOperand() -> parseFailPrimary(ctx)
            name == "try" && tryTakesOperand() -> parseTryPrimary(ctx)
            name == "provide" && look(1) === T.LBRACE -> parseProvidePrimary(ctx)
            name == "scope" && (look(1) === T.LBRACE || look(1) === T.LPAREN) -> parseScopePrimary(ctx)
            name == "with_timeout" && look(1) === T.LPAREN -> parseWithTimeoutPrimary(ctx)
            name == "fork" && look(1) === T.LBRACE -> parseForkPrimary()
            name == "all" && look(1) === T.LBRACE -> parseAllLikePrimary(T.ALL_EXPR)
            name == "race" && look(1) === T.LBRACE -> parseAllLikePrimary(T.RACE_EXPR)
            name == "race_ok" && look(1) === T.LBRACE -> parseAllLikePrimary(T.RACE_OK_EXPR)
            name == "quote" && look(1) === T.LBRACE -> parseQuotePrimary()
            (name == "defer" || name == "errdefer") && deferTakesAction() -> parseDeferPrimary(ctx)
            else -> parsePathPrimary(ctx)
        }
    }

    private fun assertTakesOperand(): Boolean {
        val l1 = look(1) ?: return false
        if (isOperandStartType(l1)) return true
        if (l1 === T.DOT && !newlineImmediatelyAfterCurrent()) {
            val after = charAfterCurrentToken()
            return after == ' ' || after == '\t' || after == '\r'
        }
        return false
    }

    private fun failTakesOperand(): Boolean {
        if (newlineImmediatelyAfterCurrent()) return false
        val l1 = look(1) ?: return false
        if (l1 === T.DOT) {
            if (newlineImmediatelyAfterCurrent()) return false
            val after = charAfterCurrentToken()
            return after == ' ' || after == '\t' || after == '\r'
        }
        if (l1 === T.EQ || l1 === T.EQEQ || l1 === T.NEQ || l1 === T.LT || l1 === T.LE || l1 === T.GT || l1 === T.GE ||
            l1 === T.AMP || l1 === T.AMPAMP || l1 === T.PIPE_PIPE || l1 === T.QQ || l1 === T.DOTDOT || l1 === T.DOTDOT_EQ ||
            l1 === T.EQ || l1 === T.PLUS_EQ || l1 === T.MINUS_EQ || l1 === T.STAR_EQ || l1 === T.SLASH_EQ ||
            l1 === T.PERCENT_EQ || l1 === T.AMP_EQ || l1 === T.PIPE_EQ || l1 === T.CARET_EQ || l1 === T.SHL_EQ ||
            l1 === T.SHR_EQ || l1 === T.PLUS || l1 === T.STAR || l1 === T.SLASH || l1 === T.PERCENT ||
            l1 === T.CARET || l1 === T.SHL || l1 === T.SHR || l1 === T.COMMA || l1 === T.RPAREN ||
            l1 === T.RBRACE || l1 === T.RBRACKET || l1 === T.SEMICOLON
        ) return false
        if (l1 === T.IDENTIFIER && nextWordAfterCurrent() == "is") return false
        return true
    }

    private fun tryTakesOperand(): Boolean {
        val l1 = look(1) ?: return false
        if (l1 === T.LBRACE || l1 === T.LPAREN) return true
        if (l1 === T.DOT || l1 === T.EQ || l1 === T.COLON || l1 === T.COMMA || l1 === T.RPAREN ||
            l1 === T.RBRACKET || l1 === T.RBRACE || l1 === T.SEMICOLON || l1 === T.QQ
        ) return false
        return isOperandStartType(l1)
    }

    private fun deferTakesAction(): Boolean {
        if (newlineImmediatelyAfterCurrent()) return false
        val l1 = look(1) ?: return false
        if (l1 === T.EQ || l1 === T.DOT || l1 === T.COLON || l1 === T.RBRACE || l1 === T.SEMICOLON ||
            l1 === T.COMMA || l1 === T.RPAREN || l1 === T.RBRACKET || l1 === T.STRING_INTERP_END
        ) return false
        return isOperandStartType(l1)
    }

    private fun parseAssertPrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (atHardStop(ctx) || eof()) report("expected expression after `assert`")
        else if (!parseExpression(ctx)) report("expected expression after `assert`")
        m.done(T.ASSERT_EXPR)
        return true
    }

    private fun parseFailPrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (atHardStop(ctx) || eof()) report("expected expression after `fail`")
        else if (!parseExpression(ctx)) report("expected expression after `fail`")
        m.done(T.FAIL_EXPR)
        return true
    }

    private fun parseTryPrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) {
            parseBlock()
            if (!newlineBeforeCurrent() && atIdent() && text() == "catch" && look(1) === T.LBRACE) {
                wrapContextual()
                parseBracedArms(T.CATCH_ARM)
            }
        } else {
            if (atHardStop(ctx) || eof()) report("expected expression after `try`")
            else if (!parseExpression(ctx)) report("expected expression after `try`")
        }
        m.done(T.TRY_EXPR)
        return true
    }

    private fun parseProvidePrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) {
            advance()
            var guard = 0
            while (!eof() && guard++ < 100_000) {
                if (at(T.RBRACE)) {
                    advance()
                    break
                }
                when {
                    atIdent() -> wrapReference()
                    at(T.DOT) || at(T.COMMA) -> advance()
                    at(T.STRING_START) -> parseStringLiteral()
                    else -> advanceOrString()
                }
            }
        } else {
            report("expected `{ ... }` after `provide`")
        }
        if (at(T.LBRACE)) parseBlock() else report("expected a `provide` body block")
        m.done(T.PROVIDE_EXPR)
        return true
    }

    private fun parseScopePrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LPAREN)) parseArgumentList(ctx)
        if (at(T.LBRACE)) parseBlock()
        m.done(T.SCOPE_EXPR)
        return true
    }

    private fun parseWithTimeoutPrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LPAREN)) parseArgumentList(ctx) else report("expected `(` after `with_timeout`")
        if (at(T.LBRACE)) parseBlock() else report("expected a `with_timeout` body block")
        m.done(T.WITH_TIMEOUT_EXPR)
        return true
    }

    private fun parseForkPrimary(): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) parseBlock() else report("expected a `fork` body block")
        m.done(T.FORK_EXPR)
        return true
    }

    private fun parseAllLikePrimary(type: IElementType): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) parseStructLiteral() else report("expected `{ ... }` after concurrency head")
        m.done(type)
        return true
    }

    private fun parseQuotePrimary(): Boolean {
        val m = mark()
        wrapContextual()
        if (at(T.LBRACE)) {
            advance()
            var depth = 1
            var guard = 0
            while (!eof() && guard++ < 1_000_000) {
                when {
                    at(T.STRING_START) -> parseStringLiteral()
                    at(T.LBRACE) -> { depth++; advance() }
                    at(T.RBRACE) -> {
                        depth--
                        advance()
                        if (depth <= 0) break
                    }
                    else -> advanceOrString()
                }
            }
            if (depth > 0) report("unclosed delimiter (missing '}')")
        } else {
            report("expected `{ ... }` after `quote`")
        }
        m.done(T.QUOTE_EXPR)
        return true
    }

    private fun parseDeferPrimary(ctx: ExprCtx): Boolean {
        val m = mark()
        val type = if (text() == "defer") T.DEFER_EXPR else T.ERRDEFER_EXPR
        wrapContextual()
        if (atHardStop(ctx) || eof()) report("expected an action expression after `${if (type === T.DEFER_EXPR) "defer" else "errdefer"}`")
        else if (!parseExpression(ctx)) report("expected an action expression after cleanup head")
        m.done(type)
        return true
    }

    private fun parseKeywordPrimary(ctx: ExprCtx): Boolean {
        val word = text()
        return when (word) {
            "true", "false" -> {
                val m = mark()
                advance()
                m.done(T.LITERAL_EXPR)
                true
            }
            "self", "Self", "_", "view" -> parsePathPrimary(ctx)
            "move" -> { parseMovePrimary(ctx); true }
            "if" -> { parseIf(); true }
            "while" -> { parseWhile(); true }
            "for" -> { parseFor(); true }
            "loop" -> { parseLoop(); true }
            "match" -> { parseMatch(); true }
            "let" -> { parseLetDecl(); true }
            "return" -> { parseReturnLike(T.RETURN_EXPR, ctx); true }
            "break" -> { parseReturnLike(T.BREAK_EXPR, ctx); true }
            "continue" -> { parseContinue(ctx); true }
            "recur" -> { parseRemovedRecur(ctx); true }
            "region" -> { parseRemovedRegion(ctx); true }
            "else" -> {
                report("unexpected `else`")
                advance()
                false
            }
            else -> parseUnexpectedPrimary(ctx)
        }
    }

    private fun parseMovePrimary(ctx: ExprCtx): Boolean = withDepthLimit(false) {
        val m = mark()
        advance() // move (ownership operand prefix, not a postfix modifier)
        if (atHardStop(ctx) || eof()) {
            report("expected an operand after `move`")
        } else if (!parseUnary(ctx)) {
            report("expected an operand after `move`")
        }
        m.done(T.MOVE_EXPR)
        true
    }

    private fun parseReturnLike(type: IElementType, ctx: ExprCtx): Boolean {
        val m = mark()
        advance()
        if (!eof() && !atHardStop(ctx) && !newlineBeforeCurrent() &&
            !at(T.SEMICOLON) && !at(T.COMMA) && !at(T.RPAREN) && !at(T.RBRACKET) && !at(T.RBRACE)
        ) {
            val valueCtx = nestedExprCtx(ctx, ctx.stop)
            if (!parseExpression(valueCtx)) report("expected a value after `${if (type === T.RETURN_EXPR) "return" else "break"}`")
        }
        m.done(type)
        return true
    }

    private fun parseContinue(ctx: ExprCtx): Boolean {
        val m = mark()
        advance()
        if (at(T.LPAREN) && !newlineBeforeCurrent()) parseArgumentList(ctx)
        m.done(T.CONTINUE_EXPR)
        return true
    }

    private fun parseRemovedRecur(ctx: ExprCtx): Boolean {
        val m = mark()
        report("`recur` was removed; write `continue(args)` instead")
        advance()
        if (at(T.LPAREN)) parseArgumentList(ctx)
        m.done(T.OLD_SYNTAX_EXPR)
        return true
    }

    private fun parseRemovedRegion(ctx: ExprCtx): Boolean {
        val m = mark()
        report("`region { .. }` was removed; write `provide { std.mem.Arena } { .. }` instead")
        advance()
        if (at(T.LBRACE)) parseBlock()
        m.done(T.OLD_SYNTAX_EXPR)
        return true
    }

    private fun parsePathPrimary(ctx: ExprCtx? = null): Boolean {
        val startType = tt()
        val startsDot = startType === T.DOT
        val startsWord = atIdent() || (startType === T.KEYWORD && text() in setOf("self", "Self", "_", "view"))
        if (!startsDot && !startsWord) return false
        val m = mark()
        if (startsDot) {
            advance() // leading .
            if (atIdent() || atKeyword("view")) {
                wrapReference()
            } else {
                report("expected a variant name after `.`")
                m.done(T.ERROR_EXPR)
                return true
            }
        } else {
            if (atIdent() || atKeyword("view")) wrapReference() else advance()
        }
        var guard = 0
        while (at(T.DOT) && guard++ < 10_000) {
            val next = look(1)
            val continues = next === T.IDENTIFIER || next === T.INTEGER ||
                (next === T.KEYWORD && nextWordAfterCurrent() in setOf("view", "move"))
            if (!continues) break
            if (newlineBeforeCurrent() && leadingDotLiteralAhead()) break
            advance() // .
            if (atIdent() || atKeyword("view")) wrapReference() else if (at(T.INTEGER)) advance() else if (at(T.KEYWORD)) wrapReference() else break
        }
        val headerAllowsConstruct = ctx == null || !ctx.stop.brace ||
            headerBraceIsExpression(
                ctx.matchScrutinee,
                advanceCount - ctx.exprStartAdvance >= 2 && prevType === T.IDENTIFIER && prevWasPathLike,
            )
        if (headerAllowsConstruct && at(T.LBRACE) && !newlineBeforeCurrent() &&
            !hasTopLevelFatArrowInCurrentBrace() && looksLikeStructLiteral() && prevWasPathLike
        ) {
            // Keep constructor head references as direct siblings of STRUCT_LITERAL
            // inside CONSTRUCT_EXPR: field labels resolve from the previous sibling.
            val lit = mark()
            parseStructLiteralBracesIntoCurrent()
            lit.done(T.STRUCT_LITERAL)
            m.done(T.CONSTRUCT_EXPR)
            return true
        }
        m.done(T.PATH_EXPR)
        return true
    }

    private fun parseTypeArgumentList() {
        if (!at(T.LT)) return
        val list = mark()
        val closed = scanExprTypeArguments()
        if (!closed) report("expected `>` at end of type argument list")
        list.done(T.TYPE_ARGUMENT_LIST)
        prevWasPathLike = true
    }

    private fun parseArgumentList(ctx: ExprCtx) {
        if (!at(T.LPAREN)) return
        val list = mark()
        advance() // (
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 200_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (at(T.RBRACE)) break
            if (at(T.COMMA)) {
                report("expected expression before `,`")
                advance()
                continue
            }
            val before = b.currentOffset
            val arg = mark()
            if (atNameToken() && (look(1) === T.COLON || look(1) === T.EQ)) {
                val labelAt = b.currentOffset
                remapViewNameToken()
                advance() // label leaf (never a reference)
                advance() // : or =
                val valueCtx = innerParenCtx(ctx, innerStop(comma = true, rparen = true))
                if (!parseExpression(valueCtx)) {
                    reportOnce(labelAt, "expected argument value after label")
                }
                arg.done(T.NAMED_ARGUMENT)
            } else {
                if (atKeyword("mut") || atKeyword("move")) advance()
                val valueCtx = innerParenCtx(ctx, innerStop(comma = true, rparen = true))
                if (!parseExpression(valueCtx)) {
                    report("expected argument expression")
                }
                arg.done(T.ARGUMENT)
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (newlineBeforeCurrent()) continue
            report("expected `,` or `)`")
            recoverToDelimiter(T.RPAREN, T.COMMA)
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RPAREN)) {
                advance()
                closed = true
                break
            }
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        if (!closed) report("expected `)`")
        list.done(T.ARGUMENT_LIST)
    }

    private fun parseIndexSuffix(ctx: ExprCtx) {
        if (!at(T.LBRACKET)) return
        advance() // [
        val indexCtx = nestedExprCtx(
            ctx,
            stop = innerStop(comma = false, rbracket = true, rparen = false),
            argumentContext = false,
            parenDepth = ctx.parenDepth + 1,
            rangeOpenEndAllowed = true,
        )
        if (at(T.DOTDOT) || at(T.DOTDOT_EQ)) {
            val range = mark()
            val opText = text()
            advance()
            if (!at(T.RBRACKET) && !atHardStop(indexCtx)) {
                if (!parseExpression(indexCtx)) report("expected slice bound after `$opText`")
            }
            range.done(T.RANGE_EXPR)
        } else if (!at(T.RBRACKET)) {
            if (!parseExpression(indexCtx)) {
                report("expected index expression")
                recoverToDelimiter(T.RBRACKET)
            }
        }
        if (at(T.RBRACKET)) advance() else report("expected `]`")
    }

    private fun parseStructLiteral() {
        if (!at(T.LBRACE)) return
        val m = mark()
        parseStructLiteralBracesIntoCurrent()
        m.done(T.STRUCT_LITERAL)
    }

    /**
     * Parses `{ fields }` into the already-open [STRUCT_LITERAL] marker. Labels
     * and shorthand entries stay direct children so [BloodFieldLabels] sees
     * them exactly as before AST wrapping.
     */
    private fun parseStructLiteralBracesIntoCurrent() {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 500_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RBRACE)) {
                advance()
                closed = true
                break
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            val valueCtx = ExprCtx(
                Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false),
                exprStartAdvance = advanceCount,
            )
            when {
                at(T.DOTDOT) -> {
                    val spread = mark()
                    advance() // ..
                    if (inExpressionNullaryPosition()) report("expected expression after `..`")
                    else if (!parseExpression(valueCtx)) report("expected expression after `..`")
                    spread.done(T.SPREAD_FIELD)
                }
                atNameToken() && look(1) === T.COLON -> {
                    remapViewNameToken()
                    advance() // field label: plain leaf direct under STRUCT_LITERAL
                    advance() // :
                    if (inExpressionNullaryPosition()) {
                        report("expected field value after `:`")
                    } else if (!parseExpression(valueCtx)) {
                        report("expected field value after `:`")
                    }
                }
                atNameToken() && look(1) === T.EQ -> {
                    remapViewNameToken()
                    advance() // named argument/arm label leaf
                    advance() // =
                    if (inExpressionNullaryPosition()) {
                        report("expected value after `=`")
                    } else if (!parseExpression(valueCtx)) {
                        report("expected value after `=`")
                    }
                }
                atNameToken() && (look(1) === T.COMMA || look(1) === T.RBRACE || newlineBeforeCurrentAfterLookahead()) -> {
                    wrapReference() // shorthand field: direct REFERENCE_EXPR for field references
                    if (!at(T.COMMA) && !at(T.RBRACE) && !eof() && !at(T.STRING_INTERP_END)) {
                        // Newline-separated shorthand has no source comma; a zero-width
                        // COMMA separator composite keeps BloodFieldLabels' shorthand shape.
                        val separator = mark()
                        val inner = mark()
                        inner.done(T.COMMA)
                        separator.done(T.COMMA)
                    }
                }
                atKeyword("true") || atKeyword("false") || atKeyword("view") || at(T.INTEGER) || at(T.FLOAT) ||
                    at(T.STRING_START) || at(T.RAW_STRING) || at(T.BYTE_STRING) || at(T.C_STRING) ||
                    at(T.CHAR) || at(T.LPAREN) || at(T.LBRACKET) || at(T.LBRACE) || at(T.IDENTIFIER) -> {
                    val wrapper = mark()
                    if (!parseExpression(valueCtx)) report("expected struct literal entry")
                    wrapper.drop()
                }
                else -> {
                    report("expected a field label or `..`")
                    recoverToDelimiter(T.RBRACE, T.COMMA)
                }
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.RBRACE)) continue
            if (eof() || at(T.STRING_INTERP_END)) break
            if (newlineBeforeCurrent()) continue
            if (b.currentOffset == before) {
                report("expected `,` or `}`")
                advanceOrString()
            } else {
                report("expected `,` or `}`")
                recoverToDelimiter(T.RBRACE, T.COMMA)
            }
        }
        if (!closed) report("unclosed delimiter (missing '}')")
    }

    /** True when a line break (or comment then line break) follows the current token. */
    private fun newlineBeforeCurrentAfterLookahead(): Boolean {
        val token = b.tokenText ?: return false
        val source = originalText
        var i = (b.currentOffset + token.length).coerceAtLeast(0)
        var guard = 0
        while (i < source.length && guard++ < 100_000) {
            val c = source[i]
            when {
                c == '\n' || c == '\r' -> return true
                c == ' ' || c == '\t' || c == '\u000C' -> i++
                c == '/' && i + 1 < source.length && source[i + 1] == '/' -> {
                    while (i < source.length && source[i] != '\n' && source[i] != '\r') i++
                }
                else -> return false
            }
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Closures
    // ---------------------------------------------------------------------

    private fun parseClosure() {
        if (!at(T.LBRACE)) return
        val m = mark()
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            val type = tt() ?: break
            if (type === T.FAT_ARROW || type === T.RBRACE || type === T.STRING_INTERP_END) break
            when {
                type === T.LPAREN -> parseClosureBinderList()
                type === T.ARROW -> {
                    advance()
                    scanType(
                        stopAtFatArrow = true, stopAtNewline = false, stopAtClauses = false,
                        stopAtBrace = false, stopAtComma = false,
                    )
                }
                atParameterPatternStart() -> parseDestructuringParam(stopAtFatArrow = true)
                type === T.IDENTIFIER || (type === T.KEYWORD && text() == "view") -> {
                    declareBinder()
                    if (at(T.COLON)) {
                        advance()
                        scanType(
                            stopAtComma = true, stopAtFatArrow = true, stopAtNewline = false,
                            stopAtClauses = false, stopAtBrace = false,
                        )
                    }
                }
                type === T.COMMA -> advance()
                else -> advanceOrString()
            }
        }
        if (at(T.FAT_ARROW)) {
            advance()
            val bodyCtx = ExprCtx(
                Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false),
                exprStartAdvance = advanceCount,
            )
            if (atHardStop(bodyCtx) || eof()) {
                report("expected closure body after `=>`")
            } else if (!parseExpression(bodyCtx)) {
                report("expected closure body after `=>`")
            }
        } else {
            report("expected `=>` in closure")
            if (at(T.RBRACE)) advance() else recoverToDelimiter(T.RBRACE)
        }
        if (at(T.RBRACE)) advance() else report("expected `}` at end of closure")
        m.done(T.CLOSURE)
    }

    private fun parseZeroArgPipeClosure(ctx: ExprCtx): Boolean {
        if (!at(T.PIPE_PIPE)) return parseUnaryFallback(ctx)
        val m = mark()
        advance() // || (zero-argument legacy pipe closure)
        parsePipeClosureBody(ctx)
        m.done(T.CLOSURE)
        return true
    }

    private fun parsePipeClosure(ctx: ExprCtx): Boolean {
        if (!at(T.PIPE)) return parseUnaryFallback(ctx)
        val m = mark()
        advance() // |
        var guard = 0
        var closed = false
        var needSeparator = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.PIPE)) {
                advance() // closing delimiter; never a pattern `|` alternation
                closed = true
                break
            }
            if (at(T.COMMA)) {
                advance()
                needSeparator = false
                continue
            }
            if (needSeparator) {
                report("expected `,` or `|` between closure parameters")
                needSeparator = false
            }
            while (atKeyword("mut") || atKeyword("move")) advance()
            if (at(T.PIPE)) continue
            if (atKeyword("_")) {
                advance()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtFatArrow = true, stopAtNewline = false,
                        stopAtClauses = false, stopAtBrace = false, stopAtParamStart = true,
                        stopAtPipe = true,
                    )
                }
                needSeparator = true
                continue
            }
            if (isPipeDestructuringParamStart()) {
                parseDestructuringParam(stopAtFatArrow = false, stopAtPipe = true)
                needSeparator = true
                continue
            }
            if (atNameToken()) {
                declareBinder()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtFatArrow = true, stopAtNewline = false,
                        stopAtClauses = false, stopAtBrace = false, stopAtParamStart = true,
                        stopAtPipe = true,
                    )
                }
                needSeparator = true
                continue
            }
            report("expected a closure parameter")
            if (!at(T.PIPE) && !at(T.COMMA)) advanceOrString()
        }
        if (!closed) report("expected `|` to close closure parameters")
        parsePipeClosureBody(ctx)
        m.done(T.CLOSURE)
        return true
    }

    private fun isPipeDestructuringParamStart(): Boolean {
        if (at(T.LPAREN) || at(T.LBRACE) || at(T.DOT) || at(T.LBRACKET)) return true
        if (!atNameToken()) return false
        return when (look(1)) {
            T.LBRACE, T.LPAREN -> true
            T.DOT -> look(2) === T.IDENTIFIER || look(2) === T.KEYWORD
            else -> false
        }
    }

    private fun parsePipeClosureBody(ctx: ExprCtx) {
        if (at(T.ARROW)) {
            advance()
            scanType(stopAtNewline = false, stopAtClauses = false, stopAtBrace = true, stopAtComma = false)
        }
        when {
            at(T.LBRACE) -> parseBlock()
            atHardStop(ctx) || eof() -> report("expected closure body after pipe parameters")
            else -> {
                val bodyCtx = nestedExprCtx(ctx, ctx.stop)
                if (!parseExpression(bodyCtx)) report("expected closure body after pipe parameters")
            }
        }
    }

    private fun parseUnaryFallback(ctx: ExprCtx): Boolean {
        report("expected expression")
        return false
    }

    private fun parseClosureBinderList() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE)) {
                report("expected `)`")
                return
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            while (atKeyword("mut") || atKeyword("move")) advance()
            when {
                atParameterPatternStart() -> parseDestructuringParam(stopAtFatArrow = false)
                atNameToken() -> {
                    declareBinder()
                    if (at(T.COLON)) {
                        advance()
                        scanType(
                            stopAtComma = true, stopAtRparen = true, stopAtNewline = false,
                            stopAtClauses = false, stopAtBrace = false,
                        )
                    }
                }
                atKeyword("_") -> {
                    advance()
                    if (at(T.COLON)) {
                        advance()
                        scanType(
                            stopAtComma = true, stopAtRparen = true, stopAtNewline = false,
                            stopAtClauses = false, stopAtBrace = false,
                        )
                    }
                }
                else -> {
                    report("expected closure parameter")
                    advanceOrString()
                }
            }
            if (at(T.COMMA)) advance()
            else if (at(T.RPAREN)) { advance(); return }
            else if (newlineBeforeCurrent()) continue
            if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
        }
        report("expected `)`")
    }

    // ---------------------------------------------------------------------
    // Control-flow constructs
    // ---------------------------------------------------------------------

    private fun parseIf() {
        val m = mark()
        advance() // if
        val condCtx = ExprCtx(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            conditionMode = true,
            header = HeaderKind.IfCondition,
            exprStartAdvance = advanceCount,
        )
        if (at(T.LBRACE) || eof()) {
            report("expected an `if` condition")
        } else if (!parseExpression(condCtx)) {
            report("expected an `if` condition")
        }
        if (at(T.LBRACE)) parseBlock() else report("expected `{` after `if` condition")
        if (atKeyword("else")) {
            advance()
            when {
                atKeyword("if") -> parseIf()
                at(T.LBRACE) -> parseBlock()
                else -> {
                    val elseCtx = ExprCtx(
                        Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false),
                        exprStartAdvance = advanceCount,
                    )
                    if (!parseExpression(elseCtx)) report("expected an `else` block or expression")
                }
            }
        }
        m.done(T.IF_EXPR)
    }

    private fun parseWhile() {
        val m = mark()
        advance() // while
        val condCtx = ExprCtx(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            conditionMode = true,
            header = HeaderKind.WhileCondition,
            exprStartAdvance = advanceCount,
        )
        if (at(T.LBRACE) || eof()) report("expected a `while` condition")
        else if (!parseExpression(condCtx)) report("expected a `while` condition")
        if (at(T.LBRACE)) parseBlock() else report("expected `{` after `while` condition")
        m.done(T.WHILE_EXPR)
    }

    private fun parseFor() {
        val m = mark()
        advance() // for
        val beforePattern = b.currentOffset
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
        if (b.currentOffset == beforePattern) report("expected a `for` binding pattern")
        if (at(T.COLON)) {
            advance()
            scanType(stopAtClauses = true, stopAtBrace = true, stopAtNewline = false, stopAtComma = false)
        }
        if (atContextual("in")) wrapContextual() else report("expected `in` in `for` loop")
        while (atKeyword("move") || atKeyword("mut")) advance()
        val iterCtx = ExprCtx(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            header = HeaderKind.ForIterable,
            exprStartAdvance = advanceCount,
        )
        if (at(T.LBRACE) || eof()) report("expected an iterable expression after `in`")
        else if (!parseExpression(iterCtx)) report("expected an iterable expression after `in`")
        if (at(T.LBRACE)) parseBlock() else report("expected `{` after `for` iterable")
        if (atKeyword("else")) {
            advance()
            if (at(T.LBRACE)) parseBlock()
            else {
                val elseCtx = ExprCtx(
                    Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false),
                    exprStartAdvance = advanceCount,
                )
                if (!parseExpression(elseCtx)) report("expected an `else` block after `for`")
            }
        }
        m.done(T.FOR_EXPR)
    }

    private fun parseLoop() {
        val m = mark()
        advance() // loop
        if (at(T.LPAREN)) parseLoopStateHeader()
        if (at(T.LBRACE)) parseBlock()
        else {
            val bodyCtx = ExprCtx(
                Stop(newline = true, comma = false, brace = false, letElse = false, semicolon = true),
                exprStartAdvance = advanceCount,
            )
            if (!parseExpression(bodyCtx)) report("expected a `loop` body")
        }
        m.done(T.LOOP_EXPR)
    }

    /** `loop (i: u64 = 0, acc: u64 = 0) { ... }` */
    private fun parseLoopStateHeader() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE)) {
                report("expected `)`")
                return
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            val valueCtx = innerParenCtx(
                ExprCtx(Stop(), exprStartAdvance = advanceCount),
                innerStop(comma = true, rparen = true),
            )
            if (atNameToken() && look(1) === T.COLON) {
                declareBinder()
                advance() // :
                scanType(
                    stopAtComma = true, stopAtRparen = true, stopAtAssign = true,
                    stopAtClauses = false, stopAtNewline = false, stopAtBrace = true,
                )
                if (at(T.EQ)) {
                    advance()
                    if (!parseExpression(valueCtx)) report("expected loop state initializer")
                } else {
                    report("expected `=` in loop state")
                }
            } else if (atNameToken() && look(1) === T.EQ) {
                declareBinder()
                advance() // =
                if (!parseExpression(valueCtx)) report("expected loop state initializer")
            } else if (at(T.STRING_INTERP_END)) {
                return
            } else {
                report("expected loop state binder")
                advanceOrString()
            }
            if (at(T.COMMA)) advance()
            else if (at(T.RPAREN)) { advance(); return }
            else if (newlineBeforeCurrent()) continue
            if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
        }
        report("expected `)`")
    }

    private fun parseMatch() {
        val m = mark()
        advance() // match
        val scrutineeCtx = ExprCtx(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            matchScrutinee = true,
            header = HeaderKind.MatchScrutinee,
            exprStartAdvance = advanceCount,
        )
        if (at(T.LBRACE) || eof()) report("expected a `match` scrutinee")
        else if (!parseExpression(scrutineeCtx)) report("expected a `match` scrutinee")
        if (at(T.LBRACE)) parseBracedArms(T.MATCH_ARM) else report("expected `{` for `match` arms")
        m.done(T.MATCH_EXPR)
    }

    private fun parseCatchExpr() {
        val m = mark()
        wrapContextual() // catch
        if (at(T.LBRACE)) parseBracedArms(T.CATCH_ARM)
        m.done(T.CATCH_EXPR)
    }

    private fun parseBracedArms(armType: IElementType) {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 500_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RBRACE)) {
                advance()
                closed = true
                return
            }
            if (at(T.COMMA) || at(T.SEMICOLON)) {
                advance()
                continue
            }
            val before = b.currentOffset
            val arm = mark()
            val patternBefore = b.currentOffset
            if (at(T.FAT_ARROW) || at(T.COMMA) || at(T.RBRACE)) {
                report("expected a pattern")
            } else {
                parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Always)
            }
            if (b.currentOffset == patternBefore && !at(T.FAT_ARROW) && !at(T.COMMA) && !at(T.RBRACE)) {
                report("expected a pattern")
                recoverToDelimiter(T.FAT_ARROW, T.COMMA, T.RBRACE)
            }
            if (atKeyword("if")) {
                advance()
                val guardCtx = innerParenCtx(
                    ExprCtx(
                        Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false, fatArrow = true),
                        exprStartAdvance = advanceCount,
                    ),
                    innerStop(fatArrow = true, rparen = false, rbracket = false, rbrace = false, comma = false),
                )
                if (!parseExpression(guardCtx)) report("expected an arm guard expression after `if`")
            }
            if (at(T.FAT_ARROW)) {
                advance()
                val bodyCtx = ExprCtx(
                    Stop(newline = true, comma = true, brace = false, letElse = true, semicolon = false),
                    exprStartAdvance = advanceCount,
                )
                if (at(T.COMMA) || at(T.RBRACE) || at(T.STRING_INTERP_END) || eof()) {
                    report("expected an arm body after `=>`")
                } else if (!parseExpression(bodyCtx)) {
                    report("expected an arm body after `=>`")
                    recoverToDelimiter(T.COMMA, T.RBRACE)
                }
            } else {
                report("expected `=>` after pattern")
                recoverToDelimiter(T.COMMA, T.RBRACE)
            }
            arm.done(armType)
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) {
                report("expected `,` or `}`")
                recoverToDelimiter(T.COMMA, T.RBRACE)
                if (at(T.COMMA)) advance()
            }
        }
        if (!closed) report("unclosed delimiter (missing '}')")
    }

    // ---------------------------------------------------------------------
    // Patterns (kept flat inside their owning container for field labels)
    // ---------------------------------------------------------------------

    private enum class BraceMode { Always, Hesitant }

    private fun parsePatternNoScope() {
        val m = mark()
        parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Always)
        m.done(T.PATTERN)
    }

    private fun parsePattern(
        bindingAllowed: Boolean,
        matchLike: Boolean,
        braceMode: BraceMode,
        stopAtPipe: Boolean = false,
    ) {
        withDepthLimit(Unit) {
            parsePatternBody(bindingAllowed, matchLike, braceMode, stopAtPipe)
        }
    }

    private fun parsePatternBody(
        bindingAllowed: Boolean,
        matchLike: Boolean,
        braceMode: BraceMode,
        stopAtPipe: Boolean,
    ) {
        val before = b.currentOffset
        if (at(T.FAT_ARROW) || at(T.COMMA) || at(T.RPAREN) || at(T.RBRACE) || at(T.RBRACKET) ||
            at(T.EQ) || at(T.COLON) || at(T.STRING_INTERP_END) || eof()
        ) {
            report("expected a pattern")
            return
        }
        parsePatternUnit(bindingAllowed, matchLike, braceMode)
        if (b.currentOffset == before) {
            report("expected a pattern")
            if (!at(T.FAT_ARROW) && !at(T.COMMA) && !at(T.RPAREN) && !at(T.RBRACE) && !eof()) advanceOrString()
            return
        }
        var guard = 0
        while (!eof() && at(T.PIPE) && !stopAtPipe && guard++ < 10_000) {
            advance() // |
            if (at(T.FAT_ARROW) || at(T.COMMA) || at(T.RPAREN) || at(T.RBRACE) || eof()) {
                report("expected a pattern after `|`")
                break
            }
            parsePatternUnit(bindingAllowed, matchLike, braceMode)
        }
    }

    private fun parsePatternUnit(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        if (eof()) return
        val type = tt() ?: return
        when {
            type === T.KEYWORD -> {
                when (text()) {
                    "mut", "move" -> {
                        advance()
                        parsePatternUnit(bindingAllowed, matchLike, braceMode)
                    }
                    "view" -> parseViewKeywordPattern(bindingAllowed, matchLike, braceMode)
                    else -> advanceOrString()
                }
            }
            type === T.MINUS || type === T.PLUS -> {
                advance()
                parsePatternUnit(bindingAllowed, matchLike, braceMode)
            }
            type === T.STRING_START -> parseStringLiteral()
            type === T.INTEGER || type === T.FLOAT || type === T.CHAR ||
                type === T.RAW_STRING || type === T.BYTE_STRING || type === T.C_STRING -> advance()
            type === T.LPAREN -> {
                advance() // (
                var guard = 0
                while (!eof() && !at(T.RPAREN) && guard++ < 100_000) {
                    if (at(T.STRING_INTERP_END)) break
                    if (at(T.COMMA)) {
                        advance()
                        continue
                    }
                    if (at(T.RBRACE)) break
                    val before = b.currentOffset
                    parsePattern(bindingAllowed, matchLike, BraceMode.Always)
                    if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
                }
                if (at(T.RPAREN)) advance() else report("expected `)`")
            }
            type === T.LBRACKET -> {
                report("Blood has no slice patterns (`[a, ..rest]`): use an if check with len()/indexing")
                advance() // [
                var guard = 0
                while (!eof() && !at(T.RBRACKET) && guard++ < 10_000) {
                    if (at(T.STRING_INTERP_END)) break
                    if (at(T.COMMA) || at(T.DOTDOT)) {
                        advance()
                        continue
                    }
                    val before = b.currentOffset
                    parsePattern(bindingAllowed, matchLike, BraceMode.Always)
                    if (b.currentOffset == before && !at(T.RBRACKET)) advanceOrString()
                }
                if (at(T.RBRACKET)) advance() else report("expected `]`")
            }
            type === T.LBRACE -> parseStructPatternFields(bindingAllowed, matchLike)
            type === T.DOT -> {
                advance() // leading-dot variant pattern: `.Some(v)`, `.Note { .. }`
                if (atIdent()) {
                    wrapReference()
                    while (at(T.DOT) && !newlineBeforeCurrent() && look(1) === T.IDENTIFIER) {
                        advance()
                        wrapReference()
                    }
                    parsePatternSuffix(bindingAllowed, matchLike, braceMode)
                } else {
                    report("expected a variant name after `.`")
                }
            }
            type === T.IDENTIFIER -> parseIdentifierPattern(bindingAllowed, matchLike, braceMode)
            type === T.DOTDOT -> advance()
            else -> advanceOrString()
        }
    }

    /** `view` is a valid identifier outside type position, including patterns. */
    private fun parseViewKeywordPattern(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        val n1 = look(1)
        if ((n1 === T.DOT && (look(2) === T.IDENTIFIER || look(2) === T.KEYWORD)) ||
            n1 === T.LPAREN || n1 === T.LBRACE
        ) {
            wrapReference()
            if (n1 === T.DOT) {
                var guard = 0
                while (at(T.DOT) && !newlineBeforeCurrent() && guard++ < 10_000 &&
                    (look(1) === T.IDENTIFIER || look(1) === T.KEYWORD)
                ) {
                    advance()
                    if (atNameToken()) wrapReference() else break
                }
            }
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        val name = text()
        val startsUpper = name.isNotEmpty() && name[0].isUpperCase()
        if (bindingAllowed && !(matchLike && startsUpper)) declareBinder() else wrapReference()
    }

    private fun parseIdentifierPattern(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        val name = text()
        val n1 = look(1)
        if (n1 === T.DOT && (look(2) === T.IDENTIFIER || look(2) === T.KEYWORD)) {
            // Dotted path pattern: `Shape.Rect { w, h }`, `Option.Some(v)`, `std.NotFound {}`.
            while (!eof() && atNameToken()) {
                wrapReference()
                if (at(T.DOT) && !newlineBeforeCurrent() && (look(1) === T.IDENTIFIER || look(1) === T.KEYWORD)) advance() else break
            }
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        if (n1 === T.LPAREN) {
            wrapReference() // tuple variant/constructor path: `Some(v)`, `Pt(x, y)`
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        if (n1 === T.LBRACE) {
            if (braceMode == BraceMode.Hesitant && !looksLikePatternBraceBeforeBody()) {
                // The brace is the `if`/`while` body, not a struct pattern: `Name` is a unit pattern.
                wrapReference()
                return
            }
            wrapReference()
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        // Bare identifier.
        val startsUpper = name.isNotEmpty() && name[0].isUpperCase()
        if (bindingAllowed && !(matchLike && startsUpper)) {
            declareBinder()
        } else {
            wrapReference() // unit variant or constant pattern, e.g. `None`, `MAX_LINES`
        }
    }

    private fun parsePatternSuffix(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        when {
            at(T.LPAREN) -> {
                advance() // (
                var guard = 0
                while (!eof() && !at(T.RPAREN) && guard++ < 100_000) {
                    if (at(T.STRING_INTERP_END)) break
                    if (at(T.COMMA)) {
                        advance()
                        continue
                    }
                    if (at(T.RBRACE)) break
                    val before = b.currentOffset
                    parsePattern(bindingAllowed, matchLike, BraceMode.Always)
                    if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
                }
                if (at(T.RPAREN)) advance() else report("expected `)`")
            }
            at(T.LBRACE) -> {
                if (braceMode == BraceMode.Hesitant && !looksLikePatternBraceBeforeBody()) return
                parseStructPatternFields(bindingAllowed, matchLike)
            }
        }
    }

    /**
     * In `if x is PATTERN { body }`, a `{` after a path may start a struct
     * pattern (`if x is .Rect { w, h } { ... }`) or the body (`if d is Door.Open { d.since }`).
     * It is a struct pattern only when the matching `}` is followed by another
     * `{`, `&&` or `||`.
     */
    private fun looksLikePatternBraceBeforeBody(): Boolean {
        if (!at(T.LBRACE)) return false
        var depth = 1
        var k = 1
        while (k < 4096) {
            val type = look(k) ?: return false
            if (type === T.STRING_START) {
                k = skipStringLiteralAhead(k) ?: return false
                continue
            }
            if (type === T.LBRACE) {
                depth++
            } else if (type === T.RBRACE) {
                depth--
                if (depth == 0) {
                    val next = look(k + 1)
                    return next === T.LBRACE || next === T.AMPAMP || next === T.PIPE_PIPE
                }
            }
            k++
        }
        return false
    }

    private fun parseStructPatternFields(bindingAllowed: Boolean, matchLike: Boolean) {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        var closed = false
        while (!eof() && guard++ < 100_000) {
            if (at(T.RBRACE)) {
                advance()
                closed = true
                return
            }
            if (at(T.STRING_INTERP_END)) break
            if (at(T.COMMA) || at(T.DOTDOT)) {
                advance()
                continue
            }
            val before = b.currentOffset
            if (atNameToken()) {
                if (look(1) === T.COLON) {
                    remapViewNameToken()
                    advance() // field label: plain leaf direct under pattern container
                    advance() // :
                    if (at(T.COMMA) || at(T.RBRACE) || newlineBeforeCurrent() || eof()) {
                        report("expected a pattern after `:`")
                    } else {
                        parsePattern(bindingAllowed, matchLike, BraceMode.Always)
                    }
                } else {
                    val name = text()
                    val startsUpper = name.isNotEmpty() && name[0].isUpperCase()
                    if (bindingAllowed && !(matchLike && startsUpper)) declareBinder()
                    else wrapReference()
                    if (!at(T.COMMA) && !at(T.RBRACE) && !eof() && !at(T.STRING_INTERP_END)) {
                        val separator = mark()
                        val inner = mark()
                        inner.done(T.COMMA)
                        separator.done(T.COMMA)
                    }
                }
                if (at(T.COMMA)) {
                    advance()
                    continue
                }
                if (at(T.RBRACE)) continue
                if (newlineBeforeCurrent()) continue
                if (!at(T.STRING_INTERP_END) && !eof()) {
                    report("expected `,` or `}`")
                    recoverToDelimiter(T.RBRACE, T.COMMA)
                    if (at(T.COMMA)) advance()
                }
                continue
            }
            if (at(T.DOTDOT)) {
                advance()
                if (at(T.COMMA)) advance()
                continue
            }
            report("expected a pattern field")
            advanceOrString()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        if (!closed) report("unclosed delimiter (missing '}')")
    }

    // ---------------------------------------------------------------------
    // Lookahead helpers retained from the tolerant parser
    // ---------------------------------------------------------------------

    private fun isTypeStartToken(type: IElementType?): Boolean = when (type) {
        T.IDENTIFIER, T.KEYWORD, T.LPAREN, T.LBRACKET -> true
        else -> false
    }

    /**
     * Tokens that cannot occur at the top level of a type argument list
     * (outside nested `()`/`[]`, where const expressions are allowed).
     */
    private fun isExpressionOnlyInTypeArgs(type: IElementType?): Boolean = when (type) {
        T.INTEGER, T.FLOAT, T.CHAR,
        T.STRING_START, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
        T.STRING_INTERP_START, T.STRING_NAME_START, T.STRING_INTERP_END,
        T.RAW_STRING, T.BYTE_STRING, T.C_STRING,
        T.AMPAMP, T.PIPE_PIPE, T.EQEQ, T.NEQ, T.EQ, T.QUESTION, T.QQ, T.DOLLAR,
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.PIPE, T.CARET, T.TILDE, T.BANG,
        T.SHL, T.LE, T.GE,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ,
        T.CARET_EQ, T.SHL_EQ, T.SHR_EQ, T.DOTDOT, T.DOTDOT_EQ, T.FAT_ARROW -> true
        else -> false
    }

    private fun typeArgFollowerValid(closeIndex: Int, allowDot: Boolean, allowBrace: Boolean): Boolean {
        return when (look(closeIndex + 1)) {
            T.LPAREN -> true
            T.DOT -> allowDot
            T.LBRACE -> allowBrace && looksLikeConstructBraceAt(closeIndex + 1)
            else -> false
        }
    }

    private fun looksLikeConstructBraceAt(braceIndex: Int): Boolean {
        if (look(braceIndex) !== T.LBRACE) return false
        return when (look(braceIndex + 1)) {
            T.RBRACE, T.DOTDOT -> true
            T.IDENTIFIER -> when (look(braceIndex + 2)) {
                T.COLON, T.COMMA, T.RBRACE -> true
                else -> false
            }
            else -> false
        }
    }

    private fun hasTypeArgumentListBeforeParen(
        ltIndex: Int,
        allowDot: Boolean = false,
        allowBrace: Boolean = false,
    ): Boolean {
        if (look(ltIndex) !== T.LT) return false
        if (!isTypeStartToken(look(ltIndex + 1))) return false
        var angleDepth = 0
        var parenDepth = 0
        var bracketDepth = 0
        var k = ltIndex
        val limit = ltIndex + 2048
        while (k < limit) {
            val type = look(k) ?: return false
            if (type === T.STRING_START) {
                if (angleDepth > 0 && parenDepth == 0 && bracketDepth == 0) return false
                k = skipStringLiteralAhead(k) ?: return false
                continue
            }
            when (type) {
                T.LT -> angleDepth++
                T.GT -> {
                    if (angleDepth > 1) {
                        angleDepth--
                    } else if (angleDepth == 1 && parenDepth == 0 && bracketDepth == 0) {
                        angleDepth = 0
                        return typeArgFollowerValid(k, allowDot, allowBrace)
                    }
                }
                T.SHR -> {
                    if (angleDepth >= 3) {
                        angleDepth -= 2
                    } else if (angleDepth == 2 && parenDepth == 0 && bracketDepth == 0) {
                        angleDepth = 0
                        return typeArgFollowerValid(k, allowDot, allowBrace)
                    } else if (angleDepth == 1 && parenDepth == 0 && bracketDepth == 0) {
                        return false
                    }
                }
                T.LPAREN -> parenDepth++
                T.RPAREN -> {
                    if (parenDepth == 0) return false
                    parenDepth--
                }
                T.LBRACKET -> bracketDepth++
                T.RBRACKET -> {
                    if (bracketDepth == 0) return false
                    bracketDepth--
                }
                T.SEMICOLON -> if (bracketDepth == 0 && parenDepth == 0) return false
                T.LBRACE, T.RBRACE, T.EQ -> return false
                else -> {
                    if (angleDepth > 0 && parenDepth == 0 && bracketDepth == 0 &&
                        isExpressionOnlyInTypeArgs(type)
                    ) return false
                }
            }
            k++
        }
        return false
    }

    /**
     * Consumes `<...>` type arguments in expression position. Type-head words
     * become contextual keywords; every other identifier is left as a plain
     * leaf so nothing inside expression type arguments can resolve to a value
     * local (generic type parameters are conservatively unresolved here).
     */
    private fun scanExprTypeArguments(): Boolean {
        if (!at(T.LT)) return false
        var depth = 0
        var parenDepth = 0
        var bracketDepth = 0
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            val type = tt() ?: return false
            if (type === T.STRING_INTERP_END) return false
            if (type === T.STRING_START) {
                parseStringLiteral()
                continue
            }
            when (type) {
                T.LT -> {
                    depth++
                    advance()
                }
                T.GT -> {
                    depth--
                    advance()
                    if (depth <= 0) return true
                }
                T.SHR -> {
                    depth -= 2
                    advance()
                    if (depth <= 0) return true
                }
                T.LPAREN -> {
                    parenDepth++
                    advance()
                }
                T.RPAREN -> {
                    if (parenDepth > 0) parenDepth--
                    advance()
                }
                T.LBRACKET -> {
                    bracketDepth++
                    advance()
                }
                T.RBRACKET -> {
                    if (bracketDepth > 0) bracketDepth--
                    advance()
                }
                T.IDENTIFIER -> {
                    if (text() in T.TYPE_HEAD_WORDS) wrapContextual() else advance()
                }
                T.SEMICOLON -> {
                    if (bracketDepth == 0 && parenDepth == 0) return false
                    advance()
                }
                T.LBRACE, T.RBRACE -> return false
                else -> advanceOrString()
            }
        }
        return false
    }

    private fun headerBraceIsExpression(matchScrutinee: Boolean, immediatePathContext: Boolean): Boolean {
        if (!at(T.LBRACE)) return false
        val fatArrow = hasTopLevelFatArrowInCurrentBrace()
        val structLiteral = !fatArrow && looksLikeStructLiteral()
        if (!fatArrow && !structLiteral) return false
        val close = matchingBraceOffset() ?: return false
        val after = look(close + 1) ?: return false

        if (matchScrutinee) {
            if (after !== T.LBRACE) return false
            if (fatArrow) {
                return hasTopLevelFatArrowInBraceAt(close + 1)
            }
            return true
        }

        if (fatArrow) {
            return after === T.LBRACE || isHeaderContinuation(after)
        }

        if (looksLikeExplicitStructLiteral()) {
            return after === T.LBRACE || isHeaderContinuation(after)
        }

        return after === T.LBRACE && immediatePathContext
    }

    private fun isHeaderContinuation(type: IElementType): Boolean = when (type) {
        T.DOT, T.LPAREN, T.LBRACKET, T.QUESTION, T.QQ,
        T.AMPAMP, T.PIPE_PIPE, T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT,
        T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.CARET, T.AMP, T.PIPE -> true
        else -> false
    }

    private fun looksLikeExplicitStructLiteral(): Boolean {
        if (!at(T.LBRACE)) return false
        val t1 = look(1) ?: return false
        val t2 = look(2)
        return when (t1) {
            T.DOTDOT -> true
            T.IDENTIFIER -> t2 === T.COLON
            T.DOT -> t2 === T.IDENTIFIER && look(3) === T.COLON
            else -> false
        }
    }

    private fun matchingBraceOffset(): Int? {
        var depth = 0
        var k = 0
        while (k < 8192) {
            val type = lookAt(k)
            if (type === T.STRING_START) {
                k = skipStringLiteralAhead(k) ?: return null
                continue
            }
            when (type) {
                T.LBRACE -> depth++
                T.RBRACE -> {
                    depth--
                    if (depth == 0) return k
                }
                null -> return null
            }
            k++
        }
        return null
    }

    private fun hasTopLevelFatArrowInCurrentBrace(): Boolean = hasTopLevelFatArrowInBraceAt(0)

    private fun hasTopLevelFatArrowInBraceAt(braceIndex: Int): Boolean {
        var depth = 0
        var k = braceIndex + 1
        val limit = braceIndex + 20_000
        while (k < limit) {
            val type = look(k) ?: return false
            if (type === T.STRING_START) {
                k = skipStringLiteralAhead(k) ?: return false
                continue
            }
            when (type) {
                T.LBRACE -> depth++
                T.RBRACE -> {
                    if (depth == 0) return false
                    depth--
                }
                T.FAT_ARROW -> if (depth == 0) return true
                else -> {}
            }
            k++
        }
        return false
    }

    /** True when a line break follows the first token inside the current `{`. */
    private fun newlineAfterBraceFirstToken(): Boolean {
        if (!at(T.LBRACE)) return false
        val token = b.tokenText ?: "{"
        val source = originalText
        var i = (b.currentOffset + token.length).coerceAtLeast(0)
        var guard = 0
        // skip horizontal whitespace/comments before the first entry token
        while (i < source.length && guard++ < 100_000) {
            val c = source[i]
            when {
                c == ' ' || c == '\t' || c == '\u000C' -> i++
                c == '\n' || c == '\r' -> return false
                else -> break
            }
        }
        // consume the first entry token up to whitespace/punctuation
        while (i < source.length && guard++ < 100_000) {
            val c = source[i]
            if (c.isWhitespace() || c in ",:;{}()[]\"") break
            i++
        }
        // now detect a line break before the next token
        while (i < source.length && guard++ < 100_000) {
            val c = source[i]
            when {
                c == '\n' || c == '\r' -> return true
                c == ' ' || c == '\t' || c == '\u000C' -> i++
                c == '/' && i + 1 < source.length && source[i + 1] == '/' -> {
                    while (i < source.length && source[i] != '\n' && source[i] != '\r') i++
                }
                else -> return false
            }
        }
        return false
    }

    private fun looksLikeStructLiteral(): Boolean {
        if (!at(T.LBRACE)) return false
        val t1 = look(1) ?: return false
        val t2 = look(2)
        return when (t1) {
            T.RBRACE -> false
            T.DOTDOT -> true
            T.IDENTIFIER -> when (t2) {
                T.COLON -> true
                T.COMMA -> true
                T.RBRACE -> prevWasPathLike
                else -> newlineAfterBraceFirstToken()
            }
            T.DOT -> {
                val t3 = look(3)
                t2 === T.IDENTIFIER && (t3 === T.COLON || t3 === T.COMMA || t3 === T.RBRACE)
            }
            else -> false
        }
    }
}
