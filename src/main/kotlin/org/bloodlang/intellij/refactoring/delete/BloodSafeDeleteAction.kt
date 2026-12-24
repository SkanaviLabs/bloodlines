// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.refactoring.extract.BloodRefactoringAction

/**
 * Action: Safe Delete (Blood).
 *
 * Enabled whenever the caret is on a deletable Blood declaration, including
 * declarations with usages: invoking it then explains the usages and refuses
 * to delete instead of silently leaving broken references.
 */
class BloodSafeDeleteAction : BloodRefactoringAction() {
    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        BloodSafeDeleteProcessor.targetAt(file, editor.caretModel.offset) != null

    override fun handler() = BloodSafeDeleteHandler()
}
