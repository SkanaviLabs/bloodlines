// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel

/**
 * Go-to-declaration tests: lexical scoping, shadowing, the let-RHS rule,
 * top-level declarations, companions, qualified names and cross-file lookup.
 */
class BloodResolutionTest : BloodLightTestCase() {

    private fun indexOf(snippet: String, plus: Int = 0): Int {
        val idx = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found in test file: $snippet", idx >= 0)
        return idx + plus
    }

    private fun assertResolvesAt(name: String, nameOffset: Int, kind: IElementType? = null): BloodNamedElementImpl {
        val target = resolveAtCaret()
        assertNotNull("Expected reference at caret to resolve", target)
        assertTrue("Expected BloodNamedElementImpl but was ${target?.javaClass?.simpleName}", target is BloodNamedElementImpl)
        val named = target as BloodNamedElementImpl
        assertEquals("Resolved declaration name", name, named.name)
        assertEquals("Resolved declaration offset", nameOffset, named.textOffset)
        if (kind != null) assertEquals("Resolved declaration kind", kind, named.kind)
        return named
    }

    // ------------------------------------------------------------------
    // Top-level declarations (same file)
    // ------------------------------------------------------------------

    fun testFunctionCallResolvesToDeclaration() {
        configure(
            """
            fn add(a: u64, b: u64) -> u64 { a + b }
            fn twice(x: u64) -> u64 {
                <caret>add(x, x)
            }
            """.trimIndent(),
        )
        assertResolvesAt("add", indexOf("fn add") + 3, T.FN_DECL)
    }

    fun testTypeReferenceResolvesToStruct() {
        configure(
            """
            pub struct Line { qty: u64 }
            fn f(l: <caret>Line) -> u64 { 0 }
            """.trimIndent(),
        )
        assertResolvesAt("Line", indexOf("struct Line") + 7, T.STRUCT_DECL)
    }

    fun testConstReferenceResolves() {
        configure(
            """
            const LIMIT: u64 = 10
            fn f() -> u64 { <caret>LIMIT }
            """.trimIndent(),
        )
        assertResolvesAt("LIMIT", indexOf("const LIMIT") + 6, T.CONST_DECL)
    }

    fun testTypeAliasReferenceResolves() {
        configure(
            """
            type Percent = u64 where self <= 100
            fn f(p: <caret>Percent) -> u64 { 0 }
            """.trimIndent(),
        )
        assertResolvesAt("Percent", indexOf("type Percent") + 5, T.TYPE_ALIAS_DECL)
    }

    fun testTraitReferenceInImplResolves() {
        configure(
            """
            pub trait Priced { fn price(x: Self) -> u64; }
            pub struct Line { qty: u64 }
            impl <caret>Priced for Line {
                fn price(x: Line) -> u64 { x.qty }
            }
            """.trimIndent(),
        )
        assertResolvesAt("Priced", indexOf("trait Priced") + 6, T.TRAIT_DECL)
    }

    fun testServiceDefaultLayerResolvesToLayerDeclaration() {
        configure(
            """
            pub service Greeter default Greeter.<caret>Plain {
                fn greet(name: str) -> str;
            }
            pub layer Greeter.Plain: Greeter {
                fn greet(name: str) -> str { "hi" }
            }
            """.trimIndent(),
        )
        assertResolvesAt("Plain", indexOf("layer Greeter.Plain") + 14, T.LAYER_DECL)
    }

    fun testBundleMemberResolvesToLayer() {
        configure(
            """
            pub service Greeter default Greeter.Plain { fn greet(name: str) -> str; }
            pub layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            pub bundle Quiet = { Greeter.<caret>Plain }
            """.trimIndent(),
        )
        assertResolvesAt("Plain", indexOf("layer Greeter.Plain") + 14, T.LAYER_DECL)
    }

    fun testBundleReferenceResolvesToBundle() {
        configure(
            """
            pub bundle Quiet = { Greeter.Plain }
            fn f() {
                let q = <caret>Quiet
            }
            """.trimIndent(),
        )
        assertResolvesAt("Quiet", indexOf("bundle Quiet") + 7, T.BUNDLE_DECL)
    }

