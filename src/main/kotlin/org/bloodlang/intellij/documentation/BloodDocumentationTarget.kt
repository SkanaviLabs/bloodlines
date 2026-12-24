// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.documentation

import com.intellij.model.Pointer
import com.intellij.openapi.project.DumbAware
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.documentation.PsiDocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.editor.BloodDeclarationPresentation
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodSemantics
import org.bloodlang.intellij.semantics.BloodType

/** Hover and Quick Documentation for the name under the mouse or caret. */
class BloodDocumentationTargetProvider : DocumentationTargetProvider, DumbAware {

    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        if (file !is BloodFile) return emptyList()
        val leaf = nameLeafAt(file, offset) ?: return emptyList()
        return listOfNotNull(targetOf(file, leaf))
    }

    /** The name at [offset], or the one that ends there, as when the caret follows it. */
    private fun nameLeafAt(file: BloodFile, offset: Int): PsiElement? =
        sequenceOf(offset, offset - 1).filter { it >= 0 }.mapNotNull(file::findElementAt).firstOrNull(::isName)

    private fun isName(leaf: PsiElement): Boolean = when (leaf.node.elementType) {
        T.IDENTIFIER -> true
        T.KEYWORD -> leaf.text == "self" || leaf.text == "Self"
        else -> false
    }

    private fun targetOf(file: BloodFile, leaf: PsiElement): DocumentationTarget? {
        if (leaf.node.elementType === T.KEYWORD) {
            val owner = BloodSemantics.withSession(file) { it.inference.ownerTypeAt(leaf) } ?: return null
            return if (leaf.text == "Self" && owner is BloodType.Resolved) {
                BloodDeclarationTarget(owner.decl)
            } else {
                typeTarget(leaf, owner)
            }
        }
        val parent = leaf.parent
        // A shorthand pattern field (`Point { x }`) both declares a binder and names a field: describe the binder.
        if (parent.node.elementType === T.NAME) {
            return (parent.parent as? BloodNamedElementImpl)?.let { declarationTarget(it) }
        }
        if (parent is BloodReferenceExprImpl) {
            declarationOf(parent.reference.resolve())?.let { return declarationTarget(it, parent) }
            // Prelude members such as `xs.len` have a type but no declaration in the project.
            return BloodSemantics.inferTypeAt(parent)?.let { typeTarget(leaf, it) }
        }
        val label = file.findReferenceAt(leaf.textRange.startOffset) ?: return null
        return declarationOf(label.resolve())?.let { BloodDeclarationTarget(it) }
    }

    /** No target for a local whose type is unknown: a popup would only repeat its name. */
    private fun declarationTarget(element: BloodNamedElementImpl, usage: BloodReferenceExprImpl? = null): DocumentationTarget? =
        if (BloodDocumentationRenderer.isBareName(element)) null else BloodDeclarationTarget(element, usage)

    private fun declarationOf(target: PsiElement?): BloodNamedElementImpl? =
        generateSequence(target) { it.parent }.take(3).firstNotNullOfOrNull { it as? BloodNamedElementImpl }

    private fun typeTarget(leaf: PsiElement, type: BloodType): DocumentationTarget? =
        BloodDocumentationRenderer.typeText(type)?.let { BloodTypedNameTarget(leaf, it) }
}

/** Quick Documentation where the platform already has the declaration, such as completion and Go to Symbol. */
class BloodPsiDocumentationTargetProvider : PsiDocumentationTargetProvider, DumbAware {
    override fun documentationTarget(element: PsiElement, originalElement: PsiElement?): DocumentationTarget? =
        (element as? BloodNamedElementImpl)?.let { BloodDeclarationTarget(it) }
}

/** Documentation of [element]; [usage] is the reference it was reached from, if any. */
internal class BloodDeclarationTarget(
    private val element: BloodNamedElementImpl,
    private val usage: BloodReferenceExprImpl? = null,
) : DocumentationTarget {

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val elementPointer = SmartPointerManager.createPointer(element)
        val usagePointer = usage?.let { SmartPointerManager.createPointer(it) }
        return Pointer { elementPointer.element?.let { BloodDeclarationTarget(it, usagePointer?.element) } }
    }

    override fun computePresentation(): TargetPresentation =
        TargetPresentation.builder(BloodDeclarationPresentation.name(element) ?: element.text.take(40))
            .icon(BloodDeclarationPresentation.icon(element.kind))
            .containerText(BloodDocumentationRenderer.container(element))
            .presentation()

    override val navigatable: Navigatable get() = element

    override fun computeDocumentationHint(): String = BloodDocumentationRenderer.definition(element)

    override fun computeDocumentation(): DocumentationResult =
        DocumentationResult.documentation(BloodDocumentationRenderer.documentation(element, usage))
}

/** A name whose type is known although it has no declaration: `self`, or a prelude member. */
internal class BloodTypedNameTarget(private val leaf: PsiElement, private val type: String) : DocumentationTarget {

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val pointer = SmartPointerManager.createPointer(leaf)
        return Pointer { pointer.element?.let { BloodTypedNameTarget(it, type) } }
    }

    override fun computePresentation(): TargetPresentation = TargetPresentation.builder(leaf.text).presentation()

    override fun computeDocumentationHint(): String = BloodDocumentationRenderer.typedName(leaf.text, type)

    override fun computeDocumentation(): DocumentationResult =
        DocumentationResult.documentation(BloodDocumentationRenderer.typedNameDocumentation(leaf.text, type))
}
