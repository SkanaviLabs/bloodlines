package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/** PSI navigation helpers shared by semantic inference. */
internal object BloodPsiNav {

    fun isTrivia(element: PsiElement): Boolean {
        if (element is PsiWhiteSpace || element is PsiComment) return true
        val type = element.node?.elementType
        return type === T.WHITE_SPACE || type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG
    }

    fun significantChildren(container: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = container.firstChild
        while (child != null) {
            if (!isTrivia(child)) result.add(child)
            child = child.nextSibling
        }
        return result
    }

    fun prevSignificant(element: PsiElement): PsiElement? {
        var sibling = element.prevSibling
        while (sibling != null) {
            if (!isTrivia(sibling)) return sibling
            sibling = sibling.prevSibling
        }
        return null
    }

    fun nextSignificant(element: PsiElement): PsiElement? {
        var sibling = element.nextSibling
        while (sibling != null) {
            if (!isTrivia(sibling)) return sibling
            sibling = sibling.nextSibling
        }
        return null
    }

    fun directChildrenOfType(container: PsiElement, type: IElementType): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = container.node.firstChildNode
        while (child != null) {
            if (child.elementType === type) result.add(child.psi)
            child = child.treeNext
        }
        return result
    }
}

/**
 * Tolerant member-name access for `FIELD_DECL`, `VARIANT_DECL` and `OP_DECL`.
 *
 * Fields, enum variants and operations are currently plain identifier leaves
 * inside their composite member node. Another track converts them into named
 * elements (`PsiNamedElement` / `PsiNameIdentifierOwner`, optionally with a
 * `NAME` child). These helpers resolve and report the name for either shape,
 * returning the named element itself when the member is a named element and
 * the identifier leaf otherwise.
 */
object BloodMemberNames {

    /** The semantic member name of a member composite (or identifier leaf). */
    fun nameOf(composite: PsiElement): String? {
        val type = composite.node?.elementType
        if (type === T.IDENTIFIER) return T.semanticName(composite.text)
        if (type === T.NAME) {
            val child = firstIdentifierLeaf(composite)
            return (child?.text ?: composite.text).let { T.semanticName(it) }.takeIf { it.isNotEmpty() }
        }
        val named = composite as? PsiNamedElement
        if (named != null) {
            val name = safeName(named)
            if (!name.isNullOrEmpty()) return T.semanticName(name)
        }
        val nameNode = composite.node?.findChildByType(T.NAME)
        if (nameNode != null) {
            val leaf = firstIdentifierLeaf(nameNode.psi)
            if (leaf != null) return T.semanticName(leaf.text)
            val text = nameNode.text.trim()
            if (text.isNotEmpty()) return T.semanticName(text)
        }
        val leaf = firstDirectIdentifier(composite)
        if (leaf != null) return T.semanticName(leaf.text)
        return null
    }

    /**
     * The PSI target for a member: the named element if the member composite
     * is already a [PsiNamedElement]/[PsiNameIdentifierOwner], otherwise the
     * member's identifier leaf (or the `NAME` child's leaf).
     */
    fun nameElement(composite: PsiElement, expectedName: String? = null): PsiElement? {
        val type = composite.node?.elementType
        if (type === T.IDENTIFIER) {
            if (expectedName == null || T.semanticName(composite.text) == expectedName) return composite
            return null
        }
        if (type === T.NAME) {
            val leaf = firstIdentifierLeaf(composite) ?: return composite.takeIf {
                expectedName == null || T.semanticName(it.text) == expectedName
            }
            return leaf.takeIf { expectedName == null || T.semanticName(it.text) == expectedName }
        }
        if (composite is PsiNameIdentifierOwner || composite is PsiNamedElement) {
            val name = nameOf(composite)
            if (name != null && (expectedName == null || name == expectedName)) {
                return composite
            }
            // A named composite whose name does not match must not fall through to a
            // different identifier leaf (for example a parameter inside the member).
            if (name != null) return null
        }
        val nameNode = composite.node?.findChildByType(T.NAME)
        if (nameNode != null) {
            val leaf = firstIdentifierLeaf(nameNode.psi)
            val name = (leaf?.text ?: nameNode.text).let { T.semanticName(it.trim()) }
            if (expectedName == null || name == expectedName) return leaf ?: nameNode.psi
            return null
        }
        val leaf = firstDirectIdentifier(composite)
        if (leaf != null && (expectedName == null || T.semanticName(leaf.text) == expectedName)) return leaf
        return null
    }

    /** All direct identifier leaves of a composite, skipping nested composites. */
    fun directIdentifierLeaves(composite: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = composite.node.firstChildNode
        while (child != null) {
            if (child.elementType === T.IDENTIFIER && child.firstChildNode == null) {
                result.add(child.psi)
            }
            child = child.treeNext
        }
        return result
    }

    private fun firstDirectIdentifier(composite: PsiElement): PsiElement? {
        var child = composite.node.firstChildNode
        while (child != null) {
            if (child.elementType === T.IDENTIFIER && child.firstChildNode == null) return child.psi
            child = child.treeNext
        }
        return null
    }

    private fun firstIdentifierLeaf(element: PsiElement): PsiElement? {
        var node = element.node.firstChildNode
        while (node != null) {
            if (node.elementType === T.IDENTIFIER && node.firstChildNode == null) return node.psi
            if (node.firstChildNode != null) {
                val nested = firstIdentifierLeaf(node.psi)
                if (nested != null) return nested
            }
            node = node.treeNext
        }
        return null
    }

    private fun safeName(named: PsiNamedElement): String? = try {
        named.name
    } catch (e: Exception) {
        null
    }
}
