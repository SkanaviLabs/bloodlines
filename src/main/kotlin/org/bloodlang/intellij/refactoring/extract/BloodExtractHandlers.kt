// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.RefactoringActionHandler
import com.intellij.refactoring.rename.inplace.MemberInplaceRenameHandler
import com.intellij.refactoring.util.CommonRefactoringUtil
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/** Current selection or caret range in an editor. */
internal fun editorSelectionRange(editor: Editor): TextRange =
    TextRange(editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)

/**
 * Editor side of an extraction: runs the headless processor, reports refusals
 * and warnings at the caret, and starts an in-place rename of the new name.
 */
abstract class BloodExtractHandler(private val title: String) : RefactoringActionHandler {

    /** What happened: the reason for a refusal, or where the new name is. */
    protected class Outcome(val refusal: String?, val nameOffset: Int = 0, val warnings: List<String> = emptyList())

    protected abstract fun extract(project: Project, file: PsiFile, selection: TextRange): Outcome

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?, dataContext: DataContext?) {
        if (editor == null || file == null) {
            CommonRefactoringUtil.showErrorHint(project, editor, "Open a Blood file and select the code to extract.", title, null)
            return
        }
        val outcome = extract(project, file, editorSelectionRange(editor))
        if (outcome.refusal != null) {
            CommonRefactoringUtil.showErrorHint(project, editor, outcome.refusal, title, null)
            return
        }
        editor.selectionModel.removeSelection()
        editor.caretModel.moveToOffset(outcome.nameOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        if (outcome.warnings.isNotEmpty()) {
            HintManager.getInstance().showInformationHint(editor, outcome.warnings.joinToString("<br>"))
        }
        if (ApplicationManager.getApplication().isUnitTestMode) return
        val declaration = PsiTreeUtil.getParentOfType(file.findElementAt(outcome.nameOffset), BloodNamedElementImpl::class.java)
        if (declaration != null) MemberInplaceRenameHandler().doRename(declaration, editor, dataContext)
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        CommonRefactoringUtil.showErrorHint(project, null, "$title needs a selection in a Blood editor.", title, null)
    }
}

/** Extract Variable, also registered as the platform's Introduce Variable for Blood. */
class BloodIntroduceVariableHandler : BloodExtractHandler("Extract Variable (Blood)") {
    override fun extract(project: Project, file: PsiFile, selection: TextRange): Outcome =
        when (val result = BloodExtractVariableProcessor(project).extractVariable(file, selection)) {
            is ExtractVariableResult.Failure -> Outcome(result.message)
            is ExtractVariableResult.Success -> Outcome(null, result.nameOffset, result.warnings)
        }
}

/** Extract Function, also registered as the platform's Extract Method for Blood. */
class BloodExtractFunctionHandler : BloodExtractHandler("Extract Function (Blood)") {
    override fun extract(project: Project, file: PsiFile, selection: TextRange): Outcome =
        when (val result = BloodExtractFunctionProcessor(project).extractFunction(file, selection)) {
            is ExtractFunctionResult.Failure -> Outcome(result.message)
            is ExtractFunctionResult.Success -> Outcome(null, result.nameOffset, result.warnings)
        }
}
