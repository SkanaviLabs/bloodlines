// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.lang.folding.LanguageFolding
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.GotoClassContributor
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.testFramework.DumbModeTestUtils
import org.bloodlang.intellij.editor.BloodGotoClassContributor
import org.bloodlang.intellij.editor.BloodGotoSymbolContributor
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/** Folding, structure view, breadcrumbs, icons and Go to Class/Symbol. */
class BloodEditorStructureTest : BloodLightTestCase() {

    // --- folding ----------------------------------------------------------

    /** Folded source text (whitespace-flattened) to placeholder. */
    private fun folds(code: String): List<Pair<String, String?>> {
        configure(code)
        val document = myFixture.editor.document
        val builder = LanguageFolding.INSTANCE.forLanguage(BloodLanguage)
        return LanguageFolding.buildFoldingDescriptors(builder, myFixture.file, document, false)
            .map { it.range.substring(document.text).replace(Regex("\\s+"), " ") to it.placeholderText }
    }

    fun testFoldsBodiesAndMemberLists() {
        assertEquals(listOf("{ 1 }"), folds("fn f() -> u64 {\n    1\n}\n").map { it.first })
        assertEquals(listOf("{ a: u64 }"), folds("struct P {\n    a: u64\n}\n").map { it.first })
        assertEquals(listOf("{ A B }"), folds("enum E {\n    A\n    B\n}\n").map { it.first })
        assertEquals(listOf("{ fn a() -> u64; }"), folds("service S {\n    fn a() -> u64;\n}\n").map { it.first })
        assertEquals(
            listOf("{ fn q() { 1 } }", "{ 1 }"),
            folds("impl Z for P {\n    fn q() {\n        1\n    }\n}\n").map { it.first },
        )
        assertEquals(listOf("{ 1 }"), folds("test \"t\" {\n    1\n}\n").map { it.first })
    }

    fun testSingleLineConstructsAreNotFolded() {
        assertEmpty(folds("fn f() { 1 }\nstruct P { a: u64 }\n/// one line\nconst A: u64 = 1\n"))
    }

    fun testFoldsRunsOfDocComments() {
        val folds = folds("/// First\n/// second\nfn f() {}\n\n/// a\n\n/// b\n/// c\nfn g() {}\n")
        assertEquals(listOf("/// First /// second" to "/// First ...", "/// b /// c" to "/// b ..."), folds)
    }

    fun testFoldsBlockStrings() {
        val folds = folds("fn f() { g(\"\"\"\n    text\n    \"\"\") }\n")
        assertTrue("$folds", ("\"\"\" text \"\"\"" to "\"\"\"...\"\"\"") in folds)
    }

    fun testFoldingToleratesUnclosedBody() {
        assertEmpty(folds("struct P {\n    a: u64\n"))
    }

    // --- structure view ---------------------------------------------------

    private val outline = """
        namespace shop
        @derive(Eq)
        pub struct Line {
            sku: str
            qty: u64 = 1
        }
        enum Status { Open, Paid { at: u64 }, Pair(u64, str) }
        pub fn Line.price(l: Line) -> u64 { let hidden = 1
            hidden }
        impl<T> Priced for Line { fn price(x: Line) -> u64 { 1 } }
        const MAX: u64 = 100
        test "adds up" { 1 }
    """.trimIndent()

    private fun withStructureView(check: (TreeElement) -> Unit) {
        val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(myFixture.file)
        val model = (builder as TreeBasedStructureViewBuilder).createStructureViewModel(myFixture.editor)
        try {
            check(model.root)
        } finally {
            Disposer.dispose(model)
        }
    }

    private fun render(element: TreeElement, indent: String = ""): String =
        indent + element.presentation.presentableText + "\n" + element.children.joinToString("") { render(it, "$indent  ") }

