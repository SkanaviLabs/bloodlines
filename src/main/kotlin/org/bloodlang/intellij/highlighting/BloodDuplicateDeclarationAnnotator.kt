package org.bloodlang.intellij.highlighting

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.AnnotationSession
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.index.DuplicateDeclarationAnnotation
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.WeakHashMap

/**
 * Surfaces the duplicate top-level declaration diagnostics from
 * [BloodProjectIndex] as visible editor annotations.
 *
 * The annotator only considers top-level [BloodNamedElementImpl] declarations
 * and emits a single [HighlightSeverity.ERROR] annotation on the declaration's
 * name identifier range. Duplicate declarations are an error in Blood, so the
 * annotation severity matches the compiler's `duplicate_definition` diagnostic.
 *
 * All non-declaration PSI elements return immediately without touching the
 * project index, so annotating a file never triggers a workspace/fallback scan
 * per element. Diagnostics are read from the index's current snapshot (smart
 * or dumb-mode fallback) and cached per snapshot identity, so repeated
 * declaration elements in one pass do not recompute duplicate groups and the
 * annotations always reflect the latest snapshot. Duplicate annotations on the
 * same element within one annotation session are suppressed.
 */
class BloodDuplicateDeclarationAnnotator : Annotator {

    private data class DiagnosticKey(val filePath: String, val nameOffset: Int)

    private class CachedDiagnostics(
        val project: Project,
        val snapshot: BloodProjectIndex.Snapshot,
        val byKey: Map<DiagnosticKey, DuplicateDeclarationAnnotation>,
    )

    @Volatile
    private var cache: CachedDiagnostics? = null

    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        // Cheap fast path: annotators run for every element in a file, while
        // only top-level declaration elements can ever carry duplicates.
        if (element !is BloodNamedElementImpl || !element.isTopLevelKind) return
        val nameIdentifier = element.nameIdentifier ?: return
        val project = element.project
        val indexPath = element.containingFile?.virtualFile?.path
            ?: element.containingFile?.name
            ?: return

        val index = BloodProjectIndex.getInstance(project)
        // Uses the current snapshot; in dumb mode this is the cached fallback
        // snapshot (or null while a background scan is pending), never a forced
        // synchronous disk walk.
        val snapshot = index.snapshot() ?: return

        val diagnostics = diagnosticsFor(project, snapshot)
        val key = DiagnosticKey(indexPath, nameIdentifier.textRange.startOffset)
        val diagnostic = diagnostics[key] ?: return
        if (!claim(holder, key)) return

        holder.newAnnotation(HighlightSeverity.ERROR, diagnostic.message)
            .range(nameIdentifier.textRange)
            .create()
    }

    /**
     * Returns the duplicate diagnostics for [snapshot], rebuilding the lookup
     * map only when the project snapshot identity changes. Snapshots are
     * immutable and replaced whenever declarations change, so this is both
     * fresh and cheap for files with many declarations.
     */
    private fun diagnosticsFor(
        project: Project,
        snapshot: BloodProjectIndex.Snapshot,
    ): Map<DiagnosticKey, DuplicateDeclarationAnnotation> {
        val existing = cache
        if (existing != null && existing.project === project && existing.snapshot === snapshot) {
            return existing.byKey
        }

        val byKey = LinkedHashMap<DiagnosticKey, DuplicateDeclarationAnnotation>()
        for (annotation in BloodProjectIndex.getInstance(project).duplicateAnnotations()) {
            val file = annotation.declaration.file
            val path = file.virtualFile?.path ?: file.name
            val nameOffset = annotation.element.nameIdentifier?.textRange?.startOffset
                ?: annotation.element.textOffset
            val key = DiagnosticKey(path, nameOffset)
            // One annotation per declaration element: keep the first diagnostic
            // if a malformed snapshot ever yields the same element twice.
            if (!byKey.containsKey(key)) byKey[key] = annotation
        }
        val built = CachedDiagnostics(project, snapshot, byKey)
        cache = built
        return built.byKey
    }

    /**
     * Records that [key] was already annotated in [holder]'s session. The
     * session is owned by the annotation holder for one file annotation pass,
     * so a weak identity-keyed map keeps the marker scoped to that pass and
     * lets it be collected when the pass ends.
     */
    private fun claim(holder: AnnotationHolder, key: DiagnosticKey): Boolean {
        val session = holder.currentAnnotationSession
        synchronized(ANNOTATED_BY_SESSION) {
            val claimed = ANNOTATED_BY_SESSION.getOrPut(session) { HashSet() }
            return claimed.add(key)
        }
    }

    companion object {
        private val ANNOTATED_BY_SESSION = WeakHashMap<AnnotationSession, MutableSet<DiagnosticKey>>()
    }
}
