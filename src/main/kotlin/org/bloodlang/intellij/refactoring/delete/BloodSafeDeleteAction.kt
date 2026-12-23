package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import org.bloodlang.intellij.refactoring.extract.BloodActionEnablement
import org.bloodlang.intellij.refactoring.extract.isBloodActionContext

/**
 * Action: Safe Delete (Blood).
 *
 * Enabled whenever the caret is on a deletable Blood declaration, including
 * declarations with usages: invoking it then explains the usages and refuses
 * to delete instead of silently leaving broken references.
 */
class BloodSafeDeleteAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val bloodFile = isBloodActionContext(e)
        e.presentation.isVisible = bloodFile
        e.presentation.isEnabled = bloodFile && BloodActionEnablement.safeDeleteTarget(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        BloodSafeDeleteHandler().invoke(project, editor, file, e.dataContext)
    }
}
