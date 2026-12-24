// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.lang.Language
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.ui.breadcrumbs.BreadcrumbsProvider
import org.bloodlang.intellij.BloodLanguage
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import javax.swing.Icon

/** Breadcrumbs (and sticky lines) for the declarations enclosing the caret. */
class BloodBreadcrumbsProvider : BreadcrumbsProvider, DumbAware {

    override fun getLanguages(): Array<Language> = arrayOf(BloodLanguage)

    override fun acceptElement(element: PsiElement): Boolean {
        val type = element.node?.elementType ?: return false
        return type in BloodStructure.SHOWN_TYPES && type !== T.NAMESPACE_DECL &&
            BloodDeclarationPresentation.label(element) != null
    }

    override fun getElementInfo(element: PsiElement): String {
        val label = BloodDeclarationPresentation.label(element).orEmpty()
        val type = element.node?.elementType
        return if (type === T.FN_DECL || type === T.OP_DECL) "$label()" else label
    }

    override fun getElementIcon(element: PsiElement): Icon? =
        element.node?.elementType?.let(BloodDeclarationPresentation::icon)

    override fun getElementTooltip(element: PsiElement): String? {
        val named = element as? BloodNamedElementImpl ?: return BloodDeclarationPresentation.label(element)
        return BloodDeclarationPresentation.label(named)?.plus(BloodDeclarationPresentation.signature(named))
    }
}
