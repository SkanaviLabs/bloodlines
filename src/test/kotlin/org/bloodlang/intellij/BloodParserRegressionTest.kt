// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Focused regression tests for the final parser re-audit findings:
 * `if`/`while` conditions that are `match` expressions, trailing closures in
 * match scrutinees, and shorthand `if` bodies followed by a parenthesized
 * statement on the next line.
 */
class BloodParserRegressionTest : BloodLightTestCase() {

    private fun elementsOfType(file: PsiFile, type: IElementType): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(file, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun directChildElementsOfType(parent: PsiElement, type: IElementType): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = parent.node.firstChildNode
        while (child != null) {
            if (child.elementType === type) result.add(child.psi)
            child = child.treeNext
        }
        return result
    }

    private fun ancestors(element: PsiElement): List<IElementType> {
        val result = ArrayList<IElementType>()
        var parent = element.parent
        while (parent != null && parent !is PsiFile) {
            result.add(parent.node.elementType)
            parent = parent.parent
        }
        return result
    }

    private fun refAt(offset: Int, text: String): BloodReferenceExprImpl {
        val ref = references().firstOrNull { it.textRange.startOffset == offset && it.text == text }
        assertNotNull("Expected reference `$text` at $offset", ref)
        return ref!!
    }

    private fun resolvedNamedAt(offset: Int, expectedName: String, expectedKind: IElementType): BloodNamedElementImpl {
        val target = resolveAt(offset)
        assertTrue(
            "Expected a BloodNamedElementImpl at $offset, got ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals("Resolved name at $offset", expectedName, named.name)
        assertEquals("Resolved kind at $offset", expectedKind, named.kind)
        return named
    }

    // ------------------------------------------------------------------
    // H-A: `if match ... { arms } { body }` / `while match ... { arms } { body }`
    // ------------------------------------------------------------------

    fun testIfMatchArmsAndOuterBodyDoNotStealEachOther() {
        val code = """
            enum BoundKind { Strict, Loose }
            fn use(v: u64) -> u64 { v }
            fn f(bound: Option<u64>, a: u64, b: u64) -> u64 {
                if match bound { BoundKind.Strict => a, .Some(v) => b } { use(v) }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val text = file.text

        val matchExprs = elementsOfType(file, T.MATCH_EXPR)
        assertEquals("Expected one MATCH_EXPR in the if condition", 1, matchExprs.size)
        val matchExpr = matchExprs.single()

        val arms = elementsOfType(file, T.MATCH_ARM)
        assertEquals("Expected both match arms", 2, arms.size)
        for (arm in arms) {
            assertTrue(
                "Match arm must live inside MATCH_EXPR, got ${ancestors(arm)}",
                ancestors(arm).contains(T.MATCH_EXPR),
            )
        }
        assertTrue("First arm must be BoundKind.Strict => a, was `${arms[0].text}`", arms[0].text.contains("BoundKind.Strict => a"))
        assertTrue("Second arm must be .Some(v) => b, was `${arms[1].text}`", arms[1].text.contains(".Some(v) => b"))
        assertTrue(
            "MATCH_EXPR must contain both arms, was `${matchExpr.text}`",
            matchExpr.textRange.containsOffset(arms[0].textRange.startOffset) &&
                matchExpr.textRange.containsOffset(arms[1].textRange.startOffset),
        )

        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Only the `.Some(v)` pattern binder is expected", listOf("v"), binders.map { it.name })
        for (bogus in listOf("BoundKind", "Strict", "Some", "None")) {
            assertTrue(
                "Path/variant `$bogus` must not be a named binder",
                namedElements(file).none { it.kind === T.BINDER && it.name == bogus },
            )
        }
        val vDecl = binders.single()
        assertEquals(text.indexOf(".Some(v)") + 6, vDecl.textOffset)

        val ifExpr = elementsOfType(file, T.IF_EXPR).single()
        val directBlocks = directChildElementsOfType(ifExpr, T.BLOCK)
        assertEquals("The outer if body must be one direct BLOCK child of IF_EXPR", 1, directBlocks.size)
        val body = directBlocks.single()
        assertTrue("The IF_EXPR body must be the `use(v)` block, got `${body.text}`", body.text.contains("use(v)"))

        val useOffset = text.indexOf("use(v)")
        val vUseOffset = useOffset + "use(".length
        refAt(useOffset, "use")
        val vRef = refAt(vUseOffset, "v")
        assertTrue(
            "The if body must contain both use and v references",
            body.textRange.containsOffset(useOffset) && body.textRange.containsOffset(vUseOffset),
        )
        assertTrue("The outer body's `v` must not be inside MATCH_EXPR", !ancestors(vRef).contains(T.MATCH_EXPR))
        assertTrue(
            "The outer body's `v` must be inside IF_EXPR and BLOCK",
            ancestors(vRef).contains(T.IF_EXPR) && ancestors(vRef).contains(T.BLOCK),
        )

        resolvedNamedAt(useOffset, "use", T.FN_DECL)
        resolvedNamedAt(text.indexOf("match bound") + "match ".length, "bound", T.PARAM)
        resolvedNamedAt(text.indexOf("BoundKind.Strict"), "BoundKind", T.ENUM_DECL)
        resolvedNamedAt(text.indexOf("Strict => a") + "Strict => ".length, "a", T.PARAM)
        resolvedNamedAt(text.indexOf(".Some(v) => b") + ".Some(v) => ".length, "b", T.PARAM)
    }

    fun testWhileMatchArmsAndOuterBodyDoNotStealEachOther() {
        val code = """
            enum BoundKind { Strict, Loose }
            fn use(v: u64) -> u64 { v }
            fn f(bound: Option<u64>, a: u64, b: u64) -> u64 {
                while match bound { BoundKind.Strict => a, .Some(v) => b } { use(v) }
                0
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val text = file.text

        val matchExprs = elementsOfType(file, T.MATCH_EXPR)
        assertEquals("Expected one MATCH_EXPR in the while condition", 1, matchExprs.size)
        val arms = elementsOfType(file, T.MATCH_ARM)
        assertEquals("Expected both match arms", 2, arms.size)
        for (arm in arms) {
            assertTrue(
                "Match arm must live inside MATCH_EXPR, got ${ancestors(arm)}",
                ancestors(arm).contains(T.MATCH_EXPR),
            )
        }

        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Only the `.Some(v)` pattern binder is expected", listOf("v"), binders.map { it.name })
        for (bogus in listOf("BoundKind", "Strict", "Some", "None")) {
            assertTrue(
                "Path/variant `$bogus` must not be a named binder",
                namedElements(file).none { it.kind === T.BINDER && it.name == bogus },
            )
        }
        assertEquals(text.indexOf(".Some(v)") + 6, binders.single().textOffset)

        val whileExpr = elementsOfType(file, T.WHILE_EXPR).single()
        val directBlocks = directChildElementsOfType(whileExpr, T.BLOCK)
        assertEquals("The outer while body must be one direct BLOCK child of WHILE_EXPR", 1, directBlocks.size)
        val body = directBlocks.single()
        assertTrue("The WHILE_EXPR body must be the `use(v)` block, got `${body.text}`", body.text.contains("use(v)"))

        val useOffset = text.indexOf("use(v)")
        val vUseOffset = useOffset + "use(".length
        refAt(useOffset, "use")
        val vRef = refAt(vUseOffset, "v")
        assertTrue(
            "The while body must contain both use and v references",
            body.textRange.containsOffset(useOffset) && body.textRange.containsOffset(vUseOffset),
        )
        assertTrue("The outer body's `v` must not be inside MATCH_EXPR", !ancestors(vRef).contains(T.MATCH_EXPR))
        assertTrue(
            "The outer body's `v` must be inside WHILE_EXPR and BLOCK",
            ancestors(vRef).contains(T.WHILE_EXPR) && ancestors(vRef).contains(T.BLOCK),
        )

        resolvedNamedAt(useOffset, "use", T.FN_DECL)
        resolvedNamedAt(text.indexOf("match bound") + "match ".length, "bound", T.PARAM)
        resolvedNamedAt(text.indexOf("BoundKind.Strict"), "BoundKind", T.ENUM_DECL)
        resolvedNamedAt(text.indexOf("Strict => a") + "Strict => ".length, "a", T.PARAM)
        resolvedNamedAt(text.indexOf(".Some(v) => b") + ".Some(v) => ".length, "b", T.PARAM)
    }

    fun testMatchScrutineeTrailingClosureStaysDistinctFromArms() {
        val code = """
            fn f(xs: Vec<u64>) -> u64 {
                match xs.filter { x => x > 0 } {
                    .Some(v) => v,
                    .None => 0,
                }
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "cannot be written unparenthesized in a `match` header")
        val text = file.text

        assertEquals(1, elementsOfType(file, T.MATCH_EXPR).size)
        val arms = elementsOfType(file, T.MATCH_ARM)
        assertEquals("Expected both match arms", 2, arms.size)
        for (arm in arms) {
            assertTrue("Arm must live inside MATCH_EXPR", ancestors(arm).contains(T.MATCH_EXPR))
            assertTrue("Arm must not be swallowed by the scrutiny closure", !ancestors(arm).contains(T.CLOSURE))
        }
        val closures = elementsOfType(file, T.CLOSURE)
        assertEquals("Expected the one scrutinee trailing closure", 1, closures.size)
        assertTrue("Closure must live in the match scrutinee", ancestors(closures.single()).contains(T.MATCH_EXPR))

        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Expected only closure x and arm binder v", listOf("x", "v"), binders.map { it.name })

        val xUse = text.indexOf("x > 0")
        val xRef = refAt(xUse, "x")
        assertTrue("Closure x usage must be inside CLOSURE", ancestors(xRef).contains(T.CLOSURE))
        assertTrue("Closure x usage must not be inside MATCH_ARM", !ancestors(xRef).contains(T.MATCH_ARM))
        resolvedNamedAt(xUse, "x", T.BINDER)
        assertEquals(text.indexOf("{ x =>") + "{ ".length, (resolveAt(xUse) as BloodNamedElementImpl).textOffset)

        val vUse = text.indexOf("v,")
        val vRef = refAt(vUse, "v")
        assertTrue("Arm v usage must be inside MATCH_ARM", ancestors(vRef).contains(T.MATCH_ARM))
        resolvedNamedAt(vUse, "v", T.BINDER)
        assertEquals(text.indexOf(".Some(v)") + 6, (resolveAt(vUse) as BloodNamedElementImpl).textOffset)
    }

    // ------------------------------------------------------------------
    // Shorthand `if cond { x }` followed by `(1)` on the next line
    // ------------------------------------------------------------------

    fun testShorthandIfBodyKeepsDirectBlockBeforeParenthesizedStatement() {
        val code = """
            fn f(cond: bool, x: u64) -> u64 {
                if cond { x }
                (1)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val text = file.text

        val ifExpr = elementsOfType(file, T.IF_EXPR).single()
        val directBlocks = directChildElementsOfType(ifExpr, T.BLOCK)
        assertEquals("Expected IF_EXPR to have one direct BLOCK body", 1, directBlocks.size)
        val body = directBlocks.single()
        assertEquals("{ x }", body.text)

        val xOffset = text.indexOf("{ x }") + "{ ".length
        val xRef = refAt(xOffset, "x")
        assertTrue("x must live in the IF_EXPR body BLOCK", body.textRange.containsOffset(xOffset))
        assertTrue("x must be inside IF_EXPR", ancestors(xRef).contains(T.IF_EXPR))
        assertTrue("x must be inside BLOCK", ancestors(xRef).contains(T.BLOCK))
        val target = resolveAt(xOffset)
        assertTrue("x in the shorthand body must resolve to parameter x", target is BloodNamedElementImpl)
        val named = target as BloodNamedElementImpl
        assertEquals("x", named.name)
        assertEquals(T.PARAM, named.kind)
        assertEquals(text.indexOf("x: u64"), named.textOffset)

        val parenOffset = text.indexOf("(1)")
        assertFalse(
            "The next line's `(1)` must not be swallowed into IF_EXPR",
            ifExpr.textRange.containsOffset(parenOffset),
        )
    }
}
