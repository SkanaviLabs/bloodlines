// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.resolve

import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.TokenType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.semantics.BloodSemantics
import org.bloodlang.intellij.semantics.BloodType

/**
 * Reference from a named field label or shorthand field use to the inferred
 * struct/enum-variant field declaration.
 *
 * Owner shapes:
 *
 *  * a bare `IDENTIFIER` leaf in an explicit label (`Point { x: 1 }`,
 *    `Point { x: y }`, `.Paid { at: t }`);
 *  * a `REFERENCE_EXPR` shorthand in a struct literal or pattern
 *    (`Point { x }`), where it is a secondary reference alongside the ordinary
 *    value/local reference;
 *  * a pattern shorthand `BINDER` (`Point { x }` in a match/catch/let pattern),
 *    where the same spelling also declares a local binding;
 *  * a call label (`row("a", gap: 2)`): labeled arguments build the struct of
 *    the callee's last parameter, so a label names a field of that struct, not
 *    a parameter.
 *
 * Resolution is delegated to [BloodSemantics.resolveFieldLabelTarget], which
 * anchors the lookup to the inferred owner type and returns `null` for unknown
 * or ambiguous owners.
 */
class BloodFieldReference(
    element: PsiElement,
    range: TextRange,
    private var labelElement: PsiElement?,
) : PsiReferenceBase<PsiElement>(element, range, true) {

    constructor(element: PsiElement) : this(element, identifierRangeIn(element), null)

    /** The PSI element handed to [BloodSemantics.resolveFieldLabelTarget]. */
    private fun label(): PsiElement = labelElement ?: element

    override fun resolve(): PsiElement? {
        val label = label()
        val argument = label.parent
        return if (argument?.node?.elementType === T.NAMED_ARGUMENT) {
            resolveCallLabel(argument, T.semanticName(label.text))
        } else {
            BloodSemantics.resolveFieldLabelTarget(label)
        }
    }

    private fun resolveCallLabel(argument: PsiElement, name: String): PsiElement? {
        val arguments = argument.parent ?: return null
        val call = arguments.parent?.takeIf { it.node.elementType === T.CALL_EXPR } ?: return null
        val callee = call.firstChild ?: return null
        val index = arguments.children.count { it.node.elementType === T.ARGUMENT }
        val options = BloodSemantics.withSession(call.containingFile as? BloodFile ?: return null) { session ->
            session.inference.inferReceiverAt(callee)?.let { session.members.expectedArgumentType(it, index) }
        } as? BloodType.Resolved ?: return null
        return options.decl.fields.firstOrNull { it.semanticName == name }
    }

    override fun handleElementRename(newElementName: String): PsiElement {
        val labelNode = label()
        if (BloodFieldLabels.isShorthandReference(labelNode) || BloodFieldLabels.isPatternShorthandBinder(labelNode)) {
            // The name keeps standing for the value: `Point { x }` becomes `Point { newName: x }`.
            BloodFieldLabels.insertLabel(labelNode, newElementName)
            return element
        }
        val leaf = identifierLeaf(labelNode) ?: return element
        if (leaf is LeafPsiElement) {
            val replacement = leaf.replaceWithText(newElementName)
            if (labelElement != null) labelElement = replacement.psi
            return if (leaf === element) replacement.psi else element
        }
        val node = leaf.node ?: return element
        val parent = node.treeParent ?: return element
        parent.replaceChild(node, com.intellij.lang.ASTFactory.leaf(T.IDENTIFIER, newElementName))
        return element
    }

    override fun isReferenceTo(element: PsiElement): Boolean {
        val target = resolve() ?: return false
        return element.manager.areElementsEquivalent(target, element)
    }

    override fun getVariants(): Array<Any> = EMPTY_ARRAY

    companion object {
        private val EMPTY_ARRAY: Array<Any> = emptyArray()

        fun identifierRangeIn(element: PsiElement): TextRange {
            if (element.node?.elementType === T.IDENTIFIER) {
                return TextRange(0, element.textLength)
            }
            val leaf = identifierLeaf(element) ?: return TextRange(0, element.textLength)
            val base = element.textRange.startOffset
            val range = leaf.textRange
            val start = (range.startOffset - base).coerceAtLeast(0)
            val end = (range.endOffset - base).coerceAtMost(element.textLength)
            return if (end > start) TextRange(start, end) else TextRange(0, element.textLength)
        }

        fun identifierLeaf(element: PsiElement): PsiElement? {
            if (element.node?.elementType === T.IDENTIFIER) return element
            var child = element.firstChild
            while (child != null) {
                val found = identifierLeaf(child)
                if (found != null) return found
                child = child.nextSibling
            }
            return null
        }
    }
}

