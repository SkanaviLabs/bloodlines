// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

/** Bracket and quote pairing, Enter handling and indentation. */
class BloodTypingTest : BloodLightTestCase() {

    private fun assertTyped(before: String, typed: String, after: String) {
        configure(before)
        myFixture.type(typed)
        myFixture.checkResult(after)
    }

    // --- brackets ---------------------------------------------------------

    fun testBracketsArePaired() {
        assertTyped("fn f<caret>", "(", "fn f(<caret>)")
        assertTyped("fn f() { <caret> }", "[", "fn f() { [<caret>] }")
        assertTyped("fn f() <caret>", "{", "fn f() {<caret>}")
        assertTyped("fn f(<caret>)", ")", "fn f()<caret>")
        assertTyped("fn f(<caret>)", "\b", "fn f")
    }

    fun testAnglesAreNotBraces() {
        assertTyped("fn f() { a <caret> }", "<", "fn f() { a <<caret> }")
        assertTyped("fn f<caret>", "<", "fn f<<caret>")
    }

    fun testInterpolationHoleIsPaired() {
        assertTyped("fn f() { \"a $<caret>\" }", "{", "fn f() { \"a \${<caret>}\" }")
        assertTyped("fn f() { \"a \${b<caret>}\" }", "}", "fn f() { \"a \${b}<caret>\" }")
    }

    fun testMatchingBraceOfHoleIsHighlighted() {
        configure("fn f() { \"\${<caret>x}\" }")
        val editor = myFixture.editor as com.intellij.openapi.editor.ex.EditorEx
        val open = editor.document.text.indexOf("\${")
        val iterator = editor.highlighter.createIterator(open)
        assertTrue(
            com.intellij.codeInsight.highlighting.BraceMatchingUtil.matchBrace(
                editor.document.charsSequence, BloodFileType, iterator, true,
            ),
        )
        assertEquals(editor.document.text.indexOf('}'), iterator.start)
    }

    // --- quotes -----------------------------------------------------------

    fun testQuotesArePaired() {
        assertTyped("fn f() { <caret> }", "\"", "fn f() { \"<caret>\" }")
        assertTyped("fn f() { \"a<caret>\" }", "\"", "fn f() { \"a\"<caret> }")
        assertTyped("fn f() { \"<caret>\" }", "\b", "fn f() { <caret> }")
        assertTyped("fn f() { g(<caret>, \"b\") }", "\"", "fn f() { g(\"<caret>\", \"b\") }")
    }

    fun testQuoteIsPairedWhenALaterLineHasStrings() {
        assertTyped(
            "fn f() {\n    let a = <caret>\n    let b = \"x\"\n}\n",
            "\"",
            "fn f() {\n    let a = \"<caret>\"\n    let b = \"x\"\n}\n",
        )
    }

    fun testQuoteInsideAHoleIsPaired() {
        assertTyped("fn f() { \"a \${<caret>} b\" }", "\"", "fn f() { \"a \${\"<caret>\"} b\" }")
        assertTyped("fn f() { \"a \${\"x<caret>\"} b\" }", "\"", "fn f() { \"a \${\"x\"<caret>} b\" }")
    }

    fun testQuoteInStringTextIsNotPaired() {
        assertTyped("fn f() { \"a\\<caret>\" }", "\"", "fn f() { \"a\\\"<caret>\" }")
        assertTyped("fn f() {\n    \"\"\"\n    say <caret>\n    \"\"\"\n}\n", "\"", "fn f() {\n    \"\"\"\n    say \"<caret>\n    \"\"\"\n}\n")
        assertTyped("// it<caret>\n", "\"", "// it\"<caret>\n")
    }

    fun testClosingAnOpenStringIsNotPaired() {
        assertTyped("fn f() { \"abc<caret>\n}\n", "\"", "fn f() { \"abc\"<caret>\n}\n")
        assertTyped("fn f() { <caret>abc\" }", "\"", "fn f() { \"<caret>abc\" }")
    }

