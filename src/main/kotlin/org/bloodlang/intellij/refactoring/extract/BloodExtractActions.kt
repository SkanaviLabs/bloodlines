package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project

/** Shared update logic for Blood refactoring actions. */
internal object BloodActionEnablement {

    fun isBloodEditor(event: AnActionEvent): Boolean {
        val file = event.getData(CommonDataKeys.PSI_FILE) ?: return false
        return event.getData(CommonDataKeys.EDITOR) != null && BloodRefactorText.isBloodFile(file)
    }

    fun extractVariableEnabled(event: AnActionEvent): Boolean {
        if (!isBloodEditor(event)) return false
        val project = event.project ?: return false
        val file = event.getData(CommonDataKeys.PSI_FILE) ?: return false
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return false
        if (!BloodRefactorText.isBloodFile(file)) return false
        return ReadAction.compute<Boolean, RuntimeException> {
            try {
                BloodExtractVariableProcessor(project).canExtract(file, editorSelectionRange(editor))
            } catch (e: RuntimeException) {
                false
            }
        }
    }

    fun extractFunctionEnabled(event: AnActionEvent): Boolean {
        if (!isBloodEditor(event)) return false
        val project = event.project ?: return false
        val file = event.getData(CommonDataKeys.PSI_FILE) ?: return false
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return false
        if (!BloodRefactorText.isBloodFile(file)) return false
        return ReadAction.compute<Boolean, RuntimeException> {
            try {
                BloodExtractFunctionProcessor(project).canExtract(file, editorSelectionRange(editor))
            } catch (e: RuntimeException) {
                false
            }
        }
    }

    fun safeDeleteTarget(event: AnActionEvent): org.bloodlang.intellij.refactoring.delete.BloodDeleteTarget? {
        if (!isBloodEditor(event)) return null
        val file = event.getData(CommonDataKeys.PSI_FILE) ?: return null
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return null
        return ReadAction.compute<org.bloodlang.intellij.refactoring.delete.BloodDeleteTarget?, RuntimeException> {
            try {
                org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteProcessor.targetAt(file, editor.caretModel.offset)
            } catch (e: RuntimeException) {
                null
            }
        }
    }
}

/** Action: Extract Variable (Blood). */
class BloodExtractVariableAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val bloodFile = isBloodActionContext(e)
        e.presentation.isVisible = bloodFile
        e.presentation.isEnabled = bloodFile && BloodActionEnablement.extractVariableEnabled(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        BloodIntroduceVariableHandler().invoke(project, editor, file, e.dataContext)
    }
}

/** Action: Extract Function (Blood). */
class BloodExtractFunctionAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val bloodFile = isBloodActionContext(e)
        e.presentation.isVisible = bloodFile
        e.presentation.isEnabled = bloodFile && BloodActionEnablement.extractFunctionEnabled(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        BloodExtractFunctionHandler().invoke(project, editor, file, e.dataContext)
    }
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
        val visible = isBloodActionContext(e)
        e.presentation.isVisible = visible
        e.presentation.isEnabled = visible
    }
}
