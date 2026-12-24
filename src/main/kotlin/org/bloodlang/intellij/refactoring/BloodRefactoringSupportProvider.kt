// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring

import com.intellij.lang.refactoring.RefactoringSupportProvider
import com.intellij.psi.PsiElement
import com.intellij.refactoring.RefactoringActionHandler
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteProcessor
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionHandler
import org.bloodlang.intellij.refactoring.extract.BloodIntroduceVariableHandler

/**
 * Refactoring capabilities for Blood.
 *
 * Rename is offered for named declarations (top-level items, companions and
 * qualified layers, struct fields, enum variants, trait/service/layer
 * operations, parameters, type parameters and pattern binders). Safe Delete
 * and Extract Variable/Function use the Blood-owned processors through their
 * platform refactoring entry points, in addition to the dedicated Blood
 * Refactorings actions.
 */
class BloodRefactoringSupportProvider : RefactoringSupportProvider() {

    /**
     * The simple in-place rename types over every occurrence without checking
     * conflicts, expanding shorthand fields or renaming implementations, so it
     * is off. The member variant edits in place too, but finishes through the
     * rename processor. It starts from [BloodNamedElementImpl.getName], which
     * omits `r#`, so raw identifiers use the dialog.
     */
    override fun isInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean = false

    override fun isMemberInplaceRenameAvailable(element: PsiElement, context: PsiElement?): Boolean =
        element is BloodNamedElementImpl && element.nameIdentifier?.text?.startsWith("r#") == false

    override fun isSafeDeleteAvailable(element: PsiElement): Boolean =
        BloodSafeDeleteProcessor.targetFor(element) != null

    override fun getIntroduceVariableHandler(): RefactoringActionHandler =
        BloodIntroduceVariableHandler()

    override fun getExtractMethodHandler(): RefactoringActionHandler =
        BloodExtractFunctionHandler()
}
