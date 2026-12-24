// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Focused resolution regressions for comparison/angle ambiguity, generic call
 * type arguments, turbofish calls, and match-arm binders in control-flow
 * headers.
 */
class BloodResolutionRegressionTest : BloodLightTestCase() {

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val text = myFixture.file.text
        val idx = text.indexOf(snippet)
        assertTrue("Snippet not found in test file: $snippet", idx >= 0)
        return idx + plus
    }

    private fun refAt(offset: Int, text: String): BloodReferenceExprImpl {
        val ref = references().firstOrNull { it.textRange.startOffset == offset && it.text == text }
        assertNotNull("Expected reference `$text` at $offset", ref)
        return ref!!
    }

    private fun resolvedNamedAt(offset: Int, expectedName: String, expectedKind: IElementType? = null): BloodNamedElementImpl {
        val target = resolveAt(offset)
        assertNotNull("Expected the reference at $offset to resolve", target)
        assertTrue(
            "Expected BloodNamedElementImpl at $offset, got ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals("Resolved name at $offset", expectedName, named.name)
        if (expectedKind != null) assertEquals("Resolved kind at $offset", expectedKind, named.kind)
        return named
    }

    private fun assertResolvesToBinder(offset: Int, expectedName: String, expectedOffset: Int) {
        val named = resolvedNamedAt(offset, expectedName, T.BINDER)
        assertEquals("Resolved binder offset for `$expectedName`", expectedOffset, named.textOffset)
    }

    // ------------------------------------------------------------------
    // H-B: comparison conditions vs expression type arguments
    // ------------------------------------------------------------------

    fun testComparisonConditionKeepsBothDlenReferences() {
        val code = """
            fn probe(dlen: u64) -> u64 {
                if dlen < 328u64 || dlen > (1u64 << 60) { 0 }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val text = file.text

        val first = text.indexOf("dlen < 328u64")
        val second = text.indexOf("|| dlen >") + "|| ".length
        assertTrue("Expected two distinct dlen condition sites", first != second)

        val firstRef = refAt(first, "dlen")
        val secondRef = refAt(second, "dlen")
        assertEquals("Both condition dlen occurrences must be references", 2, references(file).count { it.text == "dlen" })
        val conditionStart = text.indexOf("if dlen")
        val conditionEnd = text.indexOf("{ 0 }", conditionStart)
        assertTrue(firstRef.textRange.startOffset in conditionStart until conditionEnd)
        assertTrue(secondRef.textRange.startOffset in conditionStart until conditionEnd)

        val dlenDecl = namedElementsByName("dlen").single()
        assertEquals(T.PARAM, dlenDecl.kind)
        assertEquals(text.indexOf("dlen: u64"), dlenDecl.textOffset)

        val firstTarget = resolveAt(first)
        val secondTarget = resolveAt(second)
        assertTrue("First dlen must resolve to the parameter", firstTarget is BloodNamedElementImpl && firstTarget.kind === T.PARAM)
        assertTrue("Second dlen must resolve to the parameter", secondTarget is BloodNamedElementImpl && secondTarget.kind === T.PARAM)
        assertEquals("Both dlen references must resolve to the same binder", firstTarget, secondTarget)
        assertEquals(dlenDecl, firstTarget)

        val contextual = PsiTreeUtil.findChildrenOfType(file, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === T.CONTEXTUAL_KEYWORD }
            .map { it.text }
        assertTrue("Comparison condition must not create contextual type arguments, got $contextual", contextual.isEmpty())
    }

    fun testLogicalComparisonConditionKeepsOperandReferences() {
        val code = """
            fn probe(a: u64, b: u64, c: u64, d: u64) -> u64 {
                if a < b && c > (d) { 0 }
                0
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val aOffset = offsetOf("if a < b && c > (d)", "if ".length)
        val bOffset = offsetOf("a < b", "a < ".length)
        val cOffset = offsetOf("&& c >", "&& ".length)
        val dOffset = offsetOf("(d)", 1)
        refAt(aOffset, "a")
        refAt(bOffset, "b")
        refAt(cOffset, "c")
        refAt(dOffset, "d")

        resolvedNamedAt(aOffset, "a", T.PARAM)
        resolvedNamedAt(bOffset, "b", T.PARAM)
        resolvedNamedAt(cOffset, "c", T.PARAM)
        resolvedNamedAt(dOffset, "d", T.PARAM)
    }

    fun testCallArgumentComparisonsKeepInnerValueReferences() {
        val code = """
            fn probe(x: u64, y: u64, z: u64, w: u64) -> u64 {
                f(x < y, z >= (w))
                0
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val callBase = offsetOf("f(x < y, z >= (w))")
        val xOffset = callBase + "f(".length
        val yOffset = offsetOf("x < y", "x < ".length)
        val zOffset = offsetOf(", z >=", ", ".length)
        val wOffset = offsetOf("(w)", 1)
        refAt(callBase, "f")
        refAt(xOffset, "x")
        refAt(yOffset, "y")
        refAt(zOffset, "z")
        refAt(wOffset, "w")

        resolvedNamedAt(xOffset, "x", T.PARAM)
        resolvedNamedAt(yOffset, "y", T.PARAM)
        resolvedNamedAt(zOffset, "z", T.PARAM)
        resolvedNamedAt(wOffset, "w", T.PARAM)
    }

    fun testAmbiguousAngleExpressionKeepsMiddleAndRightReferences() {
        val code = """
            fn probe(a: u64, b: u64, c: u64) -> u64 {
                let r = a < b >= (c)
                r
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val aOffset = offsetOf("a < b >= (c)")
        val bOffset = offsetOf("b >=", 0)
        val cOffset = offsetOf("(c)", 1)
        refAt(aOffset, "a")
        refAt(bOffset, "b")
        refAt(cOffset, "c")

        resolvedNamedAt(aOffset, "a", T.PARAM)
        resolvedNamedAt(bOffset, "b", T.PARAM)
        resolvedNamedAt(cOffset, "c", T.PARAM)
    }

    fun testGenericCallTypeArgumentsNeverResolveAsValueLocals() {
        val code = """
            fn f<T>(x: T) -> T { x }
            fn run() -> u64 {
                let buf = 1
                let u8 = 2
                let x = 3
                let y = 4
                f<buf<u8>>(x) + f<[u8;32]>(y)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertEquals(T.BINDER, namedElementsByName("buf").single().kind)
        assertEquals(T.BINDER, namedElementsByName("u8").single().kind)

        val firstCall = "f<buf<u8>>(x)"
        val firstBase = offsetOf(firstCall)
        val bufTypeOffset = firstBase + "f<".length
        val u8TypeOffset = firstBase + "f<buf<".length
        val xValueOffset = firstBase + "f<buf<u8>>(".length
        assertNull("Type argument `buf` must not resolve to local `buf`", resolveAt(bufTypeOffset))
        assertNull("Type argument `u8` must not resolve to local `u8`", resolveAt(u8TypeOffset))
        assertResolvesToBinder(xValueOffset, "x", offsetOf("let x") + "let ".length)

        val secondCall = "f<[u8;32]>(y)"
        val secondBase = offsetOf(secondCall)
        val u8ArrayTypeOffset = secondBase + "f<[".length
        val yValueOffset = secondBase + "f<[u8;32]>(".length
        assertNull(
            "Type argument `u8` inside `[u8;32]` must not resolve to local `u8`",
            resolveAt(u8ArrayTypeOffset),
        )
        assertResolvesToBinder(yValueOffset, "y", offsetOf("let y") + "let ".length)
    }

    // ------------------------------------------------------------------
    // Turbofish calls
    // ------------------------------------------------------------------

    private fun assertCalleeReferenceResolves(identifierOffset: Int, expectedName: String) {
        val ref = references().firstOrNull {
            it.textRange.startOffset <= identifierOffset && identifierOffset < it.textRange.endOffset
        }
        assertNotNull("Expected a callee reference covering offset $identifierOffset", ref)
        val target = ReadAction.compute<PsiElement?, RuntimeException> {
            ref!!.reference.resolve()
        }
        assertTrue(
            "Expected callee reference `${ref!!.text}` to resolve to `$expectedName`, got ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl && target.name == expectedName && target.kind === T.FN_DECL,
        )
    }

    private fun assertNotLocalBinder(target: PsiElement?, name: String) {
        assertFalse(
            "Type argument `$name` must not resolve to a same-named local binder",
            target is BloodNamedElementImpl && target.kind === T.BINDER && target.name == name,
        )
    }

    fun testTurbofishCalleeAndValueReferencesSurvive() {
        val code = """
            fn show<T>(x: T) -> T { x }
            fn runner(hits: u64) -> u64 {
                let u64 = 10
                ${'$'}show::<u64>(${'$'}hits) + show::<u64>(hits)
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "type arguments follow the name directly", "type arguments follow the name directly")
        val text = file.text

        val localU64 = namedElementsByName("u64").single()
        assertEquals("Expected a local binder named u64", T.BINDER, localU64.kind)
        assertEquals(text.indexOf("let u64") + "let ".length, localU64.textOffset)
        val hitsDecl = namedElementsByName("hits").single()
        assertEquals(T.PARAM, hitsDecl.kind)

        val firstCall = "\$show::<u64>(\$hits)"
        val firstBase = offsetOf(firstCall)
        val firstShowOffset = firstBase + "\$".length
        val firstTypeArgOffset = firstBase + "\$show::<".length
        val firstHitsOffset = firstBase + "\$show::<u64>(\$".length

        val secondCall = "show::<u64>(hits)"
        val secondBase = offsetOf(secondCall)
        val secondTypeArgOffset = secondBase + "show::<".length
        val secondHitsOffset = secondBase + "show::<u64>(".length

        // Callee references survive; the host reference may cover `show` or `$show`,
        // so only require a reference covering the `show` identifier itself.
        assertCalleeReferenceResolves(firstShowOffset, "show")
        assertCalleeReferenceResolves(secondBase, "show")

        // `u64` in turbofish type arguments must not resolve to the same-named local.
        assertNotLocalBinder(resolveAt(firstTypeArgOffset), "u64")
        assertNotLocalBinder(resolveAt(secondTypeArgOffset), "u64")

        // Value arguments still resolve to the parameter.
        val firstHitsTarget = resolveAt(firstHitsOffset)
        assertTrue(
            "`\$hits` value argument must resolve to parameter hits",
            firstHitsTarget is BloodNamedElementImpl && firstHitsTarget.name == "hits" && firstHitsTarget.kind === T.PARAM,
        )
        assertEquals(hitsDecl, firstHitsTarget)
        val secondHitsTarget = resolveAt(secondHitsOffset)
        assertTrue(
            "`hits` value argument must resolve to parameter hits",
            secondHitsTarget is BloodNamedElementImpl && secondHitsTarget.name == "hits" && secondHitsTarget.kind === T.PARAM,
        )
        assertEquals(hitsDecl, secondHitsTarget)
    }
}
