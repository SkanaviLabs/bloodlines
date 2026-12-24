// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lang.annotation.HighlightSeverity

/** Escape diagnostics. The accepted and refused spellings match `blood check` 0.0.21. */
class BloodEscapeAnnotationTest : BloodLightTestCase() {

    /** The highlighted text of each escape error in a function returning [literal]. */
    private fun errors(literal: String): List<String> {
        configure("fn f() { $literal }")
        return myFixture.doHighlighting(HighlightSeverity.ERROR).map { it.text }
    }

    private fun assertValid(vararg literals: String) {
        for (literal in literals) assertEquals(literal, emptyList<String>(), errors(literal))
    }

    private fun assertInvalid(literal: String, vararg escapes: String) {
        assertEquals(literal, escapes.toList(), errors(literal))
    }

    fun testValidEscapes() {
        assertValid(
            """"a\n\t\r\\\"\'\0"""", """"\x41\x7f"""", """"\u{41}\u{10FFFF}\u{+41}"""", """"\u{0000000041}"""", "\"\$\$x\"",
            """'\''""", """'\"'""", """'\0'""", """'\u{1F600}'""",
            """b"\xff\n\'"""", """c"a\n\x41"""", """r"\q\xzz"""",
            "\"\"\"\n    a\\n\n    \"\"\"",
        )
    }

    fun testInvalidEscapesInStrings() {
        assertInvalid(""""a\qb"""", "\\q")
        assertInvalid("\"\\\$x\"", "\\$")
        assertInvalid(""""\x4"""", "\\x4")
        assertInvalid(""""\xff"""", "\\xff")
        assertInvalid(""""\u41"""", "\\u")
        assertInvalid(""""\u{}"""", "\\u{}")
        assertInvalid(""""\u{D800}"""", "\\u{D800}")
        assertInvalid(""""\u{110000}"""", "\\u{110000}")
        assertInvalid(""""\q and \z"""", "\\q", "\\z")
    }

    fun testInvalidEscapesInOtherLiterals() {
        assertInvalid("""'\q'""", "\\q")
        assertInvalid("""'\xff'""", "\\xff")
        assertInvalid("""b"ok\q"""", "\\q")
        assertInvalid("""b"\u{41}"""", "\\u{41}")
        assertInvalid("""c"a\0"""", "\\0")
        assertInvalid("""c"a\u{0}"""", "\\u{0}")
        assertInvalid("""c"\q"""", "\\q")
    }

    fun testEscapesInsideHoles() {
        assertInvalid("\"\${g(\"\\q\")}\"", "\\q")
    }
}
