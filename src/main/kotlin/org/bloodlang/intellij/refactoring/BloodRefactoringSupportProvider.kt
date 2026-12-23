package org.bloodlang.intellij.refactoring

import com.intellij.lang.refactoring.RefactoringSupportProvider
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Refactoring capabilities for Blood. Rename is offered for named declarations
 * (top-level items, companions and qualified layers, struct fields, enum
 * variants, trait/service/layer operations, parameters, type parameters and
 * pattern binders). Safe delete and extract refactorings are handled
 * separately.
 */
class BloodRefactoringSupportProvider : RefactoringSupportProvider() {

    override fun isInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is BloodNamedElementImpl && element.nameIdentifier != null

    override fun isSafeDeleteAvailable(element: PsiElement): Boolean = false
}
