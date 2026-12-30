// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.findusages.BloodFindUsagesProvider
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.BloodRefactoringSupportProvider
import org.bloodlang.intellij.refactoring.BloodRenamePsiElementProcessor

/**
 * Find Usages and Rename tests for the supported Blood declarations and binders.
 */
class BloodFindUsagesRenameTest : BloodLightTestCase() {

    /** All [BloodReferenceExprImpl] references found by ReferencesSearch for [element]. */
    private fun referenceExprs(element: PsiElement): List<BloodReferenceExprImpl> =
        ReadAction.compute<List<BloodReferenceExprImpl>, RuntimeException> {
            ReferencesSearch.search(element, GlobalSearchScope.projectScope(project))
                .findAll()
                .mapNotNull { it.element as? BloodReferenceExprImpl }
        }

    // ------------------------------------------------------------------
    // Find Usages
    // ------------------------------------------------------------------

    fun testFindUsagesOfTopLevelFunction() {
        configure(
            """
            fn add(a: u64, b: u64) -> u64 { a + b }
            fn twice(x: u64) -> u64 { add(x, x) }
            test "adds" {
                assert add(1, 2) == 3
            }
            """.trimIndent(),
        )
        val add = namedElementsByName("add").single()
        val usages = myFixture.findUsages(add)
        assertEquals("Expected two call sites of `add`", 2, usages.size)
    }

    fun testFindUsagesOfLayerState() {
        configure("layer L: S {\n fn a() -> u64 { n }\n let n: u64 = 1\n defer close(n)\n fn b(n: u64) -> u64 { n }\n fn c() -> u64 { n + n }\n}")
        val state = namedElementsByName("n").first { it.kind === T.BINDER }
        assertEquals(4, referenceExprs(state).size)
    }

