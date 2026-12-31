// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.elementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.semantics.BloodPsiNav

/** What the grammar allows at the completed identifier. */
internal sealed class BloodCompletionPosition {
    /** A new name is being written, or nothing the plugin knows about fits. */
    object None : BloodCompletionPosition()

    class Keywords(val words: List<String>) : BloodCompletionPosition()

    /** `receiver.<caret>`; [typesOnly] in a type annotation. */
    class AfterDot(val dot: PsiElement, val typesOnly: Boolean) : BloodCompletionPosition()

    /** `.<caret>` with no receiver; [anchor] is the element whose expected type names the enum. */
    class LeadingDot(val anchor: PsiElement) : BloodCompletionPosition()

    /** A label slot of `Owner { ... }`; [owner] is its name reference, or the `Self` keyword. */
    class FieldLabel(val owner: PsiElement, val present: Set<String>, val inPattern: Boolean) : BloodCompletionPosition()

    /** `$<caret>` in a string, which takes a plain name only. */
    object ShortHole : BloodCompletionPosition()

    class Type(val words: List<String>) : BloodCompletionPosition()

    class Expression(val words: List<String>) : BloodCompletionPosition()

    companion object {
        private val EXPRESSION_WRAPPERS: Set<IElementType> = setOf(T.PATH_EXPR, T.CONSTRUCT_EXPR, T.STRING_HOLE)
        private val PATTERN_OWNERS: Set<IElementType> = setOf(
            T.MATCH_ARM, T.CATCH_ARM, T.PATTERN, T.IF_EXPR, T.WHILE_EXPR, T.LET_DECL, T.FOR_EXPR,
        )
        private val MEMBER_OWNERS: Set<IElementType> = setOf(T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL, T.IMPL_DECL)
        private val OPERAND_ENDS: Set<IElementType> = setOf(
            T.IDENTIFIER, T.INTEGER, T.FLOAT, T.CHAR, T.STRING_END, T.RAW_STRING, T.BYTE_STRING, T.C_STRING,
            T.RPAREN, T.RBRACKET, T.RBRACE, T.QUESTION,
        )

        fun of(leaf: PsiElement): BloodCompletionPosition {
            val previous = previousToken(leaf)
            val previousType = previous?.elementType
            val parent = leaf.parent
            val parentType = parent?.elementType

            if (previousType === T.STRING_NAME_START) return ShortHole
            if (PsiTreeUtil.findFirstParent(leaf) { it.elementType === T.ATTRIBUTE || it.elementType === T.NAMESPACE_DECL } != null) {
                return None
            }
            if (previousType === T.DOT) return afterDot(previous, parent)
            // A shorthand pattern field declares a variable, but its name is that of a field.
            if (parentType === T.NAME) return fieldLabel(leaf) ?: declaredName(parent, previous)

            val owner = if (parent is PsiErrorElement) parent.parent else parent
            val newLine = previous == null || hasLineBreak(previous, leaf)
            if (owner is PsiFile) {
                // Recovery may drop the rest of an unfinished body to file level.
                val body = BloodLexicalContext.at(leaf.containingFile.text, leaf.textRange.startOffset).innermost
                    ?: return topLevel(previous.takeIf { !newLine })
                val bodyOwner = leaf.containingFile.findElementAt(body.offset)?.parent
                if (bodyOwner?.elementType !in MEMBER_OWNERS) return None
                return memberOwner(leaf, bodyOwner!!, previous, newLine)
            }
            fieldLabel(leaf)?.let { return it }

            val isType = parentType === T.REFERENCE_EXPR && isTypeReference(parent)
            if (parentType !== T.REFERENCE_EXPR || isType && (previousType === T.GT || previousType in OPERAND_ENDS)) {
                // Nothing separates this word from a complete type or header, so it can only start a clause.
                val header = if (isType) parent.parent else owner
                when (header?.elementType) {
                    in MEMBER_OWNERS -> return memberOwner(leaf, header!!, previous, newLine)
                    T.FN_DECL, T.OP_DECL -> return Keywords(BloodVocabulary.SIGNATURE_WORDS)
                    T.TYPE_ALIAS_DECL -> return Keywords(listOf("where"))
                }
            }
            if (isType) return Type(typeWords(leaf))

            if (!newLine && previousType in OPERAND_ENDS || !newLine && previous.elementType === T.KEYWORD && previous.text in OPERAND_KEYWORDS) {
                return Keywords(infixWords(previous))
            }
            return Expression(expressionWords(leaf, previous, newLine))
        }

        private val OPERAND_KEYWORDS = setOf("self", "true", "false")

        // --------------------------------------------------------------
        // Positions
        // --------------------------------------------------------------

        private fun afterDot(dot: PsiElement, parent: PsiElement?): BloodCompletionPosition {
            val container = dot.parent
            val isLeading = container.elementType !== T.FIELD_EXPR && !endsReceiver(BloodPsiNav.prevSignificant(dot))
            if (isLeading) {
                val wrapped = parent?.parent?.takeIf { it.elementType in EXPRESSION_WRAPPERS }
                return LeadingDot(wrapped ?: parent ?: return None)
            }
            val typesOnly = container.elementType !in EXPRESSION_WRAPPERS && container.elementType !== T.FIELD_EXPR &&
                parent?.elementType === T.REFERENCE_EXPR && isTypeReference(parent)
            return AfterDot(dot, typesOnly)
        }

        private fun endsReceiver(element: PsiElement?): Boolean = when (element?.elementType) {
            null, T.COMMA, T.LBRACE, T.LPAREN, T.LBRACKET, T.PIPE, T.EQ, T.FAT_ARROW, T.CONTEXTUAL_KEYWORD -> false
            T.KEYWORD -> element.text == "self" || element.text == "Self"
            else -> true
        }

        private fun topLevel(previousOnLine: PsiElement?): BloodCompletionPosition = when (previousOnLine?.text) {
            null -> Keywords(BloodVocabulary.TOP_LEVEL_WORDS)
            "pub", "priv" -> Keywords(BloodVocabulary.ITEM_WORDS)
            "linear" -> Keywords(BloodVocabulary.LINEAR_WORDS)
            "extern" -> Keywords(listOf("service"))
            "shareable" -> Keywords(listOf("service", "extern"))
            else -> None
        }

        private fun declaredName(name: PsiElement, previous: PsiElement?): BloodCompletionPosition {
            val previousText = previous?.text
            return when (name.parent.elementType) {
                T.FIELD_DECL ->
                    if (previousText in BloodVocabulary.VISIBILITY_WORDS) None else Keywords(BloodVocabulary.VISIBILITY_WORDS)
                T.PARAM -> if (previousText == "(" || previousText == ",") Keywords(BloodVocabulary.BINDING_WORDS) else None
                else -> None
            }
        }

        private fun memberOwner(leaf: PsiElement, owner: PsiElement, previous: PsiElement?, newLine: Boolean): BloodCompletionPosition {
            val type = owner.elementType
            val brace = owner.node.findChildByType(T.LBRACE)
            if (brace == null || brace.startOffset > leaf.textRange.startOffset) {
                return when (type) {
                    T.IMPL_DECL -> Keywords(listOf("for"))
                    T.SERVICE_DECL -> Keywords(listOf("default"))
                    else -> None
                }
            }
            if (previous?.text in BloodVocabulary.VISIBILITY_WORDS) return Keywords(BloodVocabulary.OPERATION_WORDS)
            val startsMember = newLine || previous?.elementType in setOf(T.LBRACE, T.RBRACE, T.SEMICOLON)
            if (!startsMember) return Keywords(BloodVocabulary.SIGNATURE_WORDS)
            // Operations of an impl or a layer are as visible as their trait or service declares them.
            return Keywords(
                BloodVocabulary.OPERATION_WORDS + when (type) {
                    T.IMPL_DECL -> emptyList()
                    T.LAYER_DECL -> BloodVocabulary.LAYER_STEP_WORDS
                    else -> BloodVocabulary.VISIBILITY_WORDS
                },
            )
        }

        private fun fieldLabel(leaf: PsiElement): FieldLabel? {
            val slot = when (leaf.parent.elementType) {
                T.REFERENCE_EXPR -> leaf.parent
                T.NAME -> leaf.parent.parent.takeIf { it.elementType === T.BINDER } ?: return null
                else -> leaf
            }
            val container = slot.parent ?: return null
            val inPattern = container.elementType in PATTERN_OWNERS
            if (container.elementType !== T.STRUCT_LITERAL && !inPattern) return null

            // Walk back to the `{` this slot belongs to; every step must stay at its nesting level.
            val before = BloodPsiNav.prevSignificant(slot)
            // Entries are separated by commas or, in a literal, by line breaks.
            val startsEntry = before?.elementType === T.LBRACE || before?.elementType === T.COMMA ||
                before != null && !inPattern && hasLineBreak(PsiTreeUtil.getDeepestLast(before), leaf)
            if (!startsEntry) return null
            var depth = 0
            var open: PsiElement? = before
            while (open != null) {
                when (open.elementType) {
                    T.RBRACE, T.RPAREN, T.RBRACKET -> depth++
                    T.LPAREN, T.LBRACKET -> if (depth-- == 0) return null
                    T.LBRACE -> if (depth-- == 0) break
                }
                open = BloodPsiNav.prevSignificant(open)
            }
            if (open == null) return null
            var owner = if (inPattern) BloodPsiNav.prevSignificant(open) else BloodPsiNav.prevSignificant(container)
            if (owner?.elementType === T.TYPE_ARGUMENT_LIST) owner = BloodPsiNav.prevSignificant(owner)
            if (owner == null || owner.elementType !== T.REFERENCE_EXPR && owner.text != "Self") return null

            val present = HashSet<String>()
            var entry = BloodPsiNav.nextSignificant(open)
            while (entry != null) {
                val isLabel = when (entry.elementType) {
                    T.IDENTIFIER -> BloodPsiNav.nextSignificant(entry)?.elementType === T.COLON
                    T.REFERENCE_EXPR, T.BINDER -> BloodPsiNav.prevSignificant(entry)?.elementType !== T.COLON
                    else -> false
                }
                if (isLabel && entry !== slot) present.add(T.semanticName(entry.text))
                entry = BloodPsiNav.nextSignificant(entry)
            }
            return FieldLabel(owner, present, inPattern)
        }

        /** True for a reference that names a type; expression references are wrapped in expression nodes. */
        private fun isTypeReference(reference: PsiElement): Boolean {
            val container = reference.parent
            return when (container.elementType) {
                T.STRUCT_LITERAL, T.MATCH_ARM, T.CATCH_ARM, T.PATTERN, T.IF_EXPR, T.WHILE_EXPR, T.CONSTRUCT_EXPR,
                T.PATH_EXPR, T.FIELD_EXPR, T.STRING_HOLE -> false
                T.LET_DECL, T.FOR_EXPR -> {
                    var sibling = BloodPsiNav.prevSignificant(reference)
                    while (sibling != null && sibling.elementType !== T.COLON) sibling = BloodPsiNav.prevSignificant(sibling)
                    sibling != null
                }
                else -> true
            }
        }

        // --------------------------------------------------------------
        // Keywords
        // --------------------------------------------------------------

        private fun typeWords(leaf: PsiElement): List<String> =
            if (enclosing(leaf, MEMBER_OWNERS)) BloodVocabulary.TYPE_WORDS + "Self" else BloodVocabulary.TYPE_WORDS

        private fun infixWords(previous: PsiElement): List<String> {
            val previousParent = previous.parent
            if (previousParent.elementType === T.NAME && previousParent.parent.parent.elementType === T.FOR_EXPR) return listOf("in")
            if (previous.elementType === T.RBRACE && previousParent.parent.elementType === T.IF_EXPR) {
                return listOf("else") + BloodVocabulary.INFIX_WORDS
            }
            return BloodVocabulary.INFIX_WORDS
        }

        private fun expressionWords(leaf: PsiElement, previous: PsiElement?, newLine: Boolean): List<String> {
            if (previous?.elementType === T.KEYWORD && previous.text == "else" && !newLine) return listOf("if")
            if (previous?.elementType === T.KEYWORD && previous.text in BloodVocabulary.BINDING_WORDS) return selfWords(leaf)
            val words = ArrayList(BloodVocabulary.EXPRESSION_WORDS)
            if (previous?.elementType === T.LPAREN || previous?.elementType === T.COMMA) words.add("mut")
            if (enclosing(leaf, setOf(T.FOR_EXPR, T.WHILE_EXPR, T.LOOP_EXPR))) words.addAll(BloodVocabulary.LOOP_WORDS)
            if (newLine || previous?.elementType === T.LBRACE || previous?.elementType === T.SEMICOLON) {
                words.addAll(BloodVocabulary.STATEMENT_WORDS)
            }
            return words + selfWords(leaf)
        }

        /** `self` where the enclosing declaration has one, `Self` inside a type's operations. */
        private fun selfWords(leaf: PsiElement): List<String> {
            val words = ArrayList<String>()
            val operation = generateSequence(leaf.parent) { it.parent }
                .firstOrNull { it.elementType in T.DECL_OWNER_TYPES }
            val parameters = operation?.let { BloodPsiNav.directChildrenOfType(it, T.PARAM_LIST).firstOrNull() }
            if (operation?.elementType === T.TYPE_ALIAS_DECL ||
                parameters != null && PsiTreeUtil.collectElements(parameters) { it.elementType === T.KEYWORD && it.text == "self" }.isNotEmpty()
            ) {
                words.add("self")
            }
            if (enclosing(leaf, MEMBER_OWNERS)) words.add("Self")
            return words
        }

        // --------------------------------------------------------------
        // Tree helpers
        // --------------------------------------------------------------

        private fun enclosing(leaf: PsiElement, types: Set<IElementType>): Boolean =
            generateSequence(leaf.parent) { it.parent }.takeWhile { it !is BloodFile }.any { it.elementType in types }

        private fun previousToken(leaf: PsiElement): PsiElement? {
            var previous = PsiTreeUtil.prevLeaf(leaf)
            while (previous != null && (previous.textLength == 0 || BloodPsiNav.isTrivia(previous))) {
                previous = PsiTreeUtil.prevLeaf(previous)
            }
            return previous
        }

        private fun hasLineBreak(from: PsiElement, to: PsiElement): Boolean {
            var current = PsiTreeUtil.nextLeaf(from)
            while (current != null && current !== to) {
                if (current is PsiWhiteSpace && current.textContains('\n')) return true
                current = PsiTreeUtil.nextLeaf(current)
            }
            return false
        }
    }
}
