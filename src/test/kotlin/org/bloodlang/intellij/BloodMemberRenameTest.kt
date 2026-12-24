// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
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
 * Find Usages / Rename coverage for member declarations (struct fields, enum
 * variants, trait/service/layer operations), companions and qualified layers.
 *
 * Some tests exercise receiver and member reference resolution and depend on
 * the resolver/semantic inference track; they are marked as integration tests
 * in their names and verify reference-based rename once those references resolve.
 */
class BloodMemberRenameTest : BloodLightTestCase() {

    private fun referenceExprs(element: PsiElement): List<BloodReferenceExprImpl> =
        ReadAction.compute<List<BloodReferenceExprImpl>, RuntimeException> {
            ReferencesSearch.search(element, GlobalSearchScope.projectScope(project))
                .findAll()
                .mapNotNull { it.element as? BloodReferenceExprImpl }
        }

    // ------------------------------------------------------------------
    // Declaration-level member metadata / rename
    // ------------------------------------------------------------------

    fun testMemberDeclarationsAreNamedAndOfferedForFindUsagesAndRename() {
        configure(
            """
            struct Line { qty: u64 }
            enum Status { Open, Paid { at: u64 } }
            trait Priced { fn price(x: Self) -> u64; }
            service Greeter { fn greet(name: str) -> str; }
            layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            """.trimIndent(),
        )
        val elements = namedElements(myFixture.file)
        val field = elements.single { it.kind === T.FIELD_DECL && it.name == "qty" }
        val variant = elements.first { it.kind === T.VARIANT_DECL && it.name == "Open" }
        val variantField = elements.single { it.kind === T.FIELD_DECL && it.name == "at" }
        val traitOp = elements.single { it.kind === T.OP_DECL && it.memberOwnerKind === T.TRAIT_DECL }
        val serviceOp = elements.single { it.kind === T.OP_DECL && it.memberOwnerKind === T.SERVICE_DECL }
        val layerOp = elements.single { it.kind === T.OP_DECL && it.memberOwnerKind === T.LAYER_DECL }

        for (member in listOf(field, variant, variantField, traitOp, serviceOp, layerOp)) {
            assertTrue("${member.qualifiedMemberName} must be a named element", member.nameIdentifier != null)
            assertTrue("${member.qualifiedMemberName} is a member", member.isMemberDeclaration)
            assertFalse("${member.qualifiedMemberName} is not a local binding", member.isLocalBinding)
        }
        assertTrue(field.isField)
        assertTrue(variant.isVariant)
        assertTrue(traitOp.isOperation)
        assertEquals("Line.qty", field.qualifiedMemberName)
        assertEquals("Status.Paid.at", variantField.qualifiedMemberName)
        assertEquals("Priced.price", traitOp.qualifiedMemberName)
        assertEquals("Greeter.greet", serviceOp.qualifiedMemberName)
        assertEquals("Greeter.Plain.greet", layerOp.qualifiedMemberName)

        val support = BloodRefactoringSupportProvider()
        val findUsages = BloodFindUsagesProvider()
        val processor = BloodRenamePsiElementProcessor()
        for (member in listOf(field, variant, traitOp, serviceOp, layerOp)) {
            assertTrue(support.isMemberInplaceRenameAvailable(member, null))
            assertTrue(findUsages.canFindUsagesFor(member))
            assertTrue(processor.canProcessElement(member))
            member.checkSetName("renamed_${member.name}")
        }
        assertEquals("field", findUsages.getType(field))
        assertEquals("enum variant", findUsages.getType(variant))
        assertEquals("operation", findUsages.getType(traitOp))
        assertEquals("qty", findUsages.getDescriptiveName(field))
    }

    fun testRawFieldVariantAndOperationDeclarationsRename() {
        configure(
            """
            struct Line { r#type: u64 }
            enum Kind { r#type, Other }
            trait Shape { fn r#type() -> u64; }
            """.trimIndent(),
        )
        val elements = namedElements(myFixture.file)
        val field = elements.single { it.kind === T.FIELD_DECL && it.name == "type" }
        val variant = elements.single { it.kind === T.VARIANT_DECL && it.name == "type" }
        val op = elements.single { it.kind === T.OP_DECL && it.name == "type" }
        for (element in listOf(field, variant, op)) {
            assertEquals("r#type", element.nameIdentifier?.text)
            assertEquals("type", element.semanticName)
        }

        myFixture.renameElement(field, "kind")
        myFixture.renameElement(variant, "KindKind")
        myFixture.renameElement(op, "shape_kind")
        myFixture.checkResult(
            """
            struct Line { kind: u64 }
            enum Kind { KindKind, Other }
            trait Shape { fn shape_kind() -> u64; }
            """.trimIndent(),
        )
    }

