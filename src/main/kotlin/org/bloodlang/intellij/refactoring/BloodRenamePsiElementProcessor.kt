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
import com.intellij.util.IncorrectOperationException
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Rename processor for Blood named elements.
 *
 * Renaming uses the normal platform pipeline: [com.intellij.psi.PsiNamedElement.setName]
 * on the declaration and [com.intellij.psi.PsiReference.handleElementRename] on
 * every reference found through [ReferencesSearch]. Local elements (parameters,
 * type parameters, pattern binders) can only be referenced inside their own
 * file, so the search is restricted to that file. Top-level declarations are
 * searched in the scope chosen by the platform.
 *
 * Companion declarations (`fn Line.price`) are claimed by this processor but
 * refused at every rename entry point. Claiming them is intentional: if
 * [canProcessElement] returned `false`, the platform would fall back to its
 * default processor, which renames any [com.intellij.psi.PsiNamedElement] and
 * would silently bypass the refusal.
 */
class BloodRenamePsiElementProcessor : RenamePsiElementProcessor() {

    override fun canProcessElement(element: PsiElement): Boolean = element is BloodNamedElementImpl

    /**
     * Refuses companion declarations before any rename dialog or processor is
     * invoked. Returning `null` makes `PsiElementRenameHandler` and the test
     * fixture skip the rename without touching the file.
     */
    override fun substituteElementToRename(element: PsiElement, editor: Editor?): PsiElement? {
        if (element is BloodNamedElementImpl && element.isCompanion) return null
        return super.substituteElementToRename(element, editor)
    }

    /**
     * Defense in depth for programmatic `RenameProcessor` runs, which call
     * [renameElement] directly rather than going through
     * [substituteElementToRename].
     */
    override fun renameElement(
        element: PsiElement,
        newName: String,
        usages: Array<UsageInfo>,
        listener: RefactoringElementListener?,
    ) {
        if (element is BloodNamedElementImpl && element.isCompanion) {
            throw IncorrectOperationException(BloodNamedElementImpl.COMPANION_RENAME_MESSAGE)
        }
        super.renameElement(element, newName, usages, listener)
    }

    override fun findReferences(
        element: PsiElement,
        searchScope: SearchScope,
        searchInCommentsAndStrings: Boolean,
    ): Collection<PsiReference> {
        val scope: SearchScope =
            if (element is BloodNamedElementImpl && !element.isTopLevelKind) {
                LocalSearchScope(element.containingFile)
            } else {
                searchScope
            }
        return ReferencesSearch.search(element, scope, searchInCommentsAndStrings).findAll()
    }
}
