// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * Hand-written incremental lexer for Blood.
 *
 * Design notes
 * ------------
 * * Hard reserved words are returned as [BloodTypes.KEYWORD]; every contextual
 *   word (and raw identifier `r#word`) is a single [BloodTypes.IDENTIFIER]
 *   token. The parser decides where a contextual word acts as a keyword.
 * * There are no block comments in Blood: `//` runs to end of line, `///` and
 *   `////` start a doc comment.
 * * Ordinary and block strings are lexed as structured pieces:
 *   `STRING_START`, runs of `STRING_TEXT`, `STRING_ESCAPE` (`\...` or `$$`),
 *   interpolation holes (`STRING_INTERP_START` `${` ... `STRING_INTERP_END` `}`
 *   or `STRING_NAME_START` `$` + `IDENTIFIER`) and `STRING_END`. Code inside a
 *   hole is returned as ordinary Blood tokens, and nested ordinary, block,
 *   raw, byte and C strings inside a hole are lexed normally (raw/b/c strings
 *   never interpolate or produce hole tokens).
 * * Raw (`r"..."`, `r#"..."#`) and block (`""" ... """`) multi-line literals
 *   are emitted in line chunks where needed, but the state encoding below is
 *   the single source of incremental context.
 * * Ordinary, byte and C strings may contain literal newlines; chars stay
 *   single-line.
 *
 * Incremental state
 * -----------------
 * [getState] is a non-negative 31-bit value:
 *
 * ```
 * bits  0..5   raw code: 0 = not inside a multi-line raw chunk;
 *              1..63 = raw chunk in progress with (code - 1) closing hashes
 * bit      6   pending short interpolation name: the next token is the
 *              IDENTIFIER of a `$name` hole
 * bits  7..30  3-bit frame stack, 8 frames maximum, top frame in the lowest
 *              bits of the stack field (6 hash bits + 1 flag bit + 24 stack
 *              bits = 31 non-negative bits):
 *                1 = ORDINARY_STRING  (lexing ordinary string content)
 *                2 = BLOCK_STRING     (lexing block string content)
 *                3 = HOLE_EXPR        (code directly inside `${...}`)
 *                4 = HOLE_BRACE       (code inside a nested `{...}` in a hole)
 * ```
 * A stack frame is pushed for every host/nested string and every `${...}` /
 * `{...}` inside a hole. `STRING_END` pops the string frame; `}` at
 * `HOLE_EXPR` emits `STRING_INTERP_END` and pops; `}` at `HOLE_BRACE` emits
 * `RBRACE` and pops. A multi-line raw string inside a hole keeps the frame
 * stack intact while `rawCode != 0`.
 *
 * Every token boundary is restartable: `start(buffer, tokenStart, endOffset,
 * token.stateBefore)` reproduces the remaining tokens and states. Restarting
 * inside an unterminated string, hole or raw chunk keeps the corresponding
 * state (it is never reset to 0 at EOF). Nesting is bounded: pushes beyond
 * [MAX_FRAMES] are refused (a `{`/quote that cannot push degrades to a single
 * [BloodTypes.BAD_CHARACTER]; a `${` that cannot push becomes inert
 * `STRING_TEXT`), and raw strings with more than [MAX_RAW_HASHES] hashes are
 * emitted as one opaque token without persistent raw state.
 */
class BloodLexer : LexerBase() {

