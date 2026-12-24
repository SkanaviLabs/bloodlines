// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Find Usages and Rename for names referenced from string interpolation holes.
 * Only the identifier leaf inside STRING_HOLE is a reference, so renames must
 * preserve `$`, `${`, `}`, literal text, `$$`, raw/byte/C strings and block
 * string layout.
 */
class BloodInterpolationRenameTest : BloodLightTestCase() {

    private fun holeUsages(element: PsiElement): List<PsiElement> =
        myFixture.findUsages(element).mapNotNull { usage ->
            val target = usage.element ?: return@mapNotNull null
            if (isInHole(target)) target else null
        }

    private fun isInHole(element: PsiElement): Boolean {
        var parent: PsiElement? = element
        while (parent != null && parent !is com.intellij.psi.PsiFile) {
            if (parent.node.elementType === T.STRING_HOLE) return true
            parent = parent.parent
        }
        return false
    }

    fun testFindUsagesOfParameterReferencedOnlyFromHoles() {
        val code = """
            fn f(who: str) -> str {
                "hi ${'$'}who and ${'$'}{who} and ${'$'}{who + 1}"
            }
        """.trimIndent()
        configure(code)
        val parameter = namedElementsByName("who").single()
        assertEquals(T.PARAM, parameter.kind)

        val usages = holeUsages(parameter)
        assertEquals(3, usages.size)
        assertTrue(usages.all { it is BloodReferenceExprImpl && it.text == "who" })
        assertTrue("Every usage must have a STRING_HOLE ancestor", usages.all { isInHole(it) })
        assertTrue(
            "No usage may include dollar or brace delimiters in the reference element",
            usages.all { it.textLength == "who".length && !it.text.contains('$') && !it.text.contains('}') },
        )
    }

    fun testRenameLocalFromDeclarationPreservesLiteralContent() {
        val code = """
            fn f() -> str {
                let <caret>who = "world"
                let raw = r#"${'$'}who"#
                let bytes = b"${'$'}who"
                let cstr = c"${'$'}who"
                let literal = "${'$'}${'$'}who and ${'$'}who and ${'$'}{who}!"
                ${'"'}${'"'}${'"'}
                block ${'$'}who ${'$'}{who}
                ${'"'}${'"'}${'"'}
            }
        """.trimIndent()
        configure(code)
        myFixture.renameElementAtCaret("person")
        val expected = """
            fn f() -> str {
                let person = "world"
                let raw = r#"${'$'}who"#
                let bytes = b"${'$'}who"
                let cstr = c"${'$'}who"
                let literal = "${'$'}${'$'}who and ${'$'}person and ${'$'}{person}!"
                ${'"'}${'"'}${'"'}
                block ${'$'}person ${'$'}{person}
                ${'"'}${'"'}${'"'}
            }
        """.trimIndent()
        assertEquals(
            "Rename must change only interpolation identifiers; raw/b/c/\$\$/text and delimiters stay intact",
            expected,
            myFixture.file.text,
        )
    }

