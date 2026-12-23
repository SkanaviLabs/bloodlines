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
 *   `////` start a doc comment. A slash followed by a star is simply two
 *   operator tokens, so false block comments are impossible.
 * * Ordinary, byte and C strings are one token and may contain literal
 *   newlines; char literals stay single-line.
 * * Multi-line raw strings (`r"..."`, `r#"..."#`) and block strings
 *   (`""" ... """`) are emitted in *line chunks*, all carrying the same token
 *   type. After a chunk that does not close the literal, [getState] is
 *   non-zero and encodes the literal kind (and, for raw strings, the number of
 *   closing hashes). Restarting the lexer inside the literal with that state
 *   resumes right where it left off, so an edit inside a huge string only
 *   re-lexes one line instead of the whole literal.
 * * Ordinary strings may contain `$name` and `${expr}` interpolation. The
 *   opaque token scanner skips `${...}` holes (including nested strings,
 *   chars, comments and braces) so a quote inside a hole does not terminate
 *   the outer string. The hole itself is part of the string token and is
 *   highlighted as string content; it is not exposed as code tokens.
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
    // Token location
    // ---------------------------------------------------------------------

    private fun locateToken() {
        if (tokenStart >= endOffset) {
            tokenType = null
            tokenEnd = tokenStart
            return
        }
        when {
            state == STATE_BLOCK_STRING -> locateBlockStringContinuation()
            state >= RAW_STATE_BASE -> locateRawStringContinuation(state - RAW_STATE_BASE)
            else -> locateNormal()
        }
    }

    private fun setToken(type: IElementType, end: Int, newState: Int) {
        tokenType = type
        tokenEnd = end
        state = newState
    }

    private fun locateNormal() {
        val pos = tokenStart
        val c = charAt(pos)

        // Optional shebang at byte 0.
        if (pos == 0 && c == '#' && charAt(1) == '!') {
            var i = pos + 2
            while (i < endOffset && charAt(i) != '\n' && charAt(i) != '\r') i++
            setToken(T.SHEBANG, i, STATE_NONE)
            return
        }

        if (isWhitespace(c)) {
            var i = pos + 1
            while (i < endOffset && isWhitespace(charAt(i))) i++
            setToken(T.WHITE_SPACE, i, STATE_NONE)
            return
        }

        // Line / doc comments: `//`, `///`, `////` ... There are no block comments.
        if (c == '/' && charAt(pos + 1) == '/') {
            val isDoc = charAt(pos + 2) == '/'
            var i = pos + 2
            while (i < endOffset && charAt(i) != '\n' && charAt(i) != '\r') i++
            setToken(if (isDoc) T.DOC_COMMENT else T.LINE_COMMENT, i, STATE_NONE)
            return
        }

        when {
            c == '"' -> {
                if (charAt(pos + 1) == '"' && charAt(pos + 2) == '"') {
                    locateBlockStringStart()
                } else {
                    locateInterpolatedString(pos)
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
                    setToken(T.IDENTIFIER, k, STATE_NONE)
                    return
                }
                val end = locateIdentifierEnd(pos)
                setToken(T.IDENTIFIER, end, STATE_NONE)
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
                setToken(T.DOLLAR, pos + 1, STATE_NONE)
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

    private fun locateIdentifierStart(pos: Int): Int = locateIdentifierEnd(pos)

    private fun locateIdentifierEnd(pos: Int): Int {
        var i = pos + 1
        while (i < endOffset && isIdentPart(charAt(i))) i++
        return i
    }

    private fun locateIdentifier(pos: Int) {
        val end = locateIdentifierStart(pos)
        val text = buffer.subSequence(pos, end).toString()
        setToken(if (text in T.HARD_KEYWORDS) T.KEYWORD else T.IDENTIFIER, end, STATE_NONE)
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
                    setToken(T.INTEGER, suffix ?: j, STATE_NONE)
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
            setToken(T.FLOAT, suffix ?: i, STATE_NONE)
        } else {
            val intSuffix = matchIntegerSuffix(i)
            if (intSuffix != null) {
                setToken(T.INTEGER, intSuffix, STATE_NONE)
            } else {
                val floatSuffix = matchFloatSuffix(i)
                if (floatSuffix != null) {
                    setToken(T.FLOAT, floatSuffix, STATE_NONE)
                } else {
                    setToken(T.INTEGER, i, STATE_NONE)
                }
            }
        }
    }

    private fun afterMemberDot(pos: Int): Boolean =
        pos > 0 && charAt(pos - 1) == '.' && !(pos > 1 && charAt(pos - 2) == '.')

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
        setToken(type, pos + len, STATE_NONE)
    }

    // ---------------------------------------------------------------------
    // Strings and chars
    // ---------------------------------------------------------------------

    /**
     * Ordinary `"..."` string, with `$name` / `${expr}` interpolation awareness.
     * May contain literal newlines and spans one token up to the closing quote
     * or EOF.
     */
    private fun locateInterpolatedString(quotePos: Int) {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    if (i + 1 >= endOffset) {
                        i++
                        setToken(T.STRING, i, STATE_NONE)
                        return
                    }
                    i += 2
                }
                ch == '"' -> {
                    i++
                    setToken(T.STRING, i, STATE_NONE)
                    return
                }
                ch == '$' -> {
                    val next = charAt(i + 1)
                    when {
                        next == '{' -> {
                            val afterHole = scanInterpolationHole(i + 2)
                            i = if (afterHole >= 0) afterHole else i + 2
                        }
                        next == '$' -> i += 2
                        isIdentStart(next) -> {
                            i += 2
                            while (i < endOffset && isIdentPart(charAt(i))) i++
                        }
                        else -> i++
                    }
                }
                else -> i++
            }
        }
        setToken(T.STRING, endOffset, STATE_NONE)
    }

    /**
     * Scans a `${ ... }` interpolation hole starting right after `${`.
     * Returns the index just after the matching `}`, or -1 when the hole is not
     * closed before the end of the buffer.
     */
    private fun scanInterpolationHole(start: Int): Int {
        var i = start
        var depth = 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == 'r' && isRawStringPrefixAt(i) -> {
                    i = scanNestedRawString(i)
                }
                ch == '"' -> {
                    val after = scanNestedString(i)
                    i = after
                }
                ch == '\'' -> {
                    i = scanNestedChar(i)
                }
                ch == '/' && charAt(i + 1) == '/' -> {
                    while (i < endOffset && charAt(i) != '\n' && charAt(i) != '\r') i++
                }
                ch == '{' -> {
                    depth++
                    i++
                }
                ch == '}' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return -1
    }

    /** True when [index] starts a raw-string prefix (`r"`, `r#"`, `r##"`, ...). */
    private fun isRawStringPrefixAt(index: Int): Boolean {
        if (charAt(index) != 'r') return false
        // An `r` glued to the end of an identifier is not a raw-string prefix.
        if (index > 0 && isIdentPart(charAt(index - 1))) return false
        var j = index + 1
        while (charAt(j) == '#') j++
        return charAt(j) == '"'
    }

    /**
     * Skips a raw string nested inside an interpolation hole, starting at its
     * `r` prefix. Honours the closing hash count and may span several lines.
     * Returns the index just after the closing quote/hashes, or the end of the
     * buffer if unterminated.
     */
    private fun scanNestedRawString(rPos: Int): Int {
        var j = rPos + 1
        var hashes = 0
        while (charAt(j) == '#') {
            hashes++
            j++
        }
        // charAt(j) == '"' (checked by isRawStringPrefixAt)
        var pos = j + 1
        while (pos < endOffset) {
            val scan = scanRawChunk(pos, hashes)
            if (scan.closed || scan.end >= endOffset) return scan.end
            pos = scan.end
        }
        return endOffset
    }

    /**
     * Returns the index just after a nested string starting at [quotePos]
     * (or the buffer end if unterminated). Nested ordinary strings may span
     * newlines just like top-level ones.
     */
    private fun scanNestedString(quotePos: Int): Int {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    if (i + 1 >= endOffset) return i + 1
                    i += 2
                }
                ch == '"' -> return i + 1
                ch == '$' && charAt(i + 1) == '{' -> {
                    val afterHole = scanInterpolationHole(i + 2)
                    i = if (afterHole >= 0) afterHole else i + 2
                }
                else -> i++
            }
        }
        return endOffset
    }

    /** Nested char literal: escapes, and still refuses to cross a line break. */
    private fun scanNestedChar(quotePos: Int): Int {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    val next = charAt(i + 1)
                    if (i + 1 >= endOffset) return endOffset
                    if (next == '\n' || next == '\r') return i + 1
                    i += 2
                }
                ch == '\'' -> return i + 1
                ch == '\n' || ch == '\r' -> return i
                else -> i++
            }
        }
        return endOffset.coerceAtMost(i)
    }

    /** Byte and C strings: escapes, no interpolation; may contain literal newlines. */
    private fun locatePlainQuotedString(tokenPos: Int, quotePos: Int, type: IElementType) {
        var i = quotePos + 1
        while (i < endOffset) {
            val ch = charAt(i)
            when {
                ch == '\\' -> {
                    if (i + 1 >= endOffset) {
                        i++
                        setToken(type, i, STATE_NONE)
                        return
                    }
                    i += 2
                }
                ch == '"' -> {
                    i++
                    setToken(type, i, STATE_NONE)
                    return
                }
                else -> i++
            }
        }
        setToken(type, endOffset, STATE_NONE)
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
                        setToken(T.CHAR, i, STATE_NONE)
                        return
                    }
                    if (next == '\n' || next == '\r') {
                        setToken(T.CHAR, i + 1, STATE_NONE)
                        return
                    }
                    i += 2
                }
                ch == '\'' -> {
                    i++
                    setToken(T.CHAR, i.coerceAtMost(endOffset), STATE_NONE)
                    return
                }
                ch == '\n' || ch == '\r' -> {
                    setToken(T.CHAR, i, STATE_NONE)
                    return
                }
                else -> i++
            }
        }
        setToken(T.CHAR, endOffset, STATE_NONE)
    }

    // ---------------------------------------------------------------------
    // Multi-line raw strings (line chunks, state = RAW_STATE_BASE + hashes)
    // ---------------------------------------------------------------------

    private fun locateRawStringStart(quotePos: Int, hashes: Int) {
        val scan = scanRawChunk(quotePos + 1, hashes)
        val newState = if (scan.closed) STATE_NONE else RAW_STATE_BASE + hashes
        setToken(T.RAW_STRING, scan.end, newState)
    }

    private fun locateRawStringContinuation(hashes: Int) {
        val scan = scanRawChunk(tokenStart, hashes)
        val newState = if (scan.closed) STATE_NONE else RAW_STATE_BASE + hashes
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

    private fun matchesHashes(from: Int, count: Int): Boolean {
        if (from + count > endOffset) return false
        for (k in 0 until count) {
            if (charAt(from + k) != '#') return false
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Multi-line block strings (line chunks, state = STATE_BLOCK_STRING)
    // ---------------------------------------------------------------------

    private fun locateBlockStringStart() {
        var i = tokenStart + 3
        var closed = false
        while (i < endOffset) {
            val ch = charAt(i)
            if (ch == '"' && charAt(i + 1) == '"' && charAt(i + 2) == '"') {
                i += 3
                closed = true
                break
            }
            if (ch == '\n') {
                i++
                break
            }
            if (ch == '\r') {
                i++
                if (i < endOffset && charAt(i) == '\n') i++
                break
            }
            i++
        }
        setToken(T.BLOCK_STRING, i, if (closed) STATE_NONE else STATE_BLOCK_STRING)
    }

    private fun locateBlockStringContinuation() {
        val prev = charAt(tokenStart - 1)
        // Accept lone CR as a line break too, not just LF and CRLF.
        val atLineStart = tokenStart == 0 || prev == '\n' || prev == '\r'
        if (atLineStart) {
            var j = tokenStart
            while (j < endOffset && (charAt(j) == ' ' || charAt(j) == '\t')) j++
            if (charAt(j) == '"' && charAt(j + 1) == '"' && charAt(j + 2) == '"') {
                // Closing delimiter line: swallow the indentation and the three quotes.
                setToken(T.BLOCK_STRING, j + 3, STATE_NONE)
                return
            }
        }
        // Otherwise this chunk is one complete line of string content.
        var i = tokenStart
        while (i < endOffset) {
            val ch = charAt(i)
            i++
            if (ch == '\n') break
            if (ch == '\r') {
                if (i < endOffset && charAt(i) == '\n') i++
                break
            }
        }
        setToken(T.BLOCK_STRING, i, STATE_BLOCK_STRING)
    }

    // ---------------------------------------------------------------------
    // Character helpers
    // ---------------------------------------------------------------------

    private fun charAt(index: Int): Char =
        if (index >= 0 && index < endOffset) buffer[index] else '\u0000'

    private fun isWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'

    private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isIdentPart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    companion object {
        const val STATE_NONE = 0
        const val STATE_BLOCK_STRING = 1

        /** Raw-string states are `RAW_STATE_BASE + hashCount`. */
        const val RAW_STATE_BASE = 1 shl 16

        private val INTEGER_SUFFIXES = arrayOf("u64", "u32", "u16", "u8", "i64", "i32", "i16", "i8")
        private val FLOAT_SUFFIXES = arrayOf("f64", "f32")
    }
}
