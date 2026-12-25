// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodSemantics
import org.bloodlang.intellij.semantics.BloodType

/**
 * Member resolution on value receivers: struct fields, companion methods,
 * impl/trait/service/layer operations, generic chains, self, shadowing,
 * cross-file and same-named members on different types.
 */
class BloodMemberResolutionTest : BloodLightTestCase() {

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val idx = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found in test file: $snippet", idx >= 0)
        return idx + plus
    }

    private fun memberNameOf(target: PsiElement): String? =
        (target as? BloodNamedElementImpl)?.semanticName
            ?: (target as? com.intellij.psi.PsiNamedElement)?.name?.let { T.semanticName(it) }
            ?: T.semanticName(target.text)

    private fun memberNameStart(target: PsiElement): Int =
        (target as? com.intellij.psi.PsiNameIdentifierOwner)?.nameIdentifier?.textRange?.startOffset
            ?: (target as? com.intellij.psi.PsiNamedElement)?.takeIf { it.name != null }?.textOffset
            ?: target.textRange.startOffset

    private fun assertMemberNameLeafOrNamed(
        target: PsiElement,
        name: String,
        declOffset: Int,
        compositeKind: com.intellij.psi.tree.IElementType,
    ) {
        assertEquals("Resolved member name", name, memberNameOf(target))
        assertEquals("Resolved member declaration offset", declOffset, memberNameStart(target))
        val isTargetNamedComposite = target is com.intellij.psi.PsiNamedElement &&
            target.node.elementType !== T.IDENTIFIER && target.node.elementType !== T.NAME
        if (!isTargetNamedComposite) {
            val parentType = target.node.treeParent?.elementType
            assertTrue(
                "Member target must be a name leaf under $compositeKind or a named element, was parent $parentType",
                parentType === compositeKind || parentType === T.NAME,
            )
        }
    }

    private fun assertFieldAt(offset: Int, name: String, declOffset: Int) {
        val target = resolveAt(offset)
        assertNotNull("Expected field resolution at $offset", target)
        assertMemberNameLeafOrNamed(target!!, name, declOffset, T.FIELD_DECL)
    }

    private fun assertOpAt(offset: Int, name: String, declOffset: Int) {
        val target = resolveAt(offset)
        assertNotNull("Expected operation resolution at $offset", target)
        assertMemberNameLeafOrNamed(target!!, name, declOffset, T.OP_DECL)
    }

    private fun assertCompanionAt(offset: Int, name: String, declOffset: Int) {
        val target = resolveAt(offset)
        assertNotNull("Expected companion resolution at $offset", target)
        assertTrue("Expected BloodNamedElementImpl companion, got ${target!!.javaClass.simpleName}", target is BloodNamedElementImpl)
        val named = target as BloodNamedElementImpl
        assertEquals(name, named.name)
        assertEquals(declOffset, named.textOffset)
        assertEquals(T.FN_DECL, named.kind)
    }

    private fun inferTypeAt(offset: Int): String? = ReadAction.compute<String?, RuntimeException> {
        val leaf = myFixture.file.findElementAt(offset) ?: return@compute null
        var element: PsiElement? = leaf
        while (element != null && element !is BloodReferenceExprImpl) element = element.parent
        val ref = element as? BloodReferenceExprImpl ?: return@compute null
        BloodSemantics.inferTypeAt(ref)?.displayName()
    }

    // ------------------------------------------------------------------
    // Struct fields
    // ------------------------------------------------------------------

    fun testLocalValueFieldResolvesToStructField() {
        configure(
            """
            struct Line { qty: u64, sku: str }
            fn f(l: Line) -> u64 {
                l.qty
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("l.qty") + 2, "qty", offsetOf("qty: u64"))
    }

    fun testFieldDoesNotResolveToSameNamedLocalConstOrCompanion() {
        configure(
            """
            struct Line { qty: u64 }
            const qty: u64 = 99
            fn Line.qty_of(l: Line) -> u64 { l.qty }
            fn f(l: Line) -> u64 {
                let qty = 1
                l.qty + qty
            }
            """.trimIndent(),
        )
        // l.qty is the struct field, not the local or the const.
        assertFieldAt(offsetOf("l.qty") + 2, "qty", offsetOf("qty: u64"))
        // The bare `qty` after `+` is the local binder.
        val localTarget = resolveAt(offsetOf("l.qty + qty") + "l.qty + ".length)
        assertTrue(localTarget is BloodNamedElementImpl && (localTarget as BloodNamedElementImpl).kind === T.BINDER)
    }

    fun testSameFieldNameOnDifferentStructsResolvesToCorrectOwner() {
        val file = configure(
            """
            struct A { value: u64 }
            struct B { value: str }
            fn f(a: A, b: B) {
                a.value
                b.value
            }
            """.trimIndent(),
        )
        val aTarget = resolveAt(offsetOf("a.value") + 2)
        val bTarget = resolveAt(offsetOf("b.value") + 2)
        assertNotNull(aTarget)
        assertNotNull(bTarget)
        assertEquals(offsetOf("struct A { value") + "struct A { ".length, aTarget!!.textRange.startOffset)
        assertEquals(offsetOf("struct B { value") + "struct B { ".length, bTarget!!.textRange.startOffset)
    }

    fun testFieldThroughParenthesesAndCallResultChain() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            struct Segment { from: Point, to: Point }
            fn make() -> Segment { Segment { from: Point { x: 1, y: 2 }, to: Point { x: 3, y: 4 } } }
            fn f(p: Point) -> u64 {
                let a = p.x
                let b = (p).y
                let c = p
                let d = c.x
                (make()).from.x + a + b + d
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("(p).y") + "(p).".length, "y", offsetOf("y: u64"))
        assertFieldAt(offsetOf("c.x") + 2, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("(make()).from.x") + "(make()).".length, "from", offsetOf("from: Point"))
        assertFieldAt(offsetOf("(make()).from.x") + "(make()).from.".length, "x", offsetOf("x: u64"))
    }

    // ------------------------------------------------------------------
    // Companion value-receiver methods
    // ------------------------------------------------------------------

    fun testCompanionValueReceiverCallResolves() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                l.price()
            }
            """.trimIndent(),
        )
        assertCompanionAt(offsetOf("l.price()") + 2, "price", offsetOf("fn Line.price") + 8)
    }

    fun testCompanionQualifiedAndValueReceiverBothResolve() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                Line.price(l) + l.price()
            }
            """.trimIndent(),
        )
        assertCompanionAt(offsetOf("Line.price(l)") + 5, "price", offsetOf("fn Line.price") + 8)
        assertCompanionAt(offsetOf("l.price()") + 2, "price", offsetOf("fn Line.price") + 8)
    }

    fun testSameNamedCompanionsOnDifferentTypesStayDistinct() {
        val file = configure(
            """
            struct A { n: u64 }
            struct B { n: u64 }
            fn A.total(a: A) -> u64 { a.n }
            fn B.total(b: B) -> u64 { b.n + 1 }
            fn f(a: A, b: B) -> u64 {
                a.total() + b.total()
            }
            """.trimIndent(),
        )
        val aTarget = resolveAt(offsetOf("a.total()") + 2)
        val bTarget = resolveAt(offsetOf("b.total()") + 2)
        assertTrue(aTarget is BloodNamedElementImpl)
        assertTrue(bTarget is BloodNamedElementImpl)
        assertEquals(offsetOf("fn A.total") + 5, (aTarget as BloodNamedElementImpl).textOffset)
        assertEquals(offsetOf("fn B.total") + 5, (bTarget as BloodNamedElementImpl).textOffset)
    }

    fun testCompanionWithWrongReceiverTypeIsNotGuessed() {
        val file = configure(
            """
            struct Line { qty: u64 }
            struct Other { qty: u64 }
            fn Line.price(o: Other) -> u64 { o.qty }
            fn f(l: Line) -> u64 {
                l.price()
            }
            """.trimIndent(),
        )
        // fn Line.price is owned by Line but its first parameter is Other, so a
        // value receiver of type Line must not resolve it.
        val target = resolveAt(offsetOf("l.price()") + 2)
        assertNull("A companion whose receiver parameter type mismatches must not resolve", target)
    }

    fun testUnrelatedSameNamedCompanionIsNotGuessed() {
        configure(
            """
            struct Line { qty: u64 }
            struct Other { qty: u64 }
            fn Other.price(o: Other) -> u64 { o.qty }
            fn f(l: Line) -> u64 {
                l.price()
            }
            """.trimIndent(),
        )
        assertNull(resolveAt(offsetOf("l.price()") + 2))
    }

    fun testStandaloneValueMethodChainResolvesThroughCalls() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn Point.scale(p: Point, k: u64) -> Point { Point { x: p.x * k, y: p.y * k } }
            fn Point.sum(p: Point) -> u64 { p.x + p.y }
            fn f() -> u64 {
                Point { x: 1, y: 2 }.scale(3).sum()
            }
            """.trimIndent(),
        )
        assertCompanionAt(offsetOf(".scale(3)") + 1, "scale", offsetOf("fn Point.scale") + 9)
        assertCompanionAt(offsetOf(".sum()") + 1, "sum", offsetOf("fn Point.sum") + 9)
    }

    // ------------------------------------------------------------------
    // impl / trait / service / layer operations
    // ------------------------------------------------------------------

    fun testImplOperationResolvesOnReceiverValue() {
        configure(
            """
            struct Line { qty: u64 }
            trait Priced { fn price(self) -> u64; }
            impl Priced for Line {
                fn price(self) -> u64 { self.qty }
            }
            fn f(l: Line) -> u64 {
                l.price()
            }
            """.trimIndent(),
        )
        assertOpAt(offsetOf("l.price()") + 2, "price", offsetOf("impl Priced for Line {\n    fn price") + "impl Priced for Line {\n    fn ".length)
        // Inside the impl, self.qty resolves to the struct field.
        assertFieldAt(offsetOf("self.qty") + 5, "qty", offsetOf("qty: u64"))
    }

    fun testSelfFieldResolutionInsideImplAndTrait() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            impl Point {
                fn sum(self) -> u64 {
                    self.x + self.y
                }
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("self.x") + 5, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("self.y") + 5, "y", offsetOf("y: u64"))
    }

    fun testServiceImplOpResolvesThroughServiceType() {
        configure(
            """
            service Greeter {
                fn greet(name: str) -> str;
            }
            fn run(g: Greeter) -> str {
                g.greet("hi")
            }
            """.trimIndent(),
        )
        assertOpAt(offsetOf("g.greet(") + 2, "greet", offsetOf("service Greeter {\n    fn greet") + "service Greeter {\n    fn ".length)
    }

    fun testLayerImplementedOpResolvesThroughLayerType() {
        configure(
            """
            service Greeter {
                fn greet(name: str) -> str;
            }
            layer Greeter.Plain: Greeter {
                fn greet(name: str) -> str { name }
            }
            fn run() -> str {
                let g = Greeter.Plain
                g.greet("hi")
            }
            """.trimIndent(),
        )
        val gTarget = resolveAt(offsetOf("= Greeter.Plain") + "= Greeter.".length)
        assertTrue(gTarget is BloodNamedElementImpl)
        assertEquals(T.LAYER_DECL, (gTarget as BloodNamedElementImpl).kind)
        assertOpAt(offsetOf("g.greet(") + 2, "greet", offsetOf("layer Greeter.Plain: Greeter {\n    fn greet") + "layer Greeter.Plain: Greeter {\n    fn ".length)
    }

    fun testLayerFallsBackToServiceOpWhenNotOverridden() {
        configure(
            """
            service Greeter {
                fn greet(name: str) -> str;
                fn ping() -> bool;
            }
            layer Greeter.Plain: Greeter {
                fn greet(name: str) -> str { name }
            }
            fn run(g: Greeter.Plain) -> bool {
                g.ping()
            }
            """.trimIndent(),
        )
        assertOpAt(offsetOf("g.ping(") + 2, "ping", offsetOf("service Greeter {\n    fn greet") + "service Greeter {\n    fn greet(name: str) -> str;\n    fn ".length)
    }

    fun testGenericImplMethodResolvesAndSubstitutes() {
        configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            impl<T> Box<T> {
                fn peek(self) -> T { self.value }
            }
            fn f(b: Box<Point>) -> Point {
                b.peek()
            }
            """.trimIndent(),
        )
        assertOpAt(offsetOf("b.peek(") + 2, "peek", offsetOf("impl<T> Box<T> {\n    fn peek") + "impl<T> Box<T> {\n    fn ".length)
        // self.value inside the generic impl resolves to the field.
        assertFieldAt(offsetOf("self.value") + 5, "value", offsetOf("value: T"))
    }

    // ------------------------------------------------------------------
    // Generic / enum / prelude receivers
    // ------------------------------------------------------------------

    fun testEnumVariantResolvesThroughTypeAndPatterns() {
        configure(
            """
            enum Shape { Empty, Pt(u64, u64) }
            fn f() -> Shape {
                Shape.Pt(1, 2)
            }
            fn g(s: Shape) -> u64 {
                match s {
                    .Pt(x, y) => x + y,
                    .Empty => 0,
                }
            }
            """.trimIndent(),
        )
        val variant = resolveAt(offsetOf("Shape.Pt") + "Shape.".length)
        assertNotNull(variant)
        assertEquals("Pt", memberNameOf(variant!!))
        assertTrue(
            "Variant target must be a name leaf under VARIANT_DECL or a named element",
            variant is com.intellij.psi.PsiNamedElement || variant.node.treeParent?.elementType === T.VARIANT_DECL ||
                variant.node.treeParent?.elementType === T.NAME,
        )
        // Pattern binder payload types inferred from the enum payload.
        assertEquals("u64", inferTypeAt(offsetOf("x + y") + 0))
        assertEquals("u64", inferTypeAt(offsetOf("x + y") + 4))
    }

    fun testGenericChainThroughPreludeContainersResolvesField() {
        configure(
            """
            struct Point { x: u64 }
            fn f(o: Option<Point>, m: Map<str, Point>) -> u64 {
                let a = o.unwrap_or(Point { x: 1 }).x
                let b = m.get("k").x
                a + b
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("unwrap_or(Point { x: 1 }).x") + "unwrap_or(Point { x: 1 }).".length, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("m.get(\"k\").x") + "m.get(\"k\").".length, "x", offsetOf("x: u64"))
    }

    fun testCompanionValueReceiverThroughGenericFieldChain() {
        configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            fn Box.peek<T>(b: Box<T>) -> T { b.value }
            fn Point.scale(p: Point, k: u64) -> Point { Point { x: p.x * k } }
            fn f(b: Box<Point>) -> u64 {
                b.peek().scale(2).x
            }
            """.trimIndent(),
        )
        assertCompanionAt(offsetOf("b.peek()") + 2, "peek", offsetOf("fn Box.peek") + 7)
        assertCompanionAt(offsetOf(".scale(2)") + 1, "scale", offsetOf("fn Point.scale") + 9)
        assertFieldAt(offsetOf(".scale(2).x") + ".scale(2).".length, "x", offsetOf("x: u64"))
    }

    // ------------------------------------------------------------------
    // Cross-file and namespaces
    // ------------------------------------------------------------------

    fun testCrossFileSameMemberNamesResolvePerType() {
        val linesFile = myFixture.addFileToProject(
            "shop/lines.blood",
            """
            namespace shop
            pub struct Line { qty: u64, total: u64 }
            pub fn Line.weight(l: Line) -> u64 { l.qty }
            """.trimIndent(),
        )
        val boxesFile = myFixture.addFileToProject(
            "shop/boxes.blood",
            """
            namespace shop
            pub struct Box { qty: str, total: str }
            pub fn Box.weight(b: Box) -> str { b.qty }
            """.trimIndent(),
        )
        configure(
            """
            namespace shop
            fn f(l: Line, b: Box) {
                l.qty
                b.qty
                l.weight()
                b.weight()
            }
            """.trimIndent(),
        )
        val lineField = resolveAt(offsetOf("l.qty") + 2)
        val boxField = resolveAt(offsetOf("b.qty") + 2)
        assertNotNull(lineField)
        assertNotNull(boxField)
        assertEquals("lines.blood", lineField!!.containingFile.name)
        assertEquals("boxes.blood", boxField!!.containingFile.name)
        assertEquals(
            linesFile.text.indexOf("pub struct Line { qty") + "pub struct Line { ".length,
            lineField.textRange.startOffset,
        )
        assertEquals(
            boxesFile.text.indexOf("pub struct Box { qty") + "pub struct Box { ".length,
            boxField.textRange.startOffset,
        )
        val lineMethod = resolveAt(offsetOf("l.weight()") + 2)
        val boxMethod = resolveAt(offsetOf("b.weight()") + 2)
        assertTrue(lineMethod is BloodNamedElementImpl && lineMethod.containingFile.name == "lines.blood")
        assertTrue(boxMethod is BloodNamedElementImpl && boxMethod.containingFile.name == "boxes.blood")
    }

    fun testValueMemberInOtherNamespaceDoesNotMatchWrongNamespaceType() {
        myFixture.addFileToProject(
            "a/point.blood",
            """
            namespace a
            pub struct Point { x: u64 }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "b/point.blood",
            """
            namespace b
            pub struct Point { x: str }
            """.trimIndent(),
        )
        configure(
            """
            fn f(p: a.Point, q: b.Point) {
                p.x
                q.x
            }
            """.trimIndent(),
        )
        val pTarget = resolveAt(offsetOf("p.x") + 2)
        val qTarget = resolveAt(offsetOf("q.x") + 2)
        assertNotNull(pTarget)
        assertNotNull(qTarget)
        assertTrue(pTarget!!.containingFile.virtualFile.path.contains("a/point.blood"))
        assertTrue(qTarget!!.containingFile.virtualFile.path.contains("b/point.blood"))
    }

    // ------------------------------------------------------------------
    // Member helper API / integration hooks
    // ------------------------------------------------------------------

    fun testMemberNameHelperToleratesLeafMembers() {
        val file = configure(
            """
            struct Line { qty: u64 }
            enum Shape { Empty }
            trait Priced { fn price(self) -> u64; }
            """.trimIndent(),
        )
        fun firstComposite(kind: com.intellij.psi.tree.IElementType): PsiElement =
            com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, PsiElement::class.java)
                .first { it.node.elementType === kind }

        val field = firstComposite(T.FIELD_DECL)
        val variant = firstComposite(T.VARIANT_DECL)
        val op = firstComposite(T.OP_DECL)
        ReadAction.run<RuntimeException> {
            assertEquals("qty", BloodSemantics.memberName(field))
            val fieldName = BloodSemantics.memberNameElement(field, "qty")
            assertNotNull(fieldName)
            assertEquals("qty", memberNameOf(fieldName!!))
            assertEquals("Empty", BloodSemantics.memberName(variant))
            val variantName = BloodSemantics.memberNameElement(variant, "Empty")
            assertNotNull(variantName)
            assertEquals("Empty", memberNameOf(variantName!!))
            assertEquals("price", BloodSemantics.memberName(op))
            val opName = BloodSemantics.memberNameElement(op, "price")
            assertNotNull(opName)
            assertEquals("price", memberNameOf(opName!!))
            assertNull(BloodSemantics.memberNameElement(field, "other"))
        }
    }

    fun testReferenceSearchFindsValueReceiverCompanionCalls() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = l.price()
                let b = Line.price(l)
                a + b
            }
            """.trimIndent(),
        )
        val companion = namedElements().single { it.kind === T.FN_DECL && it.name == "price" }
        val usages = ReadAction.compute<Int, RuntimeException> {
            ReferencesSearch.search(companion, GlobalSearchScope.projectScope(project), false).findAll().size
        }
        // Declaration itself is not a reference; both call sites are.
        assertEquals("Expected both qualified and value-receiver usages", 2, usages)
    }

    fun testInferenceIsDeterministicAcrossRepeatedResolution() {
        configure(
            """
            struct Point { x: u64 }
            fn make() -> Point { Point { x: 1 } }
            fn f() -> u64 {
                make().x
            }
            """.trimIndent(),
        )
        val first = resolveAt(offsetOf("make().x") + "make().".length)
        val second = resolveAt(offsetOf("make().x") + "make().".length)
        assertNotNull(first)
        assertSame("Repeated resolution uses the same cached semantic result", first, second)
        assertEquals("x", memberNameOf(first!!))
    }

    fun testUnannotatedUnknownReceiverStaysUnresolved() {
        configure(
            """
            struct Line { qty: u64 }
            fn f(mystery) {
                mystery.qty
            }
            """.trimIndent(),
        )
        assertNull("An unknown receiver must not resolve a same-named field on another type", resolveAt(offsetOf("mystery.qty") + 8))
    }

    // ------------------------------------------------------------------
    // Additional member-resolution coverage
    // ------------------------------------------------------------------

    fun testCrossFileImplOperationAndSelfFieldResolution() {
        val geom = myFixture.addFileToProject(
            "shop/geom.blood",
            """
            namespace shop
            pub struct Point { x: u64, y: u64 }
            impl Point {
                fn magnitude(self) -> u64 {
                    self.x + self.y
                }
            }
            """.trimIndent(),
        )
        configure(
            """
            namespace shop
            fn f(p: Point) -> u64 {
                p.magnitude()
            }
            """.trimIndent(),
        )
        val target = resolveAt(offsetOf("p.magnitude()") + 2)
        assertNotNull("Expected cross-file impl operation to resolve", target)
        assertEquals("magnitude", memberNameOf(target!!))
        assertTrue(
            "Impl op target must be a name leaf under OP_DECL or a named element",
            target is com.intellij.psi.PsiNamedElement || target.node.treeParent?.elementType === T.OP_DECL ||
                target.node.treeParent?.elementType === T.NAME,
        )
        assertEquals("geom.blood", target.containingFile.name)
        // The impl body's self.x resolves to the cross-file struct field.
        val geomOffset = geom.text.indexOf("self.x") + "self.".length
        val geomFileTarget = ReadAction.compute<PsiElement?, RuntimeException> {
            val leaf = geom.findElementAt(geomOffset)
            var element: PsiElement? = leaf
            while (element != null && element !is BloodReferenceExprImpl) element = element.parent
            (element as? BloodReferenceExprImpl)?.reference?.resolve()
        }
        assertNotNull("Expected self.x inside the cross-file impl to resolve", geomFileTarget)
        assertMemberNameLeafOrNamed(geomFileTarget!!, "x", geom.text.indexOf("x: u64"), T.FIELD_DECL)
    }

    fun testSelfOperationCallInsideServiceOp() {
        configure(
            """
            service Greeter {
                fn hi(self) -> str;
                fn greet(self) -> str {
                    self.hi()
                }
            }
            """.trimIndent(),
        )
        val target = resolveAt(offsetOf("self.hi()") + "self.".length)
        assertNotNull("Expected self.hi() to resolve to the service op", target)
        assertMemberNameLeafOrNamed(target!!, "hi", offsetOf("fn hi(") + 3, T.OP_DECL)
    }

    fun testEnumStructVariantPatternFieldsResolveTypes() {
        configure(
            """
            enum Shape {
                Rect { w: u64, h: u64 },
                Empty,
            }
            fn f(s: Shape) -> u64 {
                match s {
                    .Rect { w, h } => w + h,
                    .Empty => 0,
                }
            }
            """.trimIndent(),
        )
        assertEquals("u64", inferTypeAt(offsetOf("w + h") + 0))
        assertEquals("u64", inferTypeAt(offsetOf("w + h") + 4))
    }

    fun testShadowedLocalUsesInnerMemberType() {
        configure(
            """
            struct Point { x: u64 }
            struct Line { qty: u64 }
            fn f(p: Point) -> u64 {
                let outer = p.x
                if true {
                    let p: Line = Line { qty: 2 }
                    p.qty
                } else { 0 }
                outer
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("p.qty") + 2, "qty", offsetOf("qty: u64"))
    }

    fun testTraitOperationResolvesThroughTraitValueReceiver() {
        configure(
            """
            trait Priced { fn price(self) -> u64; }
            fn f(p: Priced) -> u64 {
                p.price()
            }
            """.trimIndent(),
        )
        val target = resolveAt(offsetOf("p.price()") + 2)
        assertNotNull("Expected trait op to resolve through a trait value receiver", target)
        assertMemberNameLeafOrNamed(target!!, "price", offsetOf("fn price(") + 3, T.OP_DECL)
    }

    fun testDestructuringParameterBinderMemberResolution() {
        configure(
            """
            struct Point { x: u64 }
            struct Row { p: Point }
            fn f(Row { p }: Row) -> u64 {
                p.x
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    // ------------------------------------------------------------------
    // Leading-dot variants, if/loop result members, catch binders
    // ------------------------------------------------------------------

    private fun variantElement(name: String): BloodNamedElementImpl =
        namedElements().single { it.kind === T.VARIANT_DECL && it.name == name }

    private fun assertResolvesToDeclarationAt(offset: Int, expected: PsiElement) {
        val target = ReadAction.compute<PsiElement?, RuntimeException> {
            resolveAt(offset)
        }
        assertNotNull("Expected a declaration at $offset", target)
        assertTrue(
            "Expected ${expected.text} (${expected.javaClass.simpleName}) but got ${target!!.text} (${target.javaClass.simpleName})",
            com.intellij.psi.PsiManager.getInstance(project).areElementsEquivalent(target, expected),
        )
    }

    fun testLeadingDotEnumVariantsInPatternsAndExpressions() {
        val file = configure(
            """
            enum Status {
                Open,
                Closed,
                Paid { at: u64 },
                Note(u64),
            }
            fn f(s: Status) -> u64 {
                match s {
                    .Open => 0,
                    .Closed => 1,
                    .Paid { at } => at,
                    .Note(n) => n,
                }
            }
            fn g() {
                let a: Status = .Open
                let b: Status = .Paid { at: 5 }
                let c: Status = .Note(7)
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf(".Open => 0") + 1, variantElement("Open"))
        assertResolvesToDeclarationAt(offsetOf(".Closed => 1") + 1, variantElement("Closed"))
        assertResolvesToDeclarationAt(offsetOf(".Paid { at }") + 1, variantElement("Paid"))
        assertResolvesToDeclarationAt(offsetOf(".Note(n)") + 1, variantElement("Note"))
        assertResolvesToDeclarationAt(offsetOf("= .Open") + "= .".length, variantElement("Open"))
        assertResolvesToDeclarationAt(offsetOf("= .Paid") + "= .".length, variantElement("Paid"))
        assertResolvesToDeclarationAt(offsetOf("= .Note") + "= .".length, variantElement("Note"))
        // Pattern payload binders keep their payload types.
        assertEquals("u64", inferTypeAt(offsetOf("=> at") + 3))
        assertEquals("u64", inferTypeAt(offsetOf("=> n") + 3))
        assertNoErrors(file)
    }

    fun testLeadingDotPatternsIfWhileLetElseResolveProjectVariant() {
        val file = configure(
            """
            enum Maybe<T> { Some(T), None }
            struct Point { x: u64 }
            fn f(m: Maybe<Point>, n: Maybe<Point>) -> u64 {
                let .Some(p) = m else { return 0 }
                if n is .Some(q) {
                    q.x
                } else {
                    p.x
                }
            }
            fn g(m: Maybe<u64>) {
                while m is .Some(x) {
                    x
                }
            }
            """.trimIndent(),
        )
        val some = variantElement("Some")
        assertResolvesToDeclarationAt(offsetOf(".Some(p)") + 1, some)
        assertResolvesToDeclarationAt(offsetOf(".Some(q)") + 1, some)
        assertResolvesToDeclarationAt(offsetOf(".Some(x)") + 1, some)
        assertFieldAt(offsetOf("q.x") + 2, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
        assertNoErrors(file)
    }

    fun testLeadingDotExpressionExpectedFromCallReturnAndStructField() {
        val file = configure(
            """
            enum Color { Red, Green, Blue }
            struct Bucket { color: Color }
            fn paint(c: Color) -> u64 { 0 }
            fn pick() -> Color { .Green }
            fn f() -> u64 {
                let b = Bucket { color: .Red }
                let n = paint(.Blue)
                let c = pick()
                n
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf("color: .Red") + "color: .".length, variantElement("Red"))
        assertResolvesToDeclarationAt(offsetOf("paint(.Blue)") + "paint(.".length, variantElement("Blue"))
        assertResolvesToDeclarationAt(offsetOf("pick() -> Color { .Green") + "pick() -> Color { .".length, variantElement("Green"))
        assertNoErrors(file)
    }

    fun testLeadingDotAmbiguousOrUnexpectedVariantStaysUnresolved() {
        val file = configure(
            """
            enum A { Open }
            enum B { Open }
            enum ErrA { Open, VariantA { n: u64 } }
            enum ErrB { Open, VariantB { n: u64 } }
            fn risky() -> u64 fails { ErrA, ErrB } { 1 }
            fn f() -> u64 {
                let x = .Open
                try { risky()? } catch {
                    .Open => x,
                }
            }
            """.trimIndent(),
        )
        // No expected type at all.
        assertNull("A leading-dot variant without a known expected type must stay unresolved", resolveAt(offsetOf("= .Open") + "= .".length))
        // Two failure types both declare `.Open`: ambiguous, must not guess.
        assertNull(
            "An ambiguous leading-dot variant across failure types must stay unresolved",
            resolveAt(offsetOf("catch {\n        .Open") + "catch {\n        .".length),
        )
        assertNoErrors(file)
    }

    fun testLeadingDotPreludeOptionHasNoFakeTarget() {
        configure(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(v) => v,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        assertNull("Prelude Option has no project PSI declaration to resolve to", resolveAt(offsetOf(".Some(v)") + 1))
        assertNull("Prelude Option has no project PSI declaration to resolve to", resolveAt(offsetOf(".None") + 1))
        assertEquals("u64", inferTypeAt(offsetOf("=> v") + 3))
    }

    fun testIfElseResultMemberResolution() {
        configure(
            """
            struct Point { x: u64 }
            fn f(c: bool, a: Point, b: Point) -> u64 {
                let p = if c { a } else { b }
                (if c { a } else { b }).x + p.x
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("(if c { a } else { b }).x") + "(if c { a } else { b }).".length, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testLoopBreakResultMemberResolution() {
        configure(
            """
            struct Point { x: u64 }
            fn f(c: bool, a: Point, b: Point) -> u64 {
                let p = loop { if c { break a } else { break b } }
                let q = loop { break Point { x: 5 } }
                p.x + q.x + (loop { break a }).x
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("q.x") + 2, "x", offsetOf("x: u64"))
        assertFieldAt(offsetOf("(loop { break a }).x") + "(loop { break a }).".length, "x", offsetOf("x: u64"))
    }

    fun testCatchBinderMemberResolutionWithFailsTypes() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct TooBig { point: Point, n: u64 }
            fn risky() -> u64 fails { TooBig } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    TooBig { point, n: count } => point.x + count,
                }
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("point.x") + "point.".length, "x", offsetOf("x: u64"))
        val label = file.findElementAt(offsetOf("TooBig { point, n: count") + "TooBig { point, ".length)
        assertNotNull(label)
        val fieldTarget = ReadAction.compute<PsiElement?, RuntimeException> {
            BloodSemantics.resolveFieldLabelTarget(label!!)
        }
        val nField = namedElements().single { it.kind === T.FIELD_DECL && it.name == "n" }
        assertTrue(
            "Catch pattern field label should resolve to the failure type's field",
            com.intellij.psi.PsiManager.getInstance(project).areElementsEquivalent(fieldTarget, nField),
        )
    }

    fun testCatchVariantResolutionFromResultErrorEnum() {
        configure(
            """
            enum MyErr { NotFound, Bad { code: u64 } }
            fn read() -> Result<u64, MyErr> { Result.Ok(1) }
            fn f() -> u64 {
                try { read()? } catch {
                    .NotFound => 0,
                    MyErr.Bad { code } => code,
                }
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf(".NotFound") + 1, variantElement("NotFound"))
        assertResolvesToDeclarationAt(offsetOf("MyErr.Bad") + "MyErr.".length, variantElement("Bad"))
    }

    fun testLeadingDotVariantFindUsagesIncludesPatternsAndExpressions() {
        configure(
            """
            enum Status { Open, Closed }
            fn f(s: Status) -> u64 {
                let a: Status = .Open
                match s {
                    .Open => 0,
                    .Closed => 1,
                }
            }
            """.trimIndent(),
        )
        val open = variantElement("Open")
        val usages = ReadAction.compute<Int, RuntimeException> {
            ReferencesSearch.search(open, GlobalSearchScope.projectScope(project), false).findAll().size
        }
        assertEquals("Expected both expression and pattern .Open usages", 2, usages)
    }

    fun testFieldLabelHelperResolvesExpressionAndPatternLabels() {
        val file = configure(
            """
            enum Color { Red, Green }
            enum Shape {
                Rect { w: u64, h: u64 },
                Empty,
            }
            struct Bucket { color: Color, size: u64 }
            fn f() {
                let b = Bucket { color: .Red, size: 1 }
                let s: Shape = .Rect { w: 1, h: 2 }
            }
            fn g(s: Shape) -> u64 {
                match s {
                    .Rect { w: width, h: height } => width + height,
                    .Empty => 0,
                }
            }
            fn h(b: Bucket) -> u64 {
                match b {
                    Bucket { color: c, size } => size,
                }
            }
            """.trimIndent(),
        )
        val bucketColorField = namedElements().single { it.kind === T.FIELD_DECL && it.name == "color" }
        val variantWField = namedElements().single { it.kind === T.FIELD_DECL && it.name == "w" }
        val variantHField = namedElements().single { it.kind === T.FIELD_DECL && it.name == "h" }
        ReadAction.run<RuntimeException> {
            // Struct literal field label.
            val labelColor = file.findElementAt(offsetOf("let b = Bucket { color") + "let b = Bucket { ".length)
            assertNotNull(labelColor)
            assertTrue(
                com.intellij.psi.PsiManager.getInstance(project)
                    .areElementsEquivalent(BloodSemantics.resolveFieldLabelTarget(labelColor!!), bucketColorField),
            )
            // Enum struct-variant literal field label.
            val labelWLiteral = file.findElementAt(offsetOf(".Rect { w: 1") + ".Rect { ".length)
            assertNotNull(labelWLiteral)
            assertTrue(
                com.intellij.psi.PsiManager.getInstance(project)
                    .areElementsEquivalent(BloodSemantics.resolveFieldLabelTarget(labelWLiteral!!), variantWField),
            )
            // Pattern field labels (variant and struct pattern).
            val labelWPattern = file.findElementAt(offsetOf(".Rect { w: width") + ".Rect { ".length)
            val labelHPattern = file.findElementAt(offsetOf("w: width, h") + "w: width, ".length)
            val labelColorPattern = file.findElementAt(offsetOf("Bucket { color: c") + "Bucket { ".length)
            assertNotNull(labelWPattern)
            assertNotNull(labelHPattern)
            assertNotNull(labelColorPattern)
            assertTrue(
                com.intellij.psi.PsiManager.getInstance(project)
                    .areElementsEquivalent(BloodSemantics.resolveFieldLabelTarget(labelWPattern!!), variantWField),
            )
            assertTrue(
                com.intellij.psi.PsiManager.getInstance(project)
                    .areElementsEquivalent(BloodSemantics.resolveFieldLabelTarget(labelHPattern!!), variantHField),
            )
            assertTrue(
                com.intellij.psi.PsiManager.getInstance(project)
                    .areElementsEquivalent(BloodSemantics.resolveFieldLabelTarget(labelColorPattern!!), bucketColorField),
            )
        }
        assertNoErrors(file)
    }

    fun testAmbiguousCatchFieldLabelStaysUnresolved() {
        val file = configure(
            """
            enum ErrA { Same { n: u64 } }
            enum ErrB { Same { n: str } }
            fn risky() -> u64 fails { ErrA, ErrB } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    .Same { n: v } => 0,
                }
            }
            """.trimIndent(),
        )
        val label = file.findElementAt(offsetOf(".Same { n: v") + ".Same { ".length)
        assertNotNull(label)
        val target = ReadAction.compute<PsiElement?, RuntimeException> {
            BloodSemantics.resolveFieldLabelTarget(label!!)
        }
        assertNull("An ambiguous field label across failure types must not resolve to an arbitrary field", target)
    }

    fun testLeadingDotExpectedInIfAndLoopResolvesVariants() {
        configure(
            """
            enum Color { Red, Green }
            fn f(c: bool) -> Color {
                let a: Color = if c { .Red } else { .Green }
                let b: Color = loop { break .Green }
                a
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf("if c { .Red") + "if c { .".length, variantElement("Red"))
        assertResolvesToDeclarationAt(offsetOf("else { .Green") + "else { .".length, variantElement("Green"))
        assertResolvesToDeclarationAt(offsetOf("break .Green") + "break .".length, variantElement("Green"))
    }

    fun testDestructuringParamLeadingDotVariantAndPayloadMember() {
        configure(
            """
            enum Maybe<T> { Some(T), None }
            struct Point { x: u64 }
            fn f(.Some(p): Maybe<Point>) -> u64 {
                p.x
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf(".Some(p)") + 1, variantElement("Some"))
        assertFieldAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testLeadingDotAssignmentVariantResolution() {
        configure(
            """
            enum Status { Open, Closed }
            fn f(s: Status) {
                s = .Closed
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf("s = .Closed") + "s = .".length, variantElement("Closed"))
    }

    fun testFailLeadingDotVariantResolution() {
        configure(
            """
            enum Errors { NotFound, Bad { code: u64 } }
            fn f(c: bool) fails { Errors } {
                fail .NotFound
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf("fail .NotFound") + "fail .".length, variantElement("NotFound"))
    }

    fun testMemberAccessInsideInterpolationHoleResolves() {
        configure(
            """
            struct Point { x: u64 }
            fn f(p: Point, name: str) -> str {
                "point ${'$'}{p.x} by ${'$'}{name.trim()}"
            }
            """.trimIndent(),
        )
        assertFieldAt(offsetOf("${'$'}{p.x}") + "${'$'}{p.".length, "x", offsetOf("x: u64"))
    }

    fun testUpdateAfterNamedArgumentsKeepsLabelsAndBaseResolved() {
        val file = configure(
            """
            struct PaintOptions { gap: u64 = 0, pad: u64 = 0 }
            fn paint(width: u64, options: PaintOptions) -> u64 { 0 }
            fn f(base: PaintOptions) -> u64 { paint(1, gap: 2, ..base) }
            """.trimIndent(),
        )
        assertNoErrors(file)
        val label = myFixture.file.findReferenceAt(offsetOf("gap: 2"))?.resolve()
        assertMemberNameLeafOrNamed(label!!, "gap", offsetOf("gap: u64"), T.FIELD_DECL)
        val target = resolveAt(offsetOf("..base") + "..".length)
        assertEquals("base", (target as BloodNamedElementImpl).name)
        assertEquals(T.PARAM, target.kind)
    }

    fun testNamedArgumentLeadingDotResolution() {
        configure(
            """
            enum Color { Red, Blue }
            struct PaintOptions { color: Color }
            fn paint(width: u64, options: PaintOptions) -> u64 { 0 }
            fn f() -> u64 {
                paint(1, color: .Red)
            }
            """.trimIndent(),
        )
        assertResolvesToDeclarationAt(offsetOf("color: .Red") + "color: .".length, variantElement("Red"))
    }
}
