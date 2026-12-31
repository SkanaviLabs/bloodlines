// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodSemantics

/**
 * Native semantic type inference: literals, explicit types, struct literals,
 * enum constructors, call/field chains, generics, `self`/`Self`, prelude types,
 * aliases, patterns and cross-file types.
 */
class BloodTypeInferenceTest : BloodLightTestCase() {

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val idx = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found in test file: $snippet", idx >= 0)
        return idx + plus
    }

    private fun referenceAt(offset: Int): BloodReferenceExprImpl {
        val leaf = myFixture.file.findElementAt(offset)
        assertNotNull("Expected a PSI element at $offset", leaf)
        var element: PsiElement? = leaf
        while (element != null && element !is BloodReferenceExprImpl) element = element.parent
        assertNotNull("Expected a reference expression at $offset", element)
        return element as BloodReferenceExprImpl
    }

    private fun inferredTypeAt(offset: Int): String? = ReadAction.compute<String?, RuntimeException> {
        BloodSemantics.inferTypeAt(referenceAt(offset))?.displayName()
    }

    private fun assertInferredTypeAt(offset: Int, expected: String) {
        assertEquals("Inferred type at offset $offset", expected, inferredTypeAt(offset))
    }

    private fun bindingType(name: String, kind: IElementType = T.BINDER, occurrence: Int = 0): String? =
        ReadAction.compute<String?, RuntimeException> {
            val candidates = namedElements().filter { it.kind === kind && it.name == name }
            val element = candidates.getOrNull(occurrence) ?: return@compute null
            BloodSemantics.inferBindingType(element)?.displayName()
        }

    private fun assertBindingType(
        name: String,
        expected: String,
        kind: IElementType = T.BINDER,
        occurrence: Int = 0,
    ) {
        assertEquals("Inferred type of binding `$name`", expected, bindingType(name, kind, occurrence))
    }

    private fun memberNameOf(target: PsiElement): String? =
        (target as? org.bloodlang.intellij.psi.BloodNamedElementImpl)?.semanticName
            ?: (target as? com.intellij.psi.PsiNamedElement)?.name?.let { T.semanticName(it) }
            ?: T.semanticName(target.text)

    private fun memberNameStart(target: PsiElement): Int =
        (target as? com.intellij.psi.PsiNameIdentifierOwner)?.nameIdentifier?.textRange?.startOffset
            ?: (target as? com.intellij.psi.PsiNamedElement)?.takeIf { it.name != null }?.textOffset
            ?: target.textRange.startOffset

    private fun assertMemberNameLeafOrNamed(target: PsiElement, expectedName: String, expectedOffset: Int, compositeKind: IElementType) {
        assertEquals("Resolved member name", expectedName, memberNameOf(target))
        assertEquals("Resolved member declaration offset", expectedOffset, memberNameStart(target))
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

    private fun assertFieldResolvesAt(offset: Int, fieldName: String, fieldDeclOffset: Int) {
        val target = resolveAt(offset)
        assertNotNull("Expected a field target at $offset", target)
        assertMemberNameLeafOrNamed(target!!, fieldName, fieldDeclOffset, T.FIELD_DECL)
    }

    // ------------------------------------------------------------------
    // Literals and explicit types
    // ------------------------------------------------------------------

    fun testInferLetTypesFromLiterals() {
        val file = configure(
            """
            fn f() {
                let n = 42
                let ratio = 1.5
                let name = "line"
                let ok = true
                let c = 'x'
                let bytes = b"AB"
                let n2 = n
                let name2 = name
            }
            """.trimIndent(),
        )
        assertBindingType("n", "u64")
        assertBindingType("ratio", "f64")
        assertBindingType("name", "str")
        assertBindingType("ok", "bool")
        assertBindingType("c", "char")
        assertBindingType("bytes", "[u8; ?]")
        // Alias of a typed local.
        assertBindingType("n2", "u64")
        assertBindingType("name2", "str")
        assertNoErrors(file)
    }

    fun testExplicitParameterTypeInference() {
        val file = configure(
            """
            struct Line { qty: u64, sku: str }
            fn total(l: Line) -> u64 {
                let a = l.qty
                let b = l.sku
                a
            }
            """.trimIndent(),
        )
        assertBindingType("l", "Line", kind = T.PARAM)
        assertBindingType("a", "u64")
        assertBindingType("b", "str")
        assertInferredTypeAt(offsetOf("l.qty") + 2, "u64")
        assertFieldResolvesAt(offsetOf("l.qty") + 2, "qty", offsetOf("qty: u64"))
        assertFieldResolvesAt(offsetOf("l.sku") + 2, "sku", offsetOf("sku: str"))
        assertNoErrors(file)
    }

    fun testExplicitLetAnnotationIsUsed() {
        configure(
            """
            struct Line { qty: u64 }
            fn f() -> u64 {
                let l: Line = make()
                l.qty
            }
            fn make() -> Line { Line { qty: 1 } }
            """.trimIndent(),
        )
        assertBindingType("l", "Line")
        assertInferredTypeAt(offsetOf("l.qty") + 2, "u64")
        assertFieldResolvesAt(offsetOf("l.qty") + 2, "qty", offsetOf("qty: u64"))
    }

    // ------------------------------------------------------------------
    // Struct literals and field chains
    // ------------------------------------------------------------------

    fun testStructLiteralInfersLetTypeAndFieldChain() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            struct Segment { from: Point, to: Point }
            fn f() -> u64 {
                let p = Point { x: 1, y: 2 }
                let seg = Segment { from: p, to: Point { x: 3, y: 4 } }
                let a = p.x
                let b = seg.from
                let c = seg.from.x
                let d = seg.to.y
                a + b.x + c + d
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertBindingType("seg", "Segment")
        assertBindingType("a", "u64")
        assertBindingType("b", "Point")
        assertBindingType("c", "u64")
        assertBindingType("d", "u64")
        assertFieldResolvesAt(offsetOf("b.x") + 2, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("seg.from.x") + 4, "from", offsetOf("from: Point"))
        assertFieldResolvesAt(offsetOf("seg.from.x") + 9, "x", offsetOf("x: u64"))
        assertNoErrors(file)
    }

    fun testGenericStructLiteralInfersTypeArguments() {
        val file = configure(
            """
            struct Box<T> { value: T }
            struct Point { x: u64 }
            fn f() -> u64 {
                let b = Box { value: Point { x: 1 } }
                let v = b.value
                v.x
            }
            """.trimIndent(),
        )
        assertBindingType("b", "Box<Point>")
        assertBindingType("v", "Point")
        assertFieldResolvesAt(offsetOf("v.x") + 2, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("b.value") + 2, "value", offsetOf("value: T"))
        assertNoErrors(file)
    }

    fun testGenericStructFieldSubstitutionThroughAnnotation() {
        val file = configure(
            """
            struct Box<T> { value: T }
            struct Point { x: u64 }
            fn take(b: Box<Point>) -> u64 {
                b.value.x
            }
            """.trimIndent(),
        )
        assertInferredTypeAt(offsetOf("b.value.x") + 0, "Box<Point>")
        assertInferredTypeAt(offsetOf("b.value.x") + 2, "Point")
        assertInferredTypeAt(offsetOf("b.value.x") + 8, "u64")
        assertFieldResolvesAt(offsetOf("b.value.x") + 8, "x", offsetOf("x: u64"))
    }

    // ------------------------------------------------------------------
    // Enum constructors and payloads
    // ------------------------------------------------------------------

    fun testEnumUnitStructAndTupleConstructorsInferType() {
        val file = configure(
            """
            enum Shape {
                Empty,
                Rect { w: u64, h: u64 },
                Pt(u64, u64),
            }
            fn f() {
                let a = Shape.Empty
                let b = Shape.Rect { w: 1, h: 2 }
                let c = Shape.Pt(3, 4)
            }
            """.trimIndent(),
        )
        assertBindingType("a", "Shape")
        assertBindingType("b", "Shape")
        assertBindingType("c", "Shape")
        assertNoErrors(file)
    }

    fun testGenericEnumConstructorInfersArgumentFromPayload() {
        val file = configure(
            """
            enum Maybe<T> { Some(T), None }
            struct Point { x: u64 }
            fn f() -> u64 {
                let m = Maybe.Some(Point { x: 1 })
                match m {
                    .Some(p) => p.x,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        assertBindingType("m", "Maybe<Point>")
        // Payload binder p has Point type and p.x resolves to the struct field.
        assertInferredTypeAt(offsetOf("p.x") + 0, "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testPreludeOptionMatchPayload() {
        val file = configure(
            """
            fn f(o: Option<u64>) -> u64 {
                let r = match o {
                    .Some(v) => v + 1,
                    .None => 0,
                }
                r
            }
            """.trimIndent(),
        )
        assertBindingType("v", "u64")
        assertInferredTypeAt(offsetOf("v + 1") + 0, "u64")
        assertBindingType("r", "u64")
        assertNoErrors(file)
    }

    fun testOptionConstructorCallInfersGenericType() {
        val file = configure(
            """
            fn f() -> Option<u64> {
                let o = Option.Some(42)
                let n = o.is_some()
                let p = Option.None
                o
            }
            """.trimIndent(),
        )
        assertBindingType("o", "Option<u64>")
        assertBindingType("n", "bool")
        assertBindingType("p", "Option<T>")
        assertNoErrors(file)
    }

    fun testLetElsePatternPayloadInference() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(o: Option<Point>) -> u64 {
                let .Some(p) = o else { return 0 }
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertInferredTypeAt(offsetOf("p.x") + 0, "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testIfIsPatternPayloadInference() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(o: Option<Point>) -> u64 {
                if o is .Some(p) && p.x > 0 { p.x } else { 0 }
            }
            """.trimIndent(),
        )
        assertInferredTypeAt(offsetOf("p.x > 0") + 0, "Point")
        assertFieldResolvesAt(offsetOf("p.x > 0") + 2, "x", offsetOf("x: u64"))
    }

    fun testDestructuringLetStructBinderType() {
        val file = configure(
            """
            struct Row { n: u64, tag: str }
            fn f(r: Row) -> u64 {
                let Row { n, tag } = r
                let k = n
                k
            }
            """.trimIndent(),
        )
        assertBindingType("n", "u64")
        assertBindingType("tag", "str")
        assertBindingType("k", "u64")
        assertInferredTypeAt(offsetOf("k = n") + 4, "u64")
    }

    // ------------------------------------------------------------------
    // Functions, companions, calls and chains
    // ------------------------------------------------------------------

    fun testFunctionCallReturnTypeAndFieldChain() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn make_point() -> Point { Point { x: 1, y: 2 } }
            fn Point.scale(p: Point, k: u64) -> Point { Point { x: p.x * k, y: p.y * k } }
            fn f(p: Point) -> u64 {
                let a = make_point().x
                let b = (p).y
                let c = p.scale(2).x
                let d = make_point().scale(3).y
                a + b + c + d
            }
            """.trimIndent(),
        )
        assertBindingType("a", "u64")
        assertBindingType("b", "u64")
        assertBindingType("c", "u64")
        assertBindingType("d", "u64")
        assertInferredTypeAt(offsetOf("a = make_point().x") + "a = make_point().".length, "u64")
        assertFieldResolvesAt(offsetOf("make_point().x") + "make_point().".length, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("(p).y") + "(p).".length, "y", offsetOf("y: u64"))
        assertFieldResolvesAt(offsetOf("p.scale(2).x") + "p.scale(2).".length, "x", offsetOf("x: u64"))
        assertNoErrors(file)
    }

    fun testAliasAssignmentsAndParenthesesKeepType() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn make() -> Point { Point { x: 1 } }
            fn f() -> u64 {
                let a = make()
                let b = a
                let c = (b)
                let d = c
                d.x + ((a).x)
            }
            """.trimIndent(),
        )
        assertBindingType("a", "Point")
        assertBindingType("b", "Point")
        assertBindingType("c", "Point")
        assertBindingType("d", "Point")
        assertFieldResolvesAt(offsetOf("d.x") + 2, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("((a).x)") + "((a).".length, "x", offsetOf("x: u64"))
        assertInferredTypeAt(offsetOf("d.x") + 0, "Point")
    }

    fun testCompanionValueReceiverCallReturnType() {
        val file = configure(
            """
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 {
                let a = l.total()
                let b = Line.total(l)
                a + b
            }
            """.trimIndent(),
        )
        assertBindingType("a", "u64")
        assertBindingType("b", "u64")
        assertInferredTypeAt(offsetOf("a + b") + 0, "u64")
    }

    fun testCompanionGenericReturnSubstitution() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            fn Box.take<T>(b: Box<T>) -> T { b.value }
            fn f(b: Box<Point>) -> u64 {
                let p = b.take()
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testGenericCompanionConstructorInfersBoxArgument() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            fn Box.new<T>(v: T) -> Box<T> { Box { value: v } }
            fn f() -> u64 {
                let b = Box.new(Point { x: 1 })
                let v = b.value
                v.x
            }
            """.trimIndent(),
        )
        assertBindingType("b", "Box<Point>")
        assertBindingType("v", "Point")
        assertFieldResolvesAt(offsetOf("v.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testImplMethodReturnTypeWithGenericSubstitution() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            impl<T> Box<T> {
                fn peek(self) -> T { self.value }
            }
            fn f(b: Box<Point>) -> u64 {
                let p = b.peek()
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
        // self.value returns the generic field type T inside the impl.
        assertInferredTypeAt(offsetOf("self.value") + 5, "T")
        assertFieldResolvesAt(offsetOf("self.value") + 5, "value", offsetOf("value: T"))
    }

    fun testSelfFieldAndOwnTypeInsideImpl() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            trait Movable {
                fn shift(self) -> Self;
            }
            impl Movable for Point {
                fn shift(self) -> Self {
                    let a = self.x + self.y
                    let p: Self = self
                    let b = p.x
                    self
                }
            }
            """.trimIndent(),
        )
        assertBindingType("a", "u64")
        assertBindingType("p", "Point")
        assertBindingType("b", "u64")
        assertInferredTypeAt(offsetOf("self.x") + 5, "u64")
        assertFieldResolvesAt(offsetOf("self.x") + 5, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("self.y") + 5, "y", offsetOf("y: u64"))
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testSelfParamTypeInheritedFromImplTarget() {
        val file = configure(
            """
            struct Point { x: u64 }
            impl Point {
                fn from_point(p: Point) -> u64 { p.x }
                fn via_self(p: Self) -> u64 { p.x }
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point", kind = T.PARAM, occurrence = 0)
        assertBindingType("p", "Point", kind = T.PARAM, occurrence = 1)
        assertFieldResolvesAt(
            offsetOf("via_self(p: Self) -> u64 { p.x") + "via_self(p: Self) -> u64 { p.".length,
            "x",
            offsetOf("x: u64"),
        )
    }

    // ------------------------------------------------------------------
    // Prelude / builtin type inference
    // ------------------------------------------------------------------

    fun testPreludeStrAndVecChains() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(xs: Vec<Point>) -> u64 {
                let s = "  hi  "
                let t = s.trim()
                let n = t.len()
                let p = xs.get(0)
                let total = p.x
                let count = xs.len()
                n + total + count
            }
            """.trimIndent(),
        )
        assertBindingType("t", "str")
        assertBindingType("n", "u64")
        assertBindingType("p", "Point")
        assertBindingType("total", "u64")
        assertBindingType("count", "u64")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testClonedOptionKeepsItsValueType() {
        assertNoErrors(configure("fn f(xs: Vec<str>) {\n let a = xs.first().cloned()\n let b = a ?? \"\"\n}"))
        assertBindingType("a", "Option<str>")
        assertBindingType("b", "str")
    }

    fun testBorrowedOptionAndSortedVecKeepTheirElementType() {
        assertNoErrors(
            configure(
                "fn f(o: Option<str>, v: Vec<str>) {\n let a = o.view_of()\n" +
                    " let b = v.sorted_by_key() |s| { s.len() }\n}",
            ),
        )
        assertBindingType("a", "Option<str>")
        assertBindingType("b", "Vec<str>")
    }

    fun testBoxGivesItsValueBack() {
        assertNoErrors(configure("fn f() {\n let b = Box.new(\"a\")\n let v = b.into_inner()\n}"))
        assertBindingType("v", "str")
    }

    fun testPreludeGenericConstructorsInferTypes() {
        val file = configure(
            """
            fn f() {
                let v = Vec.new()
                let m = Map.new()
                let o = Option.Some(1u64)
            }
            """.trimIndent(),
        )
        assertBindingType("v", "Vec<T>")
        assertBindingType("m", "Map<K, V>")
        assertBindingType("o", "Option<u64>")
        assertNoErrors(file)
    }

    fun testForBinderElementTypeFromVec() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(xs: Vec<Point>) -> u64 {
                let total = 0
                for p in xs {
                    total += p.x
                }
                total
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testTypeAliasFollowsToUnderlyingStruct() {
        val file = configure(
            """
            struct Point { x: u64 }
            type Pt = Point
            fn f(p: Pt) -> u64 {
                let q = p
                q.x
            }
            """.trimIndent(),
        )
        assertBindingType("q", "Pt")
        assertFieldResolvesAt(offsetOf("q.x") + 2, "x", offsetOf("x: u64"))
    }

    // ------------------------------------------------------------------
    // Cross-file inference
    // ------------------------------------------------------------------

    fun testCrossFileStructFieldAndCompanionInference() {
        val geom = myFixture.addFileToProject(
            "shop/geom.blood",
            """
            namespace shop
            pub struct Point { x: u64, y: u64 }
            pub fn Point.origin() -> Point { Point { x: 0, y: 0 } }
            pub fn Point.sum(p: Point) -> u64 { p.x + p.y }
            """.trimIndent(),
        )
        val file = configure(
            """
            namespace shop
            fn f(p: Point) -> u64 {
                let a = p.x
                let b = p.sum()
                let c = Point.origin().y
                a + b + c
            }
            """.trimIndent(),
        )
        assertBindingType("a", "u64")
        assertBindingType("b", "u64")
        assertBindingType("c", "u64")
        val fieldTarget = resolveAt(offsetOf("p.x") + 2)
        assertNotNull("Expected cross-file field to resolve", fieldTarget)
        assertEquals("x", memberNameOf(fieldTarget!!))
        assertEquals("geom.blood", fieldTarget.containingFile.name)
        val companionTarget = resolveAt(offsetOf("p.sum()") + 2)
        assertNotNull("Expected cross-file companion to resolve", companionTarget)
        assertEquals("sum", (companionTarget as? org.bloodlang.intellij.psi.BloodNamedElementImpl)?.name)
        assertEquals("geom.blood", companionTarget!!.containingFile.name)
        val yTarget = resolveAt(offsetOf("Point.origin().y") + "Point.origin().".length)
        assertNotNull("Expected chained cross-file field to resolve", yTarget)
        assertEquals("y", memberNameOf(yTarget!!))
        assertEquals("geom.blood", yTarget.containingFile.name)
        assertEquals(
            geom.text.indexOf("pub struct Point { x: u64, ") + "pub struct Point { x: u64, ".length,
            yTarget.textRange.startOffset,
        )
        assertNoErrors(file)
    }

    fun testCrossFileQualifiedStructTypeInference() {
        myFixture.addFileToProject(
            "shop/geom.blood",
            """
            namespace shop
            pub struct Point { x: u64 }
            pub fn Point.make() -> Point { Point { x: 1 } }
            """.trimIndent(),
        )
        configure(
            """
            namespace other
            fn f(p: shop.Point) -> u64 {
                let q = shop.Point.make()
                p.x + q.x
            }
            """.trimIndent(),
        )
        assertBindingType("q", "Point")
        val target = resolveAt(offsetOf("p.x") + 2)
        assertNotNull(target)
        assertEquals("x", memberNameOf(target!!))
        assertEquals("geom.blood", target.containingFile.name)
        val target2 = resolveAt(offsetOf("q.x") + 2)
        assertNotNull(target2)
        assertEquals("x", memberNameOf(target2!!))
        assertEquals("geom.blood", target2.containingFile.name)
    }

    // ------------------------------------------------------------------
    // Additional inference coverage: raw ids, Self, generics, aliases
    // ------------------------------------------------------------------

    fun testRawIdentifierFieldAndCompanionResolution() {
        val file = configure(
            """
            struct Line { r#type: u64, qty: u64 }
            fn Line.r#total(l: Line) -> u64 { l.r#type + l.qty }
            fn f(l: Line) -> u64 {
                let a = l.r#type
                let b = l.r#total()
                a + b
            }
            """.trimIndent(),
        )
        assertBindingType("a", "u64")
        assertBindingType("b", "u64")
        val fieldTarget = resolveAt(offsetOf("l.r#type") + 2)
        assertNotNull("Expected raw-identifier field to resolve", fieldTarget)
        assertMemberNameLeafOrNamed(fieldTarget!!, "type", offsetOf("r#type: u64"), T.FIELD_DECL)
        val companionTarget = resolveAt(offsetOf("l.r#total()") + 2)
        assertNotNull("Expected raw-identifier companion to resolve", companionTarget)
        assertTrue(companionTarget is org.bloodlang.intellij.psi.BloodNamedElementImpl)
        assertEquals("total", (companionTarget as org.bloodlang.intellij.psi.BloodNamedElementImpl).name)
        assertNoErrors(file)
    }

    fun testCompanionSelfReturnTypeResolves() {
        val file = configure(
            """
            struct Line { qty: u64 }
            fn Line.copy(l: Line) -> Self { Line { qty: l.qty } }
            fn f(l: Line) -> u64 {
                let c = l.copy()
                c.qty
            }
            """.trimIndent(),
        )
        assertBindingType("c", "Line")
        assertFieldResolvesAt(offsetOf("c.qty") + 2, "qty", offsetOf("qty: u64"))
    }

    fun testFreeGenericFunctionCallInference() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn id<T>(x: T) -> T { x }
            fn f() -> u64 {
                let p = id(Point { x: 1 })
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
    }

    fun testNestedGenericFieldTypeThroughPreludeContainer() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct Bag<T> { items: Vec<T> }
            fn f(b: Bag<Point>) -> u64 {
                let v = b.items
                b.items.get(0).x + v.get(0).x
            }
            """.trimIndent(),
        )
        assertBindingType("v", "Vec<Point>")
        assertInferredTypeAt(offsetOf("b.items.get(0).x") + "b.items.get(0).".length, "u64")
        assertFieldResolvesAt(offsetOf("b.items.get(0).x") + "b.items.get(0).".length, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("v.get(0).x") + "v.get(0).".length, "x", offsetOf("x: u64"))
    }

    fun testGenericTypeAliasMemberInference() {
        val file = configure(
            """
            struct Point { x: u64 }
            type Points = Vec<Point>
            fn f(ps: Points) -> u64 {
                ps.get(0).x
            }
            """.trimIndent(),
        )
        assertBindingType("ps", "Points", kind = T.PARAM)
        assertFieldResolvesAt(offsetOf("ps.get(0).x") + "ps.get(0).".length, "x", offsetOf("x: u64"))
    }

    fun testReassignmentKeepsInferredType() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn make() -> Point { Point { x: 1 } }
            fn other() -> Point { Point { x: 2 } }
            fn f() -> u64 {
                let p = make()
                p = other()
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p = other()\n    p.x") + "p = other()\n    p.".length, "x", offsetOf("x: u64"))
    }

    fun testLiteralMethodChainInference() {
        val file = configure(
            """
            fn f() -> u64 {
                let n = "  hi  ".trim().len()
                n
            }
            """.trimIndent(),
        )
        assertBindingType("n", "u64")
        assertNoErrors(file)
    }

    fun testNestedGenericTypeWithShiftClose() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(m: Map<str, Vec<Point>>) -> u64 {
                let p = m.get("k").get(0)
                p.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
        assertNoErrors(file)
    }

    fun testSelfInsideCompanionBodyAndQualifier() {
        val file = configure(
            """
            struct Line { qty: u64 }
            fn Line.origin() -> Self { Line { qty: 0 } }
            fn Line.copy(l: Line) -> Self {
                let x: Self = l
                let y = Self.origin()
                let z = x.qty + y.qty
                x
            }
            """.trimIndent(),
        )
        assertBindingType("x", "Line")
        assertBindingType("y", "Line")
        assertBindingType("z", "u64")
        assertFieldResolvesAt(offsetOf("x.qty") + 2, "qty", offsetOf("qty: u64"))
        assertFieldResolvesAt(offsetOf("y.qty") + 2, "qty", offsetOf("qty: u64"))
        val origin = resolveAt(offsetOf("Self.origin()") + "Self.".length)
        assertNotNull("Expected Self.origin() to resolve to the companion", origin)
        assertTrue(origin is org.bloodlang.intellij.psi.BloodNamedElementImpl)
        assertEquals("origin", (origin as org.bloodlang.intellij.psi.BloodNamedElementImpl).name)
    }

    fun testDestructuringParameterBinderTypes() {
        val file = configure(
            """
            struct Point { x: u64 }
            struct Row { n: u64, tag: str }
            fn f(Row { n, tag }: Row, (a, b): (u64, str)) -> u64 {
                let total = n
                let name = tag
                total + a
            }
            """.trimIndent(),
        )
        assertBindingType("n", "u64")
        assertBindingType("tag", "str")
        assertBindingType("a", "u64")
        assertBindingType("b", "str")
        assertErrors(file, "a parameter is a single name", "a parameter is a single name")
    }

    // ------------------------------------------------------------------
    // Leading-dot variants, if/loop results, catch failure types
    // ------------------------------------------------------------------

    fun testLeadingDotExpressionAndReturnExpectedTypes() {
        val file = configure(
            """
            enum Color { Red, Green, Blue }
            struct Bucket { color: Color }
            fn paint(c: Color) -> u64 { 0 }
            fn pick() -> Color { .Green }
            fn f() -> u64 {
                let a: Color = .Red
                let b = Bucket { color: .Blue }
                let n = paint(.Green)
                let c = pick()
                n
            }
            """.trimIndent(),
        )
        assertInferredTypeAt(offsetOf("= .Red") + "= .".length, "Color")
        assertInferredTypeAt(offsetOf("color: .Blue") + "color: .".length, "Color")
        assertInferredTypeAt(offsetOf("paint(.Green)") + "paint(.".length, "Color")
        assertInferredTypeAt(offsetOf("pick() -> Color { .Green") + "pick() -> Color { .".length, "Color")
        assertBindingType("b", "Bucket")
        assertBindingType("c", "Color")
        assertNoErrors(file)
    }

    fun testPreludeLeadingDotExpressionInference() {
        val file = configure(
            """
            fn f() -> u64 {
                let o: Option<u64> = .Some(1)
                let p: Option<u64> = .None
                let e: Result<u64, str> = .Err("bad")
                let n = o.unwrap_or(0)
                n
            }
            """.trimIndent(),
        )
        assertInferredTypeAt(offsetOf("= .Some") + "= .".length, "Option<u64>")
        assertInferredTypeAt(offsetOf("= .None") + "= .".length, "Option<u64>")
        assertInferredTypeAt(offsetOf("= .Err") + "= .".length, "Result<u64, str>")
        assertBindingType("n", "u64")
        assertNoErrors(file)
    }

    fun testIfElseExpressionResultTypes() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(c: bool, a: Point, b: Point) -> u64 {
                let p = if c { a } else { b }
                let q = if c { Point { x: 1 } } else { Point { x: 2 } }
                let n = if c { 1 } else { if false { 2 } else { 3 } }
                let bad = if c { 1 } else { "no" }
                let px = p.x
                let qx = q.x
                n + px + qx
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertBindingType("q", "Point")
        assertBindingType("n", "u64")
        assertNull("Incompatible if branches must not pick a random type", bindingType("bad"))
        assertBindingType("px", "u64")
        assertBindingType("qx", "u64")
        assertNoErrors(file)
    }

    fun testLoopBreakResultTypes() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(c: bool, a: Point) -> u64 {
                let p = loop { if c { break a } else { break a } }
                let n = loop { break 5 }
                let m = loop (i: u64 = 0) { if i > 2 { break i } else { continue(i + 1) } }
                let bad = loop { if c { break a } else { break 5 } }
                let none = loop { }
                let x = p.x
                n + m + x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertBindingType("n", "u64")
        assertBindingType("m", "u64")
        assertNull("Incompatible break values must not pick a random type", bindingType("bad"))
        assertNull("A loop with no break value has no inferred result type", bindingType("none"))
        assertBindingType("x", "u64")
        assertNoErrors(file)
    }

    fun testCatchArmTypesFromFailsClause() {
        val file = configure(
            """
            struct TooBig { n: u64, tag: str }
            struct OtherErr { m: u64, tag: u64 }
            fn risky() -> u64 fails { TooBig, OtherErr } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    TooBig { n, tag: label } => n + label.len(),
                    OtherErr { m, tag } => m + tag,
                }
            }
            """.trimIndent(),
        )
        assertBindingType("n", "u64")
        assertBindingType("label", "str")
        assertBindingType("m", "u64")
        assertBindingType("tag", "u64")
        assertInferredTypeAt(offsetOf("label.len()") + 0, "str")
        assertInferredTypeAt(offsetOf("m + tag") + 4, "u64")
        assertNoErrors(file)
    }

    fun testCatchArmTypesFromResultErrorType() {
        val file = configure(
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
        assertBindingType("code", "u64")
        assertInferredTypeAt(offsetOf("=> code") + 3, "u64")
        assertNoErrors(file)
    }

    fun testCatchWithoutTryUsesPrecedingCallFailsTypes() {
        val file = configure(
            """
            struct TooBig { n: u64 }
            fn risky() -> u64 fails { TooBig } { 1 }
            fn f() -> u64 {
                risky() catch { TooBig { n: big } => big }
            }
            """.trimIndent(),
        )
        assertBindingType("big", "u64")
        assertNoErrors(file)
    }

    fun testCatchArmWithUnknownOrMismatchedFailureTypeStaysUnknown() {
        val file = configure(
            """
            struct TooBig { n: u64 }
            struct Unrelated { n: u64 }
            fn mystery() -> u64 { 1 }
            fn risky() -> u64 fails { TooBig } { 1 }
            fn f() -> u64 {
                let a = try { mystery() } catch { TooBig { n: bigA } => bigA }
                let b = try { risky()? } catch { Unrelated { n: bigB } => bigB }
                a + b
            }
            """.trimIndent(),
        )
        assertNull("A call without failure information must not guess a catch binder type", bindingType("bigA"))
        assertNull("A catch pattern for an unrelated error type must stay unknown", bindingType("bigB"))
        assertNoErrors(file)
    }

    fun testLeadingDotGenericEnumPatternsAndPayloadTypes() {
        val file = configure(
            """
            enum Maybe<T> { Some(T), None }
            struct Point { x: u64 }
            fn f(m: Maybe<Point>, n: Maybe<Point>) -> u64 {
                let .Some(p) = m else { return 0 }
                let q = if n is .Some(v) { v } else { Point { x: 0 } }
                p.x + q.x
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertBindingType("v", "Point")
        assertBindingType("q", "Point")
        assertFieldResolvesAt(offsetOf("p.x") + 2, "x", offsetOf("x: u64"))
        assertFieldResolvesAt(offsetOf("q.x") + 2, "x", offsetOf("x: u64"))
        assertNoErrors(file)
    }

    fun testLeadingDotExpectedThroughIfAndLoopInitializers() {
        val file = configure(
            """
            enum Color { Red, Green }
            fn f(c: bool) -> Color {
                let a: Color = if c { .Red } else { .Green }
                let b: Color = loop { break .Green }
                a
            }
            """.trimIndent(),
        )
        assertBindingType("a", "Color")
        assertBindingType("b", "Color")
        assertInferredTypeAt(offsetOf("if c { .Red") + "if c { .".length, "Color")
        assertInferredTypeAt(offsetOf("break .Green") + "break .".length, "Color")
        assertNoErrors(file)
    }

    fun testCatchAmbiguousFailureFieldTypesStayUnknown() {
        val file = configure(
            """
            enum ErrA { Same { n: u64 } }
            enum ErrB { Same { n: str } }
            fn risky() -> u64 fails { ErrA, ErrB } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    .Same { n } => 0,
                }
            }
            """.trimIndent(),
        )
        assertNull("Ambiguous failure enum field types must not pick a random type", bindingType("n"))
        assertNoErrors(file)
    }

    fun testUnbracedFailsClauseTypesCatchBinders() {
        val file = configure(
            """
            struct TooBig { n: u64 }
            fn risky() -> u64 fails TooBig { 1 }
            fn f() -> u64 {
                risky() catch {
                    TooBig { n: big } => big,
                }
            }
            """.trimIndent(),
        )
        assertBindingType("big", "u64")
        assertErrors(file, "the names of a row go in braces")
    }

    fun testFailLeadingDotExpectedFromFailsClause() {
        val file = configure(
            """
            enum Errors { NotFound, Bad { code: u64 } }
            fn f(c: bool) -> u64 fails { Errors } {
                if c { fail .NotFound } else { fail .Bad { code: 1 } }
            }
            """.trimIndent(),
        )
        assertInferredTypeAt(offsetOf("fail .NotFound") + "fail .".length, "Errors")
        assertInferredTypeAt(offsetOf("fail .Bad") + "fail .".length, "Errors")
        assertNoErrors(file)
    }

    fun testCatchArmTypesFromFinalResultCallWithoutQuestion() {
        val file = configure(
            """
            enum MyErr { NotFound, Bad { code: u64 } }
            fn read() -> Result<u64, MyErr> { Result.Ok(1) }
            fn f() -> u64 {
                try { read() } catch {
                    MyErr.Bad { code } => code,
                }
            }
            """.trimIndent(),
        )
        assertBindingType("code", "u64")
        assertInferredTypeAt(offsetOf("=> code") + 3, "u64")
        assertNoErrors(file)
    }

    // ------------------------------------------------------------------
    // String literal PSI (STRING_LITERAL / holes)
    // ------------------------------------------------------------------

    fun testInterpolatedStringLiteralTypesAndChains() {
        val file = configure(
            """
            struct Point { x: u64 }
            fn f(name: str, p: Point) -> u64 {
                let plain = "hello"
                let interp = "hi ${'$'}name and ${'$'}{p.x}"
                let trimmed = interp.trim()
                let n = "hi ${'$'}{p.x}".trim().len()
                let hole = "${'$'}{p.x}"
                let k = hole.len()
                let nested = "a ${'$'}{ "b ${'$'}{name}".trim() } c"
                n + k
            }
            """.trimIndent(),
        )
        assertBindingType("plain", "str")
        assertBindingType("interp", "str")
        assertBindingType("trimmed", "str")
        assertBindingType("n", "u64")
        assertBindingType("hole", "str")
        assertBindingType("k", "u64")
        assertBindingType("nested", "str")
        assertFieldResolvesAt(
            offsetOf("and ${'$'}{p.x}") + "and ${'$'}{p.".length,
            "x",
            offsetOf("x: u64"),
        )
        assertNoErrors(file)
    }

    fun testBlockStringLiteralTypesAndChains() {
        val code = "fn f(name: str) -> u64 {\n" +
            "    let block = \"\"\"\n" +
            "hi ${'$'}name\n" +
            "\"\"\"\n" +
            "    let trimmed = block.trim()\n" +
            "    let n = block.trim().len()\n" +
            "    n\n" +
            "}"
        val file = configure(code)
        assertBindingType("block", "str")
        assertBindingType("trimmed", "str")
        assertBindingType("n", "u64")
        assertNoErrors(file)
    }

    fun testRawByteAndCStringTypesStayCorrect() {
        val file = configure(
            """
            fn f() -> u64 {
                let raw = r"raw ${'$'}not_a_hole"
                let rawLen = raw.len()
                let bytes = b"AB"
                let bytesLen = bytes.len()
                let cstr = c"AB"
                let cLen = cstr.len()
                rawLen + bytesLen + cLen
            }
            """.trimIndent(),
        )
        assertBindingType("raw", "str")
        assertBindingType("rawLen", "u64")
        assertBindingType("bytes", "[u8; ?]")
        assertBindingType("bytesLen", "u64")
        assertBindingType("cstr", "str")
        assertBindingType("cLen", "u64")
        assertNoErrors(file)
    }

    // ------------------------------------------------------------------
    // Full expression AST coverage
    // ------------------------------------------------------------------

    fun testExpressionAstVariantsInference() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn get() -> Option<Point> { Option.None }
            fn f(p: Point, xs: Vec<Point>) -> u64 {
                let a = (p)
                let t = (p.x, p.y)
                let pair = (p, p)
                let first = pair.0
                let list = [p, p]
                let comp = [q.x * 2 for q in xs]
                let neg = -p.x
                let ok = !false && p.x > 1
                let range = 0..p.x
                let idx = xs[0]
                let field = idx.x
                let maybe = get()?
                let m = [1, 2][0]
                let n = (if p.x > 0 { p } else { p }).x
                let r = first.x + field + n + m + comp.len() + maybe.x
                r
            }
            """.trimIndent(),
        )
        assertBindingType("a", "Point")
        assertBindingType("t", "(u64, u64)")
        assertBindingType("pair", "(Point, Point)")
        assertBindingType("first", "Point")
        assertBindingType("list", "Vec<Point>")
        assertBindingType("comp", "Vec<u64>")
        assertBindingType("neg", "u64")
        assertBindingType("ok", "bool")
        assertBindingType("range", "Range<u64>")
        assertBindingType("idx", "Point")
        assertBindingType("field", "u64")
        assertBindingType("maybe", "Point")
        assertBindingType("m", "u64")
        assertBindingType("n", "u64")
        assertInferredTypeAt(offsetOf("first.x") + 0, "Point")
        assertInferredTypeAt(offsetOf("idx.x") + 0, "Point")
        assertInferredTypeAt(offsetOf("(if p.x > 0 { p } else { p }).x") + "(if p.x > 0 { p } else { p }).".length, "u64")
        assertNoErrors(file)
    }
}