/**
 * Structural recognition of field labels and shorthand fields. All checks are
 * anchored to the syntactic owner (`STRUCT_LITERAL` or a pattern container)
 * and to the containing `{ ... }` entry list, or to a `NAMED_ARGUMENT`, so
 * attributes, declaration names and unrelated identifiers never qualify.
 */
object BloodFieldLabels {

    private val PATTERN_CONTAINERS: Set<IElementType> = setOf(
        T.MATCH_ARM, T.CATCH_ARM, T.PATTERN, T.LET_DECL, T.FOR_EXPR,
        T.IF_EXPR, T.WHILE_EXPR, T.PARAM,
    )

    /** True for a bare identifier leaf occupying an explicit `field:` label slot. */
    fun isExplicitLabelLeaf(element: PsiElement): Boolean {
        val node = element.node ?: return false
        return isExplicitLabelLeafNode(node)
    }

    /** AST-level variant used while creating PSI elements. */
    fun isExplicitLabelLeafNode(node: ASTNode): Boolean {
        if (node.elementType !== T.IDENTIFIER) return false
        val parent = node.treeParent ?: return false
        return isExplicitLabelPosition(parent, node)
    }

    /** True for element types whose PSI exposes explicit field-label references. */
    fun isFieldLabelContainerType(type: IElementType): Boolean =
        type === T.STRUCT_LITERAL || type === T.NAMED_ARGUMENT || type in PATTERN_CONTAINERS

    /**
     * Builds field references for every explicit `field:` label that is a
     * direct child of [container] (a struct literal or pattern container).
     */
    fun explicitLabelReferences(container: PsiElement): List<BloodFieldReference> {
        val parent = container.node ?: return emptyList()
        if (!isFieldLabelContainerType(parent.elementType)) return emptyList()
        val baseOffset = parent.startOffset
        val result = ArrayList<BloodFieldReference>()
        var child = parent.firstChildNode
        while (child != null) {
            if (child.elementType === T.IDENTIFIER && isExplicitLabelLeafNode(child)) {
                val start = child.startOffset - baseOffset
                val end = start + child.textLength
                if (start >= 0 && end > start) {
                    result.add(BloodFieldReference(container, TextRange(start, end), child.psi))
                }
            }
            child = child.treeNext
        }
        return result
    }

    /** True for a `REFERENCE_EXPR` that is a shorthand field in a literal or pattern. */
    fun isShorthandReference(element: PsiElement): Boolean {
        val node = element.node ?: return false
        if (node.elementType !== T.REFERENCE_EXPR) return false
        return isShorthandPosition(node)
    }

    /** True for a pattern `BINDER` that is a shorthand struct-pattern field (`Point { x }`). */
    fun isPatternShorthandBinder(element: PsiElement): Boolean {
        val node = element.node ?: return false
        if (node.elementType !== T.BINDER) return false
        return isShorthandPosition(node)
    }

    /**
     * Writes `label: ` in front of the shorthand field [shorthand]. A value in a
     * literal becomes the `PATH_EXPR` the parser builds after a label; the
     * returned node holds the name that is now only the value.
     */
    fun insertLabel(shorthand: PsiElement, label: String, valueName: String? = null): PsiElement {
        val parent = shorthand.node.treeParent
        val text = "fn f() { P { $label: ${valueName ?: shorthand.text} } }"
        val sample = PsiFileFactory.getInstance(shorthand.project).createFileFromText("label.blood", BloodFileType, text)
        val literal = PsiTreeUtil.collectElements(sample) { it.node.elementType === T.STRUCT_LITERAL }.single().node
        val entry = generateSequence(literal.firstChildNode) { it.treeNext }.dropWhile { it.elementType !== T.IDENTIFIER }
            .takeWhile { it.firstChildNode == null }.map { it.copyElement() }.toList()
        var anchor = shorthand.node
        if (anchor.elementType === T.REFERENCE_EXPR) {
            val value = generateSequence(literal.firstChildNode) { it.treeNext }.first { it.firstChildNode != null }.copyElement()
            parent.replaceChild(anchor, value)
            anchor = value
        }
        entry.forEach { parent.addChild(it, anchor) }
        return anchor.psi
    }

