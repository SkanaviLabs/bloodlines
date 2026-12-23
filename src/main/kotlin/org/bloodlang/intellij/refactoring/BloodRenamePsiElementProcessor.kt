package org.bloodlang.intellij.refactoring

import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.refactoring.listeners.RefactoringElementListener
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.usageView.UsageInfo
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Rename processor for Blood named elements.
 *
 * Renaming uses the normal platform pipeline: [com.intellij.psi.PsiNamedElement.setName]
 * on the declaration and [com.intellij.psi.PsiReference.handleElementRename] on
 * every reference found through [ReferencesSearch]. Local elements (parameters,
 * type parameters, pattern binders) can only be referenced inside their own
 * file, so the search is restricted to that file. Top-level declarations,
 * companions, qualified layers and member declarations (fields, enum variants,
 * trait/service/layer operations) are visible across files and use the scope
 * chosen by the platform.
 */
class BloodRenamePsiElementProcessor : RenamePsiElementProcessor() {

    override fun canProcessElement(element: PsiElement): Boolean =
        element is BloodNamedElementImpl && element.nameIdentifier != null

    override fun renameElement(
        element: PsiElement,
        newName: String,
        usages: Array<UsageInfo>,
        listener: RefactoringElementListener?,
    ) {
        super.renameElement(element, newName, usages, listener)
    }

    override fun findReferences(
        element: PsiElement,
        searchScope: SearchScope,
        searchInCommentsAndStrings: Boolean,
    ): Collection<PsiReference> {
        val scope: SearchScope =
            if (element is BloodNamedElementImpl && element.isLocalBinding) {
                LocalSearchScope(element.containingFile)
            } else {
                searchScope
            }
        return ReferencesSearch.search(element, scope, searchInCommentsAndStrings).findAll()
    }
}
