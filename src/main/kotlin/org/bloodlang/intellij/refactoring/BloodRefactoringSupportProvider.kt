package org.bloodlang.intellij.refactoring

import com.intellij.lang.refactoring.RefactoringSupportProvider
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Refactoring capabilities for Blood. Only rename of named declarations
 * (top-level items, parameters, type parameters and pattern binders) is
 * offered; safe delete and extract refactorings are intentionally omitted.
 *
 * Companion declarations (`fn Line.price`) are excluded: their value-receiver
 * call sites (`line.price()`) are intentionally unresolved, so in-place rename
 * must not be offered for them.
 */
class BloodRefactoringSupportProvider : RefactoringSupportProvider() {

    override fun isInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is BloodNamedElementImpl && !element.isCompanion

    override fun isSafeDeleteAvailable(element: PsiElement): Boolean = false
}
