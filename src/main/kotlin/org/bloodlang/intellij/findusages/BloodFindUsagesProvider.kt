// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.findusages

import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Find Usages support for Blood declarations.
 *
 * A fresh [DefaultWordsScanner] is created per request (the scanner is not
 * thread-safe). Identifier tokens are indexed as code words, comments and
 * strings as comment/literal words. Raw identifiers such as `r#region` are
 * indexed as their words (`r`, `region`); declarations report their semantic
 * name (`region`), so find usages and rename find raw-identifier occurrences
 * as well.
 *
 * Named declarations include top-level items, companions and qualified layers,
 * struct fields, enum variants, trait/service/layer/impl operations, and local
 * bindings. Member declarations are searchable once references resolve to them.
 */
class BloodFindUsagesProvider : FindUsagesProvider {

    override fun getWordsScanner(): WordsScanner =
        DefaultWordsScanner(BloodLexer(), T.IDENTIFIER_SET, T.COMMENT_SET, T.STRING_LITERAL_SET)

    override fun canFindUsagesFor(element: PsiElement): Boolean =
        element is BloodNamedElementImpl && element.nameIdentifier != null

    override fun getHelpId(element: PsiElement): String = "blood.findUsages"

    override fun getType(element: PsiElement): String {
        val named = element as? BloodNamedElementImpl ?: return ""
        return when (named.kind) {
            T.FN_DECL -> "function"
            T.STRUCT_DECL -> "struct"
            T.ENUM_DECL -> "enum"
            T.CONST_DECL -> "constant"
            T.TYPE_ALIAS_DECL -> "type alias"
            T.TRAIT_DECL -> "trait"
            T.SERVICE_DECL -> "service"
            T.LAYER_DECL -> "layer"
            T.BUNDLE_DECL -> "bundle"
            T.FIELD_DECL -> "field"
            T.VARIANT_DECL -> "enum variant"
            T.OP_DECL -> "operation"
            T.PARAM -> "parameter"
            T.TYPE_PARAM -> "type parameter"
            T.BINDER -> "variable"
            else -> ""
        }
    }

    override fun getDescriptiveName(element: PsiElement): String =
        (element as? BloodNamedElementImpl)?.name ?: ""

    override fun getNodeText(element: PsiElement, useFullName: Boolean): String =
        (element as? BloodNamedElementImpl)?.name ?: element.text
}
