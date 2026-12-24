// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.highlighting

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.AnnotationSession
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.WeakHashMap

/**
 * Reports top-level names that a package declares twice, or that two packages export,
 * like the compiler's `duplicate_definition`.
 *
 * Only top-level declarations reach the project index, so annotating a file never
 * triggers a workspace scan per element. The diagnostics are computed once per project
 * snapshot, and one annotation session reports each declaration once.
 */
class BloodDuplicateDeclarationAnnotator : Annotator {

    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is BloodNamedElementImpl || !element.isTopLevelKind) return
        val nameIdentifier = element.nameIdentifier ?: return
        // In dumb mode this is the fallback snapshot, or null while its scan is pending.
        val snapshot = BloodProjectIndex.getInstance(element.project).snapshot() ?: return
        val diagnostic = snapshot.duplicateAnnotation(element) ?: return
        if (!claim(holder, element)) return

        holder.newAnnotation(HighlightSeverity.ERROR, diagnostic.message)
            .range(nameIdentifier.textRange)
            .create()
    }

    private fun claim(holder: AnnotationHolder, element: PsiElement): Boolean =
        synchronized(ANNOTATED_BY_SESSION) {
            ANNOTATED_BY_SESSION.getOrPut(holder.currentAnnotationSession) { HashSet() }.add(element)
        }

    companion object {
        private val ANNOTATED_BY_SESSION = WeakHashMap<AnnotationSession, MutableSet<PsiElement>>()
    }
}