    /** True when [element] (or its containing composite) is in an explicit label slot. */
    private fun isExplicitLabelPosition(parent: ASTNode, node: ASTNode): Boolean {
        val parentType = parent.elementType
        if (parentType === T.NAMED_ARGUMENT) {
            return parent.firstChildNode === node && nextSignificant(node)?.elementType === T.COLON
        }
        val patternContext = parentType in PATTERN_CONTAINERS
        if (parentType !== T.STRUCT_LITERAL && !patternContext) return false
        if (patternContext && !isBeforePatternBody(parent, node)) return false
        if (!isBraceEntry(parent, node)) return false
        return nextSignificant(node)?.elementType === T.COLON
    }

    private fun isShorthandPosition(node: ASTNode): Boolean {
        val parent = node.treeParent ?: return false
        val parentType = parent.elementType
        val patternContext = parentType in PATTERN_CONTAINERS
        if (parentType !== T.STRUCT_LITERAL && !patternContext) return false
        if (patternContext && !isBeforePatternBody(parent, node)) return false
        if (!isBraceEntry(parent, node)) return false
        val nextType = nextSignificant(node)?.elementType
        return nextType === T.COMMA || nextType === T.RBRACE
    }

    /**
     * True when the direct child [node] is at the top level of a `{ ... }`
     * entry list inside [parent] and directly follows `{` or `,`. Nested
     * parentheses/brackets (for example a call with named arguments inside a
     * struct-literal value) are tracked with a delimiter stack, so a label
     * inside them never qualifies.
     */
    private fun isBraceEntry(parent: ASTNode, node: ASTNode): Boolean {
        val stack = ArrayList<IElementType>()
        var previousSignificant: ASTNode? = null
        var child = parent.firstChildNode
        while (child != null && child !== node) {
            if (!isTrivia(child)) {
                when (child.elementType) {
                    T.LBRACE, T.LPAREN, T.LBRACKET -> stack.add(child.elementType)
                    T.RBRACE -> popIf(stack, T.LBRACE)
                    T.RPAREN -> popIf(stack, T.LPAREN)
                    T.RBRACKET -> popIf(stack, T.LBRACKET)
                    else -> {}
                }
                previousSignificant = child
            }
            child = child.treeNext
        }
        if (child !== node) return false
        if (stack.isEmpty() || stack[stack.size - 1] !== T.LBRACE) return false
        val prevType = previousSignificant?.elementType
        return prevType === T.LBRACE || prevType === T.COMMA
    }

    private fun popIf(stack: MutableList<IElementType>, type: IElementType) {
        if (stack.isNotEmpty() && stack[stack.size - 1] === type) {
            stack.removeAt(stack.size - 1)
        }
    }

    /** Pattern tokens must precede the arm body/guard separator or body block. */
    private fun isBeforePatternBody(parent: ASTNode, node: ASTNode): Boolean = when (parent.elementType) {
        T.MATCH_ARM, T.CATCH_ARM -> !hasDirectChildBefore(parent, node) { it.elementType === T.FAT_ARROW }
        T.LET_DECL, T.PARAM -> !hasDirectChildBefore(parent, node) { it.elementType === T.EQ }
        T.FOR_EXPR -> !hasDirectChildBefore(parent, node) {
            it.elementType === T.CONTEXTUAL_KEYWORD && it.text == "in"
        }
        T.IF_EXPR, T.WHILE_EXPR -> !hasDirectChildBefore(parent, node) { it.elementType === T.BLOCK }
        else -> true
    }

    private fun hasDirectChildBefore(parent: ASTNode, node: ASTNode, predicate: (ASTNode) -> Boolean): Boolean {
        var child = parent.firstChildNode
        while (child != null && child !== node) {
            if (!isTrivia(child) && predicate(child)) return true
            child = child.treeNext
        }
        return false
    }

    private fun nextSignificant(node: ASTNode): ASTNode? {
        var sibling = node.treeNext
        while (sibling != null) {
            if (!isTrivia(sibling)) return sibling
            sibling = sibling.treeNext
        }
        return null
    }

    private fun isTrivia(node: ASTNode): Boolean {
        val type = node.elementType
        return type === TokenType.WHITE_SPACE || type === T.WHITE_SPACE ||
            type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG
    }
}
