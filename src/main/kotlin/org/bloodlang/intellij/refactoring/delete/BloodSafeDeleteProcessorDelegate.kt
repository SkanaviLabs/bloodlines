// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.refactoring.safeDelete.NonCodeUsageSearchInfo
import com.intellij.refactoring.safeDelete.SafeDeleteProcessorDelegate
import com.intellij.usageView.UsageInfo
import com.intellij.util.IncorrectOperationException
import com.intellij.util.containers.MultiMap
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText

/**
 * Platform Safe Delete processor delegate for Blood declarations.
 *
 * It reports resolved and possible unresolved usages and conflict messages for
 * Blood declarations, and performs the same region-aware deletion as
 * [BloodSafeDeleteProcessor] inside [prepareForDeletion]: the declaration
 * (plus the enclosing `let`, parameter comma, field line, ...) is removed in
 * the platform's write action, which invalidates the element so the platform's
 * default `PsiElement.delete()` does not leave broken syntax behind.
 */
class BloodSafeDeleteProcessorDelegate : SafeDeleteProcessorDelegate {

    override fun handlesElement(element: PsiElement): Boolean = targetOf(element) != null

    override fun findUsages(
        element: PsiElement,
        allElements: Array<out PsiElement>,
        usages: MutableList<in UsageInfo>,
    ): NonCodeUsageSearchInfo? {
        val analysis = analyze(element) ?: return null
        analysis.usages.mapNotNull { it.element }.filter { it.isValid }.mapTo(usages) { UsageInfo(it) }
        return NonCodeUsageSearchInfo({ false }, listOf(element))
    }

    override fun getElementsToSearch(
        element: PsiElement,
        allElements: MutableCollection<out PsiElement>,
    ): Collection<PsiElement> = if (targetOf(element) == null) emptyList() else listOf(element)

    override fun getAdditionalElementsToDelete(
        element: PsiElement,
        allElements: MutableCollection<out PsiElement>,
        toDelete: Boolean,
    ): Collection<PsiElement> = emptyList()

    override fun findConflicts(
        element: PsiElement,
        allElements: Array<out PsiElement>,
        usages: Array<out UsageInfo>,
        conflicts: MultiMap<PsiElement, String>,
    ) {
        analyze(element)?.conflicts?.forEach { conflicts.putValue(element, it) }
    }

    override fun preprocessUsages(project: Project, usages: Array<UsageInfo>): Array<UsageInfo> = usages

    override fun prepareForDeletion(element: PsiElement) {
        val analysis = analyze(element) ?: return
        val plan = analysis.plan?.takeIf { analysis.supported && it.isNotEmpty() }
            // Falling through would let the platform delete the bare name out of its statement.
            ?: throw IncorrectOperationException(analysis.describeProblems())
        val document = PsiDocumentManager.getInstance(element.project).getDocument(element.containingFile) ?: return
        BloodRefactorText.applyEditsToDocument(element.project, document, plan)
    }

    private fun targetOf(element: PsiElement): BloodDeleteTarget? =
        ReadAction.computeBlocking<BloodDeleteTarget?, RuntimeException> { BloodSafeDeleteProcessor.targetFor(element) }

    private fun analyze(element: PsiElement): BloodSafeDeleteAnalysis? =
        targetOf(element)?.let { BloodSafeDeleteProcessor(element.project).analyzeTarget(it) }

    override fun isToSearchInComments(element: PsiElement): Boolean = false

    override fun setToSearchInComments(element: PsiElement, enabled: Boolean) {}

    override fun isToSearchForTextOccurrences(element: PsiElement): Boolean = false

    override fun setToSearchForTextOccurrences(element: PsiElement, enabled: Boolean) {}
}
