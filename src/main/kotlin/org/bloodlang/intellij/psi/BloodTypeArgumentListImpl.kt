// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.psi

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.impl.source.tree.LeafPsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

/**
 * Type arguments of an expression (`Vec.new<shop.Line>()`). The names in it are
 * plain leaves, so the list itself carries one reference per name.
 */
class BloodTypeArgumentListImpl(node: ASTNode) : ASTWrapperPsiElement(node) {

    override fun getReference(): PsiReference? = references.singleOrNull()

    override fun getReferences(): Array<PsiReference> =
        generateSequence(firstChild) { it.nextSibling }
            .filter { it.node.elementType === T.IDENTIFIER }
            .map { BloodTypeNameReference(this, it) }
            .toList().toTypedArray()
}

private class BloodTypeNameReference(list: BloodTypeArgumentListImpl, private val name: PsiElement) :
    PsiReferenceBase<BloodTypeArgumentListImpl>(list, TextRange.from(name.startOffsetInParent, name.textLength), true) {

    override fun resolve(): PsiElement? {
        val file = element.containingFile as? BloodFile ?: return null
        val model = BloodFileModel.get(file)
        val offset = name.textRange.startOffset
        val path = path()
        if (path.size == 1) {
            model.resolveLocal(path[0], offset)?.takeIf { it.kind === T.TYPE_PARAM }?.let { return it.element }
        }
        val qualified = path.joinToString(".")
        val namespace = model.namespaceAt(offset)
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
        return listOf(if (namespace.isEmpty()) qualified else "$namespace.$qualified", qualified).distinct().firstNotNullOfOrNull { key ->
            val candidates = (model.topLevelByQualifiedName[key].orEmpty() + snapshot?.byQualifiedName?.get(key).orEmpty())
                .distinctBy { it.element }.filter { it.kind in T.TYPE_LIKE_KINDS }
            candidates.singleOrNull { it.file === file } ?: candidates.singleOrNull()
        }?.element
    }

    /** Segments of the dotted name that end with [name]. */
    private fun path(): List<String> {
        val segments = ArrayList<String>()
        var current = name
        while (true) {
            segments.add(0, T.semanticName(current.text))
            val dot = current.prevSibling?.takeIf { it.node.elementType === T.DOT } ?: break
            current = dot.prevSibling?.takeIf { it.node.elementType === T.IDENTIFIER } ?: break
        }
        return segments
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        (name as LeafPsiElement).replaceWithText(newElementName)
        return element
    }

    override fun isReferenceTo(element: PsiElement): Boolean =
        resolve()?.let { element.manager.areElementsEquivalent(it, element) } ?: false
}