    fun testPrefixedStringQuotes() {
        assertTyped("fn f() { b<caret> }", "\"", "fn f() { b\"<caret>\" }")
        assertTyped("fn f() { b\"a<caret>\" }", "\"", "fn f() { b\"a\"<caret> }")
        assertTyped("fn f() { r<caret> }", "\"", "fn f() { r\"<caret>\" }")
        assertTyped("fn f() { r#<caret> }", "\"", "fn f() { r#\"<caret>\"# }")
        assertTyped("fn f() { r#\"a<caret>\"# }", "\"", "fn f() { r#\"a\"<caret># }")
    }

    fun testThirdQuoteOpensABlockString() {
        assertTyped("fn f() { <caret> }", "\"\"\"", "fn f() { \"\"\"<caret> }")
    }

    // --- Enter ------------------------------------------------------------

    fun testEnterAfterOpeners() {
        for ((open, close) in listOf("{" to "}", "(" to ")", "[" to "]")) {
            assertTyped("fn f() {\n    g$open<caret>$close\n}\n", "\n", "fn f() {\n    g$open\n        <caret>\n    $close\n}\n")
        }
        assertTyped("fn f() {<caret>\n}\n", "\n", "fn f() {\n    <caret>\n}\n")
        assertTyped("fn f() {<caret> 1 }", "\n", "fn f() {\n    <caret>1 }")
    }

    fun testEnterKeepsIndentation() {
        assertTyped("fn f() {\n    let a = 1<caret>\n}\n", "\n", "fn f() {\n    let a = 1\n    <caret>\n}\n")
        assertTyped("fn f() {\n    let a = b\n        + c<caret>\n}\n", "\n", "fn f() {\n    let a = b\n        + c\n        <caret>\n}\n")
        assertTyped("fn f() {}<caret>", "\n", "fn f() {}\n<caret>")
    }

    fun testEnterAfterAMultiLineCallReturnsToItsStart() {
        assertTyped(
            "fn f() {\n    call(a,\n         b)<caret>\n}\n",
            "\n",
            "fn f() {\n    call(a,\n         b)\n    <caret>\n}\n",
        )
    }

    fun testEnterBeforeACloserAlignsIt() {
        assertTyped("fn f() {\n    1<caret>}", "\n", "fn f() {\n    1\n<caret>}")
    }

    fun testBracketsInTextDoNotIndent() {
        assertTyped("fn f() {\n    g(\"{\") // [<caret>\n}\n", "\n", "fn f() {\n    g(\"{\") // [\n    <caret>\n}\n")
    }

    fun testEnterInStringsAddsNoBracketIndentation() {
        assertTyped("fn f() {\n    let a = \"x<caret>y\"\n}\n", "\n", "fn f() {\n    let a = \"x\n<caret>y\"\n}\n")
        assertTyped("fn f() {\n    let a = r\"x<caret>y\"\n}\n", "\n", "fn f() {\n    let a = r\"x\n<caret>y\"\n}\n")
        assertTyped(
            "fn f() {\n    \"\"\"\n      text {<caret>\n    \"\"\"\n}\n",
            "\n",
            "fn f() {\n    \"\"\"\n      text {\n      <caret>\n    \"\"\"\n}\n",
        )
    }

    fun testEnterContinuesDocComments() {
        assertTyped("/// First<caret>\nfn f() {}\n", "\n", "/// First\n/// <caret>\nfn f() {}\n")
        assertTyped("struct P {\n    /// First<caret> second\n    x: u64\n}\n", "\n", "struct P {\n    /// First\n    /// <caret>second\n    x: u64\n}\n")
        assertTyped("/// <caret>\nfn f() {}\n", "\n", "/// \n/// <caret>\nfn f() {}\n")
    }

    fun testEnterInLineComments() {
        assertTyped("// one<caret>\n", "\n", "// one\n<caret>\n")
        assertTyped("// one<caret> two\n", "\n", "// one\n// <caret>two\n")
        assertTyped("<caret>/// doc\n", "\n", "\n<caret>/// doc\n")
        assertTyped("//////<caret>\n", "\n", "//////\n<caret>\n")
    }

    fun testClosingBraceTypedOnItsOwnLine() {
        assertTyped("fn f() {\n    if a {\n        1\n        <caret>\n}\n", "}", "fn f() {\n    if a {\n        1\n    }<caret>\n}\n")
    }
}
