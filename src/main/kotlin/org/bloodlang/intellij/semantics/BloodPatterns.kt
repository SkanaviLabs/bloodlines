// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * What a pattern gives its parts: the type each binder has, the type each written
 * path is matched against, and the declaration each field label names.
 *
 * A part can have several candidates, because a `catch` pattern is matched against
 * every failure type of its body.
 */
internal class BloodPatternTyping {
    private val binders = HashMap<PsiElement, List<BloodType>>()
    private val paths = HashMap<PsiElement, List<BloodType>>()
    private val fields = HashMap<PsiElement, List<PsiElement>>()

    fun binderTypes(binder: PsiElement): List<BloodType> = binders[binder].orEmpty()

    /** Types the path reference [ref] is matched against, or `null` when it is not part of the pattern. */
    fun matchedTypes(ref: PsiElement): List<BloodType>? = paths[ref]

    /** The field named by a label or shorthand entry; `null` when unknown or ambiguous. */
    fun fieldTarget(label: PsiElement): PsiElement? = fields[label].orEmpty().distinct().singleOrNull()

    /**
     * Walks the flat token run of a pattern. Nested patterns are typed by the
     * payload slot or field that holds them, never by the outer scrutinee.
     */
    class Walker(
        items: List<PsiElement>,
        private val members: BloodMemberResolver,
        private val typing: BloodPatternTyping,
    ) {
        private val items = flatten(items)
        private var pos = 0

        fun walk(types: List<BloodType>): BloodPatternTyping {
            while (pos < items.size && at(T.KEYWORD) && items[pos].text in INTRODUCERS) pos++
            alternatives(types)
            return typing
        }

        /** Error elements are looked through too, so a refused pattern still types its names. */
        private fun flatten(items: List<PsiElement>): List<PsiElement> = items.flatMap {
            if (it.node.elementType === T.PATTERN || it is PsiErrorElement) flatten(BloodPsiNav.significantChildren(it)) else listOf(it)
        }

        private fun at(type: IElementType, offset: Int = 0): Boolean = items.getOrNull(pos + offset)?.node?.elementType === type

        /** `A | B`: every alternative matches the same value. */
        private fun alternatives(types: List<BloodType>) {
            unit(types)
            while (at(T.PIPE)) {
                pos++
                unit(types)
            }
        }

        private fun unit(types: List<BloodType>) {
            while (at(T.MINUS) || at(T.PLUS) || at(T.KEYWORD) && (items[pos].text == "mut" || items[pos].text == "move")) pos++
            when {
                at(T.BINDER) -> typing.binders[items[pos++]] = types
                at(T.DOT) || at(T.REFERENCE_EXPR) || at(T.KEYWORD) && items[pos].text == "Self" -> path(types)
                at(T.LPAREN) -> parenthesized(types)
                at(T.LBRACE) -> fields(types.mapNotNull { members.patternShape(it, emptyList(), false) })
                !at(T.COMMA) && !at(T.RPAREN) && !at(T.RBRACE) -> pos++
            }
        }

        private fun path(types: List<BloodType>) {
            val leadingDot = at(T.DOT)
            if (leadingDot) pos++
            val names = ArrayList<PsiElement>()
            while (at(T.REFERENCE_EXPR) || at(T.KEYWORD) && items[pos].text == "Self") {
                names.add(items[pos++])
                skipTypeArguments()
                if (!at(T.DOT)) break
                pos++
            }
            for (name in names) typing.paths[name] = types
            if (!at(T.LPAREN) && !at(T.LBRACE)) return
            val shapes = types.mapNotNull { members.patternShape(it, names, leadingDot) }
            if (at(T.LBRACE)) {
                fields(shapes)
            } else {
                slots { index -> shapes.mapNotNull { it.positional.getOrNull(index) } }
            }
        }

        private fun skipTypeArguments() {
            if (!at(T.LT)) return
            var depth = 0
            while (pos < items.size) {
                when (items[pos++].node.elementType) {
                    T.LT -> depth++
                    T.GT -> depth--
                    T.SHR -> depth -= 2
                }
                if (depth <= 0) return
            }
        }

        private fun parenthesized(types: List<BloodType>) {
            if (!hasTopLevelComma()) {
                slots { types }
                return
            }
            val tuples = types.mapNotNull { members.normalizeAliasType(it) as? BloodType.Tuple }
            slots { index -> tuples.mapNotNull { it.elements.getOrNull(index) } }
        }

        private fun hasTopLevelComma(): Boolean {
            var depth = 0
            for (i in pos until items.size) {
                when (items[i].node.elementType) {
                    T.LPAREN, T.LBRACE, T.LBRACKET -> depth++
                    T.RPAREN, T.RBRACE, T.RBRACKET -> if (--depth == 0) return false
                    T.COMMA -> if (depth == 1) return true
                }
            }
            return false
        }

        /** `( p0, p1, .. )`: literals and wildcards occupy a slot like any other pattern. */
        private fun slots(typesAt: (Int) -> List<BloodType>) {
            pos++ // (
            var index = 0
            while (pos < items.size) {
                when {
                    at(T.RPAREN) -> {
                        pos++
                        return
                    }
                    at(T.COMMA) -> {
                        pos++
                        index++
                    }
                    at(T.RBRACE) -> return
                    else -> alternatives(typesAt(index))
                }
            }
        }

        private fun fields(shapes: List<BloodPatternShape>) {
            pos++ // {
            while (pos < items.size) {
                val item = items[pos]
                when {
                    at(T.RBRACE) -> {
                        pos++
                        return
                    }
                    at(T.IDENTIFIER) && at(T.COLON, 1) -> {
                        val name = T.semanticName(item.text)
                        typing.fields[item] = shapes.mapNotNull { it.fieldTarget(name) }
                        pos += 2
                        alternatives(shapes.mapNotNull { it.fieldType(name) })
                    }
                    at(T.BINDER) || at(T.REFERENCE_EXPR) -> {
                        val name = (item as? BloodNamedElementImpl)?.semanticName ?: T.semanticName(item.text)
                        typing.fields[item] = shapes.mapNotNull { it.fieldTarget(name) }
                        typing.binders[item] = shapes.mapNotNull { it.fieldType(name) }
                        pos++
                    }
                    else -> pos++
                }
            }
        }
    }

    private companion object {
        val INTRODUCERS = setOf("let", "for", "assert")
    }
}

/** The payload a struct or variant pattern takes apart. */
internal class BloodPatternShape(
    /** Slot types of `V(a, b)`; a sole named field also takes slot 0. */
    val positional: List<BloodType>,
    val fieldType: (String) -> BloodType?,
    val fieldTarget: (String) -> PsiElement?,
)
