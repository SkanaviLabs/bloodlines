// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Name resolution through interpolated strings. The references inside holes are
 * ordinary BloodReferenceExprImpl nodes owned by STRING_HOLE, so the existing
 * lexical/top-level/member resolution chain must work on them unchanged.
 */
class BloodInterpolationResolutionTest : BloodLightTestCase() {

    private fun holeRefs() = references(myFixture.file).filter { ref ->
        var parent: PsiElement? = ref.parent
        var inHole = false
        while (parent != null && parent !is com.intellij.psi.PsiFile) {
            if (parent.node.elementType === T.STRING_HOLE) {
                inHole = true
                break
            }
            parent = parent.parent
        }
        inHole
    }

    private fun assertResolvesAt(offset: Int, expected: BloodNamedElementImpl, message: String = "") {
        val target = resolveAt(offset)
        assertNotNull("$message: expected resolution at offset $offset", target)
        assertTrue(
            "$message: expected BloodNamedElementImpl, got ${target?.javaClass?.simpleName}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals("$message: resolved name", expected.name, named.name)
        assertEquals("$message: resolved declaration range", expected.textRange, named.textRange)
        assertEquals("$message: resolved declaration kind", expected.kind, named.kind)
    }

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val index = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found: $snippet", index >= 0)
        return index + plus
    }

    fun testLocalResolvesThroughShortAndBracedHoles() {
        val code = """
            fn f() -> str {
                let who = "world"
                "hi ${'$'}who and ${'$'}{who} and ${'$'}who."
            }
        """.trimIndent()
        configure(code)
        val declaration = namedElementsByName("who").single()
        assertEquals(T.BINDER, declaration.kind)

        val references = holeRefs()
        assertEquals(3, references.size)
        assertTrue(references.all { it.text == "who" })
        for (ref in references) {
            assertEquals(T.STRING_HOLE, ref.parent.node.elementType)
            assertResolvesAt(ref.textRange.startOffset, declaration)
        }
    }

    fun testParameterShadowedByLocalResolvesCorrectlyInHoles() {
        val code = """
            fn f(name: str) -> str {
                let inner = {
                    let name = "inner"
                    "nested ${'$'}name ${'$'}{name}"
                }
                "outer ${'$'}name ${'$'}{name}"
            }
        """.trimIndent()
        configure(code)
        val boundNames = namedElementsByName("name")
        val parameter = boundNames.single { it.kind === T.PARAM }
        val local = boundNames.single { it.kind === T.BINDER }

        val innerStart = code.indexOf("let name = \"inner\"")
        val innerShort = code.indexOf("\$name", innerStart) + 1
        val innerBraced = code.indexOf("\${name}", innerStart) + 2
        val outerStart = code.indexOf("\"outer")
        val outerShort = code.indexOf("\$name", outerStart) + 1
        val outerBraced = code.indexOf("\${name}", outerStart) + 2

        assertResolvesAt(innerShort, local, "nested short hole")
        assertResolvesAt(innerBraced, local, "nested braced hole")
        assertResolvesAt(outerShort, parameter, "outer short hole")
        assertResolvesAt(outerBraced, parameter, "outer braced hole")
    }

    fun testLetRightHandSideRuleAppliesInsideHoleInitializer() {
        val code = """
            fn f() -> str {
                let x = 1
                let x = "${'$'}{x}"
                "${'$'}x"
            }
        """.trimIndent()
        configure(code)
        val xBindings = namedElementsByName("x")
        assertEquals(2, xBindings.size)
        val first = xBindings.minByOrNull { it.textRange.startOffset }!!
        val second = xBindings.maxByOrNull { it.textRange.startOffset }!!

        val inInitializer = code.indexOf("\${x}") + 2
        val after = code.indexOf("\$x", code.indexOf("\${x}") + 1) + 1
        assertResolvesAt(inInitializer, first, "hole in the second let initializer resolves the previous binding")
        assertResolvesAt(after, second, "hole after the second let resolves the new binding")
    }

