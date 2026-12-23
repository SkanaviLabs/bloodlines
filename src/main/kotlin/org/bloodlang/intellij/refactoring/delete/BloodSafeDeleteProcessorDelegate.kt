package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Condition
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.refactoring.safeDelete.NonCodeUsageSearchInfo
import com.intellij.refactoring.safeDelete.SafeDeleteProcessorDelegate
import com.intellij.usageView.UsageInfo
import com.intellij.util.containers.MultiMap
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText

/**
 * Platform Safe Delete processor delegate for Blood declarations.
 *
 * This is the platform extension point used by
 * [com.intellij.refactoring.safeDelete.SafeDeleteProcessor]. It reports
 * resolved and possible unresolved usages and conflict messages for Blood
 * declarations, and performs the same region-aware deletion as
 * [BloodSafeDeleteProcessor] inside [prepareForDeletion]: the declaration
 * (plus the enclosing `let`, parameter comma, field line, ...) is removed in
 * the platform's write action, which invalidates the element so the platform's
 * default `PsiElement.delete()` does not leave broken syntax behind.
 */
class BloodSafeDeleteProcessorDelegate : SafeDeleteProcessorDelegate {

    override fun handlesElement(element: PsiElement): Boolean {
        return ReadAction.compute<Boolean, RuntimeException> {
            try {
                BloodSafeDeleteProcessor.targetFor(element) != null
            } catch (e: RuntimeException) {
                false
            }
        }
    }

    override fun findUsages(
        element: PsiElement,
        allElements: Array<out PsiElement>,
        usages: MutableList<in UsageInfo>,
    ): NonCodeUsageSearchInfo? {
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> {
            BloodSafeDeleteProcessor.targetFor(element)
        } ?: return null
        val analysis = BloodSafeDeleteProcessor(element.project).analyzeTarget(target)
        for (usage in analysis.usages) {
            val usageElement = usage.element ?: continue
            if (!usageElement.isValid) continue
            usages.add(UsageInfo(usageElement))
        }
        val insideDeleted = Condition<PsiElement> { _ -> false }
        return NonCodeUsageSearchInfo(insideDeleted, listOf(element))
    }

    override fun getElementsToSearch(
        element: PsiElement,
        allElements: MutableCollection<out PsiElement>,
    ): Collection<PsiElement> {
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> {
            BloodSafeDeleteProcessor.targetFor(element)
        } ?: return emptyList()
        return listOf(element)
    }

    override fun getAdditionalElementsToDelete(
        element: PsiElement,
        allElements: MutableCollection<out PsiElement>,
        toDelete: Boolean,
    ): Collection<PsiElement> = emptyList()

    override fun findConflicts(element: PsiElement, allElements: Array<out PsiElement>): Collection<String> {
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> {
            BloodSafeDeleteProcessor.targetFor(element)
        } ?: return emptyList()
        val analysis = BloodSafeDeleteProcessor(element.project).analyzeTarget(target)
        return analysis.conflicts
    }

    override fun findConflicts(
        element: PsiElement,
        allElements: Array<out PsiElement>,
        usages: Array<out UsageInfo>,
        conflicts: MultiMap<PsiElement, String>,
    ) {
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> {
            BloodSafeDeleteProcessor.targetFor(element)
        } ?: return
        val analysis = BloodSafeDeleteProcessor(element.project).analyzeTarget(target)
        for (message in analysis.conflicts) {
            conflicts.putValue(element, message)
        }
    }

    override fun preprocessUsages(project: Project, usages: Array<UsageInfo>): Array<UsageInfo> = usages

    override fun prepareForDeletion(element: PsiElement) {
        // The platform calls this inside its write action immediately before
        // DeleteHandler.deleteElementImpl(element). Applying the region-aware
        // plan here removes the whole syntactic region (for example the `let`
        // statement for a binder or the comma-aware parameter/field region) and
        // invalidates `element`, so the platform's default element.delete()
        // does not leave broken syntax behind.
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> {
            BloodSafeDeleteProcessor.targetFor(element)
        } ?: return
        val analysis = BloodSafeDeleteProcessor(element.project).analyzeTarget(target)
        val plan = analysis.plan ?: return
        if (!analysis.supported || plan.isEmpty()) return
        val file = target.element.containingFile ?: return
        val document = PsiDocumentManager.getInstance(element.project).getDocument(file) ?: return
        BloodRefactorText.applyEditsToDocument(element.project, document, plan)
    }

    override fun isToSearchInComments(element: PsiElement): Boolean = false

    override fun setToSearchInComments(element: PsiElement, enabled: Boolean) {}

    override fun isToSearchForTextOccurrences(element: PsiElement): Boolean = false

    override fun setToSearchForTextOccurrences(element: PsiElement, enabled: Boolean) {}
}
