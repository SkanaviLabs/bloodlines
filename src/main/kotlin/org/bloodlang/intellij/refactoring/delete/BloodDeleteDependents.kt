// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.delete

import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.BloodOperationContracts
import org.bloodlang.intellij.refactoring.BloodUnresolvedMembers
import org.bloodlang.intellij.refactoring.extract.BloodExpressions
import org.bloodlang.intellij.semantics.BloodReceiver

/**
 * Code that depends on a declaration without naming it: call sites that pass an
 * argument for a parameter, positional variant payloads, and the other side of
 * a trait or service operation.
 */
internal object BloodDeleteDependents {

    /** Elements that would no longer compile if [target] were deleted. */
    fun of(target: BloodDeleteTarget): List<PsiElement> {
        val declaration = target.element
        return when (declaration.kind) {
            T.OP_DECL -> {
                val family = BloodOperationContracts.familyOf(declaration)
                if (family.declaration === declaration) family.implementations else emptyList()
            }
            T.PARAM -> {
                val owner = declaration.parent?.parent as? BloodNamedElementImpl ?: return emptyList()
                val index = owner.parameters.indexOf(declaration)
                counterparts(owner) + referencesTo(owner).filter { passesArgument(it, owner, index) }
            }
            T.TYPE_PARAM -> {
                val owner = declaration.parent?.parent as? BloodNamedElementImpl ?: return emptyList()
                counterparts(owner) + referencesTo(owner).filter { hasTypeArguments(it) }
            }
            // `Status.Paid(ts)` fills the only field of a variant by position.
            T.FIELD_DECL -> (declaration.memberOwner as? BloodNamedElementImpl)?.takeIf { it.kind === T.VARIANT_DECL }
                ?.let { variant -> referencesTo(variant).filter { followedBy(it) in setOf(T.LPAREN, T.ARGUMENT_LIST) } }.orEmpty()
            else -> emptyList()
        }
    }

    /** Names that did not resolve but may use [target], or call the function whose parameter it is. */
    fun possibleUsages(target: BloodDeleteTarget): List<PsiElement> {
        val declaration = target.element
        val owner = if (declaration.kind === T.PARAM || declaration.kind === T.TYPE_PARAM) declaration.parent?.parent else declaration
        return (owner as? BloodNamedElementImpl)?.let { BloodUnresolvedMembers.of(it) }.orEmpty()
    }

    /** Why an implementation cannot be removed from its `impl` or layer, or null. */
    fun conflict(target: BloodDeleteTarget): String? {
        val declaration = target.element
        val operation = when (declaration.kind) {
            T.OP_DECL -> declaration
            T.PARAM, T.TYPE_PARAM -> (declaration.parent?.parent as? BloodNamedElementImpl)?.takeIf { it.kind === T.OP_DECL }
            else -> null
        } ?: return null
        val family = BloodOperationContracts.familyOf(operation)
        val name = operation.semanticName
        family.unresolvedContract?.let {
            return "`$name` implements an operation of `$it`, which was not found in the project, so it is unknown whether it is required."
        }
        val contract = family.declaration ?: return null
        if (declaration.kind !== T.OP_DECL || contract === operation) return null
        val owner = operation.memberOwner ?: return null
        val optional = contract.node.findChildByType(T.BLOCK) != null || BloodOperationContracts.forwardsOperations(owner)
        return if (optional) null else "`$name` is required by `${contract.memberOwnerName}`; without it this implementation is incomplete."
    }

    private fun counterparts(owner: BloodNamedElementImpl): List<PsiElement> =
        if (owner.kind === T.OP_DECL) BloodOperationContracts.familyOf(owner).all.filter { it !== owner } else emptyList()

    private fun referencesTo(element: BloodNamedElementImpl): List<PsiElement> =
        ReferencesSearch.search(element, GlobalSearchScope.projectScope(element.project), false).findAll().map { it.element }

    /** True unless [reference] is a call that leaves the parameter at [index] to its default. */
    private fun passesArgument(reference: PsiElement, owner: BloodNamedElementImpl, index: Int): Boolean {
        if (owner.kind === T.LAYER_DECL) return followedBy(reference) in setOf(T.LPAREN, T.ARGUMENT_LIST)
        if (reference !is BloodReferenceExprImpl) return true
        val callee = reference.parent
        val call = callee?.parent?.takeIf { it.node.elementType === T.CALL_EXPR } ?: return true
        val expressions = BloodExpressions(reference.containingFile as BloodFile)
        if (expressions.calleeReference(call) !== reference) return true
        val function = expressions.session.inference.inferReceiverAt(callee) as? BloodReceiver.FunctionValue ?: return true
        val arguments = BloodExpressions.children(call).filter { it.node.elementType === T.ARGUMENT_LIST }
            .flatMap { BloodExpressions.children(it) }
        // Labeled arguments together fill one struct parameter; a trailing closure is one more argument.
        val passed = arguments.count { it.node.elementType === T.ARGUMENT } +
            (if (arguments.any { it.node.elementType === T.NAMED_ARGUMENT }) 1 else 0) +
            BloodExpressions.children(call).count { it.node.elementType === T.CLOSURE } +
            (if (function.callable.dropFirstParam) 1 else 0)
        return passed > index
    }

    private fun hasTypeArguments(reference: PsiElement): Boolean {
        if (followedBy(reference) === T.LT) return true
        val callee = reference.parent?.takeIf { it.lastChild === reference } ?: return false
        return followedBy(callee) === T.TYPE_ARGUMENT_LIST || followedBy(reference) === T.TYPE_ARGUMENT_LIST
    }

    private fun followedBy(element: PsiElement) = (
        BloodExpressions.nextSignificant(element)
            ?: element.parent?.takeIf { it.node.elementType === T.PATH_EXPR }?.let { BloodExpressions.nextSignificant(it) }
        )?.node?.elementType
}
