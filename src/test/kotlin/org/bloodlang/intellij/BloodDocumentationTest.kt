// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.documentation.PsiDocumentationTargetProvider
import com.intellij.testFramework.DumbModeTestUtils
import org.bloodlang.intellij.documentation.BloodDocumentationTargetProvider
import org.bloodlang.intellij.documentation.BloodPsiDocumentationTargetProvider

/** Hover and Quick Documentation. */
class BloodDocumentationTest : BloodLightTestCase() {

    fun testFunctionSignatureDocAndNamespace() {
        code(
            """
            namespace shop

            /// Adds `a` and **b**.
            ///
            /// Never overflows a Vec<u64>.
            @inline
            pub fn add(a: u64, /* no */ b: u64) -> u64 needs { Log } fails { Bad } { a + b }

            fn main() { add(1, 2) }
            """.replace("/* no */ ", ""),
        )
        assertHint("pub fn add(a: u64, b: u64) -> u64 needs { Log } fails { Bad }", "|add(1")
        val html = doc("|add(1")
        assertContains(html, "<b>b</b>")
        assertContains(html, "Never overflows a Vec")
        assertContains(html, "shop")
        assertFalse(html, "@inline" in text(html))
        assertFalse(html, "///" in html)
    }

    fun testDocLinesBetweenAttributesOfAField() {
        code("struct S {\n    /// First.\n    @align(16)\n    /// Second.\n    pub a: u64\n}\nfn f(s: S) -> u64 { s.a }")
        val html = doc("|a }")
        assertContains(html, "First.")
        assertContains(html, "Second.")
    }

    /** Names in a signature have the colours they have in the editor. */
    fun testSignatureColoursNamesByRole() {
        code("struct Line { qty: u64 }\nfn add(a: Line, b: Line) -> Line { a }")
        val html = doc("|add(a")
        fun styleOf(name: String): String =
            Regex("<span style=\"([^\"]*)\">$name</span>").find(html)?.groupValues?.get(1) ?: error("$name is plain in $html")
        assertEquals("Function, type and parameter should differ", 3, setOf(styleOf("add"), styleOf("Line"), styleOf("a")).size)
    }

    fun testLongSignatureHasOneParameterPerLine() {
        code(
            """
            fn configure(first_parameter: Vec<u64>, second_parameter: Option<str>, third_parameter: u64, last: bool,) -> u64 { 1 }
            """,
        )
        assertHint(
            "fn configure(\n    first_parameter: Vec<u64>,\n    second_parameter: Option<str>,\n" +
                "    third_parameter: u64,\n    last: bool,\n) -> u64",
            "|configure",
        )
    }

    fun testStructListsFieldsWithoutTheirComments() {
        code(
            """
            /// A line.
            pub struct Line {
                /// How many.
                qty: u64,
                name: str,
            }
            fn f(l: Line) { l.qty }
            """,
        )
        assertHint("pub struct Line {\n    qty: u64\n    name: str\n}", "l: |Line")
        assertContains(doc("l: |Line"), "A line.")
        assertHint("qty: u64", "l.|qty")
        val field = doc("l.|qty")
        assertContains(field, "How many.")
        assertContains(field, "Line")
        assertFalse(doc("|name: str"), "How many" in doc("|name: str"))
    }

    fun testEnumAndVariant() {
        code(
            """
            enum Shape {
                /// Nothing.
                Empty,
                /// A dot.
                Pt(u64, u64),
            }
            fn f() -> Shape { Shape.Pt(1, 2) }
            """,
        )
        assertHint("enum Shape {\n    Empty\n    Pt(u64, u64)\n}", "|Shape.Pt")
        assertHint("Pt(u64, u64)", "Shape.|Pt")
        assertContains(doc("Shape.|Pt"), "A dot.")
        assertContains(doc("|Empty"), "Nothing.")
    }

    fun testTraitListsOperations() {
        code(
            """
            trait Priced {
                /// The price.
                fn price(p: Self) -> u64
            }
            fn f<T: Priced>(t: T) { }
            """,
        )
        assertHint("trait Priced {\n    fn price(p: Self) -> u64\n}", "T: |Priced")
        assertContains(doc("fn |price"), "The price.")
    }

