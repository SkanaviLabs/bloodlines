// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dap.xdebugger.DapLineBreakpointTypeBase
import com.intellij.platform.dap.xdebugger.DefaultDapEditorsProvider
import com.intellij.psi.TokenType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFiles

/** Breakpoints on lines of `.blood` files that hold more than a comment. */
class BloodLineBreakpointType : DapLineBreakpointTypeBase("blood-line", "Blood Line Breakpoints", DefaultDapEditorsProvider()) {

    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        if (!BloodWorkspaceFiles.isBloodFile(file) || file.name in BloodPackages.MANIFESTS) return false
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return false
        return line in 0 until document.lineCount && hasCode(document, line)
    }

    private fun hasCode(document: Document, line: Int): Boolean {
        val text = document.immutableCharSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))
        val lexer = BloodLexer()
        lexer.start(text)
        while (true) {
            val type = lexer.tokenType ?: return false
            if (type !== TokenType.WHITE_SPACE && type !== BloodTypes.WHITE_SPACE && !BloodTypes.COMMENT_SET.contains(type)) return true
            lexer.advance()
        }
    }
}