    fun testStructureViewOutline() {
        configure(outline)
        withStructureView { root ->
            assertEquals(
                """
                shop
                Line
                  sku: str
                  qty: u64
                Status
                  Open
                  Paid
                    at: u64
                  Pair(u64, str)
                Line.price(l: Line): u64
                impl<T> Priced for Line
                  price(x: Line): u64
                MAX: u64
                test "adds up"
                """.trimIndent() + "\n",
                root.children.joinToString("") { render(it) },
            )
            fun checkIcons(element: TreeElement) {
                assertNotNull("No icon for ${element.presentation.presentableText}", element.presentation.getIcon(false))
                element.children.forEach(::checkIcons)
            }
            checkIcons(root)
        }
    }

    // --- breadcrumbs and icons --------------------------------------------

    fun testBreadcrumbs() {
        configure(outline.replace("fn price(x: Line) -> u64 { 1 }", "fn price(x: Line) -> u64 { <caret>1 }"))
        assertEquals(
            listOf("impl<T> Priced for Line", "price()"),
            myFixture.breadcrumbsAtCaret.map { it.text },
        )
        assertTrue(myFixture.breadcrumbsAtCaret.all { it.icon != null })
        configure("test \"adds up\" { let a = <caret>1 }")
        assertEquals(listOf("test \"adds up\""), myFixture.breadcrumbsAtCaret.map { it.text })
    }

    fun testEveryDeclarationHasAnIcon() {
        configure(outline)
        for (element in namedElements()) assertNotNull("No icon for ${element.text}", element.getIcon(0))
    }

    // --- Go to Class / Symbol ---------------------------------------------

    private fun names(contributor: ChooseByNameContributor): Set<String> = contributor.getNames(project, false).toSet()

    private fun items(contributor: ChooseByNameContributor, name: String): List<NavigationItem> =
        contributor.getItemsByName(name, name, project, false).toList()

    private val classes: GotoClassContributor
        get() = ChooseByNameContributor.CLASS_EP_NAME.extensionList.filterIsInstance<BloodGotoClassContributor>().single()

    private val symbols: GotoClassContributor
        get() = ChooseByNameContributor.SYMBOL_EP_NAME.extensionList.filterIsInstance<BloodGotoSymbolContributor>().single()

    fun testGotoSymbolFindsOperationsOfFileWithOnlyImpls() {
        myFixture.addFileToProject("p.blood", "pub struct P { x: u64 }\npub trait Q { fn show_only_in_impl(p: Self) -> u64 }\n")
        val impls = myFixture.addFileToProject("impls.blood", "impl Q for P { fn show_only_in_impl(p: P) -> u64 { 1 } }\n")
        val found = symbols.getItemsByName("show_only_in_impl", "show_only_in_impl", project, false)
        assertTrue(found.any { (it as BloodNamedElementImpl).containingFile == impls })
    }

    fun testGotoClassFindsTypesOnly() {
        myFixture.addFileToProject("shop.blood", outline)
        assertEquals(setOf("Line", "Status"), names(classes))
        val line = items(classes, "Line").single()
        assertEquals("shop.Line", classes.getQualifiedName(line))
        assertEquals("shop.blood", (line as PsiElement).containingFile.name)
    }

    fun testGotoSymbolFindsDeclarationsAndMembers() {
        myFixture.addFileToProject("shop.blood", outline)
        val found = names(symbols)
        for (name in listOf("Line", "price", "MAX", "sku", "Paid", "at")) assertTrue("$name in $found", name in found)
        for (name in listOf("hidden", "l", "T")) assertFalse("$name in $found", name in found)
        // The companion `Line.price` and the impl operation.
        assertEquals(2, items(symbols, "price").size)
        assertTrue(items(symbols, "price").all { it is BloodNamedElementImpl })
        assertEquals("shop.Line.qty", symbols.getQualifiedName(items(symbols, "qty").single()))
        assertEmpty(items(symbols, "missing"))
    }

    fun testGotoSymbolInDumbMode() {
        myFixture.addFileToProject("shop.blood", outline)
        assertTrue("Line" in names(classes))
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertEquals(1, items(classes, "Line").size)
        }
    }
}
