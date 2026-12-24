// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.refactoring.listeners.RefactoringElementListener
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.containers.MultiMap
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.children

/**
 * Rename processor for Blood named elements.
 *
 * Renaming uses the normal platform pipeline: [com.intellij.psi.PsiNamedElement.setName]
 * on the declaration and [com.intellij.psi.PsiReference.handleElementRename] on
 * every reference found through [ReferencesSearch]. Local elements (parameters,
 * type parameters, pattern binders) can only be referenced inside their own
 * file, so the search is restricted to that file. A trait or service operation
 * is renamed together with its implementations, and names that would clash or
 * change what other code refers to are reported by [BloodRenameConflicts].
 */
class BloodRenamePsiElementProcessor : RenamePsiElementProcessor() {

    override fun canProcessElement(element: PsiElement): Boolean =
        element is BloodNamedElementImpl && element.nameIdentifier != null

    override fun prepareRenaming(
        element: PsiElement,
        newName: String,
        allRenames: MutableMap<PsiElement, String>,
        scope: SearchScope,
    ) {
        if (element !is BloodNamedElementImpl) return
        val counterparts = when (element.kind) {
            T.OP_DECL -> BloodOperationContracts.familyOf(element).all
            // `.A(x) | .B(x) => x`: every alternative binds the same name.
            T.BINDER -> if (element.parent.node.elementType in ARMS) {
                children(element.parent).filter { it is BloodNamedElementImpl && it.semanticName == element.semanticName }
            } else {
                emptyList()
            }
            else -> emptyList()
        }
        for (counterpart in counterparts) if (counterpart !== element) allRenames[counterpart] = newName
    }

    override fun findExistingNameConflicts(
        element: PsiElement,
        newName: String,
        conflicts: MultiMap<PsiElement, String>,
        allRenames: MutableMap<PsiElement, String>,
    ) {
        if (element is BloodNamedElementImpl) BloodRenameConflicts(element, newName, allRenames.keys, conflicts).collect()
    }

    override fun renameElement(
        element: PsiElement,
        newName: String,
        usages: Array<UsageInfo>,
        listener: RefactoringElementListener?,
    ) {
        super.renameElement(element, spelling(element, newName), usages, listener)
    }

    /** Adds the `r#` prefix to a name that Blood would otherwise read as a keyword where [element] is used. */
    private fun spelling(element: PsiElement, name: String): String {
        val reserved = name in T.HARD_KEYWORDS ||
            name in EXPRESSION_WORDS && element is BloodNamedElementImpl && !element.isMemberDeclaration
        return if (reserved) "r#$name" else name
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

    private companion object {
        val ARMS = setOf(T.MATCH_ARM, T.CATCH_ARM)

        /** Ordinary names that start a special form at the head of an expression, as in `assert (x)`. */
        val EXPRESSION_WORDS = setOf("assert", "fail", "try", "provide", "scope", "defer", "errdefer", "with_timeout", "is")
    }
}