    private var buffer: CharSequence = ""
    private var startOffset: Int = 0
    private var endOffset: Int = 0
    private var tokenStart: Int = 0
    private var tokenEnd: Int = 0
    private var tokenType: IElementType? = null
    private var state: Int = STATE_NONE

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.startOffset = startOffset
        this.endOffset = endOffset
        this.state = initialState
        this.tokenStart = startOffset
        this.tokenEnd = startOffset
        this.tokenType = null
        locateToken()
    }

    override fun getState(): Int = state

    override fun getTokenType(): IElementType? = tokenType

    override fun getTokenStart(): Int = tokenStart

    override fun getTokenEnd(): Int = tokenEnd

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = endOffset

    override fun advance() {
        tokenStart = tokenEnd
        locateToken()
    }

    // ---------------------------------------------------------------------
    // State encoding helpers
    // ---------------------------------------------------------------------

    private fun rawCodeOf(s: Int): Int = s and RAW_MASK

    private fun rawHashesOf(s: Int): Int = (s and RAW_MASK) - 1

    private fun hasPendingName(s: Int): Boolean = (s and PENDING_NAME_FLAG) != 0

    private fun stackOf(s: Int): Int = s ushr STACK_SHIFT

    private fun topFrameOf(s: Int): Int = stackOf(s) and FRAME_MASK

    private fun withRawCode(s: Int, code: Int): Int = (s and RAW_MASK.inv()) or (code and RAW_MASK)

    private fun withPendingName(s: Int): Int = s or PENDING_NAME_FLAG

    private fun withoutPendingName(s: Int): Int = s and PENDING_NAME_FLAG.inv()

    /** Pushes [frame] unless the bounded stack is already at [MAX_FRAMES]; returns null on overflow. */
    private fun pushFrame(s: Int, frame: Int): Int? {
        val stack = stackOf(s)
        if (stack >= STACK_FULL_THRESHOLD) return null
        val newStack = (stack shl FRAME_BITS) or frame
        return (s and LOW_BITS_MASK) or (newStack shl STACK_SHIFT)
    }

    private fun popFrame(s: Int): Int {
        val stack = stackOf(s)
        val newStack = stack ushr FRAME_BITS
        return (s and LOW_BITS_MASK) or (newStack shl STACK_SHIFT)
    }

    // ---------------------------------------------------------------------
    // Token location
    // ---------------------------------------------------------------------

    private fun locateToken() {
        if (tokenStart >= endOffset) {
            // Deliberately do not reset `state`: restarting inside an
            // unterminated string/hole/raw chunk must resume there.
            tokenType = null
            tokenEnd = tokenStart
            return
        }
        when {
            rawCodeOf(state) != 0 -> locateRawStringContinuation(rawHashesOf(state))
            hasPendingName(state) -> locatePendingName()
            else -> when (topFrameOf(state)) {
                FRAME_ORDINARY -> locateOrdinaryStringContent()
                FRAME_BLOCK -> locateBlockStringContent()
                FRAME_HOLE, FRAME_BRACE -> locateCode(inHole = true)
                else -> locateCode(inHole = false)
            }
        }
    }

    private fun setToken(type: IElementType, end: Int, newState: Int) {
        tokenType = type
        tokenEnd = end
        state = newState
    }

    private fun locatePendingName() {
        val pos = tokenStart
        var i = pos
        while (i < endOffset && isIdentPart(charAt(i))) i++
        val cleared = withoutPendingName(state)
        if (i == pos) {
            // Only reachable from a malformed caller-supplied state; clear the
            // flag and continue with ordinary dispatch at the same offset.
            state = cleared
            locateToken()
            return
        }
        // Keywords are not special in a `$name` hole: the parser decides how to
        // treat the identifier leaf (e.g. `$self`, `$if`).
        setToken(T.IDENTIFIER, i, cleared)
    }

    // ---------------------------------------------------------------------
    // Code mode (top level and inside interpolation holes)
    // ---------------------------------------------------------------------

    private fun locateCode(inHole: Boolean) {
        val pos = tokenStart
        val c = charAt(pos)

        if (inHole) {
            if (c == '}') {
                when (topFrameOf(state)) {
                    FRAME_HOLE -> {
                        tokenType = T.STRING_INTERP_END
                        tokenEnd = pos + 1
                        state = popFrame(state)
                        return
                    }
                    FRAME_BRACE -> {
                        tokenType = T.RBRACE
                        tokenEnd = pos + 1
                        state = popFrame(state)
                        return
                    }
                }
            } else if (c == '{') {
                val pushed = pushFrame(state, FRAME_BRACE)
                if (pushed != null) {
                    tokenType = T.LBRACE
                    tokenEnd = pos + 1
                    state = pushed
                    return
                }
                // Bounded-stack overflow: never grow state; lex this character
                // as an ordinary bad character and keep scanning at this depth.
                setToken(T.BAD_CHARACTER, pos + 1, state)
                return
            }
        }

        // Optional shebang at byte 0.
        if (!inHole && pos == 0 && c == '#' && charAt(1) == '!') {
            var i = pos + 2
            while (i < endOffset && charAt(i) != '\n' && charAt(i) != '\r') i++
            setToken(T.SHEBANG, i, STATE_NONE)
            return
        }

        if (isWhitespace(c)) {
            var i = pos + 1
            while (i < endOffset && isWhitespace(charAt(i))) i++
            setToken(T.WHITE_SPACE, i, state)
            return
        }

        // Line / doc comments: `//`, `///`, `////` ... There are no block comments.
        if (c == '/' && charAt(pos + 1) == '/') {
            val isDoc = charAt(pos + 2) == '/'
            var i = pos + 2
            while (i < endOffset && charAt(i) != '\n' && charAt(i) != '\r') i++
            setToken(if (isDoc) T.DOC_COMMENT else T.LINE_COMMENT, i, state)
            return
        }

        when {
            c == '"' -> {
                if (charAt(pos + 1) == '"' && charAt(pos + 2) == '"') {
                    val pushed = pushFrame(state, FRAME_BLOCK)
                    if (pushed == null) {
                        setToken(T.BAD_CHARACTER, pos + 1, state)
                        return
                    }
                    setToken(T.STRING_START, pos + 3, pushed)
                } else {
                    val pushed = pushFrame(state, FRAME_ORDINARY)
                    if (pushed == null) {
                        setToken(T.BAD_CHARACTER, pos + 1, state)
                        return
                    }
                    setToken(T.STRING_START, pos + 1, pushed)
                }
                return
            }

            c == 'r' -> {
                var j = pos + 1
                var hashes = 0
                while (charAt(j) == '#') {
                    hashes++
                    j++
                }
                if (charAt(j) == '"') {
                    locateRawStringStart(j, hashes)
                    return
                }
                if (hashes == 0) {
                    locateIdentifier(pos)
                    return
                }
                if (hashes == 1 && isIdentStart(charAt(pos + 2))) {
                    var k = pos + 3
                    while (k < endOffset && isIdentPart(charAt(k))) k++
                    setToken(T.IDENTIFIER, k, state)
                    return
                }
                val end = locateIdentifierEnd(pos)
                setToken(T.IDENTIFIER, end, state)
                return
            }

            c == 'b' && charAt(pos + 1) == '"' -> {
                locatePlainQuotedString(pos, pos + 1, T.BYTE_STRING)
                return
            }

            c == 'c' && charAt(pos + 1) == '"' -> {
                locatePlainQuotedString(pos, pos + 1, T.C_STRING)
                return
            }

            c == '\'' -> {
                locateCharLiteral(pos)
                return
            }

            c == '$' -> {
                setToken(T.DOLLAR, pos + 1, state)
                return
            }

            c in '0'..'9' -> {
                locateNumber(pos)
                return
            }

            isIdentStart(c) -> {
                locateIdentifier(pos)
                return
            }
        }

        locateOperator(pos)
    }

    // ---------------------------------------------------------------------
    // Comments / identifiers / numbers / operators
    // ---------------------------------------------------------------------

    private fun locateIdentifierEnd(pos: Int): Int {
        var i = pos + 1
        while (i < endOffset && isIdentPart(charAt(i))) i++
        return i
    }

    private fun locateIdentifier(pos: Int) {
        val end = locateIdentifierEnd(pos)
        val text = buffer.subSequence(pos, end).toString()
        setToken(if (text in T.HARD_KEYWORDS) T.KEYWORD else T.IDENTIFIER, end, state)
    }

    private fun locateNumber(pos: Int) {
        var i = pos

        // Radix-prefixed integer: 0x / 0o / 0b.
        if (charAt(i) == '0') {
            val p = charAt(i + 1)
            if (p == 'x' || p == 'X' || p == 'o' || p == 'O' || p == 'b' || p == 'B') {
                val digitsStart = i + 2
                var j = digitsStart
                while (j < endOffset && isRadixDigit(charAt(j), p)) j++
                if (j > digitsStart) {
                    val suffix = matchIntegerSuffix(j)
                    setToken(T.INTEGER, suffix ?: j, state)
                    return
                }
            }
        }

        // Decimal integer or float. Right after a member dot a number is a
        // tuple index (`pair.1.0` is `pair` `.` `1` `.` `0`), so it never
        // takes a fractional part; `..` ranges are unaffected.
        while (i < endOffset && (charAt(i).isDigit() || charAt(i) == '_')) i++
        var isFloat = false
        if (charAt(i) == '.' && charAt(i + 1).isDigit() && !afterMemberDot(pos)) {
            isFloat = true
            i += 2
            while (i < endOffset && (charAt(i).isDigit() || charAt(i) == '_')) i++
        }
        val e = charAt(i)
        if (e == 'e' || e == 'E') {
            var j = i + 1
            if (charAt(j) == '+' || charAt(j) == '-') j++
            if (charAt(j).isDigit()) {
                j++
                while (j < endOffset && (charAt(j).isDigit() || charAt(j) == '_')) j++
                isFloat = true
                i = j
            }
        }
        if (isFloat) {
            val suffix = matchFloatSuffix(i) ?: matchIntegerSuffix(i)
            setToken(T.FLOAT, suffix ?: i, state)
        } else {
            val intSuffix = matchIntegerSuffix(i)
            if (intSuffix != null) {
                setToken(T.INTEGER, intSuffix, state)
            } else {
                val floatSuffix = matchFloatSuffix(i)
                if (floatSuffix != null) {
                    setToken(T.FLOAT, floatSuffix, state)
                } else {
                    setToken(T.INTEGER, i, state)
                }
            }
        }
    }

    /** Whether the last token before [pos] is a `.`; blanks, line breaks and `//` comments may stand between. */
    private fun afterMemberDot(pos: Int): Boolean {
        var end = pos
        while (true) {
            var brokeLine = false
            while (end > 0 && charAt(end - 1).isWhitespace()) {
                end--
                if (charAt(end) == '\n' || charAt(end) == '\r') brokeLine = true
            }
            if (brokeLine) {
                var lineStart = end
                while (lineStart > 0 && charAt(lineStart - 1) != '\n' && charAt(lineStart - 1) != '\r') lineStart--
                val comment = (lineStart until end - 1).firstOrNull { charAt(it) == '/' && charAt(it + 1) == '/' }
                if (comment != null) {
                    // A doc comment is a token of its own.
                    if (charAt(comment + 2) == '/' && charAt(comment + 3) != '/') return false
                    end = comment
                    continue
                }
            }
            return end > 0 && charAt(end - 1) == '.' && !(end > 1 && charAt(end - 2) == '.')
        }
    }

    private fun matchIntegerSuffix(index: Int): Int? {
        for (suffix in INTEGER_SUFFIXES) {
            if (matchesSuffixAt(index, suffix)) return index + suffix.length
        }
        return null
    }

    private fun matchFloatSuffix(index: Int): Int? {
        for (suffix in FLOAT_SUFFIXES) {
            if (matchesSuffixAt(index, suffix)) return index + suffix.length
        }
        return null
    }

    private fun matchesSuffixAt(index: Int, suffix: String): Boolean {
        if (index + suffix.length > endOffset) return false
        for (k in suffix.indices) {
            if (charAt(index + k) != suffix[k]) return false
        }
        val after = index + suffix.length
        return after >= endOffset || !isIdentPart(charAt(after))
    }

    private fun isRadixDigit(c: Char, prefix: Char): Boolean = when (prefix) {
        'x', 'X' -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' || c == '_'
        'o', 'O' -> c in '0'..'7' || c == '_'
        'b', 'B' -> c == '0' || c == '1' || c == '_'
        else -> false
    }

    private fun locateOperator(pos: Int) {
        val c = charAt(pos)
        val n = charAt(pos + 1)
        val n2 = charAt(pos + 2)
        var len = 1
        val type: IElementType = when (c) {
            '(' -> T.LPAREN
            ')' -> T.RPAREN
            '{' -> T.LBRACE
            '}' -> T.RBRACE
            '[' -> T.LBRACKET
            ']' -> T.RBRACKET
            ',' -> T.COMMA
            ';' -> T.SEMICOLON
            '@' -> if (n == '#') {
                var e = pos + 2
                while (e < endOffset && isHexDigit(charAt(e))) e++
                if (e > pos + 2) { len = e - pos; T.PIN } else T.AT
            } else T.AT
            '~' -> T.TILDE
            ':' -> T.COLON
            '.' -> when {
                n == '.' && n2 == '.' -> { len = 3; T.ELLIPSIS }
                n == '.' && n2 == '=' -> { len = 3; T.DOTDOT_EQ }
                n == '.' -> { len = 2; T.DOTDOT }
                else -> T.DOT
            }
            '?' -> if (n == '?') { len = 2; T.QQ } else T.QUESTION
            '-' -> when (n) {
                '>' -> { len = 2; T.ARROW }
                '=' -> { len = 2; T.MINUS_EQ }
                else -> T.MINUS
            }
            '=' -> when (n) {
                '>' -> { len = 2; T.FAT_ARROW }
                '=' -> { len = 2; T.EQEQ }
                else -> T.EQ
            }
            '!' -> if (n == '=') { len = 2; T.NEQ } else T.BANG
            '<' -> when {
                n == '<' && n2 == '=' -> { len = 3; T.SHL_EQ }
                n == '<' -> { len = 2; T.SHL }
                n == '=' -> { len = 2; T.LE }
                else -> T.LT
            }
            '>' -> when {
                n == '>' && n2 == '=' -> { len = 3; T.SHR_EQ }
                n == '>' -> { len = 2; T.SHR }
                n == '=' -> { len = 2; T.GE }
                else -> T.GT
            }
            '+' -> if (n == '=') { len = 2; T.PLUS_EQ } else T.PLUS
            '*' -> if (n == '=') { len = 2; T.STAR_EQ } else T.STAR
            '/' -> if (n == '=') { len = 2; T.SLASH_EQ } else T.SLASH
            '%' -> if (n == '=') { len = 2; T.PERCENT_EQ } else T.PERCENT
            '&' -> when (n) {
                '&' -> { len = 2; T.AMPAMP }
                '=' -> { len = 2; T.AMP_EQ }
                else -> T.AMP
            }
            '|' -> when (n) {
                '|' -> { len = 2; T.PIPE_PIPE }
                '=' -> { len = 2; T.PIPE_EQ }
                else -> T.PIPE
            }
            '^' -> if (n == '=') { len = 2; T.CARET_EQ } else T.CARET
            else -> T.BAD_CHARACTER
        }
        setToken(type, pos + len, state)
    }

    // ---------------------------------------------------------------------
    // String content: ordinary and block frames
    // ---------------------------------------------------------------------

    private fun locateOrdinaryStringContent() {
        val pos = tokenStart
        val c = charAt(pos)
        when {
            c == '"' -> {
                setToken(T.STRING_END, pos + 1, popFrame(state))
                return
            }
            c == '\\' -> {
                setToken(T.STRING_ESCAPE, scanEscapeEnd(pos), state)
                return
            }
            c == '$' && locateDollarConstruct(pos) -> return
        }

        var i = pos
        while (i < endOffset) {
            val ch = charAt(i)
            if (ch == '"' || ch == '\\') break
            if (ch == '$' && startsDollarConstruct(i)) break
            i++
        }
        if (i == pos) i = pos + 1 // defensive progress guarantee
        setToken(T.STRING_TEXT, i, state)
    }

    private fun locateBlockStringContent() {
        val pos = tokenStart

        // A closing `"""` is only recognised at the start of a line, after
        // optional indentation; the indentation is included in STRING_END.
        if (isAtLineStart(pos)) {
            var j = pos
            while (j < endOffset && (charAt(j) == ' ' || charAt(j) == '\t')) j++
            if (charAt(j) == '"' && charAt(j + 1) == '"' && charAt(j + 2) == '"') {
                setToken(T.STRING_END, j + 3, popFrame(state))
                return
            }
        }

        val c = charAt(pos)
        when {
            c == '\\' -> {
                setToken(T.STRING_ESCAPE, scanEscapeEnd(pos), state)
                return
            }
            c == '$' && locateDollarConstruct(pos) -> return
        }

        // One content chunk: up to and including the physical line break, or
        // up to the next active escape/hole marker on this line.
        var i = pos
        while (i < endOffset) {
            val ch = charAt(i)
            if (ch == '\\') break
            if (ch == '$' && startsDollarConstruct(i)) break
            i++
            if (ch == '\n') break
            if (ch == '\r') {
                if (i < endOffset && charAt(i) == '\n') i++
                break
            }
        }
        if (i == pos) i = pos + 1 // defensive progress guarantee
        setToken(T.STRING_TEXT, i, state)
    }

    /**
     * Handles a `$` at [pos] in string content. Returns true when it emitted a
     * token (`$$` escape, `${` hole start, or `$name` hole start). When the
     * frame stack is full, `${` degrades to inert [BloodTypes.STRING_TEXT].
     */
    private fun locateDollarConstruct(pos: Int): Boolean {
        val next = if (pos + 1 < endOffset) charAt(pos + 1) else '\u0000'
        return when {
            next == '$' -> {
                setToken(T.STRING_ESCAPE, pos + 2, state)
                true
            }
            next == '{' -> {
                val pushed = pushFrame(state, FRAME_HOLE)
                if (pushed == null) {
                    setToken(T.STRING_TEXT, pos + 2, state)
                } else {
                    setToken(T.STRING_INTERP_START, pos + 2, pushed)
                }
                true
            }
            isIdentStart(next) -> {
                setToken(T.STRING_NAME_START, pos + 1, withPendingName(state))
                true
            }
            else -> false
        }
    }

    /** True when a `$` at [i] starts `$$`, `${` or `$name` (and therefore is not plain text). */
    private fun startsDollarConstruct(i: Int): Boolean {
        if (i + 1 >= endOffset) return false
        val next = charAt(i + 1)
        return next == '$' || next == '{' || isIdentStart(next)
    }

    /**
     * End of the escape token starting at a backslash [pos]. Tolerates malformed
     * escapes (including `\$`, which official Blood rejects): the backslash and
     * the next character form one opaque escape token and never open a hole.
     */
    private fun scanEscapeEnd(pos: Int): Int {
        var i = pos + 1
        if (i >= endOffset) return pos + 1
        val b = charAt(i)
        if (b == 'x') {
            var j = pos + 2
            var digits = 0
            while (digits < 2 && j < endOffset && isHexDigit(charAt(j))) {
                j++
                digits++
            }
            return j
        }
        if (b == 'u' && pos + 2 < endOffset && charAt(pos + 2) == '{') {
            var j = pos + 3
            if (charAt(j) == '+') j++
            while (j < endOffset && isHexDigit(charAt(j))) j++
            if (j < endOffset && charAt(j) == '}') j++
            return j
        }
        return pos + 2
    }

    private fun isAtLineStart(pos: Int): Boolean {
        if (pos == 0) return true
        val prev = charAt(pos - 1)
        return prev == '\n' || prev == '\r'
    }

    // ---------------------------------------------------------------------
    // Byte, C and char literals (no interpolation)
    // ---------------------------------------------------------------------

    /** Byte and C strings: escapes, no interpolation; may contain literal newlines. */
    private fun locatePlainQuotedString(tokenPos: Int, quotePos: Int, type: IElementType) {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    if (i + 1 >= endOffset) {
                        i++
                        setToken(type, i, state)
                        return
                    }
                    i += 2
                }
                ch == '"' -> {
                    i++
                    setToken(type, i, state)
                    return
                }
                else -> i++
            }
        }
        setToken(type, endOffset, state)
    }

    /** Single-quoted char literal; stops at a line break or EOF. */
    private fun locateCharLiteral(quotePos: Int) {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    val next = charAt(i + 1)
                    if (i + 1 >= endOffset) {
                        i++
                        setToken(T.CHAR, i, state)
                        return
                    }
                    if (next == '\n' || next == '\r') {
                        setToken(T.CHAR, i + 1, state)
                        return
                    }
                    i += 2
                }
                ch == '\'' -> {
                    i++
                    setToken(T.CHAR, i.coerceAtMost(endOffset), state)
                    return
                }
                ch == '\n' || ch == '\r' -> {
                    setToken(T.CHAR, i, state)
                    return
                }
                else -> i++
            }
        }
        setToken(T.CHAR, endOffset, state)
    }

    // ---------------------------------------------------------------------
    // Raw strings (line chunks; rawCode lives in the shared state)
    // ---------------------------------------------------------------------

    private fun locateRawStringStart(quotePos: Int, hashes: Int) {
        if (hashes > MAX_RAW_HASHES) {
            // Bounded fallback for pathological hash counts: one opaque token,
            // no persistent raw state (the frame stack is left untouched).
            val end = scanRawOpaqueEnd(quotePos + 1, hashes)
            setToken(T.RAW_STRING, end, state)
            return
        }
        val scan = scanRawChunk(quotePos + 1, hashes)
        val newState = if (scan.closed) state else withRawCode(state, hashes + 1)
        setToken(T.RAW_STRING, scan.end, newState)
    }

    private fun locateRawStringContinuation(hashes: Int) {
        val scan = scanRawChunk(tokenStart, hashes)
        val newState = if (scan.closed) withRawCode(state, 0) else state
        setToken(T.RAW_STRING, scan.end, newState)
    }

    private class RawScan(val end: Int, val closed: Boolean)

    /**
     * Scans raw string content from [from] until the closing `"` followed by
     * [hashes] `#` characters or the end of the current line (inclusive).
     */
    private fun scanRawChunk(from: Int, hashes: Int): RawScan {
        var i = from
        while (i < endOffset) {
            val ch = charAt(i)
            if (ch == '"' && matchesHashes(i + 1, hashes)) {
                return RawScan(i + 1 + hashes, true)
            }
            if (ch == '\n') {
                return RawScan(i + 1, false)
            }
            if (ch == '\r') {
                var e = i + 1
                if (e < endOffset && charAt(e) == '\n') e++
                return RawScan(e, false)
            }
            i++
        }
        return RawScan(endOffset, false)
    }

    private fun scanRawOpaqueEnd(from: Int, hashes: Int): Int {
        var i = from
        while (i < endOffset) {
            if (charAt(i) == '"' && matchesHashes(i + 1, hashes)) {
                return i + 1 + hashes
            }
            i++
        }
        return endOffset
    }

    private fun matchesHashes(from: Int, count: Int): Boolean {
        if (from + count > endOffset) return false
        for (k in 0 until count) {
            if (charAt(from + k) != '#') return false
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Character helpers
    // ---------------------------------------------------------------------

    private fun charAt(index: Int): Char =
        if (index >= 0 && index < endOffset) buffer[index] else '\u0000'

    private fun isWhitespace(c: Char): Boolean = c == ' ' || c in '\t'..'\r'

    private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isIdentPart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    companion object {
        const val STATE_NONE = 0

        /** Maximum combined frames (strings + `${...}` + nested braces) encoded in the state. */
        const val MAX_FRAMES = 8

        /** Raw strings with more closing hashes than this use a one-token opaque fallback. */
        const val MAX_RAW_HASHES = 62

        // State bit layout: [raw code: 6][pending name: 1][frame stack: 24].
        // Eight 3-bit frames fit exactly in the 24 stack bits.
        private const val RAW_BITS = 6
        private const val RAW_MASK = (1 shl RAW_BITS) - 1 // 0x3F
        private const val PENDING_NAME_FLAG = 1 shl RAW_BITS // 0x40
        private const val STACK_SHIFT = RAW_BITS + 1 // 7
        private const val FRAME_BITS = 3
        private const val FRAME_MASK = (1 shl FRAME_BITS) - 1 // 0x7
        private const val LOW_BITS_MASK = PENDING_NAME_FLAG or RAW_MASK // 0x7F
        private const val STACK_FULL_THRESHOLD = 1 shl (FRAME_BITS * (MAX_FRAMES - 1)) // depth 7 -> push allowed

        const val FRAME_ORDINARY = 1
        const val FRAME_BLOCK = 2
        const val FRAME_HOLE = 3
        const val FRAME_BRACE = 4

        /** Number of encoded frames in a lexer state (diagnostic/test helper). */
        fun frameDepth(state: Int): Int {
            var stack = state ushr STACK_SHIFT
            var depth = 0
            while (stack != 0) {
                depth++
                stack = stack ushr FRAME_BITS
            }
            return depth
        }

        /** Top encoded frame (0 when the stack is empty); diagnostic/test helper. */
        fun topFrame(state: Int): Int = (state ushr STACK_SHIFT) and FRAME_MASK

        /** Number of closing hashes of an in-progress raw string, or -1 when none. */
        fun rawHashes(state: Int): Int {
            val code = state and RAW_MASK
            return code - 1
        }

        /** True when the next token after [state] is the pending `$name` identifier. */
        fun hasPendingName(state: Int): Boolean = (state and PENDING_NAME_FLAG) != 0

        private val INTEGER_SUFFIXES = arrayOf("u64", "u32", "u16", "u8", "i64", "i32", "i16", "i8")
        private val FLOAT_SUFFIXES = arrayOf("f64", "f32")
    }
}
