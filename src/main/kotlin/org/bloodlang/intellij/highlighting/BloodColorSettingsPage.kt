// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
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
 * uses `<ck>` and `<attr>` highlighting tags so contextual keywords and
 * attribute names show their colours in the preview even before the annotator
 * runs. In real files the same colours are produced by [BloodAnnotator].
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
        )

        private val TAGS: Map<String, TextAttributesKey> = mapOf(
            "ck" to BloodTextAttributes.CONTEXTUAL_KEYWORD,
            "attr" to BloodTextAttributes.ATTRIBUTE,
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
