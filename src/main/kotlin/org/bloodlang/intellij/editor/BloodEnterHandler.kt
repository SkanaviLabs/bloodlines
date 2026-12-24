// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegate.Result
import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegateAdapter
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile

/**
 * Enter between brackets puts the closer on its own line, and Enter in a
 * comment continues it. All other cases are indented by [BloodLineIndentProvider].
 */
class BloodEnterHandler : EnterHandlerDelegateAdapter() {

    override fun preprocessEnter(
        file: PsiFile,
        editor: Editor,
        caretOffset: Ref<Int>,
        caretAdvance: Ref<Int>,
        dataContext: DataContext,
        originalHandler: EditorActionHandler?,
    ): Result {
        if (file !is BloodFile) return Result.Continue
        val document = editor.document
        val text = document.charsSequence
        val caret = caretOffset.get()
        val lineStart = document.getLineStartOffset(document.getLineNumber(caret))
        val lineEnd = document.getLineEndOffset(document.getLineNumber(caret))
        val context = BloodLexicalContext.at(text, lineStart)

        commentMarker(text, lineStart, lineEnd, caret, context.lexerState)?.let { marker ->
            val indent = BloodLineIndentProvider.leadingWhitespace(text, lineStart)
            var from = caret
            while (from > lineStart && (text[from - 1] == ' ' || text[from - 1] == '\t')) from--
            var to = caret
            while (to < lineEnd && (text[to] == ' ' || text[to] == '\t')) to++
            // Keep the space that belongs to an otherwise empty `/// ` line.
            if (from > lineStart && text[from - 1] == '/') from = caret
            val inserted = "\n$indent$marker "
            document.replaceString(from, to, inserted)
            finish(file, editor, from + inserted.length)
            return Result.Stop
        }

        if (!isBetweenBrackets(text, lineStart, lineEnd, caret)) return Result.Continue
        var from = caret
        while (from > lineStart && (text[from - 1] == ' ' || text[from - 1] == '\t')) from--
        var to = caret
        while (text[to] == ' ' || text[to] == '\t') to++
        document.replaceString(from, to, "\n\n")
        val unit = BloodLineIndentProvider.indentUnit(file.project, editor)
        document.insertString(from + 2, BloodLineIndentProvider.indentAt(document, from + 2, unit))
        val indent = BloodLineIndentProvider.indentAt(document, from + 1, unit)
        document.insertString(from + 1, indent)
        finish(file, editor, from + 1 + indent.length)
        return Result.Stop
    }

    private fun finish(file: PsiFile, editor: Editor, caret: Int) {
        editor.caretModel.moveToOffset(caret)
        editor.scrollingModel.scrollToCaret(ScrollType.RELATIVE)
        editor.selectionModel.removeSelection()
        PsiDocumentManager.getInstance(file.project).commitDocument(editor.document)
    }

    /** `///` in a doc comment, `//` when Enter splits a line comment, `null` elsewhere. */
    private fun commentMarker(text: CharSequence, lineStart: Int, lineEnd: Int, caret: Int, state: Int): String? {
        val lexer = BloodLexer()
        lexer.start(text, lineStart, lineEnd, state)
        while (lexer.tokenType != null && lexer.tokenEnd < caret) lexer.advance()
        val start = lexer.tokenStart
        return when (lexer.tokenType) {
            // A longer slash run is a separator, not a comment to continue.
            T.DOC_COMMENT -> "///".takeIf { caret >= start + 3 && (start + 3 >= lineEnd || text[start + 3] != '/') }
            T.LINE_COMMENT -> "//".takeIf { caret >= start + 2 && text.subSequence(caret, lineEnd).isNotBlank() }
            else -> null
        }
    }

    private fun isBetweenBrackets(text: CharSequence, lineStart: Int, lineEnd: Int, caret: Int): Boolean {
        var before = caret - 1
        while (before >= lineStart && (text[before] == ' ' || text[before] == '\t')) before--
        var after = caret
        while (after < lineEnd && (text[after] == ' ' || text[after] == '\t')) after++
        if (before < lineStart || after >= lineEnd) return false
        val closer = when (text[before]) {
            '(' -> ')'
            '[' -> ']'
            '{' -> '}'
            else -> return false
        }
        if (text[after] != closer) return false
        // Also rejects brackets in comments and strings, which are never openers.
        return BloodLexicalContext.at(text, caret).innermost?.offset == before
    }
}