    fun testMatchArmAndClosureBindersResolveFromNestedHoles() {
        val code = """
            fn f(x: Option<u64>) -> str {
                let s = "${'$'}{ match x {
                    .Some(v) => "v = ${'$'}{v + 1} and ${'$'}{ "${'$'}{v}" }",
                    .None => "none",
                } }"
                let t = "${'$'}{ [1, 2].map { item => "${'$'}{item + 1}" }.len() }"
                s
            }
        """.trimIndent()
        configure(code)

        val vBinder = namedElementsByName("v").single()
        assertEquals(T.BINDER, vBinder.kind)
        val itemBinder = namedElementsByName("item").single()
        assertEquals(T.BINDER, itemBinder.kind)

        val vPlus = code.indexOf("v + 1")
        val nestedV = code.indexOf("v}\" }", vPlus) + 0
        assertResolvesAt(vPlus, vBinder, "match arm binder in first arm string hole")
        assertResolvesAt(nestedV, vBinder, "match arm binder in nested string hole")

        val itemPlus = code.indexOf("item + 1")
        assertResolvesAt(itemPlus, itemBinder, "closure binder in nested string hole")

        // The holes are nested: the reference in `${v}` belongs to a STRING_LITERAL inside a STRING_HOLE.
        val nestedRef = holeRefs().single { it.textRange.startOffset == nestedV }
        assertTrue(
            "Reference inside the nested string must be isolated in STRING_HOLE",
            nestedRef.parent.node.elementType === T.STRING_HOLE,
        )
        val itemRef = holeRefs().single { it.textRange.startOffset == itemPlus }
        assertTrue(
            "Closure-body reference must live inside the interpolation hole under STRING_HOLE",
            generateSequence(itemRef.parent) { it.parent }.any { it.node.elementType === T.STRING_HOLE },
        )
    }

    fun testTopLevelConstFunctionAndCompanionResolveInsideHoles() {
        val code = """
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty * 3 }
            const LIMIT: u64 = 10
            fn helper(n: u64) -> u64 { n + LIMIT }
            fn f(l: Line) -> str {
                "total ${'$'}{Line.total(l)} limit ${'$'}{LIMIT} helper ${'$'}{helper(2)}"
            }
        """.trimIndent()
        configure(code)

        val lineStruct = namedElementsByName("Line").single { it.kind === T.STRUCT_DECL }
        val companion = namedElementsByName("total").single()
        assertEquals(T.FN_DECL, companion.kind)
        assertTrue("Expected companion declaration", companion.isCompanion)
        val limit = namedElementsByName("LIMIT").single()
        assertEquals(T.CONST_DECL, limit.kind)
        val helper = namedElementsByName("helper").single()
        assertEquals(T.FN_DECL, helper.kind)
        val fParam = namedElementsByName("l").first { it.textOffset > code.indexOf("fn f(") }

        assertResolvesAt(code.indexOf("Line.total(l)"), lineStruct, "type name inside member path in hole")
        assertResolvesAt(code.indexOf("total(l)"), companion, "companion member inside hole")
        assertResolvesAt(code.indexOf("l)", code.indexOf("total(")), fParam, "parameter argument inside hole")
        assertResolvesAt(code.indexOf("LIMIT}") , limit, "const inside hole")
        assertResolvesAt(code.indexOf("helper(2)"), helper, "top-level function inside hole")
    }

    fun testTextRawByteCDollarEscapeAndNumberHolesCreateNoReferences() {
        val code = """
            fn f(ghost: str) -> str {
                let raw = r#"${'$'}ghost ${'$'}{ghost}"#
                let bytes = b"${'$'}ghost ${'$'}{ghost}"
                let cstr = c"${'$'}ghost ${'$'}{ghost}"
                let ordinary = "${'$'}${'$'}ghost ${'$'}{5} ${'$'}5 \${'$'}ghost"
                "${'$'}{raw}"
            }
        """.trimIndent()
        configure(code)
        assertTrue(
            "No reference may resolve from raw/b/C/$$/text content",
            holeRefs().map { it.text } == listOf("raw"),
        )
        assertTrue(
            "Parameter ghost must not be referenced from literal text",
            references(myFixture.file).none { it.text == "ghost" },
        )
    }

    fun testHoleReferenceElementTextNeverIncludesDollarOrBraces() {
        val code = """
            fn f(value: u64) -> str {
                "${'$'}value ${'$'}{value} ${'$'}{value + 1}"
            }
        """.trimIndent()
        configure(code)
        val refs = holeRefs()
        assertEquals(3, refs.size)
        for (ref in refs) {
            assertEquals(T.REFERENCE_EXPR, ref.node.elementType)
            assertEquals("Reference element text excludes delimiters", "value", ref.text)
            assertTrue(ref is BloodReferenceExprImpl)
        }
        val lengths = refs.map { it.textLength }.toSet()
        assertEquals(setOf("value".length), lengths)
    }
}
