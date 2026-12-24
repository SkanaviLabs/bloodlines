// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel

/**
 * Parsing, lexical scoping, navigation, Find Usages and Rename for binders in
 * destructuring parameters (tuple, struct, enum and nested patterns) of
 * functions, tests, props and closures. Blood has no such parameters: every
 * one is a syntax error, but its names still resolve.
 */
class BloodDestructuringParameterTest : BloodLightTestCase() {

    private fun binders(file: BloodFile = myFixture.file as BloodFile): List<BloodNamedElementImpl> =
        namedElements(file).filter { it.kind === T.BINDER }

    /** Binders declared inside a destructuring parameter pattern (fn/test/prop/closure). */
    private fun parameterPatternBinders(file: BloodFile = myFixture.file as BloodFile): List<BloodNamedElementImpl> =
        binders(file).filter { binder ->
            var ancestor: PsiElement? = binder.parent
            var foundParam = false
            while (ancestor != null && ancestor.node.elementType !== T.PARAM && ancestor.node.elementType !== T.LET_DECL) {
                if (ancestor.node.elementType === T.CLOSURE || ancestor.node.elementType === T.BLOCK) break
                ancestor = ancestor.parent
            }
            if (ancestor?.node?.elementType === T.PARAM) foundParam = true
            foundParam
        }

    private fun binder(file: BloodFile, name: String): BloodNamedElementImpl =
        binders(file).first { it.name == name }

    private fun model(file: BloodFile): BloodFileModel =
        ReadAction.compute<BloodFileModel, RuntimeException> { BloodFileModel.get(file) }

