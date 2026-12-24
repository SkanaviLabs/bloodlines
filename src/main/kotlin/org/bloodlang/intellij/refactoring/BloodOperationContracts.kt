// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.children

/**
 * Links an operation to its counterparts: the trait or service that declares it
 * and the `impl`s and layers that provide it. Links go through the resolved
 * trait or service, never through the operation name alone.
 */
internal object BloodOperationContracts {

    class Family(
        /** The declaration in the trait or service, when there is one. */
        val declaration: BloodNamedElementImpl?,
        val implementations: List<BloodNamedElementImpl>,
        /** Name of a trait or service that the enclosing `impl` or layer names but that was not found. */
        val unresolvedContract: String?,
    ) {
        val all: List<BloodNamedElementImpl> get() = listOfNotNull(declaration) + implementations
    }

    fun familyOf(operation: BloodNamedElementImpl): Family {
        val owner = operation.memberOwner ?: return Family(null, listOf(operation), null)
        val name = operation.semanticName
        val contract = if (owner.node.elementType in CONTRACT_KINDS) {
            owner
        } else {
            val reference = contractReference(owner) ?: return Family(null, listOf(operation), null)
            reference.reference.resolve()?.takeIf { it.node.elementType in CONTRACT_KINDS }
                ?: return Family(null, listOf(operation), reference.identifierText)
        }
        val declaration = operations(contract).firstOrNull { it.semanticName == name }
        val implementations = providersOf(contract).flatMap { operations(it) }.filter { it.semanticName == name }
        return Family(declaration, implementations, null)
    }

    /** Every `impl` and layer in the project that provides [contract]. */
    private fun providersOf(contract: PsiElement): List<PsiElement> {
        val name = (contract as? BloodNamedElementImpl)?.semanticName ?: return emptyList()
        return bloodFiles(contract).flatMap { file -> children(file) }
            .filter { it.node.elementType in PROVIDER_KINDS }
            .filter { provider ->
                val reference = contractReference(provider)
                reference != null && reference.identifierText == name && reference.reference.resolve() === contract
            }
    }

    /** The trait in `impl Trait for Type`, the service in `layer S.Name: S`. */
    private fun contractReference(provider: PsiElement): BloodReferenceExprImpl? {
        val header = children(provider).takeWhile { it.node.elementType !== T.LBRACE }
        val path = if (provider.node.elementType === T.LAYER_DECL) {
            header.dropWhile { it.node.elementType !== T.COLON }.drop(1)
        } else {
            val end = header.indexOfFirst { it.node.elementType === T.KEYWORD && it.text == "for" }
            if (end < 0) return null
            header.take(end).filter { it.node.elementType !== T.CONTEXTUAL_KEYWORD && it.node.elementType !== T.TYPE_PARAM_LIST }
        }
        return path.takeWhile { it is BloodReferenceExprImpl || it.node.elementType === T.DOT }.lastOrNull() as? BloodReferenceExprImpl
    }

    fun operations(owner: PsiElement): List<BloodNamedElementImpl> =
        children(owner).filterIsInstance<BloodNamedElementImpl>().filter { it.kind === T.OP_DECL }

    /** A trailing `..` makes a layer forward the operations it leaves out. */
    fun forwardsOperations(layer: PsiElement): Boolean = children(layer).any { it.node.elementType === T.DOTDOT }

    /** All Blood files of the project, and the one that contains [anchor]. */
    fun bloodFiles(anchor: PsiElement): List<BloodFile> {
        val project = anchor.project
        val manager = PsiManager.getInstance(project)
        val indexed = FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(project))
            .mapNotNull { manager.findFile(it) as? BloodFile }
        return (indexed + listOfNotNull<PsiFile>(anchor.containingFile).filterIsInstance<BloodFile>()).distinct()
    }

    private val CONTRACT_KINDS: Set<IElementType> = setOf(T.TRAIT_DECL, T.SERVICE_DECL)
    private val PROVIDER_KINDS: Set<IElementType> = setOf(T.IMPL_DECL, T.LAYER_DECL)
}
