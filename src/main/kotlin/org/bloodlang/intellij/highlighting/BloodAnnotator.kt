// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T

/**
 * Contextual syntax highlighting on top of the lexer-driven highlighter.
 *
 * The parser records contextual keywords by wrapping them in
 * [T.CONTEXTUAL_KEYWORD] nodes, so `pub`, `is`, `in`, `needs`, `trait`,
 * `impl`, `service`, `assert`, `try`, ... are only coloured as keywords where
 * they actually act as keywords. The same identifiers used as variables,
 * fields, parameters or member names stay plain identifiers.
 *
 * Names of functions, types, constants, fields, parameters and namespaces get
 * the colour of their role from [BloodNameRoles]; local variables stay plain.
 *
 * Attribute names (`derive` in `@derive(Eq)`) are highlighted with the
 * attribute key, and escapes the compiler refuses are reported as errors.
 *
 * The annotator only ever inspects the single element it is given and emits
 * highlights for that element's own range, which keeps it compatible with the
 * platform's parallel annotator execution.
 */
class BloodAnnotator : Annotator {

    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        when (element.node.elementType) {
            T.CONTEXTUAL_KEYWORD -> {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(element.textRange)
                    .textAttributes(BloodTextAttributes.CONTEXTUAL_KEYWORD)
                    .create()
            }
            T.IDENTIFIER -> BloodNameRoles.keyOf(element)?.let { key ->
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(element.textRange)
                    .textAttributes(key)
                    .create()
            }
            T.ATTRIBUTE -> annotateAttribute(element, holder)
            T.STRING_ESCAPE -> annotateStringEscape(element, holder)
            T.BYTE_STRING -> annotateLiteralEscapes(element, BloodEscapes.Literal.BYTE_STRING, holder)
            T.C_STRING -> annotateLiteralEscapes(element, BloodEscapes.Literal.C_STRING, holder)
            T.CHAR -> annotateLiteralEscapes(element, BloodEscapes.Literal.TEXT, holder)
        }
    }

    private fun annotateStringEscape(element: PsiElement, holder: AnnotationHolder) {
        val text = element.containingFile.viewProvider.contents
        val start = element.textRange.startOffset
        if (text[start] != '\\') return // `$$`
        // The whole escape is read from the file text: a long `\u{...}` may span several tokens.
        val problem = BloodEscapes.check(text, start, BloodEscapes.Literal.TEXT).problem ?: return
        holder.newAnnotation(HighlightSeverity.ERROR, problem).range(element.textRange).create()
    }

    private fun annotateLiteralEscapes(element: PsiElement, literal: BloodEscapes.Literal, holder: AnnotationHolder) {
        val text = element.text
        if ('\\' !in text) return
        var i = 0
        while (i < text.length) {
            if (text[i] != '\\') {
                i++
                continue
            }
            val escape = BloodEscapes.check(text, i, literal)
            if (escape.problem != null) {
                holder.newAnnotation(HighlightSeverity.ERROR, escape.problem)
                    .range(TextRange(i, escape.end).shiftRight(element.textRange.startOffset))
                    .create()
            }
            i = escape.end
        }
    }

    private fun annotateAttribute(element: PsiElement, holder: AnnotationHolder) {
        var child = element.node.firstChildNode
        var inArguments = false
        while (child != null) {
            val type = child.elementType
            if (type === T.LPAREN) inArguments = true
            if (!inArguments && (type === T.IDENTIFIER || type === T.DOT)) {
                holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(child.textRange)
                    .textAttributes(BloodTextAttributes.ATTRIBUTE)
                    .create()
            }
            child = child.treeNext
        }
    }
}
