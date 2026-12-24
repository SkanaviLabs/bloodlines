// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

/**
 * The compiler's escape rules (`string_escape` and `bytes_scan_end` in
 * `compiler/syntax/parse/string/scan.blood`).
 *
 * Every literal accepts `\"`, `\'`, `\\`, `\n`, `\r`, `\t`, `\0` and `\xNN`.
 * `\xNN` is limited to ASCII except in byte strings, `\u{...}` is refused in
 * byte strings, and a C string cannot contain NUL.
 */
internal object BloodEscapes {

    enum class Literal { TEXT, BYTE_STRING, C_STRING }

    /** [end] is the offset after the escape; [problem] is `null` for a valid one. */
    class Escape(val end: Int, val problem: String?)

    /** Checks the escape whose backslash is at [start]. */
    fun check(text: CharSequence, start: Int, literal: Literal): Escape {
        val kind = text.getOrNull(start + 1) ?: return Escape(text.length, "Unfinished escape")
        return when (kind) {
            'x' -> hexEscape(text, start, literal)
            'u' -> unicodeEscape(text, start, literal)
            '"', '\'', '\\', 'n', 'r', 't' -> Escape(start + 2, null)
            '0' -> Escape(start + 2, nulProblem(0, literal))
            '$' -> Escape(start + 2, "'\\$' is not an escape: write '$$' for a literal '$' in a string")
            else -> Escape(start + 2, "Unknown escape")
        }
    }

    private fun hexEscape(text: CharSequence, start: Int, literal: Literal): Escape {
        var end = start + 2
        while (end < text.length && end < start + 4 && Character.digit(text[end], 16) >= 0) end++
        if (end < start + 4) return Escape(end, "Expected two hexadecimal digits after '\\x'")
        val value = text.subSequence(start + 2, end).toString().toInt(16)
        val problem = when {
            literal === Literal.BYTE_STRING -> null
            value > MAX_ASCII -> "'\\x' escape must be ASCII (at most '\\x7F')"
            else -> nulProblem(value, literal)
        }
        return Escape(end, problem)
    }

    private fun unicodeEscape(text: CharSequence, start: Int, literal: Literal): Escape {
        if (text.getOrNull(start + 2) != '{') {
            return Escape(start + 2, if (literal === Literal.BYTE_STRING) NO_UNICODE_IN_BYTES else "Expected '{' after '\\u'")
        }
        val digits = if (text.getOrNull(start + 3) == '+') start + 4 else start + 3
        var end = digits
        var value = 0
        while (end < text.length) {
            val digit = Character.digit(text[end], 16)
            if (digit < 0) break
            if (value <= MAX_SCALAR) value = value * 16 + digit
            end++
        }
        val closed = text.getOrNull(end) == '}'
        val problem = when {
            literal === Literal.BYTE_STRING -> NO_UNICODE_IN_BYTES
            !closed -> "Expected hexadecimal digits and '}' in Unicode escape"
            end == digits || value in SURROGATES -> "Invalid Unicode scalar"
            value > MAX_SCALAR -> "Unicode scalar out of range (at most '\\u{10FFFF}')"
            else -> nulProblem(value, literal)
        }
        return Escape(if (closed) end + 1 else end, problem)
    }

    private fun nulProblem(value: Int, literal: Literal): String? =
        if (value == 0 && literal === Literal.C_STRING) "A C string cannot contain a NUL byte" else null

    private const val NO_UNICODE_IN_BYTES = "Byte strings have no '\\u{...}' escape: write each byte as '\\xNN'"
    private const val MAX_ASCII = 0x7F
    private const val MAX_SCALAR = 0x10FFFF
    private val SURROGATES = 0xD800..0xDFFF
}