    // ------------------------------------------------------------------
    // Parameters, type parameters, let binders
    // ------------------------------------------------------------------

    fun testParameterResolves() {
        configure(
            """
            fn add(a: u64, b: u64) -> u64 { a + <caret>b }
            """.trimIndent(),
        )
        assertResolvesAt("b", indexOf("b: u64") + 0, T.PARAM)
    }

    fun testTypeParameterResolves() {
        configure(
            """
            fn first<T>(x: T) -> <caret>T { x }
            """.trimIndent(),
        )
        assertResolvesAt("T", indexOf("fn first<T>") + 9, T.TYPE_PARAM)
    }

    fun testLetBinderResolves() {
        configure(
            """
            fn f() -> u64 {
                let answer = 41
                <caret>answer + 1
            }
            """.trimIndent(),
        )
        assertResolvesAt("answer", indexOf("let answer") + 4, T.BINDER)
    }

    fun testLetRhsResolvesPreviousBinding() {
        val file = configure(
            """
            fn f() -> u64 {
                let x = 1
                let x = <caret>x + 1
                x
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", file.text.indexOf("let x = 1") + 4, T.BINDER)
    }

    fun testLetShadowsPreviousBindingAfterStatement() {
        val file = configure(
            """
            fn f() -> u64 {
                let x = 1
                let x = x + 1
                <caret>x
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", file.text.indexOf("let x = x + 1") + 4, T.BINDER)
    }

    fun testLetInitializerDoesNotSeeNewBinderInNestedBlock() {
        // The `x` in the initializer block must resolve to the parameter, not to
        // the let binder being declared.
        configure(
            """
            fn f(x: u64) -> u64 {
                let x = {
                    <caret>x + 1
                }
                x
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("(x: u64)") + 1, T.PARAM)
    }

    // ------------------------------------------------------------------
    // Nested block shadowing
    // ------------------------------------------------------------------

    fun testNestedBlockLetShadowsParameter() {
        configure(
            """
            fn f(x: u64) -> u64 {
                let y = {
                    let x = 10
                    <caret>x
                }
                x + y
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("let x = 10") + 4, T.BINDER)
    }

    fun testReferenceAfterInnerBlockResolvesParameter() {
        configure(
            """
            fn f(x: u64) -> u64 {
                let y = {
                    let x = 10
                    x
                }
                <caret>x + y
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("(x: u64)") + 1, T.PARAM)
    }

    fun testLetInsideIfBranchShadowsOuterLet() {
        configure(
            """
            fn f() -> u64 {
                let x = 1
                if x > 0 {
                    let x = x + 5
                    <caret>x
                } else {
                    x
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("let x = x + 5") + 4, T.BINDER)
    }

    fun testLetRhsInsideIfBranchSeesOuterLet() {
        configure(
            """
            fn f() -> u64 {
                let x = 1
                if x > 0 {
                    let x = <caret>x + 5
                    x
                } else {
                    x
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("let x = 1") + 4, T.BINDER)
    }

    fun testElseBranchDoesNotSeeThenBranchLet() {
        configure(
            """
            fn f(cond: bool) -> u64 {
                let x = 1
                if cond {
                    let x = 2
                    x
                } else {
                    <caret>x
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("let x = 1") + 4, T.BINDER)
    }

    // ------------------------------------------------------------------
    // for / loop binders
    // ------------------------------------------------------------------

    fun testForBinderIsVisibleInBody() {
        configure(
            """
            fn sum(xs: Vec<u64>) -> u64 {
                let total = 0
                for x in xs {
                    total += <caret>x
                }
                total
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("for x in") + 4, T.BINDER)
    }

    fun testForIterableSeesOuterBindingNotForBinder() {
        configure(
            """
            fn f(x: Vec<u64>) -> u64 {
                let total = 0
                for x in <caret>x {
                    total += 1
                }
                total
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("(x: Vec<u64>)") + 1, T.PARAM)
    }

    fun testForBinderDoesNotLeakAfterLoop() {
        configure(
            """
            fn f(x: u64, xs: Vec<u64>) -> u64 {
                for x in xs {
                    x
                }
                <caret>x
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("(x: u64") + 1, T.PARAM)
    }

    fun testLoopStateBinderResolvesInBody() {
        configure(
            """
            fn sum_to(n: u64) -> u64 {
                loop (i: u64 = 0, acc: u64 = 0) {
                    if i > n { break acc } else { continue(<caret>i + 1, acc + i) }
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("i", indexOf("loop (i: u64") + 6, T.BINDER)
    }

    // ------------------------------------------------------------------
    // Pattern binders: let-else, match, catch, closures, if-is
    // ------------------------------------------------------------------

    fun testLetElsePatternBinderResolvesAfterLet() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                let .Some(v) = o else { return 0 }
                <caret>v
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf(".Some(v) =") + 6, T.BINDER)
    }

    fun testLetElseBinderIsNotVisibleInElseBlock() {
        configure(
            """
            fn f(o: Option<u64>, v: u64) -> u64 {
                let .Some(v) = o else { return <caret>v }
                v
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf("v: u64") + 0, T.PARAM)
    }

    fun testMatchArmBinderResolvesInArmBody() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(v) => <caret>v,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf(".Some(v) =>") + 6, T.BINDER)
    }

    fun testMatchArmBinderDoesNotLeakToOtherArm() {
        configure(
            """
            fn f(o: Option<u64>, v: u64) -> u64 {
                match o {
                    .Some(v) => v,
                    .None => <caret>v,
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf("v: u64") + 0, T.PARAM)
    }

    fun testCatchArmBinderResolves() {
        configure(
            """
            struct TooBig { n: u64 }
            fn f(o: u64) -> u64 {
                try { o } catch { TooBig { n: big } => <caret>big + 1 }
            }
            """.trimIndent(),
        )
        assertResolvesAt("big", indexOf("n: big") + 3, T.BINDER)
    }

    fun testClosureParameterResolvesInBody() {
        configure(
            """
            fn f(xs: Vec<u64>) {
                xs.retain { x => <caret>x % 2 == 0 }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("{ x =>") + 2, T.BINDER)
    }

    fun testNestedClosureShadowing() {
        configure(
            """
            fn f(xs: Vec<u64>) {
                xs.for_each { x =>
                    let ys = xs.filter { x => <caret>x > 0 }
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("{ x => x > 0 }") + 2, T.BINDER)
    }

    fun testOuterClosureParameterStillVisibleInNestedClosure() {
        configure(
            """
            fn f(xs: Vec<u64>) {
                xs.for_each { x =>
                    let ys = xs.filter { y => <caret>x > y }
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf("{ x =>") + 2, T.BINDER)
    }

    fun testIfIsPatternBinderResolvesInConditionAndBranch() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                if o is .Some(v) && <caret>v > 0 { v } else { 0 }
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf(".Some(v) &&") + 6, T.BINDER)
    }

    fun testIfIsPatternBinderDoesNotLeakIntoElse() {
        configure(
            """
            fn f(o: Option<u64>, v: u64) -> u64 {
                if o is .Some(v) { v } else { <caret>v }
            }
            """.trimIndent(),
        )
        assertResolvesAt("v", indexOf("v: u64") + 0, T.PARAM)
    }

    fun testWhileIsPatternBinderResolvesInBody() {
        configure(
            """
            struct Step { done: bool }
            fn f() {
                while make() is .Some(x) {
                    use_it(<caret>x)
                }
            }
            """.trimIndent(),
        )
        assertResolvesAt("x", indexOf(".Some(x)") + 6, T.BINDER)
    }

    // ------------------------------------------------------------------
    // Companions, enum variants, qualified names and conservative members
    // ------------------------------------------------------------------

    fun testCompanionFunctionResolvesThroughTypeName() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.<caret>total(l)
            }
            """.trimIndent(),
        )
        assertResolvesAt("total", indexOf("fn Line.total") + 8, T.FN_DECL)
    }

    fun testCompanionOwnerSegmentInDeclarationResolvesToStruct() {
        val file = configure(
            """
            struct Line { qty: u64 }
            fn <caret>Line.total(l: Line) -> u64 { l.qty * 3 }
            """.trimIndent(),
        )
        val ownerOffset = file.text.indexOf("fn Line.total") + 3
        val target = resolveAt(ownerOffset)
        assertTrue(target is BloodNamedElementImpl)
        assertEquals("Line", (target as BloodNamedElementImpl).name)
        assertEquals(T.STRUCT_DECL, target.kind)
    }

    fun testBareCompanionNameDoesNotResolveWithoutOwner() {
        configure(
            """
            namespace shop
            pub struct Line { qty: u64 }
            pub fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                <caret>total(l)
            }
            """.trimIndent(),
        )
        // `total` is only a companion (`shop.Line.total`), never a free `shop.total`.
        assertUnresolved()
    }

    fun testSameNamedCompanionsOnDifferentTypesDoNotCollide() {
        val file = configure(
            """
            struct A { n: u64 }
            struct B { n: u64 }
            fn A.total(a: A) -> u64 { a.n }
            fn B.total(b: B) -> u64 { b.n + 1 }
            fn f(a: A, b: B) -> u64 {
                A.total(a) + B.total(b)
            }
            """.trimIndent(),
        )
        val aOffset = file.text.indexOf("A.total(a)") + 2
        val aTarget = resolveAt(aOffset)
        assertTrue("Expected A.total to resolve", aTarget is BloodNamedElementImpl)
        assertEquals(T.FN_DECL, (aTarget as BloodNamedElementImpl).kind)
        assertEquals("total", aTarget.name)
        assertEquals(file.text.indexOf("fn A.total") + 5, aTarget.textOffset)

        val bOffset = file.text.indexOf("B.total(b)") + 2
        val bTarget = resolveAt(bOffset)
        assertTrue("Expected B.total to resolve", bTarget is BloodNamedElementImpl)
        assertEquals(T.FN_DECL, (bTarget as BloodNamedElementImpl).kind)
        assertEquals("total", bTarget.name)
        assertEquals(file.text.indexOf("fn B.total") + 5, bTarget.textOffset)
    }

    fun testPrivateFreeTotalWinsOverPublicCompanion() {
        configure(
            """
            namespace shop
            priv fn total() -> u64 { 7 }
            pub struct Line { qty: u64 }
            pub fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                <caret>total() + Line.total(l)
            }
            """.trimIndent(),
        )
        // The private free declaration is in the same file and must not collide
        // with the public companion's former unqualified key.
        assertResolvesAt("total", indexOf("priv fn total") + 8, T.FN_DECL)
    }

    fun testEnumVariantResolvesThroughEnumName() {
        configure(
            """
            enum Shape { Empty, Rect { w: u64, h: u64 } }
            fn f() -> Shape {
                Shape.<caret>Empty
            }
            """.trimIndent(),
        )
        val variantOffset = indexOf("enum Shape { Empty") + "enum Shape { ".length
        val variant = assertResolvesAt("Empty", variantOffset, T.VARIANT_DECL)
        assertTrue("Expected a named variant declaration", variant.isVariant)
        assertEquals("Shape", variant.memberOwnerName)
        assertEquals(T.ENUM_DECL, variant.memberOwnerKind)
        assertEquals("Shape.Empty", variant.qualifiedMemberName)
        assertEquals(listOf("Shape"), variant.memberOwnerPath)
        assertEquals("Empty", variant.nameIdentifier?.text)
    }

    fun testMemberFieldAccessOnLocalResolvesToStructField() {
        configure(
            """
            struct Line { qty: u64 }
            const qty: u64 = 99
            fn Line.qty_of(l: Line) -> u64 { l.qty }
            fn f(l: Line) -> u64 {
                let qty = 1
                l.<caret>qty + qty
            }
            """.trimIndent(),
        )
        // The receiver type anchors `l.qty` to the struct field, despite the
        // same-named local, const and companion declared in the file.
        val fieldOffset = indexOf("struct Line { qty") + "struct Line { ".length
        val field = assertResolvesAt("qty", fieldOffset, T.FIELD_DECL)
        assertTrue("Expected a named field declaration", field.isField)
        assertEquals("Line", field.memberOwnerName)
        assertEquals(T.STRUCT_DECL, field.memberOwnerKind)
        assertEquals("Line.qty", field.qualifiedMemberName)
        assertEquals(listOf("Line"), field.memberOwnerPath)
        assertEquals("qty", field.nameIdentifier?.text)
        assertEquals(fieldOffset, field.nameIdentifier?.textRange?.startOffset)
    }

    fun testMethodCallOnLocalResolvesToCompanion() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                l.<caret>total()
            }
            """.trimIndent(),
        )
        val companion = assertResolvesAt(
            "total",
            indexOf("fn Line.total") + "fn Line.".length,
            T.FN_DECL,
        )
        assertTrue("Expected a companion function", companion.isCompanion)
        assertEquals(listOf("Line"), companion.ownerSegments)
    }

    fun testFieldLabelInStructLiteralIsNotAReference() {
        configure(
            """
            struct Line { sku: str }
            fn f() -> Line {
                let sku = "local"
                Line { <caret>sku: "literal" }
            }
            """.trimIndent(),
        )
        assertNull("A struct-literal field label must not be a reference", referenceAtCaret())
    }

    fun testShorthandFieldInStructLiteralIsAReference() {
        configure(
            """
            struct Line { sku: str }
            fn f() -> Line {
                let sku = "local"
                Line { <caret>sku }
            }
            """.trimIndent(),
        )
        assertResolvesAt("sku", indexOf("let sku") + 4, T.BINDER)
    }

    fun testQualifiedPathInsideSameNamespace() {
        configure(
            """
            namespace shop.cart
            pub struct Line { qty: u64 }
            pub fn add(a: u64, b: u64) -> u64 { a + b }
            fn f() -> u64 {
                shop.cart.<caret>add(1, 2)
            }
            """.trimIndent(),
        )
        assertResolvesAt("add", indexOf("fn add") + 3, T.FN_DECL)
    }

    fun testRawIdentifierBinderResolution() {
        configure(
            """
            fn r#region(r#type: u64) -> u64 {
                let r#let = r#type + 1
                <caret>r#let
            }
            """.trimIndent(),
        )
        val target = assertResolvesAt("let", indexOf("let r#let =") + 4, T.BINDER)
        assertEquals("r#let", target.nameIdentifier?.text)
    }

    fun testRawIdentifierParameterResolution() {
        configure(
            """
            fn f(r#type: u64) -> u64 {
                let x = <caret>r#type + 1
                x
            }
            """.trimIndent(),
        )
        val target = assertResolvesAt("type", indexOf("(r#type: u64)") + 1, T.PARAM)
        assertEquals("r#type", target.nameIdentifier?.text)
    }

    // ------------------------------------------------------------------
    // Generic call type arguments vs value arguments
    // ------------------------------------------------------------------

    fun testGenericCallTypeArgumentDoesNotResolveToLocal() {
        val file = configure(
            """
            fn f<T>(x: T) -> T { x }
            fn main() {
                let buf = 1
                f<buf<u8>>(buf)
            }
            """.trimIndent(),
        )
        val typeArgOffset = file.text.indexOf("f<buf<u8>>") + 2
        assertNull(
            "Type argument `buf` must not resolve to the local value `buf`",
            resolveAt(typeArgOffset),
        )
        val valueArgOffset = file.text.indexOf("(buf)") + 1
        val target = resolveAt(valueArgOffset)
        assertNotNull("Value argument `buf` should resolve to the local binder", target)
        assertTrue("Expected BloodNamedElementImpl but was ${target?.javaClass?.simpleName}", target is BloodNamedElementImpl)
        val named = target as BloodNamedElementImpl
        assertEquals("buf", named.name)
        assertEquals(T.BINDER, named.kind)
        assertEquals(file.text.indexOf("let buf") + 4, named.textOffset)
    }

    // ------------------------------------------------------------------
    // `for` iterable with brace constructs
    // ------------------------------------------------------------------

    fun testForIterableClosureDoesNotStealLoopBody() {
        val file = configure(
            """
            fn use(x: u64) -> u64 { x }
            fn f(xs: Vec<u64>) -> u64 {
                let total = 0
                for x in xs.filter { p } {
                    total += use(x)
                }
                total
            }
            """.trimIndent(),
        )
        val target = resolveAt(file.text.indexOf("use(x)") + 4)
        assertNotNull("Expected `use(x)` inside the loop body to resolve", target)
        assertTrue("Expected BloodNamedElementImpl but was ${target?.javaClass?.simpleName}", target is BloodNamedElementImpl)
        val named = target as BloodNamedElementImpl
        assertEquals("x", named.name)
        assertEquals(T.BINDER, named.kind)
        assertEquals(file.text.indexOf("for x in") + 4, named.textOffset)
    }

    fun testForIterableClosureBinderAndLoopBinderResolve() {
        val file = configure(
            """
            fn use(x: u64) -> u64 { x }
            fn f(xs: Vec<u64>) -> u64 {
                let total = 0
                for x in xs.filter { p => p > 0 } {
                    total += use(x)
                }
                total
            }
            """.trimIndent(),
        )
        val pOffset = file.text.indexOf("p > 0")
        val pTarget = resolveAt(pOffset)
        assertNotNull("Closure parameter `p` should resolve", pTarget)
        assertTrue("Expected BloodNamedElementImpl but was ${pTarget?.javaClass?.simpleName}", pTarget is BloodNamedElementImpl)
        assertEquals(T.BINDER, (pTarget as BloodNamedElementImpl).kind)
        assertEquals(file.text.indexOf("{ p =>") + 2, pTarget.textOffset)

        val xTarget = resolveAt(file.text.indexOf("use(x)") + 4)
        assertNotNull("Loop binder `x` should resolve inside the loop body", xTarget)
        assertTrue("Expected BloodNamedElementImpl but was ${xTarget?.javaClass?.simpleName}", xTarget is BloodNamedElementImpl)
        assertEquals("x", (xTarget as BloodNamedElementImpl).name)
        assertEquals(T.BINDER, xTarget.kind)
        assertEquals(file.text.indexOf("for x in") + 4, xTarget.textOffset)
    }

    // ------------------------------------------------------------------
    // Model cache isolation
    // ------------------------------------------------------------------

    /** Checked with Blood 0.0.28: steps see the state above them, operations all state. */
    fun testLayerStateScope() {
        fun target(code: String): PsiElement? {
            configure(code)
            return resolveAtCaret()
        }
        fun state(name: String): PsiElement = namedElementsByName(name).single { it.kind === T.BINDER }

        for (code in listOf(
            "layer L: S {\n let n: u64 = 1\n fn a() -> u64 { <caret>n }\n}",
            "layer L: S {\n fn a() -> u64 { <caret>n }\n let n: u64 = 1\n}",
            "layer L: S {\n let n: u64 = 1\n defer close(<caret>n)\n}",
            "layer L: S {\n let n: u64 = 1\n fn n() -> u64 { <caret>n }\n}",
            "layer L(n: str): S {\n let n: u64 = 1\n fn a() -> u64 { <caret>n }\n}",
            "layer L(n: str): S {\n fn a() -> u64 { <caret>n }\n let n: u64 = 1\n}",
        )) {
            assertSame(code, target(code), state("n"))
        }
        assertNull(target("layer L: S {\n defer close(<caret>n)\n let n: u64 = 1\n}"))
        assertNull(target("layer L: S {\n let m: u64 = <caret>n\n let n: u64 = 1\n}"))
        assertNull(target("layer L: S {\n let n: u64 = 1\n}\nlayer M: S {\n fn a() -> u64 { <caret>n }\n}"))
        for (code in listOf(
            "layer L: S {\n let n: u64 = 1\n fn a(n: u64) -> u64 { <caret>n }\n}",
            "layer L: S {\n fn a(n: u64) -> u64 { <caret>n }\n let n: u64 = 1\n}",
        )) {
            assertEquals(code, T.PARAM, target(code)?.node?.elementType)
        }
    }

    fun testMembersOfLayerState() {
        configure("struct P { x: u64 }\nlayer L(p: P): S {\n fn a() -> u64 { q.<caret>x }\n let q: P = p\n}")
        assertEquals(T.FIELD_DECL, resolveAtCaret()?.node?.elementType)
    }

    private fun appendToFile(file: BloodFile, text: String) {
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
        assertNotNull("Expected a document for ${file.name}", document)
        WriteCommandAction.runWriteCommandAction(project) {
            document!!.insertString(document.textLength, text)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }

    fun testPerFileModelCacheIsIsolatedFromOtherFileEdits() {
        val fileA = configureNamed("a.blood", "fn a() -> u64 { 1 }\n")
        val fileB = myFixture.addFileToProject("b.blood", "fn b() -> u64 { 2 }\n") as BloodFile

        fun modelOf(file: BloodFile): BloodFileModel =
            ReadAction.compute<BloodFileModel, RuntimeException> { BloodFileModel.get(file) }

        val modelABefore = modelOf(fileA)
        assertSame("The per-file model should be cached between calls", modelABefore, modelOf(fileA))

        appendToFile(fileB, "\nfn b2() -> u64 { 3 }\n")
        assertTrue("File B's model should reflect its edit", modelOf(fileB).topLevel.any { it.name == "b2" })
        assertSame(
            "Editing file B must not rebuild file A's cached model",
            modelABefore,
            modelOf(fileA),
        )

        appendToFile(fileA, "\nfn a2() -> u64 { 4 }\n")
        val modelAAfter = modelOf(fileA)
        assertNotSame("Editing file A must rebuild its cached model", modelABefore, modelAAfter)
        assertTrue("File A's rebuilt model should reflect the edit", modelAAfter.topLevel.any { it.name == "a2" })
    }

    // ------------------------------------------------------------------
    // Cross-file resolution
    // ------------------------------------------------------------------

    private fun addShopFile() {
        myFixture.addFileToProject(
            "shop/math.blood",
            """
            namespace shop

            /// Adds two numbers.
            pub fn add(a: u64, b: u64) -> u64 { a + b }

            pub struct Line { qty: u64 }

            pub fn Line.total(l: Line) -> u64 { l.qty * 3 }

            priv fn secret() -> u64 { 7 }
            """.trimIndent(),
        )
    }

    fun testCrossFileSameNamespaceFunction() {
        addShopFile()
        configure(
            """
            namespace shop
            fn run() -> u64 {
                <caret>add(1, 2)
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("add")
        assertEquals(T.FN_DECL, target.kind)
        assertEquals("math.blood", target.containingFile.name)
    }

    fun testCrossFileSameNamespaceTypeAndCompanion() {
        addShopFile()
        configure(
            """
            namespace shop
            fn run(l: Line) -> u64 {
                Line.<caret>total(l)
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("total")
        assertEquals(T.FN_DECL, target.kind)
        assertEquals("math.blood", target.containingFile.name)
        // `Line` in the same expression resolves to the cross-file struct.
        val lineRef = references().first { it.text == "Line" }
        val lineTarget = com.intellij.openapi.application.ReadAction.compute<PsiElement?, RuntimeException> {
            lineRef.reference.resolve()
        }
        assertTrue(lineTarget is BloodNamedElementImpl)
        assertEquals(T.STRUCT_DECL, (lineTarget as BloodNamedElementImpl).kind)
        assertEquals("Line", lineTarget.name)
    }

    fun testQualifiedPathDoesNotResolveCompanionWithoutOwner() {
        addShopFile()
        configure(
            """
            namespace other
            fn run(l: shop.Line) -> u64 {
                shop.<caret>total(l)
            }
            """.trimIndent(),
        )
        // The companion is `shop.Line.total`; there is no free `shop.total`.
        assertUnresolved()
    }

    fun testQualifiedCompanionPathResolvesThroughOwnerType() {
        addShopFile()
        configure(
            """
            namespace other
            fn run(l: shop.Line) -> u64 {
                shop.Line.<caret>total(l)
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("total")
        assertEquals(T.FN_DECL, target.kind)
        assertEquals("math.blood", target.containingFile.name)
        // The owner type segment still resolves to the struct, so the path is
        // taken through `shop.Line` + member/companion rather than a flat key.
        val lineRef = references().first { it.text == "Line" }
        val lineTarget = ReadAction.compute<PsiElement?, RuntimeException> {
            lineRef.reference.resolve()
        }
        assertTrue(lineTarget is BloodNamedElementImpl)
        assertEquals(T.STRUCT_DECL, (lineTarget as BloodNamedElementImpl).kind)
        assertEquals("Line", lineTarget.name)
    }

    fun testCrossFileSameNamespacePrivateIsVisibleUnqualified() {
        addShopFile()
        configure(
            """
            namespace shop
            fn run() -> u64 {
                <caret>secret()
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("secret")
        assertEquals("math.blood", target.containingFile.name)
    }

    fun testCrossFileOtherNamespaceDoesNotResolveUnqualified() {
        addShopFile()
        configure(
            """
            namespace other
            fn run() -> u64 {
                <caret>add(1, 2)
            }
            """.trimIndent(),
        )
        assertUnresolved()
    }

    fun testCrossFileQualifiedPathResolves() {
        addShopFile()
        configure(
            """
            namespace other
            fn run() -> u64 {
                shop.<caret>add(1, 2)
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("add")
        assertEquals("math.blood", target.containingFile.name)
    }

    fun testCrossFileQualifiedPrivateFromOtherFileDoesNotResolve() {
        addShopFile()
        configure(
            """
            namespace other
            fn run() -> u64 {
                shop.<caret>secret()
            }
            """.trimIndent(),
        )
        // Private items cannot be reached through their qualified name from another file.
        assertUnresolved()
    }

    fun testSameFileQualifiedPrivateResolves() {
        configure(
            """
            namespace shop
            priv fn secret() -> u64 { 7 }
            fn run() -> u64 {
                shop.<caret>secret()
            }
            """.trimIndent(),
        )
        assertResolvesAt("secret", indexOf("priv fn secret") + 8, T.FN_DECL)
    }

    fun testCrossFileQualifiedNamespacePathToType() {
        addShopFile()
        configure(
            """
            namespace other
            fn run(l: shop.<caret>Line) -> u64 {
                0
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("Line")
        assertEquals(T.STRUCT_DECL, target.kind)
        assertEquals("math.blood", target.containingFile.name)
    }

    fun testAmbiguousCrossFileDeclarationDoesNotResolve() {
        myFixture.addFileToProject("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        myFixture.addFileToProject("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        configure(
            """
            namespace dup
            fn run() -> u64 {
                <caret>clash()
            }
            """.trimIndent(),
        )
        assertUnresolved()
    }

    fun testSameFileDeclarationWinsOverCrossFileDuplicate() {
        myFixture.addFileToProject("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        configure(
            """
            namespace dup
            pub fn clash() -> u64 { 2 }
            fn run() -> u64 {
                <caret>clash()
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("clash")
        assertEquals(myFixture.file, target.containingFile)
    }

    fun testQualifiedServicePathAcrossFiles() {
        myFixture.addFileToProject(
            "svc.blood",
            """
            namespace net
            pub service Greeter {
                fn greet(name: str) -> str;
            }
            pub layer Greeter.Plain: Greeter {
                fn greet(name: str) -> str { "hi" }
            }
            """.trimIndent(),
        )
        configure(
            """
            namespace app
            fn run() {
                let layer = net.Greeter.<caret>Plain
            }
            """.trimIndent(),
        )
        val target = assertResolvesToName("Plain")
        assertEquals(T.LAYER_DECL, target.kind)
        assertEquals("svc.blood", target.containingFile.name)
    }
}