    fun testTupleDestructuringParameterScopeNavigationFindUsagesAndRename() {
        val file = configure(
            """
            fn add((a, b): (u64, u64)) -> u64 {
                let c = a + b
                c + a
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name")

        val declared = parameterPatternBinders(file)
        assertEquals(listOf("a", "b"), declared.map { it.name })
        val a = declared.first { it.name == "a" }
        val b = declared.first { it.name == "b" }

        // The parameter wrapper is a PARAM node, not a named element of its own.
        assertNull(
            namedElements(file).firstOrNull { it.kind === T.PARAM },
        )
        var wrapper: PsiElement? = a.parent
        while (wrapper != null && wrapper.node.elementType !== T.PARAM) wrapper = wrapper.parent
        assertNotNull("Tuple binder should live inside a PARAM wrapper", wrapper)

        val aOffsets = listOf(
            file.text.indexOf("let c = a") + "let c = ".length,
            file.text.indexOf("c + a") + "c + ".length,
        )
        for (offset in aOffsets) assertEquals(a, resolveAt(offset))
        val bOffset = file.text.indexOf("a + b") + "a + ".length
        assertEquals(b, resolveAt(bOffset))

        val fn = namedElements(file).single { it.kind === T.FN_DECL }
        val binding = model(file).resolveLocal("a", aOffsets.first())
        assertNotNull("Expected a local binding for a", binding)
        assertEquals(a, binding!!.element)
        assertEquals(fn.textRange.startOffset, binding.visibleStart)
        assertEquals(fn.textRange.endOffset, binding.visibleEnd)

        assertEquals(2, myFixture.findUsages(a).size)
        assertEquals(1, myFixture.findUsages(b).size)

        myFixture.renameElement(a, "left")
        myFixture.checkResult(
            """
            fn add((left, b): (u64, u64)) -> u64 {
                let c = left + b
                c + left
            }
            """.trimIndent(),
        )
    }

    fun testStructPatternParameterNamedFieldsNestingRawIdentifierAndWildcard() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            struct Line { start: Point, qty: u64, r#type: u64 }
            fn total(Line { start: Point { x, y: _ }, qty, r#type }: Line) -> u64 {
                x + qty + r#type
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name")

        val declared = binders(file)
        assertEquals(listOf("x", "qty", "type"), declared.map { it.name })
        assertTrue("Wildcard y: _ must not bind", declared.none { it.name == "y" })
        val x = binder(file, "x")
        val qty = binder(file, "qty")
        val raw = binder(file, "type")
        assertEquals("r#type", raw.nameIdentifier?.text)

        assertEquals(x, resolveAt(file.text.indexOf("x + qty")))
        assertEquals(qty, resolveAt(file.text.indexOf("+ qty") + 2))
        assertEquals(raw, resolveAt(file.text.lastIndexOf("r#type") ))

        val fn = namedElements(file).single { it.kind === T.FN_DECL }
        val xBinding = model(file).resolveLocal("x", file.text.indexOf("x + qty"))!!
        assertEquals(fn.textRange.startOffset, xBinding.visibleStart)
        assertEquals(fn.textRange.endOffset, xBinding.visibleEnd)

        assertEquals(1, myFixture.findUsages(x).size)
        assertEquals(1, myFixture.findUsages(qty).size)
        assertEquals(1, myFixture.findUsages(raw).size)

        myFixture.renameElement(raw, "kind")
        myFixture.checkResult(
            """
            struct Point { x: u64, y: u64 }
            struct Line { start: Point, qty: u64, r#type: u64 }
            fn total(Line { start: Point { x, y: _ }, qty, r#type: kind }: Line) -> u64 {
                x + qty + kind
            }
            """.trimIndent(),
        )
    }

    fun testEnumAndTuplePatternParametersBindAndExcludeWildcard() {
        val file = configure(
            """
            fn unwrap(.Some(v): Option<u64>) -> u64 { v + v }
            fn none(Option.None: Option<u64>) -> u64 { 0 }
            fn first((a, _): (u64, u64)) -> u64 { a }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name", "a parameter is a single name", "a parameter is a single name")

        val declared = binders(file)
        assertEquals(listOf("v", "a"), declared.map { it.name })
        val v = binder(file, "v")
        val a = binder(file, "a")
        assertEquals(2, myFixture.findUsages(v).size)
        assertEquals(1, myFixture.findUsages(a).size)
        assertEquals(v, resolveAt(file.text.indexOf("v + v")))
        assertEquals(a, resolveAt(file.text.indexOf("-> u64 { a }") + "-> u64 { ".length))

        myFixture.renameElement(v, "payload")
        myFixture.checkResult(
            """
            fn unwrap(.Some(payload): Option<u64>) -> u64 { payload + payload }
            fn none(Option.None: Option<u64>) -> u64 { 0 }
            fn first((a, _): (u64, u64)) -> u64 { a }
            """.trimIndent(),
        )
    }

    fun testTestAndPropDestructuringParametersAreScopedAndRenameSeparately() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            test "test args" (Point { x, y }: Point) {
                assert x + y == 3
            }
            prop "prop args" (Point { x, y }: Point) {
                x + y > 0
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name", "a parameter is a single name")

        val declared = binders(file)
        assertEquals(listOf("x", "y", "x", "y"), declared.map { it.name })
        val testX = declared[0]
        val propX = declared[2]

        val testBodyX = file.text.indexOf("assert x") + "assert ".length
        val propBodyX = file.text.indexOf("x + y > 0")
        assertEquals("test parameter x", testX, resolveAt(testBodyX))
        assertEquals("prop parameter x", propX, resolveAt(propBodyX))
        assertEquals(1, myFixture.findUsages(testX).size)
        assertEquals(1, myFixture.findUsages(propX).size)

        myFixture.renameElement(testX, "width")
        myFixture.checkResult(
            """
            struct Point { x: u64, y: u64 }
            test "test args" (Point { x: width, y }: Point) {
                assert width + y == 3
            }
            prop "prop args" (Point { x, y }: Point) {
                x + y > 0
            }
            """.trimIndent(),
        )
    }

    fun testClosureDestructuringParametersScopeFindUsagesAndRename() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(xs: Vec<Point>) -> u64 {
                let a = xs.map(|Point { x, y }| x + y)
                let b = xs.map(|(p, q)| p + q)
                a + b
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name", "a parameter is a single name")

        val declared = parameterPatternBinders(file)
        assertEquals(listOf("x", "y", "p", "q"), declared.map { it.name })
        val x = binder(file, "x")
        val y = binder(file, "y")
        val p = binder(file, "p")
        val q = binder(file, "q")

        val xUse = file.text.indexOf("x + y")
        val yUse = file.text.indexOf("+ y") + 2
        val pUse = file.text.indexOf("p + q")
        val qUse = file.text.indexOf("+ q") + 2
        assertEquals(x, resolveAt(xUse))
        assertEquals(y, resolveAt(yUse))
        assertEquals(p, resolveAt(pUse))
        assertEquals(q, resolveAt(qUse))

        // Closure parameter binders stop at the end of their closure.
        val afterClosures = file.text.indexOf("a + b")
        assertNotNull(model(file).resolveLocal("x", xUse))
        assertNull("Closure binder x must not leak past the closure", model(file).resolveLocal("x", afterClosures))
        assertNull("Closure binder p must not leak past the closure", model(file).resolveLocal("p", afterClosures))

        assertEquals(1, myFixture.findUsages(x).size)
        assertEquals(1, myFixture.findUsages(p).size)

        myFixture.renameElement(x, "xCoord")
        myFixture.checkResult(
            """
            struct Point { x: u64, y: u64 }
            fn f(xs: Vec<Point>) -> u64 {
                let a = xs.map(|Point { x: xCoord, y }| xCoord + y)
                let b = xs.map(|(p, q)| p + q)
                a + b
            }
            """.trimIndent(),
        )
    }

    fun testDestructuringParameterShadowingAndLetRhsRule() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(Point { x, y }: Point) -> u64 {
                let x = x + 1
                x
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name")

        val declared = binders(file)
        val paramX = declared.first { it.kind === T.BINDER && it.name == "x" && it.parent.node.elementType === T.PARAM }
        val letX = declared.single { it.name == "x" && it.parent.node.elementType === T.LET_DECL }

        val rhsX = file.text.indexOf("x + 1")
        val trailingX = file.text.lastIndexOf("x")
        assertEquals("RHS x must resolve to the parameter binder", paramX, resolveAt(rhsX))
        assertEquals("Trailing x must resolve to the let binder", letX, resolveAt(trailingX))

        assertEquals(1, myFixture.findUsages(paramX).size)
        assertEquals(1, myFixture.findUsages(letX).size)

        myFixture.renameElement(paramX, "base")
        myFixture.checkResult(
            """
            struct Point { x: u64, y: u64 }
            fn f(Point { x: base, y }: Point) -> u64 {
                let x = base + 1
                x
            }
            """.trimIndent(),
        )
    }

    fun testWildcardParametersNeverDeclareBinders() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(_: u64, (a, _): (u64, u64), Point { x: _ }: Point) -> u64 { a }
            fn g(xs: Vec<u64>) -> u64 {
                xs.map { _, v => v }
            }
            """.trimIndent(),
        )
        assertErrors(file, "a parameter is a single name", "a parameter is a single name")

        val declared = binders(file)
        assertEquals(listOf("a", "v"), declared.map { it.name })
        assertTrue(declared.none { it.name == "_" || it.name == "x" || it.name == "y" })
        assertEquals(declared.first { it.name == "a" }, resolveAt(file.text.indexOf("-> u64 { a }") + "-> u64 { ".length))
        assertEquals(declared.first { it.name == "v" }, resolveAt(file.text.indexOf("=> v }") + "=> ".length))
    }

    fun testComprehensionForBinderIsScopedToBracketExpression() {
        val file = configure(
            """
            fn double(v: Vec<u64>) -> Vec<u64> {
                let xs = [e * 2 for e in v]
                xs
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val e = binders(file).single { it.name == "e" }
        val eUse = file.text.indexOf("e * 2")
        assertEquals(e, resolveAt(eUse))
        val binding = model(file).resolveLocal("e", eUse)
        assertNotNull("Comprehension binder e must be visible in the element expression", binding)
        assertTrue(binding!!.visibleStart <= eUse && eUse < binding.visibleEnd)
        val afterComprehension = file.text.indexOf("xs\n") // after the bracket expression
        assertNull("Comprehension binder must not escape the brackets", model(file).resolveLocal("e", afterComprehension))
        assertEquals(1, myFixture.findUsages(e).size)

        myFixture.renameElement(e, "item")
        myFixture.checkResult(
            """
            fn double(v: Vec<u64>) -> Vec<u64> {
                let xs = [item * 2 for item in v]
                xs
            }
            """.trimIndent(),
        )
    }

    fun testParenthesizedIsConditionPatternBinderScope() {
        val file = configure(
            """
            fn f(o: Option<u64>) -> u64 {
                let out = if (o is .Some(v)) { v } else { 0 }
                out
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val v = binders(file).single { it.name == "v" }
        val vUse = file.text.indexOf("{ v }") + "{ ".length
        assertEquals(v, resolveAt(vUse))

        val outUse = file.text.lastIndexOf("out")
        assertNull("The condition binder must not escape the if expression", model(file).resolveLocal("v", outUse))
        val binding = model(file).resolveLocal("v", vUse)
        assertNotNull(binding)
        assertTrue(binding!!.visibleStart <= vUse && vUse < binding.visibleEnd)

        assertEquals(1, myFixture.findUsages(v).size)
    }
}
