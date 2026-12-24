// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.psi.BloodFile

/** Aligns a closing bracket typed on an otherwise blank line with the line that opened it. */
class BloodTypedHandler : TypedHandlerDelegate() {

    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file !is BloodFile || c != '}' && c != ')' && c != ']') return Result.CONTINUE
        val document = editor.document
        val text = document.charsSequence
        val closer = editor.caretModel.offset - 1
        if (closer < 0 || text[closer] != c) return Result.CONTINUE
        val lineStart = document.getLineStartOffset(document.getLineNumber(closer))
        val current = BloodLineIndentProvider.leadingWhitespace(text, lineStart)
        if (lineStart + current.length != closer) return Result.CONTINUE
        val innermost = BloodLexicalContext.at(text, closer).innermost ?: return Result.CONTINUE
        if (text[innermost.offset] != OPENERS[c]) return Result.CONTINUE
        val wanted = BloodLineIndentProvider.indentAt(document, lineStart, BloodLineIndentProvider.indentUnit(project, editor))
        if (wanted != current) document.replaceString(lineStart, closer, wanted)
        return Result.CONTINUE
    }

    private companion object {
        val OPENERS = mapOf('}' to '{', ')' to '(', ']' to '[')
    }
}
