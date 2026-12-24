// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import org.bloodlang.intellij.highlighting.BloodColorSettingsPage
import org.bloodlang.intellij.highlighting.BloodTextAttributes as A

/** Names are coloured by what they stand for, whether or not their declaration is known. */
class BloodNameRolesTest : BloodLightTestCase() {

    private fun roles(code: String): List<Pair<String, TextAttributesKey>> {
        configure(code)
        assertNoErrors()
        return currentRoles()
    }

    private fun currentRoles(): List<Pair<String, TextAttributesKey>> =
        myFixture.doHighlighting().sortedBy { it.startOffset }.mapNotNull { info ->
            info.forcedTextAttributesKey?.takeIf { it in ROLES }?.let { info.text to it }
        }

    private fun assertRoles(code: String, vararg expected: Pair<String, TextAttributesKey>) {
        assertEquals(expected.joinToString("\n"), roles(code).joinToString("\n"))
    }

    fun testUnresolvedModuleMembers() = assertRoles(
        """
        pub fn is_sorted(v: rt.Val) -> bool needs { rt.Env } { rt.is_obj(v) && rt.ld8(v.bits) == T_SORTED_MAP }
        """.trimIndent(),
        "is_sorted" to A.FUNCTION_DECLARATION,
        "v" to A.PARAMETER, "rt" to A.NAMESPACE, "Val" to A.TYPE, "bool" to A.BUILTIN_TYPE,
        "rt" to A.NAMESPACE, "Env" to A.TYPE,
        "rt" to A.NAMESPACE, "is_obj" to A.FUNCTION_CALL, "v" to A.PARAMETER,
        "rt" to A.NAMESPACE, "ld8" to A.FUNCTION_CALL, "v" to A.PARAMETER, "bits" to A.FIELD,
        "T_SORTED_MAP" to A.CONSTANT,
    )

    fun testLocalsStayPlain() = assertRoles(
        """
        fn sorted_new(cx: rt.Cx) -> rt.Val {
            let p = rt.alloc(cx, 40)
            let c: i64 = p.bits.to_i64()
            rt.Val { bits: p }
        }
        """.trimIndent(),
        "sorted_new" to A.FUNCTION_DECLARATION, "cx" to A.PARAMETER, "rt" to A.NAMESPACE, "Cx" to A.TYPE,
        "rt" to A.NAMESPACE, "Val" to A.TYPE,
        "rt" to A.NAMESPACE, "alloc" to A.FUNCTION_CALL, "cx" to A.PARAMETER,
        "i64" to A.BUILTIN_TYPE, "bits" to A.FIELD, "to_i64" to A.FUNCTION_CALL,
        "rt" to A.NAMESPACE, "Val" to A.TYPE, "bits" to A.FIELD,
    )

    fun testDeclaredNames() = assertRoles(
        """
        namespace shop.cart
        const MAX: u64 = 3
        enum Status { Open }
        struct Line { qty: u64 }
        fn Line.total(l: Line) -> u64 { l.qty * MAX }
        fn f<T>(x: T, line: Line) -> Status {
            let g = line.total()
            Status.Open
        }
        """.trimIndent(),
        "shop" to A.NAMESPACE, "cart" to A.NAMESPACE,
        "MAX" to A.CONSTANT, "u64" to A.BUILTIN_TYPE,
        "Status" to A.TYPE, "Open" to A.ENUM_VARIANT,
        "Line" to A.TYPE, "qty" to A.FIELD, "u64" to A.BUILTIN_TYPE,
        "Line" to A.TYPE, "total" to A.FUNCTION_DECLARATION, "l" to A.PARAMETER, "Line" to A.TYPE,
        "u64" to A.BUILTIN_TYPE, "l" to A.PARAMETER, "qty" to A.FIELD, "MAX" to A.CONSTANT,
        "f" to A.FUNCTION_DECLARATION, "T" to A.TYPE_PARAMETER, "x" to A.PARAMETER, "T" to A.TYPE_PARAMETER,
        "line" to A.PARAMETER, "Line" to A.TYPE, "Status" to A.TYPE,
        "line" to A.PARAMETER, "total" to A.FUNCTION_CALL,
        "Status" to A.TYPE, "Open" to A.ENUM_VARIANT,
    )

    fun testTypeArgumentsAndVariantsOfExpressions() = assertRoles(
        """
        fn f<T>(x: Option<u64>) {
            let a = Vec.new<rt.Val>()
            let b = Vec.new<T>()
            let c = make<u8>()
            let d = x is .Some(1)
        }
        """.trimIndent(),
        "f" to A.FUNCTION_DECLARATION, "T" to A.TYPE_PARAMETER, "x" to A.PARAMETER, "Option" to A.TYPE, "u64" to A.BUILTIN_TYPE,
        "Vec" to A.TYPE, "new" to A.FUNCTION_CALL, "rt" to A.NAMESPACE, "Val" to A.TYPE,
        "Vec" to A.TYPE, "new" to A.FUNCTION_CALL, "T" to A.TYPE_PARAMETER,
        "make" to A.FUNCTION_CALL, "u8" to A.BUILTIN_TYPE,
        "x" to A.PARAMETER, "Some" to A.ENUM_VARIANT,
    )

    fun testNamesInInterpolationHoles() = assertRoles(
        "fn f(n: u64) -> str { \"\$n \${rt.show(n)}\" }",
        "f" to A.FUNCTION_DECLARATION, "n" to A.PARAMETER, "u64" to A.BUILTIN_TYPE, "str" to A.BUILTIN_TYPE,
        "n" to A.PARAMETER, "rt" to A.NAMESPACE, "show" to A.FUNCTION_CALL, "n" to A.PARAMETER,
    )

    /** The preview has no annotator, so its tags must say what the annotator says in a real file. */
    fun testPreviewTagsMatchTheAnnotator() {
        val tags = BloodColorSettingsPage().additionalHighlightingTagToDescriptorMap.filterValues { it in ROLES }
        val tagged = Regex("<(${tags.keys.joinToString("|")})>(.*?)</\\1>").findAll(BloodColorSettingsPage().demoText)
            .map { it.groupValues[2] to tags.getValue(it.groupValues[1]) }.toList()
        configureNamed("demo.blood", plainDemoText())
        assertEquals(currentRoles().joinToString("\n"), tagged.joinToString("\n"))
        assertEquals(ROLES, tagged.map { it.second }.toSet())
    }

    /** No role may look like plain text in the base schemes, nor in one derived from them as Light and Dark are. */
    fun testBundledSchemesColourEveryRole() {
        for (name in listOf("Default", "Darcula")) {
            val base = EditorColorsManager.getInstance().getScheme(name) ?: error("No scheme $name")
            for (scheme in listOf(base, EditorColorsSchemeImpl(base))) for (key in ROLES) {
                val colour = scheme.getAttributes(key)?.foregroundColor
                assertTrue("$key is plain text in $name", colour != null && colour != scheme.defaultForeground)
            }
        }
    }

    private companion object {
        val ROLES = setOf(
            A.FUNCTION_DECLARATION, A.FUNCTION_CALL, A.TYPE, A.BUILTIN_TYPE, A.TYPE_PARAMETER,
            A.CONSTANT, A.ENUM_VARIANT, A.FIELD, A.PARAMETER, A.NAMESPACE,
        )
    }
}