    fun testRenameParameterFromBracedHoleReference() {
        val code = """
            fn f(who: str) -> str {
                "hi ${'$'}who and ${'$'}{<caret>who} and ${'$'}{who + 1}"
            }
        """.trimIndent()
        configure(code)
        myFixture.renameElementAtCaret("name")
        assertEquals(
            """
            fn f(name: str) -> str {
                "hi ${'$'}name and ${'$'}{name} and ${'$'}{name + 1}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
    }

    fun testRenameLocalFromShortNameReference() {
        val code = """
            fn f() -> str {
                let who = "w"
                "hi ${'$'}<caret>who ${'$'}{who}"
            }
        """.trimIndent()
        configure(code)
        myFixture.renameElementAtCaret("friend")
        assertEquals(
            """
            fn f() -> str {
                let friend = "w"
                "hi ${'$'}friend ${'$'}{friend}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
    }

    fun testRenameLocalInNestedMultilineBlockAndFinalHoles() {
        val code = """
            fn f() -> str {
                let <caret>value = 1
                let nested = "${'$'}{ "${'$'}{value}" }"
                let block = ${'"'}${'"'}${'"'}
                line ${'$'}value ${'$'}{value}
                ${'"'}${'"'}${'"'}
                "${'$'}{value}"
            }
        """.trimIndent()
        configure(code)
        myFixture.renameElementAtCaret("count")
        assertEquals(
            """
            fn f() -> str {
                let count = 1
                let nested = "${'$'}{ "${'$'}{count}" }"
                let block = ${'"'}${'"'}${'"'}
                line ${'$'}count ${'$'}{count}
                ${'"'}${'"'}${'"'}
                "${'$'}{count}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
    }

    fun testFindUsagesAndRenameAcrossFilesSolelyInsideHoles() {
        val mathFile = myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn add(a: u64, b: u64) -> u64 { a + b }\n",
        )
        val code = """
            namespace shop
            pub fn one() -> str {
                "sum ${'$'}{<caret>add(1, 2)} and ${'$'}add and ${'$'}{add(3, 4)}"
            }
        """.trimIndent()
        configure(code)
        val target = assertResolvesToName("add")

        val usages = holeUsages(target)
        assertEquals("All three hole occurrences are usages", 3, usages.size)
        assertTrue(usages.all { it.text == "add" && it is BloodReferenceExprImpl })

        myFixture.renameElementAtCaret("plus")
        assertTrue(
            "Expected the cross-file declaration to be renamed, got: ${mathFile.text}",
            mathFile.text.contains("pub fn plus(a: u64, b: u64) -> u64 { a + b }"),
        )
        assertEquals(
            """
            namespace shop
            pub fn one() -> str {
                "sum ${'$'}{plus(1, 2)} and ${'$'}plus and ${'$'}{plus(3, 4)}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
    }

    fun testRenameRawTopLevelFunctionReferencedInsideHole() {
        val mathFile = myFixture.addFileToProject(
            "shop/math.blood",
            "namespace shop\npub fn r#type(x: u64) -> u64 { x }\n",
        )
        val code = """
            namespace shop
            pub fn one() -> u64 {
                "${'$'}{<caret>r#type(1)}"
            }
        """.trimIndent()
        configure(code)
        val target = assertResolvesToName("type")
        assertEquals("r#type", target.nameIdentifier?.text)
        val usages = holeUsages(target)
        assertEquals(1, usages.size)
        assertEquals("r#type", usages.single().text)

        myFixture.renameElementAtCaret("kind")
        assertTrue(
            "Expected raw declaration to be renamed to kind, got: ${mathFile.text}",
            mathFile.text.contains("pub fn kind(x: u64) -> u64 { x }"),
        )
        assertEquals(
            """
            namespace shop
            pub fn one() -> u64 {
                "${'$'}{kind(1)}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
        assertFalse(myFixture.file.text.contains("r#type"))
    }

    fun testFindUsagesIgnoresLiteralRawByteCTextAndEscapes() {
        val code = """
            fn target() -> str { "" }
            fn f() -> str {
                let raw = r#"${'$'}target ${'$'}{target}"#
                let bytes = b"${'$'}target ${'$'}{target}"
                let cstr = c"${'$'}target ${'$'}{target}"
                let literal = "${'$'}${'$'}target ${'$'}5 ${'$'}{5} text target"
                "target"
            }
        """.trimIndent()
        configure(code)
        val target = namedElementsByName("target").single()
        assertEquals(T.FN_DECL, target.kind)
        assertEquals(
            "Text, raw, byte and C string content must not create usages of target",
            0,
            myFixture.findUsages(target).size,
        )
    }

    fun testRenameDoesNotTouchRawByteCStringsWhenNameMatches() {
        val code = """
            fn f() -> str {
                let <caret>who = "x"
                r#"${'$'}who ${'$'}{who}"# + b"${'$'}who" + c"${'$'}who" + "${'$'}who ${'$'}{who}"
            }
        """.trimIndent()
        configure(code)
        myFixture.renameElementAtCaret("newWho")
        assertEquals(
            """
            fn f() -> str {
                let newWho = "x"
                r#"${'$'}who ${'$'}{who}"# + b"${'$'}who" + c"${'$'}who" + "${'$'}newWho ${'$'}{newWho}"
            }
            """.trimIndent(),
            myFixture.file.text,
        )
    }
}
