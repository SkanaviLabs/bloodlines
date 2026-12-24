// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile

/** Shared update and dispatch logic of the actions in the "Blood Refactorings" menu. */
abstract class BloodRefactoringAction : AnAction() {

    protected abstract fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean

    protected abstract fun handler(): com.intellij.refactoring.RefactoringActionHandler

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val visible = isBloodActionContext(e)
        e.presentation.isVisible = visible
        e.presentation.isEnabled = visible &&
            isAvailable(e.project!!, e.getData(CommonDataKeys.EDITOR)!!, e.getData(CommonDataKeys.PSI_FILE)!!)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        handler().invoke(project, editor, file, e.dataContext)
    }
}

/** Action: Extract Variable (Blood). */
class BloodExtractVariableAction : BloodRefactoringAction() {
    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        BloodExtractVariableProcessor(project).canExtract(file, editorSelectionRange(editor))

    override fun handler() = BloodIntroduceVariableHandler()
}

/** Action: Extract Function (Blood). */
class BloodExtractFunctionAction : BloodRefactoringAction() {
    override fun isAvailable(project: Project, editor: Editor, file: PsiFile): Boolean =
        BloodExtractFunctionProcessor(project).canExtract(file, editorSelectionRange(editor))

    override fun handler() = BloodExtractFunctionHandler()
}

internal fun isBloodActionContext(event: AnActionEvent): Boolean {
    val file = event.getData(CommonDataKeys.PSI_FILE) ?: return false
    return BloodRefactorText.isBloodFile(file) &&
        event.getData(CommonDataKeys.EDITOR) != null &&
        event.project != null
}

/**
 * "Blood Refactorings" submenu. It is visible only in Blood editors; the
 * actions themselves also hide outside Blood. It is added to the standard
 * `RefactoringMenu` group and to `EditorPopupMenu`.
 */
class BloodRefactoringActionsGroup : DefaultActionGroup("Blood Refactorings", true) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = isBloodActionContext(e)
    }
}
