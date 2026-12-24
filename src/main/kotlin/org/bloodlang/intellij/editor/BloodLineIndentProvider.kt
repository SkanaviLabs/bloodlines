// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.application.options.CodeStyle
import com.intellij.lang.Language
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.codeStyle.lineIndent.LineIndentProvider
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodLanguage
import org.bloodlang.intellij.BloodTypes as T

/**
 * Indentation for a new line, derived from the unclosed brackets before it.
 *
 * Only leading whitespace of the line at the caret is ever produced; tokens and
 * string content are not touched. Lines inside a string literal never receive
 * bracket indentation, because their leading whitespace is part of the value.
 */
class BloodLineIndentProvider : LineIndentProvider {

    override fun isSuitableFor(language: Language?): Boolean = language === BloodLanguage

    override fun getLineIndent(project: Project, editor: Editor, language: Language?, offset: Int): String? {
        val document = editor.document
        val lineStart = document.getLineStartOffset(document.getLineNumber(offset))
        return indentAt(document, lineStart, indentUnit(project, editor))
    }

    companion object {
        /** One indentation step; 4 spaces unless the user configured Blood files otherwise. */
        internal fun indentUnit(project: Project, editor: Editor): String {
            val options = CodeStyle.getSettings(project).getIndentOptions(BloodFileType)
            return if (options.USE_TAB_CHARACTER) "\t" else " ".repeat(options.INDENT_SIZE)
        }

        /** Indentation for the line starting at [lineStart]. */
        internal fun indentAt(document: Document, lineStart: Int, unit: String): String {
            val text = document.charsSequence
            val context = BloodLexicalContext.at(text, lineStart)
            if (context.insideOpaqueLiteral) return ""
            val innermost = context.innermost

            if (innermost != null && innermost.type === T.STRING_START) {
                return if (innermost.isBlockString) previousLineIndent(document, lineStart) else ""
            }

            if (innermost != null && startsWithCloser(text, lineStart)) {
                return indentOfLineAt(document, innermost.offset)
            }

            val previous = previousCodeLine(document, lineStart) ?: return ""
            // The line on which the statement ending above began: follow
            // closers on it back to the line of their openers.
            var line = previous
            while (true) {
                val start = document.getLineStartOffset(line)
                val end = document.getLineEndOffset(line)
                val opener = context.closed
                    .filter { it.closeOffset in start until end && it.openOffset < start }
                    .minOfOrNull { it.openOffset } ?: break
                line = document.getLineNumber(opener)
            }
            if (innermost != null) {
                val openerLine = document.getLineNumber(innermost.offset)
                if (openerLine >= line) return indentOfLineAt(document, innermost.offset) + unit
            }
            return leadingWhitespace(text, document.getLineStartOffset(line))
        }

        private fun startsWithCloser(text: CharSequence, lineStart: Int): Boolean {
            var i = lineStart
            while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
            return i < text.length && text[i] in ")]}"
        }

        private fun previousCodeLine(document: Document, lineStart: Int): Int? {
            var line = document.getLineNumber(lineStart) - 1
            val text = document.charsSequence
            while (line >= 0) {
                val start = document.getLineStartOffset(line)
                if (text.subSequence(start, document.getLineEndOffset(line)).isNotBlank()) return line
                line--
            }
            return null
        }

        private fun previousLineIndent(document: Document, lineStart: Int): String {
            val line = previousCodeLine(document, lineStart) ?: return ""
            return leadingWhitespace(document.charsSequence, document.getLineStartOffset(line))
        }

        private fun indentOfLineAt(document: Document, offset: Int): String =
            leadingWhitespace(document.charsSequence, document.getLineStartOffset(document.getLineNumber(offset)))

        internal fun leadingWhitespace(text: CharSequence, lineStart: Int): String {
            var i = lineStart
            while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
            return text.subSequence(lineStart, i).toString()
        }
    }
}
