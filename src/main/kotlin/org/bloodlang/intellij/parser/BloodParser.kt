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

    private val originalText: CharSequence get() = b.originalText

    private fun eof(): Boolean = b.eof()

    private fun tt(): IElementType? = b.tokenType

    private fun text(): String = b.tokenText ?: ""

    private fun at(type: IElementType): Boolean = b.tokenType === type

    private fun atKeyword(word: String): Boolean = b.tokenType === T.KEYWORD && b.tokenText == word

    private fun atContextual(word: String): Boolean = b.tokenType === T.IDENTIFIER && b.tokenText == word

    private fun atIdent(): Boolean = b.tokenType === T.IDENTIFIER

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
        b.advanceLexer()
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
        val literal = mark()
        advance() // STRING_START (" or """)
        var guard = 0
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
                    if (!eof() && !at(T.STRING_INTERP_END)) {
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
                    // Tolerant recovery: consume any leftover tokens up to the
                    // matching hole end without leaking them to the host string.
                    var tailGuard = 0
                    while (!eof() && !at(T.STRING_INTERP_END) && tailGuard++ < 1_000_000) {
                        advanceOrString()
                    }
                    if (at(T.STRING_INTERP_END)) advance()
                    hole.done(T.STRING_HOLE)
                }
                T.STRING_END -> {
                    advance()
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
        literal.done(T.STRING_LITERAL)
    }

    /**
     * Consumes the current identifier as a [T.REFERENCE_EXPR] composite. Also
     * used for `$name` interpolation identifiers, so the reference text is just
     * the name and never includes the `$` token.
     */
    private fun wrapReference() {
        val m = mark()
        advance()
        prevWasPathLike = true
        m.done(T.REFERENCE_EXPR)
    }

    /** Consumes the current identifier as the declared name ([T.NAME]) of an already open marker. */
    private fun wrapName() {
        val n = mark()
        advance()
        n.done(T.NAME)
    }

    /** Consumes the current identifier as a new [T.BINDER] named element. */
    private fun declareBinder() {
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

    private fun charAfterCurrentToken(): Char? {
        val t = b.tokenText ?: return null
        val idx = b.currentOffset + t.length
        return if (idx in 0 until originalText.length) originalText[idx] else null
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
                else -> advanceOrString()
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
                // Not a declaration after all. Keep whatever was consumed as leaves
                // and consume one more token so the file loop always makes progress.
                m.drop()
                if (!eof()) advance()
            }
        }
    }

    private fun parseNamespaceInto() {
        advance() // namespace
        while (!eof()) {
            if (atIdent()) {
                advance()
                if (at(T.DOT)) {
                    advance()
                    continue
                }
                break
            }
            break
        }
    }

    private fun parseAttribute() {
        if (!at(T.AT)) return
        val m = mark()
        advance() // @
        while (!eof()) {
            if (atIdent()) {
                advance()
                if (at(T.DOT)) {
                    advance()
                    continue
                }
            }
            break
        }
        if (at(T.LPAREN)) skipBalanced(T.LPAREN, T.RPAREN)
        m.done(T.ATTRIBUTE)
    }

    private fun skipBalanced(open: IElementType, close: IElementType) {
        if (!at(open)) return
        var depth = 0
        while (!eof()) {
            val type = tt()
            if (type === T.STRING_INTERP_END) return
            if (type === open) {
                depth++
                advance()
            } else if (type === close) {
                depth--
                advance()
                if (depth <= 0) return
            } else if (type === T.STRING_START) {
                parseStringLiteral()
            } else {
                advance()
            }
        }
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
        while (!eof() && atIdent() && look(1) == T.DOT && look(2) == T.IDENTIFIER) {
            wrapReference()
            advance() // .
        }
        if (atIdent()) wrapName()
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
        while (!eof() && guard++ < 100_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RPAREN)) {
                advance()
                break
            }
            if (at(T.RBRACE)) break
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            parseSingleParam()
            if (b.currentOffset == before && !eof() && !at(T.RPAREN)) advanceOrString()
        }
        list.done(T.PARAM_LIST)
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
            T.LBRACE, T.LPAREN, T.PIPE -> true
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
    private fun parseDestructuringParam(stopAtFatArrow: Boolean) {
        val p = mark()
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
        if (at(T.COLON)) {
            advance()
            scanType(
                stopAtComma = true,
                stopAtRparen = true,
                stopAtFatArrow = stopAtFatArrow,
                stopAtClauses = false,
                stopAtNewline = false,
                stopAtAssign = false,
                stopAtBrace = stopAtFatArrow.not(),
            )
        }
        p.done(T.PARAM)
    }

    private fun parseSingleParam() {
        if (at(T.AT)) parseAttribute()
        while (atKeyword("mut") || atKeyword("move") || atKeyword("view")) advance()
        when {
            atKeyword("self") -> {
                advance()
                if (at(T.COLON)) {
                    advance()
                    scanType(stopAtComma = true, stopAtRparen = true, stopAtClauses = false, stopAtNewline = false)
                }
            }
            atParameterPatternStart() -> {
                parseDestructuringParam(stopAtFatArrow = false)
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                }
            }
            atIdent() -> {
                val p = mark()
                wrapName()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtRparen = true, stopAtClauses = false,
                        stopAtNewline = false, stopAtAssign = false, stopAtBrace = true,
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
                    scanType(stopAtComma = true, stopAtRparen = true, stopAtClauses = false, stopAtNewline = false)
                }
            }
            else -> advanceOrString()
        }
    }

    private fun parseTypeParamList() {
        val list = mark()
        advance() // <
        var expectName = true
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            val type = tt() ?: break
            when {
                type === T.GT -> {
                    advance()
                    break
                }
                type === T.SHR -> {
                    advance()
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
                    if (listClosedByShr) break
                }
                type === T.IDENTIFIER -> wrapReference()
                type === T.RBRACE -> break
                type === T.KEYWORD -> advance()
                type === T.LPAREN -> scanParenTypeContent()
                else -> advanceOrString()
            }
        }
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
            T.IDENTIFIER -> text() in clauseWords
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
        while (!eof() && guard++ < 100_000) {
            when {
                at(T.RBRACE) -> {
                    advance()
                    return
                }
                at(T.RBRACE) -> return
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Declarations: struct, enum, const, type, trait, service, layer, bundle, impl, test
    // ---------------------------------------------------------------------

    private fun parseStructInto() {
        advance() // struct
        if (atIdent()) parseDeclNamePath()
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
                newlineBeforeCurrent() && !at(T.LBRACE) -> return
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    private fun scanTuplePayload() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE)) return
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
    }

    private fun parseStructFields() {
        if (!at(T.LBRACE)) return
        val list = mark()
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RBRACE)) {
                advance()
                break
            }
            if (at(T.COMMA)) {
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
            if (atIdent()) {
                wrapName()
                if (at(T.COLON)) {
                    advance()
                    scanType(
                        stopAtComma = true, stopAtRbrace = true, stopAtNewline = true,
                        stopAtAssign = true, stopAtClauses = false, stopAtBrace = true,
                    )
                }
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false))
                }
                f.done(T.FIELD_DECL)
            } else {
                f.drop()
            }
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        list.done(T.FIELD_LIST)
    }

    private fun parseEnumInto() {
        advance() // enum
        if (atIdent()) parseDeclNamePath()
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
                newlineBeforeCurrent() -> return
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    private fun parseEnumBody() {
        advance() // {
        val list = mark()
        var guard = 0
        while (!eof() && guard++ < 100_000) {
            if (at(T.RBRACE)) {
                advance()
                break
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.AT)) {
                parseAttribute()
                continue
            }
            val before = b.currentOffset
            if (atIdent()) {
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
                advanceOrString()
            }
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        list.done(T.VARIANT_LIST)
    }

    private fun parseConstInto() {
        advance() // const
        if (atIdent()) parseDeclNamePath()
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
                newlineBeforeCurrent() -> return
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
                newlineBeforeCurrent() -> return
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
                newlineBeforeCurrent() -> return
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
                while (!eof() && !at(T.RBRACE) && !newlineBeforeCurrent()) {
                    if (atIdent()) wrapReference() else advanceOrString()
                }
            }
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
    }

    private fun parseTestRest() {
        if (atKeyword("test")) advance() else if (atContextual("prop")) wrapContextual()
        // Title string(s): interpolated ordinary/block strings are parsed as
        // STRING_LITERAL (holes included); raw/byte/C titles stay opaque tokens.
        while (!eof()) {
            when {
                at(T.STRING_START) -> parseStringLiteral()
                at(T.RAW_STRING) || at(T.BYTE_STRING) || at(T.C_STRING) -> advance()
                else -> break
            }
        }
        // Anything before the body (for example `needs { ... }`) is scanned lightly.
        var guard = 0
        while (!eof() && guard++ < 10_000) {
            when {
                at(T.LBRACE) -> {
                    parseBlock()
                    return
                }
                at(T.RBRACE) || at(T.SEMICOLON) -> return
                atContextual("needs") || atContextual("fails") -> {
                    wrapContextual()
                    if (at(T.LBRACE)) parseBraceListWithReferences()
                }
                at(T.LPAREN) -> parseParamList()
                atIdent() -> wrapReference()
                else -> advanceOrString()
            }
        }
    }

    /** Body of a `trait`, `service`, `layer` or `impl`: contains operation signatures/bodies. */
    private fun parseItemBody() {
        if (!at(T.LBRACE)) return
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 1_000_000) {
            when {
                at(T.RBRACE) -> {
                    advance()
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
                    }
                }
                atContextual("type") || atKeyword("const") -> {
                    wrapContextualOrKeyword()
                    while (!eof() && !at(T.RBRACE) && !at(T.SEMICOLON) && !newlineBeforeCurrent()) {
                        if (atIdent()) wrapReference() else advanceOrString()
                    }
                    if (at(T.SEMICOLON)) advance()
                }
                else -> advanceOrString()
            }
        }
    }

    private fun wrapContextualOrKeyword() {
        if (at(T.KEYWORD)) advance() else wrapContextual()
    }

    // ---------------------------------------------------------------------
    // Blocks and statements
    // ---------------------------------------------------------------------

    private fun parseBlock() {
        if (!at(T.LBRACE)) return
        val m = mark()
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 1_000_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RBRACE)) {
                advance()
                break
            }
            if (at(T.SEMICOLON)) {
                advance()
                continue
            }
            val before = b.currentOffset
            if (atKeyword("let")) {
                parseLetDecl()
            } else {
                scanExpr(Stop(newline = true, comma = false, brace = false, letElse = true, semicolon = true))
            }
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        m.done(T.BLOCK)
    }

    private fun parseLetDecl() {
        val m = mark()
        advance() // let
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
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
        }
        if (atKeyword("else")) {
            advance()
            if (at(T.LBRACE)) parseBlock()
            else scanExpr(Stop(newline = true, comma = false, brace = false, letElse = false, semicolon = true))
        }
        m.done(T.LET_DECL)
    }

    // ---------------------------------------------------------------------
    // Expressions (structural scan)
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

    /**
     * Scans an expression-ish token sequence. It does not build operator trees;
     * it only recursively recognises the constructs that contain binders or
     * scopes (braces, parens, brackets, `if`, `while`, `for`, `loop`, `match`,
     * `try`/`catch`, `is` patterns, closures and struct literals).
     */
    private fun scanExpr(
        stop: Stop,
        conditionMode: Boolean = false,
        argumentContext: Boolean = false,
        matchScrutinee: Boolean = false,
    ) {
        var exprStart = true
        var afterDot = false
        var first = true
        var pendingNamedArgBlock = false
        var processedTokens = 0
        var guard = 0
        while (!eof() && guard++ < 2_000_000) {
            val type = tt() ?: return
            val namedArgBlock = pendingNamedArgBlock
            pendingNamedArgBlock = false
            // A STRING_INTERP_END closes the enclosing `${...}` hole; nested
            // strings consume their own hole ends inside parseStringLiteral().
            if (type === T.STRING_INTERP_END) return
            if (type === T.RBRACE && stop.rbrace) return
            if (type === T.RPAREN && stop.rparen) return
            if (type === T.RBRACKET && stop.rbracket) return
            if (type === T.LBRACE && stop.brace) {
                // A shorthand struct literal (`{ x }`) is only a header expression when
                // the brace follows a path that is itself preceded by header tokens;
                // this keeps `if cond { x }` (even before `(1)` or `{ ... }`) as the body.
                val immediatePathContext =
                    processedTokens >= 2 && prevType === T.IDENTIFIER && prevWasPathLike
                if (!headerBraceIsExpression(matchScrutinee, immediatePathContext)) return
            }
            if (stop.comma && type === T.COMMA) return
            if (stop.semicolon && type === T.SEMICOLON) return
            if (stop.fatArrow && type === T.FAT_ARROW) return
            if (stop.assign && type === T.EQ) return
            if (stop.colon && type === T.COLON) return
            if (type === T.KEYWORD && text() == "else" && stop.letElse) return
            if (stop.newline && !first && newlineBeforeCurrent() &&
                !prevTokenRequiresContinuation() && !isContinuationAtLineStart()
            ) return

            when {
                type === T.LBRACE -> {
                    parseBraceInExpr(namedArgBlock)
                    exprStart = false
                    afterDot = false
                    first = false
                }
                type === T.STRING_START -> {
                    parseStringLiteral()
                    exprStart = false
                    afterDot = false
                    first = false
                }
                type === T.LPAREN -> {
                    parseParenContent(conditionMode)
                    exprStart = false
                    afterDot = false
                    first = false
                }
                type === T.LBRACKET -> {
                    parseBracketContent(conditionMode)
                    exprStart = false
                    afterDot = false
                    first = false
                }
                type === T.KEYWORD -> {
                    val nextStart = handleKeywordExpr(stop)
                    exprStart = nextStart
                    afterDot = false
                    first = false
                }
                type === T.IDENTIFIER -> {
                    val name = text()
                    when {
                        !afterDot && exprStart && name in T.EXPR_HEAD_WORDS -> {
                            wrapContextual()
                            // `try`, `provide`, `assert`, ... keep expecting an operand.
                            exprStart = true
                            afterDot = false
                            // `all { hit = race { ... } }` / `race { ... }` use a named
                            // argument block after the head word.
                            pendingNamedArgBlock = name == "all" || name == "race"
                        }
                        !afterDot && name == "catch" && look(1) == T.LBRACE -> {
                            parseCatchExpr()
                            exprStart = false
                            afterDot = false
                        }
                        !afterDot && !exprStart && name == "is" -> {
                            // `is` is a pattern operator only in infix position; in operand
                            // position it remains an ordinary (contextual) identifier.
                            wrapContextual()
                            if (conditionMode) {
                                parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Hesitant)
                            } else {
                                parsePatternNoScope()
                            }
                            exprStart = false
                            afterDot = false
                        }
                        look(1) == T.COLON && look(2) == T.COLON && look(3) == T.LT &&
                            charsAfterCurrentTokenAre("::<") &&
                            hasTypeArgumentListBeforeParen(3) -> {
                            // Turbofish call (`show::<u64>($hits)`): the callee stays a
                            // reference; the two `:` tokens of `::` are consumed before
                            // scanning type arguments (the lexer emits `:`, not a `::` token).
                            wrapReference()
                            advance() // first :
                            advance() // second :
                            scanExprTypeArguments()
                            exprStart = false
                            afterDot = false
                        }
                        look(1) == T.COLON && !afterDot -> {
                            // Named argument or struct-literal label: not a reference.
                            advance()
                            exprStart = false
                            afterDot = false
                        }
                        argumentContext && exprStart && look(1) == T.EQ && !afterDot -> {
                            // Named argument label in argument position (`scope(max_concurrency = 2)`):
                            // a plain leaf, not a reference. Ordinary assignments keep their
                            // target as a reference because they are not in argument context.
                            advance()
                            exprStart = true
                            afterDot = false
                        }
                        look(1) == T.LT && charAfterCurrentToken() == '<' &&
                            hasTypeArgumentListBeforeParen(1) -> {
                            // Generic call (`f<buf<u8>>(x)`): the callee stays a reference,
                            // type arguments are scanned conservatively as type-only
                            // (type heads contextual, other identifiers unresolved leaves).
                            wrapReference()
                            scanExprTypeArguments()
                            exprStart = false
                            afterDot = false
                        }
                        else -> {
                            wrapReference()
                            exprStart = false
                            afterDot = false
                        }
                    }
                    first = false
                }
                type === T.DOT -> {
                    advance()
                    exprStart = true
                    afterDot = true
                    first = false
                }
                else -> {
                    advance()
                    if (type === T.GT) prevWasPathLike = true
                    afterDot = false
                    exprStart = startsExpressionAfter(type)
                    first = false
                }
            }
            processedTokens++
        }
    }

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

    /**
     * Conservative check for an expression generic call: the `<` at [ltIndex]
     * starts a balanced, type-shaped `<...>` list immediately followed by `(`.
     *
     * Rejected as type arguments:
     *  * a first token that cannot start a type (numbers, strings, operators...);
     *  * expression-only tokens at angle depth > 0 outside nested `()`/`[]`
     *    (so `a < b && c > (d)`, `a < 328u64 || ... > (x)` are comparisons, while
     *    `f<[u8; 32]>(x)` is allowed because the literal sits inside `[...]`);
     *  * mismatched/absent delimiters.
     *
     * Callers also require no whitespace between the callee and `<`/`::<`, so
     * spaced comparisons such as `a < b > (c)` or `f(x < y, z > (w))` are
     * never mistaken for generics. An unspaced ambiguous spelling like
     * `a<b>(c)` is still treated as a generic call: missing generic navigation
     * is preferable to dropping value references, and only unspaced generic
     * calls are recognised.
     */
    private fun hasTypeArgumentListBeforeParen(ltIndex: Int): Boolean {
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
                // A string inside a const-expression type argument is one opaque
                // expression operand here; never inspect tokens inside its holes.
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
                        return look(k + 1) === T.LPAREN
                    }
                    // `>` inside nested `()`/`[]` is an operator in a const expression.
                }
                T.SHR -> {
                    if (angleDepth >= 3) {
                        angleDepth -= 2
                    } else if (angleDepth == 2 && parenDepth == 0 && bracketDepth == 0) {
                        angleDepth = 0
                        return look(k + 1) === T.LPAREN
                    } else if (angleDepth == 1 && parenDepth == 0 && bracketDepth == 0) {
                        return false
                    }
                    // Shift inside nested `()`/`[]` or nested generic close: ignore.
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
    private fun scanExprTypeArguments() {
        if (!at(T.LT)) return
        var depth = 0
        var parenDepth = 0
        var bracketDepth = 0
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            val type = tt() ?: return
            if (type === T.STRING_INTERP_END) return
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
                    if (depth <= 0) return
                }
                T.SHR -> {
                    depth -= 2
                    advance()
                    if (depth <= 0) return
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
                    if (bracketDepth == 0 && parenDepth == 0) return
                    advance()
                }
                T.LBRACE, T.RBRACE -> return
                else -> advanceOrString()
            }
        }
    }

    /**
     * True when a `{` inside a control-flow header (where `Stop.brace` is set)
     * is part of the header expression — a trailing closure or struct literal —
     * rather than the body brace.
     *
     *  * A fat-arrow brace is a closure/arms body and needs a continuation token.
     *    For a `match` scrutinee it is only the scrutinee closure when the next
     *    brace has a top-level `=>` too (that next brace is the arm list);
     *    otherwise the current brace is the match arms and must stop the
     *    scrutinee. This keeps `if match x { A => ..., .Some(v) => ... } { body }`
     *    from treating the arms as a closure.
     *  * An explicit struct literal (`{ x: 1 }`, `{ .. }`, `.{ x: 1 }`) keeps the
     *    previous continuation rules.
     *  * A shorthand struct literal (`{ x }`, `{ x, y }`) is only accepted for
     *    non-`match` headers when a real body brace follows and the brace has
     *    immediate path context (`if cond Type { x } { body }`), so a body like
     *    `if cond { x }` followed by `(1)` or `{ ... }` stays the body.
     *  * Struct-literal `match` scrutinees keep the previous behaviour.
     */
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
                // Scrutinee closure followed by the real arm list only when the next
                // brace also has a top-level `=>`; otherwise this brace is the arms.
                return hasTopLevelFatArrowInBraceAt(close + 1)
            }
            return true // struct-literal scrutinee (explicit or shorthand)
        }

        if (fatArrow) {
            return after === T.LBRACE || isHeaderContinuation(after)
        }

        if (looksLikeExplicitStructLiteral()) {
            return after === T.LBRACE || isHeaderContinuation(after)
        }

        // Shorthand struct literal: require a following body brace and a path-like
        // token that is not the first token of the header (`if cond Type { x } { body }`).
        return after === T.LBRACE && immediatePathContext
    }

    private fun isHeaderContinuation(type: IElementType): Boolean = when (type) {
        T.DOT, T.LPAREN, T.LBRACKET, T.QUESTION, T.QQ,
        T.AMPAMP, T.PIPE_PIPE, T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT,
        T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.CARET, T.AMP, T.PIPE -> true
        else -> false
    }

    /** Explicit, unambiguous struct-literal field syntax (no bare shorthand field). */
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

    /** Offset (relative to the current token) of the `}` matching the current `{`. */
    private fun matchingBraceOffset(): Int? {
        var depth = 0
        var k = 0
        while (k < 8192) {
            val type = lookAt(k)
            if (type === T.STRING_START) {
                // Braces inside a literal or its interpolation holes do not match
                // the host expression's `{`.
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

    private fun startsExpressionAfter(type: IElementType): Boolean = when (type) {
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.TILDE, T.BANG, T.SHL, T.SHR, T.EQ, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ,
        T.SHL_EQ, T.SHR_EQ, T.ARROW, T.FAT_ARROW, T.QQ, T.DOT, T.DOTDOT, T.DOTDOT_EQ, T.COMMA, T.COLON -> true
        else -> false
    }

    private fun parseParenContent(conditionMode: Boolean = false) {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE) || at(T.RBRACKET)) return
            val before = b.currentOffset
            scanExpr(
                Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false),
                conditionMode = conditionMode,
                argumentContext = true,
            )
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (b.currentOffset == before) return
        }
    }

    private fun parseBracketContent(conditionMode: Boolean = false) {
        if (!at(T.LBRACKET)) return
        advance() // [
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RBRACKET)) {
                advance()
                return
            }
            if (at(T.RBRACE)) return
            val before = b.currentOffset
            scanExpr(
                Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false, rbracket = true),
                conditionMode = conditionMode,
            )
            if (at(T.RBRACKET)) {
                advance()
                return
            }
            if (b.currentOffset == before) return
        }
    }

    /** Handles a hard keyword inside expression position; returns the new `exprStart` flag. */
    private fun handleKeywordExpr(stop: Stop): Boolean {
        return when (text()) {
            "if" -> {
                parseIf(stop)
                false
            }
            "while" -> {
                parseWhile()
                false
            }
            "for" -> {
                parseFor()
                false
            }
            "loop" -> {
                parseLoop()
                false
            }
            "match" -> {
                parseMatch()
                false
            }
            "let" -> {
                parseLetDecl()
                true
            }
            "true", "false", "self", "Self" -> {
                advance()
                false
            }
            "return", "break", "continue", "recur" -> {
                advance()
                true
            }
            else -> {
                advance()
                false
            }
        }
    }

    private fun prevTokenRequiresContinuation(): Boolean = when (val p = prevType) {
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ,
        T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ, T.DOT, T.DOTDOT,
        T.DOTDOT_EQ, T.COMMA, T.COLON, T.ARROW, T.FAT_ARROW, T.QQ, T.QUESTION, T.TILDE, T.BANG -> true
        T.IDENTIFIER -> prevText == "is" || prevText == "as" || prevText == "catch"
        else -> false
    }

    private fun isContinuationAtLineStart(): Boolean {
        val type = tt() ?: return false
        return when (type) {
            T.DOT, T.QUESTION, T.QQ, T.DOTDOT, T.DOTDOT_EQ -> true
            T.PLUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE_PIPE, T.CARET, T.SHL, T.SHR,
            T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ,
            T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ -> true
            T.MINUS, T.PIPE -> {
                // `-x` / `|x|` written against the operand start a new statement;
                // `- x` / `| x` with a space continue the previous line.
                val next = charAfterCurrentToken()
                next == ' ' || next == '\t'
            }
            T.IDENTIFIER -> {
                // Only `catch {` continues the previous line. A new line that starts
                // with an identifier such as `is`, `as` or `catch` is a new statement,
                // because those contextual words may be ordinary variable names.
                text() == "catch" && look(1) == T.LBRACE
            }
            else -> false
        }
    }

    // ---------------------------------------------------------------------
    // Control-flow constructs
    // ---------------------------------------------------------------------

    private fun parseIf(stop: Stop) {
        val m = mark()
        advance() // if
        scanExpr(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            conditionMode = true,
        )
        if (at(T.LBRACE)) parseBlock()
        if (atKeyword("else")) {
            advance()
            when {
                atKeyword("if") -> parseIf(stop)
                at(T.LBRACE) -> parseBlock()
                else -> scanExpr(stop)
            }
        }
        m.done(T.IF_EXPR)
    }

    private fun parseWhile() {
        val m = mark()
        advance() // while
        scanExpr(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            conditionMode = true,
        )
        if (at(T.LBRACE)) parseBlock()
        m.done(T.WHILE_EXPR)
    }

    private fun parseFor() {
        val m = mark()
        advance() // for
        parsePattern(bindingAllowed = true, matchLike = false, braceMode = BraceMode.Always)
        if (atContextual("in")) wrapContextual()
        scanExpr(Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false))
        if (at(T.LBRACE)) parseBlock()
        if (atKeyword("else")) {
            advance()
            if (at(T.LBRACE)) parseBlock()
            else scanExpr(Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false))
        }
        m.done(T.FOR_EXPR)
    }

    private fun parseLoop() {
        val m = mark()
        advance() // loop
        if (at(T.LPAREN)) parseLoopStateHeader()
        if (at(T.LBRACE)) parseBlock()
        else scanExpr(Stop(newline = true, comma = false, brace = false, letElse = false, semicolon = true))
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
            if (at(T.RBRACE)) return
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            if (atIdent() && look(1) == T.COLON) {
                declareBinder()
                advance() // :
                scanType(
                    stopAtComma = true, stopAtRparen = true, stopAtAssign = true,
                    stopAtClauses = false, stopAtNewline = false, stopAtBrace = true,
                )
                if (at(T.EQ)) {
                    advance()
                    scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                }
            } else if (atIdent() && look(1) == T.EQ) {
                declareBinder()
                advance() // =
                scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
            } else if (at(T.STRING_INTERP_END)) {
                return
            } else {
                advanceOrString()
            }
            if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
        }
    }

    private fun parseMatch() {
        val m = mark()
        advance() // match
        scanExpr(
            Stop(newline = false, comma = false, brace = true, letElse = false, semicolon = false),
            matchScrutinee = true,
        )
        if (at(T.LBRACE)) parseBracedArms(T.MATCH_ARM)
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
        while (!eof() && guard++ < 200_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RBRACE)) {
                advance()
                return
            }
            if (at(T.COMMA) || at(T.SEMICOLON)) {
                advance()
                continue
            }
            val before = b.currentOffset
            val arm = mark()
            parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Always)
            if (atKeyword("if")) {
                advance()
                scanExpr(
                    Stop(
                        newline = false, comma = false, brace = false, letElse = false, semicolon = false,
                        fatArrow = true,
                    ),
                )
            }
            if (at(T.FAT_ARROW)) {
                advance()
                scanExpr(
                    Stop(newline = true, comma = true, brace = false, letElse = true, semicolon = false),
                    conditionMode = false,
                )
            }
            arm.done(armType)
            if (at(T.COMMA)) advance()
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
    }

    // ---------------------------------------------------------------------
    // Patterns
    // ---------------------------------------------------------------------

    private enum class BraceMode { Always, Hesitant }

    private fun parsePatternNoScope() {
        val m = mark()
        parsePattern(bindingAllowed = true, matchLike = true, braceMode = BraceMode.Always)
        m.done(T.PATTERN)
    }

    private fun parsePattern(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        parsePatternUnit(bindingAllowed, matchLike, braceMode)
        var guard = 0
        while (!eof() && at(T.PIPE) && guard++ < 10_000) {
            advance() // |
            parsePatternUnit(bindingAllowed, matchLike, braceMode)
        }
    }

    private fun parsePatternUnit(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        if (eof()) return
        val type = tt() ?: return
        when {
            type === T.KEYWORD -> {
                when (text()) {
                    "mut", "move", "view" -> {
                        advance()
                        parsePatternUnit(bindingAllowed, matchLike, braceMode)
                    }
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
                if (at(T.RPAREN)) advance()
            }
            type === T.LBRACKET -> {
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
                if (at(T.RBRACKET)) advance()
            }
            type === T.LBRACE -> parseStructPatternFields(bindingAllowed, matchLike)
            type === T.DOT -> {
                advance() // leading-dot variant pattern: `.Some(v)`, `.Note { .. }`
                if (atIdent()) {
                    wrapReference()
                    while (at(T.DOT) && look(1) == T.IDENTIFIER) {
                        advance()
                        wrapReference()
                    }
                    parsePatternSuffix(bindingAllowed, matchLike, braceMode)
                }
            }
            type === T.IDENTIFIER -> parseIdentifierPattern(bindingAllowed, matchLike, braceMode)
            type === T.DOTDOT -> advance()
            else -> advanceOrString()
        }
    }

    private fun parseIdentifierPattern(bindingAllowed: Boolean, matchLike: Boolean, braceMode: BraceMode) {
        val name = text()
        val n1 = look(1)
        if (n1 == T.DOT && look(2) == T.IDENTIFIER) {
            // Dotted path pattern: `Shape.Rect { w, h }`, `Option.Some(v)`, `std.NotFound {}`.
            while (!eof() && atIdent()) {
                wrapReference()
                if (at(T.DOT) && look(1) == T.IDENTIFIER) advance() else break
            }
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        if (n1 == T.LPAREN) {
            wrapReference() // tuple variant/constructor path: `Some(v)`, `Pt(x, y)`
            parsePatternSuffix(bindingAllowed, matchLike, braceMode)
            return
        }
        if (n1 == T.LBRACE) {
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
                if (at(T.RPAREN)) advance()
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
        while (!eof() && guard++ < 100_000) {
            if (at(T.RBRACE)) {
                advance()
                return
            }
            if (at(T.STRING_INTERP_END)) return
            if (at(T.COMMA) || at(T.DOTDOT)) {
                advance()
                continue
            }
            if (atIdent()) {
                if (look(1) == T.COLON) {
                    advance() // field label: plain leaf
                    advance() // :
                    parsePattern(bindingAllowed, matchLike, BraceMode.Always)
                } else {
                    val name = text()
                    val startsUpper = name.isNotEmpty() && name[0].isUpperCase()
                    if (bindingAllowed && !(matchLike && startsUpper)) declareBinder()
                    else wrapReference()
                }
                continue
            }
            advanceOrString()
        }
    }

    // ---------------------------------------------------------------------
    // Braces in expression position: closures, struct literals, blocks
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

    /** True when the current `{ ... }` contains a `=>` at its own brace depth. */
    private fun hasTopLevelFatArrowInCurrentBrace(): Boolean = hasTopLevelFatArrowInBraceAt(0)

    /**
     * True when the `{` token at lookahead index [braceIndex] contains a `=>`
     * at its own brace depth (`look(0)` is the current token).
     */
    private fun hasTopLevelFatArrowInBraceAt(braceIndex: Int): Boolean {
        var depth = 0
        var k = braceIndex + 1
        val limit = braceIndex + 20_000
        while (k < limit) {
            val type = look(k) ?: return false
            if (type === T.STRING_START) {
                // `=>` or braces inside a string/hole belong to the literal, not this brace.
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

    /**
     * Distinguishes `Point { x: 1 }`, `Point { x }` and `.{ a, b }` struct
     * literals from ordinary blocks. Only called when the brace is not a closure.
     */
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
                else -> false
            }
            T.DOT -> {
                val t3 = look(3)
                t2 === T.IDENTIFIER && (t3 === T.COLON || t3 === T.COMMA || t3 === T.RBRACE)
            }
            else -> false
        }
    }

    private fun parseStructLiteral() {
        val m = mark()
        advance() // {
        var guard = 0
        while (!eof() && guard++ < 200_000) {
            if (at(T.STRING_INTERP_END)) break
            if (at(T.RBRACE)) {
                advance()
                break
            }
            if (at(T.COMMA)) {
                advance()
                continue
            }
            if (at(T.DOTDOT)) {
                advance()
                scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                continue
            }
            if (atIdent() && look(1) == T.COLON) {
                advance() // field label: plain leaf, not a reference
                advance() // :
                scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
                continue
            }
            if (atIdent() && look(1) == T.EQ) {
                // Named argument entry in an argument block (`all { hit = race { ... } }`):
                // the label is a plain leaf, not a reference.
                advance() // label
                advance() // =
                scanExpr(Stop(newline = true, comma = true, brace = false, letElse = false, semicolon = false))
                continue
            }
            if (atIdent() && (look(1) == T.COMMA || look(1) == T.RBRACE)) {
                // Shorthand field: references a value with the same name.
                wrapReference()
                continue
            }
            val before = b.currentOffset
            scanExpr(Stop(newline = false, comma = true, brace = false, letElse = false, semicolon = false))
            if (b.currentOffset == before && !eof() && !at(T.RBRACE)) advanceOrString()
        }
        m.done(T.STRUCT_LITERAL)
    }

    private fun parseClosure() {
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
                type === T.IDENTIFIER -> {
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
            scanExpr(Stop(newline = false, comma = false, brace = false, letElse = false, semicolon = false))
        }
        if (at(T.RBRACE)) advance()
        m.done(T.CLOSURE)
    }

    private fun parseClosureBinderList() {
        if (!at(T.LPAREN)) return
        advance() // (
        var guard = 0
        while (!eof() && guard++ < 10_000) {
            if (at(T.STRING_INTERP_END)) return
            if (at(T.RPAREN)) {
                advance()
                return
            }
            if (at(T.RBRACE)) return
            if (at(T.COMMA)) {
                advance()
                continue
            }
            val before = b.currentOffset
            while (atKeyword("mut") || atKeyword("move") || atKeyword("view")) advance()
            when {
                atParameterPatternStart() -> parseDestructuringParam(stopAtFatArrow = false)
                atIdent() -> {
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
                else -> advanceOrString()
            }
            if (b.currentOffset == before && !at(T.RPAREN)) advanceOrString()
        }
    }
}