    fun testFieldDeclarationRenameAtCaretUpdatesDeclaration() {
        configure(
            """
            struct Line { <caret>qty: u64 }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("amount")
        myFixture.checkResult(
            """
            struct Line { amount: u64 }
            """.trimIndent(),
        )
    }

    fun testVariantDeclarationRenameAtCaretUpdatesDeclaration() {
        configure(
            """
            enum Status { Open, <caret>Paid { at: u64 } }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("Settled")
        myFixture.checkResult(
            """
            enum Status { Open, Settled { at: u64 } }
            """.trimIndent(),
        )
    }

    fun testOperationDeclarationRenameAtCaretUpdatesDeclaration() {
        configure(
            """
            trait Priced { fn <caret>price(x: Self) -> u64; }
            """.trimIndent(),
        )
        myFixture.renameElementAtCaret("cost")
        myFixture.checkResult(
            """
            trait Priced { fn cost(x: Self) -> u64; }
            """.trimIndent(),
        )
    }

    fun testTraitServiceLayerAndImplOperationDeclarationsAreNamed() {
        val file = configure(
            """
            trait Priced { fn price(x: Self) -> u64; }
            service Greeter { fn greet(name: str) -> str; }
            layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            struct Line { qty: u64 }
            impl Priced for Line {
                fn price(x: Line) -> u64 { x.qty }
            }
            """.trimIndent(),
        )
        assertNoErrors(file)
        val ops = namedElements(file).filter { it.kind === T.OP_DECL }
        assertEquals(4, ops.size)
        assertEquals(
            setOf(T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL, T.IMPL_DECL),
            ops.mapNotNull { it.memberOwnerKind }.toSet(),
        )
        assertTrue(ops.all { it.returnTypeText != null })
        assertTrue(ops.any { it.memberOwnerKind === T.IMPL_DECL && it.returnTypeText == "u64" })
    }

    // ------------------------------------------------------------------
    // Companions and qualified layers (qualified references)
    // ------------------------------------------------------------------

    fun testCompanionQualifiedFindUsagesAndRename() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = Line.price(l)
                Line.price(l) + a
            }
            """.trimIndent(),
        )
        val companion = namedElements(myFixture.file).single { it.kind === T.FN_DECL && it.name == "price" }
        assertTrue(companion.isCompanion)
        assertEquals(2, myFixture.findUsages(companion).size)
        assertEquals(2, referenceExprs(companion).size)

        myFixture.renameElement(companion, "cost")
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn Line.cost(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = Line.cost(l)
                Line.cost(l) + a
            }
            """.trimIndent(),
        )
    }

    fun testQualifiedLayerFindUsagesAndRenameFromReference() {
        configure(
            """
            service Greeter default Greeter.Plain { fn greet(name: str) -> str; }
            layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            bundle Quiet = { Greeter.Plain }
            fn run() -> Greeter {
                Greeter.<caret>Plain
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("Plain")
        assertEquals(T.LAYER_DECL, target.kind)
        assertTrue(target.isCompanion)
        assertEquals(3, myFixture.findUsages(target).size)

        myFixture.renameElementAtCaret("Fast")
        myFixture.checkResult(
            """
            service Greeter default Greeter.Fast { fn greet(name: str) -> str; }
            layer Greeter.Fast: Greeter { fn greet(name: str) -> str { "hi" } }
            bundle Quiet = { Greeter.Fast }
            fn run() -> Greeter {
                Greeter.Fast
            }
            """.trimIndent(),
        )
    }

    // ------------------------------------------------------------------
    // Member / companion reference resolution and rename
    // (integration with the resolver/semantic inference track)
    // ------------------------------------------------------------------

    fun testFieldMemberReferenceResolvesAndRenamesIntegration() {
        configure(
            """
            struct Line { qty: u64 }
            fn total(l: Line) -> u64 {
                let a = l.qty
                l.<caret>qty + a
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected field qty to resolve, got ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl && target.kind === T.FIELD_DECL && target.name == "qty",
        )
        val field = target as BloodNamedElementImpl
        assertEquals(2, myFixture.findUsages(field).size)

        myFixture.renameElementAtCaret("amount")
        myFixture.checkResult(
            """
            struct Line { amount: u64 }
            fn total(l: Line) -> u64 {
                let a = l.amount
                l.amount + a
            }
            """.trimIndent(),
        )
    }

    fun testFieldRenameAcrossFilesIntegration() {
        val declFile = myFixture.addFileToProject(
            "geo.blood",
            "namespace geo\npub struct Line { qty: u64 }\n",
        )
        configure(
            """
            namespace geo
            fn total(l: Line) -> u64 {
                l.<caret>qty + l.qty
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected cross-file field qty to resolve",
            target is BloodNamedElementImpl && target.kind === T.FIELD_DECL && target.name == "qty",
        )
        val field = target as BloodNamedElementImpl
        assertEquals("geo.blood", field.containingFile.name)
        assertEquals(2, myFixture.findUsages(field).size)

        myFixture.renameElementAtCaret("amount")
        assertTrue(
            "Expected the cross-file declaration to be renamed, got: ${declFile.text}",
            declFile.text.contains("pub struct Line { amount: u64 }"),
        )
        assertTrue(myFixture.file.text.contains("l.amount + l.amount"))
    }

    fun testEnumVariantReferenceResolvesAndRenamesIntegration() {
        configure(
            """
            enum Status { Open, Paid { at: u64 } }
            fn f() -> Status {
                Status.<caret>Open
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected variant Open to resolve, got ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl && target.kind === T.VARIANT_DECL && target.name == "Open",
        )
        val variant = target as BloodNamedElementImpl
        assertEquals(1, myFixture.findUsages(variant).size)

        myFixture.renameElementAtCaret("Closed")
        myFixture.checkResult(
            """
            enum Status { Closed, Paid { at: u64 } }
            fn f() -> Status {
                Status.Closed
            }
            """.trimIndent(),
        )
    }

    fun testTraitOperationReferenceResolvesAndRenamesIntegration() {
        configure(
            """
            trait Priced { fn price(x: Self) -> u64; }
            fn call(x: Priced) -> u64 {
                Priced.<caret>price(x)
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected trait operation price to resolve",
            target is BloodNamedElementImpl && target.kind === T.OP_DECL &&
                target.memberOwnerKind === T.TRAIT_DECL && target.name == "price",
        )
        val op = target as BloodNamedElementImpl
        assertEquals(1, myFixture.findUsages(op).size)

        myFixture.renameElementAtCaret("cost")
        myFixture.checkResult(
            """
            trait Priced { fn cost(x: Self) -> u64; }
            fn call(x: Priced) -> u64 {
                Priced.cost(x)
            }
            """.trimIndent(),
        )
    }

    fun testServiceOperationReferenceResolvesAndRenamesIntegration() {
        configure(
            """
            service Greeter { fn greet(name: str) -> str; }
            fn call(g: Greeter) -> str {
                Greeter.<caret>greet("x")
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected service operation greet to resolve",
            target is BloodNamedElementImpl && target.kind === T.OP_DECL &&
                target.memberOwnerKind === T.SERVICE_DECL && target.name == "greet",
        )
        val op = target as BloodNamedElementImpl
        assertEquals(1, myFixture.findUsages(op).size)

        myFixture.renameElementAtCaret("hello")
        myFixture.checkResult(
            """
            service Greeter { fn hello(name: str) -> str; }
            fn call(g: Greeter) -> str {
                Greeter.hello("x")
            }
            """.trimIndent(),
        )
    }

    fun testLayerOperationReferenceResolvesAndRenamesIntegration() {
        configure(
            """
            service Greeter { fn greet(name: str) -> str; }
            layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            fn call() -> str {
                Greeter.Plain.<caret>greet("x")
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected layer operation greet to resolve to the layer's operation",
            target is BloodNamedElementImpl && target.kind === T.OP_DECL &&
                target.memberOwnerKind === T.LAYER_DECL && target.name == "greet",
        )
        val op = target as BloodNamedElementImpl
        assertEquals(1, myFixture.findUsages(op).size)

        myFixture.renameElementAtCaret("hello")
        myFixture.checkResult(
            """
            service Greeter { fn hello(name: str) -> str; }
            layer Greeter.Plain: Greeter { fn hello(name: str) -> str { "hi" } }
            fn call() -> str {
                Greeter.Plain.hello("x")
            }
            """.trimIndent(),
        )
    }

    fun testCompanionValueReceiverAndQualifiedRenameTogetherIntegration() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = Line.price(l)
                l.<caret>price() + a
            }
            """.trimIndent(),
        )
        val target = resolveAtCaret()
        assertTrue(
            "Expected value-receiver call to resolve to companion Line.price",
            target is BloodNamedElementImpl && target.kind === T.FN_DECL &&
                target.name == "price" && target.isCompanion,
        )
        val companion = target as BloodNamedElementImpl
        assertEquals(2, myFixture.findUsages(companion).size)

        myFixture.renameElementAtCaret("cost")
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn Line.cost(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = Line.cost(l)
                l.cost() + a
            }
            """.trimIndent(),
        )
    }
}
