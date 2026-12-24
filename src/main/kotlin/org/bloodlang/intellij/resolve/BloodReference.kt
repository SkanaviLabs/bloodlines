// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.resolve

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReferenceBase
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Soft reference from an identifier usage to its declaration.
 *
 * Resolution is implemented natively in [BloodResolver]; nothing here starts a
 * read action by itself (the platform always invokes references under one, and
 * tests should wrap resolution in `ApplicationManager.getApplication().runReadAction`).
 */
class BloodReference(element: BloodReferenceExprImpl) :
    PsiReferenceBase<BloodReferenceExprImpl>(element, TextRange(0, element.textLength), true) {

    override fun resolve(): PsiElement? = BloodResolver.resolve(this)

    override fun handleElementRename(newElementName: String): PsiElement {
        element.replaceIdentifierText(newElementName)
        return element
    }

    override fun isReferenceTo(element: PsiElement): Boolean {
        val target = resolve() ?: return false
        return element.manager.areElementsEquivalent(target, element)
    }

    override fun getVariants(): Array<Any> = EMPTY_ARRAY

    companion object {
        private val EMPTY_ARRAY: Array<Any> = emptyArray()
    }
}
