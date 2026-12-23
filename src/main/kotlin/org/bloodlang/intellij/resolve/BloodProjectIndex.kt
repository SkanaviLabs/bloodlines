package org.bloodlang.intellij.resolve

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.psi.BloodFile

/**
 * Project-wide, lazily built index of top-level Blood declarations.
 *
 * Files of type Blood are enumerated through [FileTypeIndex] (an index-backed
 * lookup, not a directory walk) and each file's cached [BloodFileModel] is
 * consulted for its top-level symbols. The resulting snapshot is cached and
 * invalidated by PSI, project-root, or dumb-mode changes. While the IDE is in
 * dumb mode the snapshot is unavailable and resolution falls back to the
 * current file.
 */
@Service(Service.Level.PROJECT)
class BloodProjectIndex(private val project: Project) {

    class Snapshot(
        val byQualifiedName: Map<String, List<BloodTopLevelDecl>>,
        val byName: Map<String, List<BloodTopLevelDecl>>,
    )

    private val cachedSnapshot: CachedValue<Snapshot> =
        CachedValuesManager.getManager(project).createCachedValue({
            CachedValueProvider.Result.create(
                buildSnapshot(),
                PsiModificationTracker.MODIFICATION_COUNT,
                ProjectRootModificationTracker.getInstance(project),
                DumbService.getInstance(project).modificationTracker,
            )
        }, false)

    fun snapshot(): Snapshot? {
        if (project.isDisposed) return null
        val dumbService = DumbService.getInstance(project)
        if (dumbService.isDumb) return null
        // Never cache a snapshot built while the index is unavailable: an
        // IndexNotReadyException from the computation propagates out of the
        // CachedValue without storing a result, so the next call (once the
        // index is ready and the dumb-mode tracker has changed) retries instead
        // of reusing an empty snapshot. Callers still get the dumb-mode fallback.
        return try {
            cachedSnapshot.value
        } catch (e: IndexNotReadyException) {
            null
        }
    }

    private fun buildSnapshot(): Snapshot {
        val byQualified = HashMap<String, MutableList<BloodTopLevelDecl>>()
        val byName = HashMap<String, MutableList<BloodTopLevelDecl>>()
        val psiManager = PsiManager.getInstance(project)
        for (virtualFile in bloodFiles()) {
            val psiFile = psiManager.findFile(virtualFile) as? BloodFile ?: continue
            val model = BloodFileModel.get(psiFile)
            for (decl in model.topLevel) {
                byQualified.getOrPut(decl.qualifiedName) { ArrayList() }.add(decl)
                byName.getOrPut(decl.name) { ArrayList() }.add(decl)
            }
        }
        return Snapshot(byQualified, byName)
    }

    /**
     * [FileTypeIndex] needs the index; when it is unavailable the
     * [IndexNotReadyException] is deliberately allowed to propagate through
     * [cachedSnapshot] so no partial/empty snapshot is stored in the cache.
     */
    private fun bloodFiles(): Collection<VirtualFile> =
        FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(project))

    companion object {
        fun getInstance(project: Project): BloodProjectIndex = project.getService(BloodProjectIndex::class.java)
    }
}
