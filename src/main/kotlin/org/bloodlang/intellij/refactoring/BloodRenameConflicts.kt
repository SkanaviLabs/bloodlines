// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.util.containers.MultiMap
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.findusages.BloodFindUsagesProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodLocalBinding
import org.bloodlang.intellij.resolve.BloodProjectIndex

/** Finds what renaming [element] to [newName] would break; [renamed] are all elements renamed together. */
internal class BloodRenameConflicts(
    private val element: BloodNamedElementImpl,
    newName: String,
    private val renamed: Set<PsiElement>,
    private val conflicts: MultiMap<PsiElement, String>,
) {
    private val oldName: String = element.semanticName ?: ""
    private val name: String = T.semanticName(newName)
    private val file = element.containingFile as BloodFile
    private val model = BloodFileModel.get(file)

    fun collect() {
        if (name == oldName) return
        when {
            element.isLocalBinding -> {
                duplicateIn(bindingsOfSameConstruct())
                changedLocalResolution()
            }
            element.isTopLevelKind -> topLevel()
            element.isField -> duplicateIn(siblings(T.FIELD_DECL))
            element.isVariant -> {
                duplicateIn(siblings(T.VARIANT_DECL))
                element.memberOwner?.let { owner -> duplicateIn(topLevelNamed(qualified(owner as BloodNamedElementImpl, name))) }
            }
            element.isOperation -> {
                element.memberOwner?.let { duplicateIn(BloodOperationContracts.operations(it)) }
                BloodOperationContracts.familyOf(element).unresolvedContract?.let {
                    report(element, "`$oldName` implements an operation of `$it`, which was not found in the project and will keep its name")
                }
            }
        }
        for (leaf in BloodUnresolvedMembers.of(element)) {
            report(leaf, "`$oldName` in ${location(leaf)} did not resolve; if it refers to this ${kind(element)}, it will keep the old name")
        }
    }

    // ------------------------------------------------------------------
    // Duplicates
    // ------------------------------------------------------------------

    private fun duplicateIn(declarations: Collection<PsiElement>) {
        for (other in declarations) {
            if (other is BloodNamedElementImpl && other !in renamed && other !== element && other.semanticName == name) {
                report(other, "${kind(other).replaceFirstChar { it.uppercase() }} `$name` is already declared in ${location(other)}")
            }
        }
    }

    private fun siblings(kind: Any): List<PsiElement> =
        BloodExpressions.children(element.parent).filter { it.node.elementType === kind }

    /** Parameters of one list, or binders of one pattern, must have different names. */
    private fun bindingsOfSameConstruct(): List<PsiElement> {
        val list = generateSequence(element.parent) { it.parent }.takeWhile { it !is PsiFile && it.node.elementType !== T.BLOCK }
            .firstOrNull { it.node.elementType === T.PARAM_LIST }
        if (list != null) {
            return BloodExpressions.children(list).flatMap { if (it is BloodNamedElementImpl) listOf(it) else BloodExpressions.children(it) }
        }
        val let = element.parent
        if (let.node.elementType === T.LET_DECL && let.parent.node.elementType === T.LAYER_DECL) {
            // A layer declares each state once.
            return BloodExpressions.children(let.parent).filter { it.node.elementType === T.LET_DECL }.flatMap { BloodExpressions.children(it) }
        }
        return siblings(element.kind)
    }

    private fun qualified(owner: BloodNamedElementImpl, member: String): String =
        (listOf(namespace(owner)) + owner.ownerSegments + listOfNotNull(owner.semanticName) + member).filter { it.isNotEmpty() }.joinToString(".")

    private fun namespace(declaration: BloodNamedElementImpl): String =
        BloodFileModel.get(declaration.containingFile as BloodFile).namespaceAt(declaration.textRange.startOffset)

    private fun topLevelNamed(qualifiedName: String): List<BloodNamedElementImpl> {
        val snapshot = BloodProjectIndex.getInstance(element.project).snapshot()
        return (snapshot?.declarationsNamed(qualifiedName, file).orEmpty() + model.topLevelByQualifiedName[qualifiedName].orEmpty())
            .map { it.element }.distinct()
    }

    private fun topLevel() {
        val namespace = namespace(element)
        val owners = element.ownerSegments
        val sameName = topLevelNamed((listOf(namespace) + owners + name).filter { it.isNotEmpty() }.joinToString("."))
        duplicateIn(sameName)
        if (owners.isNotEmpty()) {
            val owner = topLevelNamed((listOf(namespace) + owners).filter { it.isNotEmpty() }.joinToString("."))
            owner.forEach { duplicateIn(it.variants) }
            return
        }
        for (reference in ReferencesSearch.search(element, element.useScope).findAll().map { it.element }) {
            if (reference !is BloodReferenceExprImpl || !isLeadingName(reference)) continue
            val local = BloodFileModel.get(reference.containingFile as BloodFile).resolveLocal(name, reference.textRange.startOffset)
            if (local != null) report(reference, "Local `$name` would hide the renamed ${kind(element)} in ${location(reference)}")
        }
        // An unqualified `Vec` in the namespace means the prelude type until the namespace declares its own.
        val snapshot = BloodProjectIndex.getInstance(element.project).snapshot()
        val files = snapshot?.run { visibleFrom(file, declarations) }.orEmpty().filter { it.namespace == namespace }.mapNotNull { it.file as? BloodFile } + file
        for (candidate in files.distinct()) {
            val candidateModel = BloodFileModel.get(candidate)
            // `test "x"` declares the name `x` in its namespace like any other item.
            BloodExpressions.children(candidate).filter {
                it.node.elementType === T.TEST_DECL && testTitle(it) == name && candidateModel.namespaceAt(it.textRange.startOffset) == namespace
            }.forEach { report(it, "A test named `$name` is already declared in ${location(it)}") }
            for (reference in BloodExpressions.references(candidate)) {
                val offset = reference.textRange.startOffset
                if (sameName.isNotEmpty() || reference.identifierText != name || !isLeadingName(reference)) continue
                if (candidateModel.namespaceAt(offset) != namespace || candidateModel.resolveLocal(name, offset) != null) continue
                report(reference, "`$name` in ${location(reference)} would refer to the renamed ${kind(element)}")
            }
        }
    }

    private fun testTitle(test: PsiElement): String? =
        BloodRefactorText.tokensIn(test, test.textRange.startOffset, test.textRange.endOffset).firstOrNull { it.type === T.STRING_TEXT }?.text

    // ------------------------------------------------------------------
    // Shadowing and capture
    // ------------------------------------------------------------------

    private fun changedLocalResolution() {
        val bindings = model.bindingsOf(element)
        for (reference in ReferencesSearch.search(element, LocalSearchScope(file)).findAll().map { it.element }) {
            val offset = reference.textRange.startOffset
            val binding = bindings.at(offset) ?: continue
            val other = model.resolveLocal(name, offset) ?: continue
            if (other.element !in renamed && wins(other, binding)) {
                report(reference, "`$oldName` in ${location(reference)} would refer to the ${kind(other.element)} `$name` declared in ${location(other.element)}")
            }
        }
        for (reference in BloodExpressions.references(file)) {
            val offset = reference.textRange.startOffset
            if (reference.identifierText != name || !isLeadingName(reference)) continue
            val binding = bindings.at(offset) ?: continue
            val current = model.resolveLocal(name, offset)
            if (current == null || current.element !in renamed && wins(binding, current)) {
                report(reference, "`$name` in ${location(reference)} would refer to the renamed ${kind(element)}")
            }
        }
    }

    /** The rule of [BloodFileModel.resolveLocal]: the binding that became visible last wins. */
    private fun wins(a: BloodLocalBinding, b: BloodLocalBinding): Boolean =
        compareValuesBy(a, b, { it.visibleStart }, { it.declOffset }) > 0

    private fun List<BloodLocalBinding>.at(offset: Int): BloodLocalBinding? =
        firstOrNull { offset >= it.visibleStart && offset < it.visibleEnd }

    /** True for a bare name or the first name of a path, false for a member after `.`. */
    private fun isLeadingName(reference: PsiElement): Boolean =
        BloodRefactorText.prevSignificantLeaf(reference.firstChild ?: reference)?.node?.elementType !== T.DOT

    // ------------------------------------------------------------------
    // Messages
    // ------------------------------------------------------------------

    private fun report(at: PsiElement, message: String) = conflicts.putValue(at, "$message.")

    private fun kind(declaration: PsiElement): String = BloodFindUsagesProvider().getType(declaration)

    private fun location(at: PsiElement): String {
        val text = at.containingFile.text
        return "${at.containingFile.name}:${BloodRefactorText.lineNumber(text, at.textRange.startOffset)}"
    }
}