    fun testFindUsagesAcrossFiles() {
        myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn add(a: u64, b: u64) -> u64 { a + b }\n",
        )
        myFixture.addFileToProject(
            "shop/use1.blood",
            "namespace shop\npub fn one() -> u64 { add(1, 2) }\n",
        )
        configure(
            """
            namespace shop
            fn two() -> u64 { <caret>add(3, 4) }
            """.trimIndent(),
        )
        val target = assertResolvesToName("add")
        val usages = myFixture.findUsages(target)
        assertEquals("Expected call sites in use1.blood and the current file", 2, usages.size)
        val fileNames = usages.mapNotNull { it.file?.name }.toSet()
        assertTrue("Expected usage in use1.blood, got $fileNames", fileNames.contains("use1.blood"))
        assertTrue("Expected usage in the current file, got $fileNames", fileNames.contains(myFixture.file.name))
    }

    fun testFindUsagesOfRawTopLevelFunctionAcrossFiles() {
        myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn r#type(x: u64) -> u64 { x }\n",
        )
        myFixture.addFileToProject(
            "shop/use1.blood",
            "namespace shop\npub fn one() -> u64 { r#type(1) }\n",
        )
        configure(
            """
            namespace shop
            pub fn two() -> u64 { <caret>r#type(2) }
            """.trimIndent(),
        )
        val target = assertResolvesToName("type")
        assertEquals(T.FN_DECL, target.kind)
        assertTrue(target.isTopLevelKind)
        assertEquals("r#type", target.nameIdentifier?.text)

        val usages = myFixture.findUsages(target)
        assertEquals("Expected call sites in use1.blood and the current file", 2, usages.size)
        val fileNames = usages.mapNotNull { it.file?.name }.toSet()
        assertEquals(setOf("use1.blood", myFixture.file.name), fileNames)
        for (usage in usages) {
            val file = usage.file
            assertNotNull("Expected a usage file", file)
            val offset = usage.navigationOffset
            assertEquals(
                "Usage in ${file!!.name} must point at the raw identifier",
                "r#type",
                file.text.substring(offset, offset + "r#type".length),
            )
        }
    }

    fun testFindUsagesOfLocalRespectsShadowing() {
        configure(
            """
            fn f(x: u64) -> u64 {
                let y = x + x
                let z = {
                    let x = 1
                    x + x
                }
                y + x + z
            }
            """.trimIndent(),
        )
        val elements = namedElements(myFixture.file)

        val param = elements.single { it.kind === T.PARAM && it.name == "x" }
        val paramUsages = myFixture.findUsages(param)
        assertEquals("Parameter x is used twice in `let y` and once at the end", 3, paramUsages.size)

        val innerLet = elements.single { it.kind === T.BINDER && it.name == "x" }
        val innerUsages = myFixture.findUsages(innerLet)
        assertEquals("Inner let x is used twice in its block", 2, innerUsages.size)
        val innerBlockStart = myFixture.file.text.indexOf("let x = 1")
        val innerRefs = referenceExprs(innerLet)
        assertEquals(2, innerRefs.size)
        assertTrue(
            "Inner let usages must be inside the nested block",
            innerRefs.all { it.textRange.startOffset > innerBlockStart },
        )
        val paramRefs = referenceExprs(param)
        assertEquals(3, paramRefs.size)
        val afterInnerBlock = myFixture.file.text.indexOf("y + x + z")
        assertEquals(
            "Two parameter usages precede the nested block",
            2,
            paramRefs.count { it.textRange.startOffset < innerBlockStart },
        )
        assertEquals(
            "One parameter usage follows the nested block",
            1,
            paramRefs.count { it.textRange.startOffset > afterInnerBlock },
        )
    }

    fun testFindUsagesOfParameterIgnoresSameNamedMemberAccess() {
        configure(
            """
            struct Line { qty: u64 }
            fn f(qty: u64, l: Line) -> u64 {
                l.qty + qty
            }
            """.trimIndent(),
        )
        val param = namedElements(myFixture.file).single { it.kind === T.PARAM && it.name == "qty" }
        val usages = myFixture.findUsages(param)
        assertEquals("Only the bare `qty` is a usage, not `l.qty`", 1, usages.size)
        val refs = referenceExprs(param)
        assertEquals(1, refs.size)
        val ref = refs.single()
        assertEquals("qty", ref.text)
        assertTrue(
            "The usage must be the bare `qty` at the end, not the member access `l.qty`",
            ref.textRange.startOffset > myFixture.file.text.indexOf("l.qty") + 4,
        )
    }

    fun testFindUsagesOfPatternBinder() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(v) => v + v,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        val binder = namedElements(myFixture.file).single { it.kind === T.BINDER && it.name == "v" }
        val usages = myFixture.findUsages(binder)
        assertEquals("Arm binder v is used twice in its arm body", 2, usages.size)
    }

    // ------------------------------------------------------------------
    // Rename
    // ------------------------------------------------------------------

    fun testRenameTopLevelFunctionFromReference() {
        configure(
            "fn add(a: u64, b: u64) -> u64 { a + b }\n" +
                "fn twice(x: u64) -> u64 {\n" +
                "    <caret>add(x, x)\n" +
                "}\n",
        )
        myFixture.renameElementAtCaret("sum")
        myFixture.checkResult(
            "fn sum(a: u64, b: u64) -> u64 { a + b }\n" +
                "fn twice(x: u64) -> u64 {\n" +
                "    sum(x, x)\n" +
                "}\n",
        )
    }

    fun testRenameTopLevelFunctionFromDeclaration() {
        configure(
            "fn ad<caret>d(a: u64, b: u64) -> u64 { a + b }\n" +
                "fn twice(x: u64) -> u64 { add(x, x) }\n",
        )
        myFixture.renameElementAtCaret("sum")
        myFixture.checkResult(
            "fn sum(a: u64, b: u64) -> u64 { a + b }\n" +
                "fn twice(x: u64) -> u64 { sum(x, x) }\n",
        )
    }

    fun testRenameLocalRespectsShadowingAndRhsRule() {
        configure(
            """
            fn f() -> u64 {
                let x = 1
                let x = <caret>x + 1
                x
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("base")
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let base = 1
                let x = base + 1
                x
            }
            """.trimIndent(),
        )
    }

    fun testRenameParameterDoesNotRenameShadowingLet() {
        configure(
            """
            fn f(x: u64) -> u64 {
                let y = <caret>x
                let x = 2
                y + x
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("first")
        myFixture.checkResult(
            """
            fn f(first: u64) -> u64 {
                let y = first
                let x = 2
                y + x
            }
            """.trimIndent(),
        )
    }

    fun testRenamePatternBinder() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(v) => <caret>v + v,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("value")
        myFixture.checkResult(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(value) => value + value,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
    }

    fun testRenameStructUpdatesTypesLiteralsAndCompanionOwner() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f() -> u64 {
                let l = <caret>Line { qty: 2 }
                let l2: Line = l
                Line.total(l2)
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("Item")
        myFixture.checkResult(
            """
            struct Item { qty: u64 }
            fn Item.total(l: Item) -> u64 { l.qty * 3 }
            fn f() -> u64 {
                let l = Item { qty: 2 }
                let l2: Item = l
                Item.total(l2)
            }
            """.trimIndent(),
        )
    }

    fun testRenameConstDoesNotTouchMemberFieldsOrLabels() {
        configure(
            """
            struct Line { qty: u64 }
            const qty: u64 = 7
            fn f(l: Line) -> u64 {
                let local = Line { qty: <caret>qty }
                l.qty + local.qty + qty
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("amount")
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            const amount: u64 = 7
            fn f(l: Line) -> u64 {
                let local = Line { qty: amount }
                l.qty + local.qty + amount
            }
            """.trimIndent(),
        )
    }

    fun testRenameAcrossFiles() {
        val mathFile = myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn add(a: u64, b: u64) -> u64 { a + b }\n",
        )
        configure(
            """
            namespace shop
            pub fn twice(x: u64) -> u64 {
                <caret>add(x, x)
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("sum")
        assertTrue(
            "Expected the declaration in math.blood to be renamed, got: ${mathFile.text}",
            mathFile.text.contains("pub fn sum(a: u64, b: u64) -> u64 { a + b }"),
        )
        assertTrue(myFixture.file.text.contains("sum(x, x)"))
        assertFalse(mathFile.text.contains("fn add"))
    }

    fun testRenameRawTopLevelFunctionAcrossFilesToPlainName() {
        val mathFile = myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn r#type(x: u64) -> u64 { x }\n",
        )
        configure(
            """
            namespace shop
            pub fn one() -> u64 {
                <caret>r#type(1)
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("add")
        assertTrue(
            "Expected the raw declaration in math.blood to be renamed, got: ${mathFile.text}",
            mathFile.text.contains("pub fn add(x: u64) -> u64 { x }"),
        )
        assertFalse("No raw declaration should remain", mathFile.text.contains("r#"))
        assertTrue(myFixture.file.text.contains("add(1)"))
        assertFalse("No stale raw reference should remain", myFixture.file.text.contains("r#"))
    }

    fun testRenameRawTopLevelFunctionToAnotherRawIdentifier() {
        val userFile = myFixture.addFileToProject(
            "shop/use1.blood",
            "namespace shop\npub fn one() -> u64 { r#type(1) }\n",
        )
        configure(
            """
            namespace shop
            pub fn r#ty<caret>pe(x: u64) -> u64 { x }
            """.trimIndent(),
        )
        val declaration = namedElementAtCaret()
        assertNotNull("Expected the raw function declaration at the caret", declaration)
        assertEquals("type", declaration!!.name)
        assertEquals("r#type", declaration.nameIdentifier?.text)
        assertEquals(T.FN_DECL, declaration.kind)

        myFixture.renameElementAtCaret("r#kind")
        assertEquals(
            "namespace shop\npub fn r#kind(x: u64) -> u64 { x }",
            myFixture.file.text,
        )
        assertTrue(
            "Expected the cross-file call site to become r#kind, got: ${userFile.text}",
            userFile.text.contains("r#kind(1)"),
        )
        assertFalse("No stale r#type reference should remain", userFile.text.contains("r#type"))

        val renamed = namedElements(myFixture.file).single { it.kind === T.FN_DECL }
        assertEquals("kind", renamed.name)
        assertEquals("r#kind", renamed.nameIdentifier?.text)
        val usages = myFixture.findUsages(renamed)
        assertEquals("The raw call site must still be found after renaming", 1, usages.size)
        assertEquals("use1.blood", usages.single().file?.name)
    }

    fun testRenameRawIdentifierBinder() {
        configure(
            """
            fn f() -> u64 {
                let r#<caret>type = 1
                r#type + r#type
            }
            """.trimIndent(),
        )
        val binder = namedElementAtCaret()
        assertNotNull("Expected a named binder at the caret", binder)
        assertEquals("type", binder!!.name)
        assertEquals("r#type", binder.nameIdentifier?.text)
        assertEquals(T.BINDER, binder.kind)

        val usages = myFixture.findUsages(binder)
        assertEquals("r#type is used twice", 2, usages.size)

        myFixture.renameElementAtCaret("kind")
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let kind = 1
                kind + kind
            }
            """.trimIndent(),
        )
    }

    fun testRenameToRawIdentifier() {
        configure(
            """
            fn f() -> u64 {
                let value = 1
                <caret>value
            }
            """.trimIndent(),
        )
        // Renaming to a raw identifier is allowed and writes the r# spelling everywhere.
        myFixture.renameElementAtCaret("r#type")
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let r#type = 1
                r#type
            }
            """.trimIndent(),
        )
        // Keyword rejection itself is enforced by BloodNamesValidator in the rename
        // dialog and is covered by BloodNamesValidatorTest.
    }

    // ------------------------------------------------------------------
    // Companion and qualified-layer declarations
    // ------------------------------------------------------------------

    fun testCompanionQualifiedNavigationStillResolves() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.<caret>price(l)
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("price")
        assertEquals(T.FN_DECL, target.kind)
        assertTrue("fn Line.price must be recognised as a companion", target.isCompanion)
        assertEquals(listOf("Line"), target.ownerSegments)
    }

    fun testCompanionIsOfferedForRenameAndFindUsages() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn helper(x: u64) -> u64 { x }
            fn f(l: Line) -> u64 {
                Line.price(l)
            }
            """.trimIndent(),
        )
        val elements = namedElements(myFixture.file)
        val companion = elements.single { it.kind === T.FN_DECL && it.name == "price" }
        val freeFunction = elements.single { it.kind === T.FN_DECL && it.name == "helper" }
        val parameter = elements.first { it.kind === T.PARAM && it.name == "l" }
        assertTrue(companion.isCompanion)
        assertTrue(companion.isTopLevelKind)
        assertEquals(listOf("Line"), companion.ownerSegments)
        assertFalse(freeFunction.isCompanion)
        assertTrue(freeFunction.ownerSegments.isEmpty())

        val support = BloodRefactoringSupportProvider()
        assertTrue(
            "In-place rename must be offered for companions",
            support.isMemberInplaceRenameAvailable(companion, null),
        )
        assertTrue(
            "In-place rename must still be offered for free functions",
            support.isMemberInplaceRenameAvailable(freeFunction, null),
        )
        assertTrue(
            "In-place rename must still be offered for locals",
            support.isMemberInplaceRenameAvailable(parameter, null),
        )

        val findUsagesProvider = BloodFindUsagesProvider()
        assertTrue(
            "Find Usages must offer companions",
            findUsagesProvider.canFindUsagesFor(companion),
        )
        assertTrue(findUsagesProvider.canFindUsagesFor(freeFunction))
        assertEquals("function", findUsagesProvider.getType(companion))

        val processor = BloodRenamePsiElementProcessor()
        assertTrue("The Blood processor must claim companions", processor.canProcessElement(companion))
        assertTrue(processor.canProcessElement(freeFunction))
        assertSame(
            "The rename dialog must process companions like other declarations",
            companion,
            processor.substituteElementToRename(companion, null),
        )
        assertSame(freeFunction, processor.substituteElementToRename(freeFunction, null))

        companion.checkSetName("cost")
    }

    fun testCompanionRenameAtCaretRenamesDeclarationAndQualifiedReferences() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.<caret>price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.price(l)
            }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("cost")
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn Line.cost(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.cost(l)
            }
            """.trimIndent(),
        )
    }

    fun testCompanionFindUsagesFindsQualifiedReference() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.price(l)
            }
            """.trimIndent(),
        )
        val companion = namedElements(myFixture.file).single { it.kind === T.FN_DECL && it.name == "price" }
        val usages = myFixture.findUsages(companion)
        assertEquals("Expected the qualified companion call site", 1, usages.size)
        val refs = referenceExprs(companion)
        assertEquals(1, refs.size)
        assertEquals("price", refs.single().text)
    }

    fun testQualifiedLayerFindUsagesAndRename() {
        configure(
            """
            namespace effects
            pub service Greeter default Greeter.Plain {
                fn greet(name: str) -> str;
            }
            pub layer Greeter.<caret>Plain: Greeter {
                fn greet(name: str) -> str { "hi" }
            }
            pub bundle Quiet = { Greeter.Plain }
            fn run() -> Greeter {
                Greeter.Plain
            }
            """.trimIndent(),
        )
        val layer = namedElements(myFixture.file).single { it.kind === T.LAYER_DECL }
        assertEquals("Plain", layer.name)
        assertTrue(layer.isCompanion)
        val usages = myFixture.findUsages(layer)
        assertEquals("Expected service default, bundle and expression references to the layer", 3, usages.size)

        myFixture.renameElementAtCaret("Fast")
        myFixture.checkResult(
            """
            namespace effects
            pub service Greeter default Greeter.Fast {
                fn greet(name: str) -> str;
            }
            pub layer Greeter.Fast: Greeter {
                fn greet(name: str) -> str { "hi" }
            }
            pub bundle Quiet = { Greeter.Fast }
            fn run() -> Greeter {
                Greeter.Fast
            }
            """.trimIndent(),
        )
    }

    // ------------------------------------------------------------------
    // Named argument labels
    // ------------------------------------------------------------------

    fun testRenameLocalDoesNotTouchNamedArgumentLabel() {
        configure(
            """
            fn connect(max_concurrency: u64) -> u64 { max_concurrency }
            fn f() -> u64 {
                let max_concurrency = 2
                connect(max_concurrency: <caret>max_concurrency)
            }
            """.trimIndent(),
        )
        val local = namedElements(myFixture.file).single {
            it.kind === T.BINDER && it.name == "max_concurrency"
        }
        val usages = myFixture.findUsages(local)
        assertEquals("Only the argument value is a usage, not the named-argument label", 1, usages.size)
        assertEquals("max_concurrency", usages.single().element?.text)

        myFixture.renameElementAtCaret("workers")
        myFixture.checkResult(
            """
            fn connect(max_concurrency: u64) -> u64 { max_concurrency }
            fn f() -> u64 {
                let workers = 2
                connect(max_concurrency: workers)
            }
            """.trimIndent(),
        )
    }
}
