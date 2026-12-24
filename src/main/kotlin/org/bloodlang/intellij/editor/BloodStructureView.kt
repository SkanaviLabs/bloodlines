// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.SortableTreeElement
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.semantics.BloodPsiNav
import javax.swing.Icon

class BloodStructureViewFactory : PsiStructureViewFactory, DumbAware {
    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder? {
        if (psiFile !is BloodFile) return null
        return object : TreeBasedStructureViewBuilder() {
            override fun createStructureViewModel(editor: Editor?): StructureViewModel =
                BloodStructureViewModel(psiFile, editor)
        }
    }
}

internal class BloodStructureViewModel(file: BloodFile, editor: Editor?) :
    StructureViewModelBase(file, editor, BloodStructureViewElement(file)),
    StructureViewModel.ElementInfoProvider {

    override fun getSorters(): Array<Sorter> = arrayOf(Sorter.ALPHA_SORTER)

    override fun isSuitable(element: PsiElement?): Boolean =
        element is PsiFile || element?.node?.elementType in BloodStructure.SHOWN_TYPES

    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false

    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean {
        val type = (element.value as? PsiElement)?.node?.elementType
        return type === T.FN_DECL || type === T.OP_DECL || type === T.FIELD_DECL || type === T.CONST_DECL ||
            type === T.TEST_DECL || type === T.NAMESPACE_DECL
    }
}

internal class BloodStructureViewElement(private val element: PsiElement) :
    StructureViewTreeElement, SortableTreeElement {

    override fun getValue(): Any = element

    override fun getAlphaSortKey(): String = presentableText().orEmpty()

    override fun getPresentation(): ItemPresentation =
        PresentationData(presentableText(), null, icon(), null)

    override fun getChildren(): Array<TreeElement> =
        if (element.isValid) {
            BloodStructure.childrenOf(element).map(::BloodStructureViewElement).toTypedArray()
        } else {
            emptyArray()
        }

    override fun navigate(requestFocus: Boolean) {
        (element as? Navigatable)?.navigate(requestFocus)
    }

    override fun canNavigate(): Boolean = (element as? Navigatable)?.canNavigate() == true

    override fun canNavigateToSource(): Boolean = (element as? Navigatable)?.canNavigateToSource() == true

    private fun presentableText(): String? {
        if (!element.isValid) return null
        if (element is PsiFile) return element.name
        val label = BloodDeclarationPresentation.label(element) ?: return null
        return if (element is BloodNamedElementImpl) label + BloodDeclarationPresentation.signature(element) else label
    }

    private fun icon(): Icon? = when {
        !element.isValid -> null
        element is PsiFile -> element.getIcon(0)
        else -> BloodDeclarationPresentation.icon(element.node.elementType)
    }
}

/** The declaration outline shared by the structure view and breadcrumbs. */
internal object BloodStructure {

    val SHOWN_TYPES: Set<IElementType> =
        T.TOP_LEVEL_NAMED_TYPES + T.MEMBER_NAMED_TYPES + setOf(T.IMPL_DECL, T.TEST_DECL, T.NAMESPACE_DECL)

    private val LIST_TYPES: Set<IElementType> = setOf(T.FIELD_LIST, T.VARIANT_LIST)

    /** Declarations directly inside [element], in source order. Function bodies are never searched. */
    fun childrenOf(element: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        for (child in BloodPsiNav.significantChildren(element)) {
            when (child.node.elementType) {
                in SHOWN_TYPES -> if (BloodDeclarationPresentation.label(child) != null) result.add(child)
                in LIST_TYPES -> result.addAll(childrenOf(child))
            }
        }
        return result
    }
}
