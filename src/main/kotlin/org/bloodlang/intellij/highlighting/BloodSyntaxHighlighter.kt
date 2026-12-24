// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T

/**
 * Text attribute keys used by Blood highlighting, each falling back to a Language Defaults key.
 *
 * Bundled colour schemes show type, parameter and namespace names like plain text, so
 * `resources/colorSchemes` gives those keys colours of their own.
 */
object BloodTextAttributes {
    @JvmField val KEYWORD: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val CONTEXTUAL_KEYWORD: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_CONTEXTUAL_KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val IDENTIFIER: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
    @JvmField val ATTRIBUTE: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_ATTRIBUTE", DefaultLanguageHighlighterColors.METADATA)
    @JvmField val NUMBER: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_NUMBER", DefaultLanguageHighlighterColors.NUMBER)
    @JvmField val PIN: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_PIN", DefaultLanguageHighlighterColors.CONSTANT)
    @JvmField val STRING: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_STRING", DefaultLanguageHighlighterColors.STRING)
    @JvmField val RAW_STRING: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_RAW_STRING", DefaultLanguageHighlighterColors.STRING)
    @JvmField val CHARACTER: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_CHARACTER", DefaultLanguageHighlighterColors.STRING)
    @JvmField val LINE_COMMENT: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
    @JvmField val DOC_COMMENT: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_DOC_COMMENT", DefaultLanguageHighlighterColors.DOC_COMMENT)
    @JvmField val OPERATOR: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_OPERATOR", DefaultLanguageHighlighterColors.OPERATION_SIGN)
    @JvmField val PUNCTUATION: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_PUNCTUATION", DefaultLanguageHighlighterColors.OPERATION_SIGN)
    @JvmField val PARENTHESES: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_PARENTHESES", DefaultLanguageHighlighterColors.PARENTHESES)
    @JvmField val BRACES: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_BRACES", DefaultLanguageHighlighterColors.BRACES)
    @JvmField val BRACKETS: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_BRACKETS", DefaultLanguageHighlighterColors.BRACKETS)

    // Names, coloured by role; see BloodNameRoles.
    @JvmField val FUNCTION_DECLARATION: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_FUNCTION_DECLARATION", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION)
    @JvmField val FUNCTION_CALL: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_FUNCTION_CALL", FUNCTION_DECLARATION)
    @JvmField val TYPE: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_TYPE", DefaultLanguageHighlighterColors.CLASS_NAME)
    @JvmField val BUILTIN_TYPE: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_BUILTIN_TYPE", DefaultLanguageHighlighterColors.KEYWORD)
    @JvmField val TYPE_PARAMETER: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_TYPE_PARAMETER", TYPE)
    @JvmField val CONSTANT: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_CONSTANT", DefaultLanguageHighlighterColors.CONSTANT)
    @JvmField val ENUM_VARIANT: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_ENUM_VARIANT", DefaultLanguageHighlighterColors.CONSTANT)
    @JvmField val FIELD: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_FIELD", DefaultLanguageHighlighterColors.INSTANCE_FIELD)
    @JvmField val PARAMETER: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_PARAMETER", DefaultLanguageHighlighterColors.PARAMETER)
    @JvmField val NAMESPACE: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("BLOOD_NAMESPACE", DefaultLanguageHighlighterColors.IDENTIFIER)
}

/**
 * Lexer-driven syntax highlighter.
 *
 * Hard keywords, literals, comments, operators and brackets are highlighted
 * here. String pieces (`STRING_START`, `STRING_TEXT`, `STRING_ESCAPE`,
 * `STRING_END`, interpolation delimiters) use the string colour, while code
 * tokens inside `${...}` holes use their ordinary token colours (so `$name`
 * and `$n` identifiers, keywords, numbers and operators inside holes look
 * like code). Contextual keywords (`pub`, `is`, `in`, `needs`, `trait`, ...)
 * are lexed as identifiers and highlighted by [BloodAnnotator] only where the
 * parser recognised them as keywords, including inside interpolation holes.
 * Other names are coloured there too, by the role [BloodNameRoles] finds.
 */
class BloodSyntaxHighlighter : SyntaxHighlighterBase() {

    override fun getHighlightingLexer(): Lexer = BloodLexer()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = when (tokenType) {
        T.KEYWORD -> pack(BloodTextAttributes.KEYWORD)
        T.IDENTIFIER -> pack(BloodTextAttributes.IDENTIFIER)
        T.LINE_COMMENT, T.SHEBANG -> pack(BloodTextAttributes.LINE_COMMENT)
        T.DOC_COMMENT -> pack(BloodTextAttributes.DOC_COMMENT)
        T.INTEGER, T.FLOAT -> pack(BloodTextAttributes.NUMBER)
        T.PIN -> pack(BloodTextAttributes.PIN)
        T.STRING_START, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
        T.STRING_INTERP_START, T.STRING_NAME_START, T.STRING_INTERP_END,
        T.BYTE_STRING, T.C_STRING, T.STRING, T.BLOCK_STRING -> pack(BloodTextAttributes.STRING)
        T.RAW_STRING -> pack(BloodTextAttributes.RAW_STRING)
        T.CHAR -> pack(BloodTextAttributes.CHARACTER)
        T.LPAREN, T.RPAREN -> pack(BloodTextAttributes.PARENTHESES)
        T.LBRACE, T.RBRACE -> pack(BloodTextAttributes.BRACES)
        T.LBRACKET, T.RBRACKET -> pack(BloodTextAttributes.BRACKETS)
        T.AT -> pack(BloodTextAttributes.ATTRIBUTE)
        T.DOT, T.COMMA, T.COLON, T.SEMICOLON -> pack(BloodTextAttributes.PUNCTUATION)
        T.DOTDOT, T.DOTDOT_EQ, T.ELLIPSIS, T.DOLLAR, T.ARROW, T.FAT_ARROW, T.EQ, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE,
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.TILDE, T.BANG, T.SHL, T.SHR, T.QUESTION, T.QQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ,
        T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ ->
            pack(BloodTextAttributes.OPERATOR)
        T.BAD_CHARACTER -> pack(HighlighterColors.BAD_CHARACTER)
        else -> TextAttributesKey.EMPTY_ARRAY
    }
}

/** Supplies the Blood syntax highlighter to editors. */
class BloodSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        BloodSyntaxHighlighter()
}
