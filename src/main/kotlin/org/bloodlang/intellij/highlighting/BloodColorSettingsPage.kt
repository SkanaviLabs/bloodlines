// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import org.bloodlang.intellij.BloodIcons
import java.nio.charset.StandardCharsets
import javax.swing.Icon

/**
 * Settings | Editor | Color Scheme | Blood page.
 *
 * The preview text (see `resources/org/bloodlang/intellij/blood-demo.txt`)
 * uses highlighting tags (`<ck>`, `<attr>` and one per role of a name) because
 * no annotator runs in the preview. In real files the same colours are produced by [BloodAnnotator].
 */
class BloodColorSettingsPage : ColorSettingsPage {

    override fun getIcon(): Icon = BloodIcons.FILE

    override fun getHighlighter(): SyntaxHighlighter = BloodSyntaxHighlighter()

    override fun getDisplayName(): String = "Blood"

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = TAGS

    override fun getDemoText(): String = DEMO_TEXT

    companion object {
        private val DESCRIPTORS: Array<AttributesDescriptor> = arrayOf(
            AttributesDescriptor("Keyword", BloodTextAttributes.KEYWORD),
            AttributesDescriptor("Contextual keyword", BloodTextAttributes.CONTEXTUAL_KEYWORD),
            AttributesDescriptor("Identifier", BloodTextAttributes.IDENTIFIER),
            AttributesDescriptor("Attribute", BloodTextAttributes.ATTRIBUTE),
            AttributesDescriptor("Number", BloodTextAttributes.NUMBER),
            AttributesDescriptor("Pin", BloodTextAttributes.PIN),
            AttributesDescriptor("String", BloodTextAttributes.STRING),
            AttributesDescriptor("Raw string", BloodTextAttributes.RAW_STRING),
            AttributesDescriptor("Character", BloodTextAttributes.CHARACTER),
            AttributesDescriptor("Line comment", BloodTextAttributes.LINE_COMMENT),
            AttributesDescriptor("Doc comment", BloodTextAttributes.DOC_COMMENT),
            AttributesDescriptor("Operator", BloodTextAttributes.OPERATOR),
            AttributesDescriptor("Punctuation", BloodTextAttributes.PUNCTUATION),
            AttributesDescriptor("Parentheses", BloodTextAttributes.PARENTHESES),
            AttributesDescriptor("Braces", BloodTextAttributes.BRACES),
            AttributesDescriptor("Brackets", BloodTextAttributes.BRACKETS),
            AttributesDescriptor("Function declaration", BloodTextAttributes.FUNCTION_DECLARATION),
            AttributesDescriptor("Function call", BloodTextAttributes.FUNCTION_CALL),
            AttributesDescriptor("Type", BloodTextAttributes.TYPE),
            AttributesDescriptor("Built-in type", BloodTextAttributes.BUILTIN_TYPE),
            AttributesDescriptor("Type parameter", BloodTextAttributes.TYPE_PARAMETER),
            AttributesDescriptor("Constant", BloodTextAttributes.CONSTANT),
            AttributesDescriptor("Enum variant", BloodTextAttributes.ENUM_VARIANT),
            AttributesDescriptor("Field", BloodTextAttributes.FIELD),
            AttributesDescriptor("Parameter", BloodTextAttributes.PARAMETER),
            AttributesDescriptor("Namespace", BloodTextAttributes.NAMESPACE),
        )

        private val TAGS: Map<String, TextAttributesKey> = mapOf(
            "ck" to BloodTextAttributes.CONTEXTUAL_KEYWORD,
            "attr" to BloodTextAttributes.ATTRIBUTE,
            "fd" to BloodTextAttributes.FUNCTION_DECLARATION,
            "fc" to BloodTextAttributes.FUNCTION_CALL,
            "ty" to BloodTextAttributes.TYPE,
            "bt" to BloodTextAttributes.BUILTIN_TYPE,
            "tp" to BloodTextAttributes.TYPE_PARAMETER,
            "co" to BloodTextAttributes.CONSTANT,
            "ev" to BloodTextAttributes.ENUM_VARIANT,
            "fi" to BloodTextAttributes.FIELD,
            "pa" to BloodTextAttributes.PARAMETER,
            "ns" to BloodTextAttributes.NAMESPACE,
        )

        private const val DEMO_RESOURCE = "/org/bloodlang/intellij/blood-demo.txt"

        val DEMO_TEXT: String by lazy { loadDemoText() }

        private fun loadDemoText(): String {
            val stream = BloodColorSettingsPage::class.java.getResourceAsStream(DEMO_RESOURCE)
                ?: return "// Blood preview text is missing from the plugin distribution.\n"
            return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        }
    }
}
