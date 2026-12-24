// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.SyntaxTraverser
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.elementType
import org.bloodlang.intellij.BloodTypes as T

/** Folds multi-line bodies, member lists, runs of doc comments and block strings. */
class BloodFoldingBuilder : FoldingBuilderEx(), DumbAware {

    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val result = ArrayList<FoldingDescriptor>()
        fun add(element: PsiElement, range: TextRange, placeholder: String) {
            if (range.endOffset > document.textLength) return
            if (document.getLineNumber(range.startOffset) == document.getLineNumber(range.endOffset)) return
            result.add(FoldingDescriptor(element.node, range, null, placeholder))
        }

        for (element in SyntaxTraverser.psiTraverser(root)) {
            when (element.elementType) {
                T.DOC_COMMENT -> if (adjacentDocComment(element, forward = false) == null) {
                    var last = element
                    while (true) last = adjacentDocComment(last, forward = true) ?: break
                    add(element, TextRange(element.textRange.startOffset, last.textRange.endOffset), docPlaceholder(element))
                }
                T.STRING_LITERAL -> {
                    val first = element.firstChild
                    if (first != null && first.elementType === T.STRING_START && first.textLength == 3) {
                        add(element, element.textRange, "\"\"\"...\"\"\"")
                    }
                }
                in BRACED_TYPES -> bracesOf(element)?.let { add(element, it, "{...}") }
            }
        }
        return result.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String = "{...}"

    override fun isCollapsedByDefault(node: ASTNode): Boolean = false

    /** From the element's own `{` to the `}` that ends it; `null` when either is missing. */
    private fun bracesOf(element: PsiElement): TextRange? {
        val open = element.node.findChildByType(T.LBRACE) ?: return null
        val close = PsiTreeUtil.getDeepestLast(element)
        if (close.elementType !== T.RBRACE) return null
        return TextRange(open.startOffset, close.textRange.endOffset)
    }

    /** The doc comment on the directly neighbouring line, if any. */
    private fun adjacentDocComment(comment: PsiElement, forward: Boolean): PsiElement? {
        val gap = if (forward) PsiTreeUtil.nextLeaf(comment) else PsiTreeUtil.prevLeaf(comment)
        if (gap !is PsiWhiteSpace || gap.text.count { it == '\n' } != 1) return null
        val neighbour = if (forward) PsiTreeUtil.nextLeaf(gap) else PsiTreeUtil.prevLeaf(gap)
        return neighbour?.takeIf { it.elementType === T.DOC_COMMENT }
    }

    private fun docPlaceholder(first: PsiElement): String {
        val text = first.text.trimEnd()
        return if (text.length <= MAX_DOC_PLACEHOLDER) "$text ..." else text.take(MAX_DOC_PLACEHOLDER) + "..."
    }

    private companion object {
        const val MAX_DOC_PLACEHOLDER = 80

        val BRACED_TYPES: Set<IElementType> = setOf(
            T.BLOCK, T.FIELD_LIST, T.ENUM_DECL, T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL, T.IMPL_DECL,
            T.BUNDLE_DECL, T.MATCH_EXPR, T.CATCH_EXPR, T.STRUCT_LITERAL, T.CLOSURE,
        )
    }
}