    fun testInferredTypes() {
        code(
            """
            struct Point { x: i64 }
            fn f(xs: Vec<u64>) {
                let p = Point { x: 1 }
                let n = p.x
                for item in xs { item }
                p
                n
            }
            """,
        )
        assertHint("p: Point", "let |p")
        assertHint("p: Point", "|p.x")
        assertHint("n: i64", "let |n")
        assertHint("item: u64", "{ |item }")
        assertHint("xs: Vec<u64>", "in |xs")
    }

    fun testGenericFieldShowsItsTypeAtTheUsage() {
        code(
            """
            struct Box<T> { value: T }
            fn f(b: Box<u64>) { b.value }
            """,
        )
        assertHint("value: T", "b.|value")
        assertContains(text(doc("b.|value")), "Type here:u64")
        assertFalse("Type here" in doc("{ |value: T"))
    }

    fun testPreludeMemberHasATypeOnly() {
        code("fn f(xs: Vec<u64>) { xs.len }")
        val hint = target("xs.|len")?.computeDocumentationHint()
        assertNotNull(hint)
        assertTrue(hint, text(hint!!).startsWith("len: "))
    }

    fun testSelf() {
        code(
            """
            struct Line { qty: u64 }
            trait Priced { fn price(self: Self) -> u64 }
            impl Priced for Line { fn price() -> u64 { self.qty } }
            """,
        )
        assertHint("self: Line", "|self.qty")
    }

    fun testFieldLabel() {
        code(
            """
            struct Point { x: i64 }
            fn f() { Point { x: 1 } }
            """,
        )
        assertHint("x: i64", "Point { |x: 1")
    }

    fun testConstantValueIsShownOnlyWhenShort() {
        val long = "\"" + "a".repeat(200) + "\""
        code("const MAX: u64 = 10\nconst LONG: str = $long\n")
        assertHint("const MAX: u64 = 10", "|MAX")
        assertHint("const LONG: str = …", "|LONG")
    }

    fun testDocCommentMustBeAdjacent() {
        code("/// About the file.\n\nfn a() {}\nconst B: u64 = 1 /// trailing\nfn c() {}\n")
        assertFalse("About" in doc("|a()"))
        assertFalse("trailing" in doc("|c()"))
    }

    fun testUnknownNamesAndKeywordsHaveNoDocumentation() {
        code("fn f() { let u = missing\n return }")
        assertNull(target("|missing"))
        assertNull(target("|return"))
        assertNull(target("let |u"))
    }

    fun testDeclarationInAnotherFileAndDumbMode() {
        myFixture.addFileToProject("other.blood", "namespace shop\n\n/// Elsewhere.\npub fn far() -> u64 { 1 }\n")
        code("namespace shop\n\nfn f() { far() }\n")
        assertContains(doc("|far"), "Elsewhere.")
        DumbModeTestUtils.runInDumbModeSynchronously(project) { assertContains(doc("|far"), "Elsewhere.") }
    }

    fun testPointerRestoresTheTarget() {
        code("/// Doc.\nfn f() {}\n")
        assertEquals(doc("|f()"), html(target("|f()")!!.createPointer().dereference()!!))
    }

    fun testProvidersAreRegistered() {
        assertTrue(DocumentationTargetProvider.EP_NAME.extensionList.any { it is BloodDocumentationTargetProvider })
        assertTrue(PsiDocumentationTargetProvider.EP_NAME.extensionList.any { it is BloodPsiDocumentationTargetProvider })
    }

    private fun code(text: String) {
        configure(text.trimIndent())
    }

    private fun target(marked: String): DocumentationTarget? {
        val index = myFixture.file.text.indexOf(marked.replace("|", ""))
        assertTrue("Missing `$marked`", index >= 0)
        return BloodDocumentationTargetProvider().documentationTargets(myFixture.file, index + marked.indexOf('|')).singleOrNull()
    }

    private fun assertHint(expected: String, marked: String) {
        assertEquals(marked, expected, target(marked)?.computeDocumentationHint()?.let(::text))
    }

    private fun doc(marked: String): String = html(target(marked) ?: error("No documentation at `$marked`"))

    private fun html(target: DocumentationTarget): String = (target.computeDocumentation() as DocumentationData).html

    private fun text(html: String): String = StringUtil.unescapeXmlEntities(html.replace(Regex("<[^>]*>"), ""))

    private fun assertContains(text: String, part: String) = assertTrue("Missing `$part` in $text", part in text)
}
