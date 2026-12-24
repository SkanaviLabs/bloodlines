package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText

/**
 * Refactoring action handler for Blood Safe Delete.
 *
 * The handler resolves the declaration at the caret, analyses usages, and
 * either deletes the declaration with its syntactic region or shows a warning
 * listing the conflicts and usage locations without modifying the file.
 */
class BloodSafeDeleteHandler : com.intellij.refactoring.RefactoringActionHandler {

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?, dataContext: DataContext?) {
        if (editor == null || file == null) {
            Messages.showWarningDialog(project, "Open a Blood file and place the caret on a declaration to safe-delete it.", "Safe Delete (Blood)")
            return
        }
        if (!BloodRefactorText.isBloodFile(file)) {
            Messages.showWarningDialog(project, "Safe Delete (Blood) is only available in Blood files.", "Safe Delete (Blood)")
            return
        }
        val target = BloodSafeDeleteProcessor.targetAt(file, editor.caretModel.offset)
        if (target == null) {
            Messages.showWarningDialog(
                project,
                "The caret is not on a Blood declaration (or a reference to one) that can be safely deleted.",
                "Safe Delete (Blood)",
            )
            return
        }
        val processor = BloodSafeDeleteProcessor(project)
        val outcome = processor.deleteTarget(target)
        if (outcome is BloodSafeDeleteOutcome.Refused) {
            val problems = outcome.analysis.describeProblems()
            val usageSummary = if (outcome.analysis.usages.isEmpty()) "" else
                "\n\nUsages found (${outcome.analysis.usages.size}):\n" +
                    outcome.analysis.usages.take(20).joinToString("\n") { "  • ${it.describe()}" } +
                    if (outcome.analysis.usages.size > 20) "\n  … and ${outcome.analysis.usages.size - 20} more" else ""
            Messages.showWarningDialog(
                project,
                "Safe Delete refused: the declaration was not deleted.\n\n$problems$usageSummary",
                "Safe Delete (Blood)",
            )
        }
    }

    override fun invoke(project: Project, elements: Array<out PsiElement>, dataContext: DataContext?) {
        if (elements.isEmpty()) {
            Messages.showWarningDialog(project, "Select a Blood declaration to safe-delete it.", "Safe Delete (Blood)")
            return
        }
        val processor = BloodSafeDeleteProcessor(project)
        val targets = ArrayList<BloodDeleteTarget>()
        for (element in elements) {
            val target = BloodSafeDeleteProcessor.targetFor(element)
            if (target == null) {
                Messages.showWarningDialog(
                    project,
                    "`${element.text.take(40)}` is not a deletable Blood declaration.",
                    "Safe Delete (Blood)",
                )
                return
            }
            targets.add(target)
        }
        // Analyse everything first so a refused batch deletes nothing.
        val analyses = targets.map { processor.analyzeTarget(it) }
        val unsafe = analyses.filter { !it.isSafe }
        if (unsafe.isNotEmpty()) {
            val message = unsafe.joinToString("\n\n") { it.describeProblems() }
            Messages.showWarningDialog(
                project,
                "Safe Delete refused: nothing was deleted.\n\n$message",
                "Safe Delete (Blood)",
            )
            return
        }
        val refused = targets.map { processor.deleteTarget(it) }.filterIsInstance<BloodSafeDeleteOutcome.Refused>()
        if (refused.isNotEmpty()) {
            Messages.showWarningDialog(
                project,
                "Some declarations were not deleted.\n\n${refused.joinToString("\n\n") { it.analysis.describeProblems() }}",
                "Safe Delete (Blood)",
            )
        }
    }
}
