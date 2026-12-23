package org.bloodlang.intellij.highlighting

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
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
 * Attribute names (`derive` in `@derive(Eq)`) are highlighted with the
 * attribute key.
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
            T.ATTRIBUTE -> annotateAttribute(element, holder)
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
