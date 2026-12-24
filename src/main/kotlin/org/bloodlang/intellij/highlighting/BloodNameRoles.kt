// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.editor.BloodVocabulary
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFieldLabels
import org.bloodlang.intellij.semantics.BloodPsiNav

/**
 * The colour of a name by what it stands for.
 *
 * A usage takes the colour of the declaration it resolves to. A name without a
 * known declaration (a dependency that is not indexed, a built-in member) is
 * judged by its position and spelling: Blood types and variants are
 * capitalized, constants are `UPPER_CASE`, everything else is lower case.
 */
internal object BloodNameRoles {

    /** The colour of the identifier leaf [name], or `null` for a local variable and any name of unknown role. */
    fun keyOf(name: PsiElement): TextAttributesKey? {
        val parent = name.parent ?: return null
        return when (parent.node.elementType) {
            T.NAME -> declarationKey(parent.parent)
            T.REFERENCE_EXPR -> (parent as? BloodReferenceExprImpl)?.let(::usageKey)
            T.TYPE_ARGUMENT_LIST -> typeArgumentKey(name)
            T.NAMESPACE_DECL -> BloodTextAttributes.NAMESPACE
            else -> if (BloodFieldLabels.isExplicitLabelLeaf(name)) BloodTextAttributes.FIELD else null
        }
    }

    private fun declarationKey(declaration: PsiElement?): TextAttributesKey? = when (declaration?.node?.elementType) {
        T.FN_DECL, T.OP_DECL -> BloodTextAttributes.FUNCTION_DECLARATION
        else -> targetKey(declaration)
    }

    /** The colour of a usage of [target]. */
    private fun targetKey(target: PsiElement?): TextAttributesKey? = when (target?.node?.elementType) {
        T.FN_DECL, T.OP_DECL -> BloodTextAttributes.FUNCTION_CALL
        T.CONST_DECL -> BloodTextAttributes.CONSTANT
        T.VARIANT_DECL -> BloodTextAttributes.ENUM_VARIANT
        T.FIELD_DECL -> BloodTextAttributes.FIELD
        T.PARAM -> BloodTextAttributes.PARAMETER
        T.TYPE_PARAM -> BloodTextAttributes.TYPE_PARAMETER
        in T.TYPE_LIKE_KINDS -> BloodTextAttributes.TYPE
        else -> null
    }

    private fun usageKey(usage: BloodReferenceExprImpl): TextAttributesKey? {
        val target = usage.reference.resolve()
        if (target != null) return targetKey(target)

        val name = usage.identifierText
        val dot = BloodPsiNav.prevSignificant(usage)?.takeIf { it.node.elementType === T.DOT }
        val owner = dot?.let(BloodPsiNav::prevSignificant)
        val next = BloodPsiNav.nextSignificant(usage)?.node?.elementType
        return when {
            dot == null && name in BUILTIN_TYPES -> BloodTextAttributes.BUILTIN_TYPE
            isConstantName(name) -> BloodTextAttributes.CONSTANT
            name.first().isUpperCase() -> if (dot != null && isVariantOwner(owner)) {
                BloodTextAttributes.ENUM_VARIANT
            } else {
                BloodTextAttributes.TYPE
            }
            isCallee(usage, next) -> BloodTextAttributes.FUNCTION_CALL
            isNamespacePath(usage, next) -> BloodTextAttributes.NAMESPACE
            dot != null -> BloodTextAttributes.FIELD
            else -> null
        }
    }

    /** `.Some` has no owner before its dot, and `Option.Some` a capitalized one; `rt.Val` is a type. */
    private fun isVariantOwner(owner: PsiElement?): Boolean =
        owner !is BloodReferenceExprImpl || owner.identifierText.first().isUpperCase()

    /** Whether [usage] ends the path that is called, as `alloc` does in `rt.alloc(cx)` and `rt.alloc<T>(cx)`. */
    private fun isCallee(usage: BloodReferenceExprImpl, next: IElementType?): Boolean {
        if (next != null && next !== T.TYPE_ARGUMENT_LIST) return false
        var callee: PsiElement = usage
        if (usage.parent?.node?.elementType in CALLEE_TYPES) callee = usage.parent
        if (callee.parent?.node?.elementType === T.TYPE_APPLICATION_EXPR) callee = callee.parent
        val call = callee.parent?.takeIf { it.node.elementType === T.CALL_EXPR } ?: return false
        return call.firstChild === callee
    }

    /**
     * Whether [usage] is a namespace in front of a longer path: it follows nothing but other
     * namespace segments, as `std` and `arena` do in `std.arena.Arena`.
     */
    private fun isNamespacePath(usage: BloodReferenceExprImpl, next: IElementType?): Boolean {
        if (next !== T.DOT) return false
        var segment = usage
        while (true) {
            val dot = BloodPsiNav.prevSignificant(segment)?.takeIf { it.node.elementType === T.DOT } ?: return true
            segment = BloodPsiNav.prevSignificant(dot) as? BloodReferenceExprImpl ?: return false
            if (segment.identifierText.first().isUpperCase() || segment.reference.resolve() != null) return false
        }
    }

    /** Names among the type arguments of an expression are leaves without a reference of their own. */
    private fun typeArgumentKey(name: PsiElement): TextAttributesKey {
        val text = T.semanticName(name.text)
        if (BloodPsiNav.nextSignificant(name)?.node?.elementType === T.DOT) return BloodTextAttributes.NAMESPACE
        if (BloodPsiNav.prevSignificant(name)?.node?.elementType !== T.DOT) {
            if (text in BUILTIN_TYPES) return BloodTextAttributes.BUILTIN_TYPE
            val offset = name.startOffsetInParent
            val target = name.parent.references.firstOrNull { it.rangeInElement.startOffset == offset }?.resolve()
            if ((target as? BloodNamedElementImpl)?.kind === T.TYPE_PARAM) return BloodTextAttributes.TYPE_PARAMETER
        }
        return BloodTextAttributes.TYPE
    }

    /** `MAX_LINES` or `NIL`; one letter, as in `T`, is a type. */
    private fun isConstantName(name: String): Boolean =
        name.length > 1 && name.first().isUpperCase() && name.none { it.isLowerCase() }

    private val BUILTIN_TYPES: Set<String> = BloodVocabulary.SCALAR_TYPES.toSet()
    private val CALLEE_TYPES: Set<IElementType> = setOf(T.PATH_EXPR, T.FIELD_EXPR)
}
