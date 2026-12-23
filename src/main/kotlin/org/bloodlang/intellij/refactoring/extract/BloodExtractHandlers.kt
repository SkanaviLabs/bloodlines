package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.refactoring.extract.ExtractFunctionResult
import org.bloodlang.intellij.refactoring.extract.ExtractVariableResult

/** Current selection or caret range in an editor. */
internal fun editorSelectionRange(editor: Editor): TextRange {
    val model = editor.selectionModel
    return TextRange(model.selectionStart.coerceAtMost(model.selectionEnd), model.selectionEnd.coerceAtLeast(model.selectionStart))
}

/**
 * Refactoring action handler for Blood Extract Variable.
 *
 * Registered through `RefactoringSupportProvider.getIntroduceVariableHandler()`
 * and used by the Blood-specific editor action. All work is delegated to the
 * headless [BloodExtractVariableProcessor].
 */
class BloodIntroduceVariableHandler : com.intellij.refactoring.RefactoringActionHandler {

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?, dataContext: DataContext?) {
        if (editor == null || file == null) {
            Messages.showErrorDialog(project, "Open a Blood file and place the caret on an expression.", "Extract Variable (Blood)")
            return
        }
        if (!BloodRefactorText.isBloodFile(file)) {
            Messages.showErrorDialog(project, "Extract Variable (Blood) is only available in Blood files.", "Extract Variable (Blood)")
            return
        }
        val processor = BloodExtractVariableProcessor(project)
        val result = processor.extractVariable(file, editorSelectionRange(editor))
        if (result is ExtractVariableResult.Failure) {
            Messages.showErrorDialog(project, result.message, "Extract Variable (Blood)")
        }
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        Messages.showErrorDialog(
            project,
            "Extract Variable (Blood) requires an editor selection of a Blood expression.",
            "Extract Variable (Blood)",
        )
    }
}

/**
 * Refactoring action handler for Blood Extract Function.
 *
 * Registered through `RefactoringSupportProvider.getExtractMethodHandler()`
 * and used by the Blood-specific editor action. All work is delegated to the
 * headless [BloodExtractFunctionProcessor].
 */
class BloodExtractFunctionHandler : com.intellij.refactoring.RefactoringActionHandler {

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?, dataContext: DataContext?) {
        if (editor == null || file == null) {
            Messages.showErrorDialog(project, "Open a Blood file and select an expression or complete statements.", "Extract Function (Blood)")
            return
        }
        if (!BloodRefactorText.isBloodFile(file)) {
            Messages.showErrorDialog(project, "Extract Function (Blood) is only available in Blood files.", "Extract Function (Blood)")
            return
        }
        val processor = BloodExtractFunctionProcessor(project)
        val result = processor.extractFunction(file, editorSelectionRange(editor))
        if (result is ExtractFunctionResult.Failure) {
            Messages.showErrorDialog(project, result.message, "Extract Function (Blood)")
        }
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        Messages.showErrorDialog(
            project,
            "Extract Function (Blood) requires an expression or complete-statement selection in a Blood editor.",
            "Extract Function (Blood)",
        )
    }
}
