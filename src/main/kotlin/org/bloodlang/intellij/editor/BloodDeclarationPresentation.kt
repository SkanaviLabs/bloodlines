// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.icons.AllIcons
import com.intellij.ide.IconProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.semantics.BloodPsiNav
import javax.swing.Icon

/** Shared icons and labels for the structure view, breadcrumbs, completion and Go to Symbol. */
internal object BloodDeclarationPresentation {

    fun icon(type: IElementType): Icon? = when (type) {
        T.FN_DECL -> AllIcons.Nodes.Function
        T.OP_DECL -> AllIcons.Nodes.Method
        T.STRUCT_DECL, T.LAYER_DECL -> AllIcons.Nodes.Class
        T.ENUM_DECL -> AllIcons.Nodes.Enum
        T.TRAIT_DECL, T.SERVICE_DECL -> AllIcons.Nodes.Interface
        T.CONST_DECL, T.VARIANT_DECL -> AllIcons.Nodes.Constant
        T.TYPE_ALIAS_DECL, T.TYPE_PARAM -> AllIcons.Nodes.Type
        T.BUNDLE_DECL -> AllIcons.Nodes.ModuleGroup
        T.FIELD_DECL -> AllIcons.Nodes.Field
        T.IMPL_DECL -> AllIcons.Nodes.AbstractClass
        T.TEST_DECL -> AllIcons.Nodes.Test
        T.PARAM -> AllIcons.Nodes.Parameter
        T.BINDER -> AllIcons.Nodes.Variable
        T.NAMESPACE_DECL -> AllIcons.Nodes.Package
        else -> null
    }

    /** `Line.price` for companions, the source spelling (`r#type`) otherwise; `null` for unnamed malformed code. */
    fun name(element: BloodNamedElementImpl): String? {
        val own = element.nameIdentifier?.text ?: return null
        val owners = element.ownerSegments
        return if (element.isTopLevelKind && owners.isNotEmpty()) (owners + own).joinToString(".") else own
    }

    /** `shop.Line`, `shop.Line.price`, or `shop.Line.qty` for a member; `null` for locals and malformed code. */
    fun qualifiedName(element: BloodNamedElementImpl): String? {
        val file = element.containingFile as? BloodFile ?: return null
        val model = BloodFileModel.get(file)
        return if (element.isTopLevelKind) {
            model.topLevel.firstOrNull { it.element === element }?.qualifiedName
        } else {
            model.members.firstOrNull { it.element === element }?.qualifiedName
        }
    }

    /** One-line label of any declaration shown in the structure view or breadcrumbs. */
    fun label(element: PsiElement): String? = when (element.node?.elementType) {
        T.TEST_DECL -> headerText(element)
        T.IMPL_DECL -> headerText(element)
        T.NAMESPACE_DECL -> oneLine(element.text).removePrefix("namespace").trim().trimEnd(';')
        else -> (element as? BloodNamedElementImpl)?.let(::name)
    }

    /** Parameters and type, for example `(l: Line): u64`, as shown after the name. */
    fun signature(element: BloodNamedElementImpl): String = when (element.kind) {
        T.FN_DECL, T.OP_DECL -> parametersText(element) + (element.returnTypeText?.let { ": " + oneLine(it) } ?: "")
        T.FIELD_DECL, T.CONST_DECL -> element.typeText?.let { ": " + oneLine(it) } ?: ""
        T.TYPE_ALIAS_DECL -> element.typeText?.let { " = " + oneLine(it) } ?: ""
        T.VARIANT_DECL -> element.variantTupleTypeTexts.takeIf { it.isNotEmpty() }
            ?.joinToString(", ", "(", ")") { oneLine(it) } ?: ""
        else -> ""
    }

    fun parametersText(element: PsiElement): String =
        BloodPsiNav.directChildrenOfType(element, T.PARAM_LIST).firstOrNull()?.let { oneLine(it.text) } ?: ""

    /** Text from the declaration keyword up to its body, so attributes and modifiers are left out. */
    private fun headerText(element: PsiElement): String {
        val header = BloodPsiNav.significantChildren(element)
            .dropWhile { it.node.elementType === T.ATTRIBUTE }
            .takeWhile { it.node.elementType !== T.LBRACE && it.node.elementType !== T.BLOCK }
        if (header.isEmpty()) return oneLine(element.text)
        val base = element.textRange.startOffset
        val text = element.text.substring(header.first().textRange.startOffset - base, header.last().textRange.endOffset - base)
        return oneLine(text)
    }

    fun oneLine(text: String): String {
        val flat = text.trim().replace(WHITESPACE, " ")
        return if (flat.length <= MAX_LABEL) flat else flat.take(MAX_LABEL - 1) + "…"
    }

    private val WHITESPACE = Regex("\\s+")
    private const val MAX_LABEL = 120
}

/** Gives Blood declarations an icon wherever the platform asks the PSI for one. */
class BloodIconProvider : IconProvider(), DumbAware {
    override fun getIcon(element: PsiElement, flags: Int): Icon? =
        (element as? BloodNamedElementImpl)?.let { BloodDeclarationPresentation.icon(it.kind) }
}
