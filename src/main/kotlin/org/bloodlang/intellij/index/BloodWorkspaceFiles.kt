// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.index

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile

/**
 * Supplies the project's Blood source files independently of the IDE's
 * [com.intellij.psi.search.FileTypeIndex].
 *
 * The production implementation is [VfsWorkspaceFileProvider]; tests can
 * install another provider to simulate dumb mode without relying on the real
 * indexing infrastructure.
 */
interface BloodWorkspaceFileProvider {
    /**
     * Returns every Blood file belonging to [project]'s source workspace. The
     * implementation may read the VFS but must not query [org.bloodlang.intellij.BloodFileType]'s
     * file type index or any other index.
     */
    fun collectBloodFiles(project: Project): List<VirtualFile>

    /**
     * Whether [collectBloodFiles] is a cheap in-memory operation that is safe
     * to run on the EDT. The default VFS walk is intentionally not considered
     * EDT-safe because loading unloaded VFS directories may touch the disk.
     */
    val isSynchronousSafe: Boolean get() = false
}

/**
 * Fast-path source for the normal, index-backed file inventory. The production
 * implementation delegates to [com.intellij.psi.search.FileTypeIndex]; tests
 * can substitute a provider that throws [com.intellij.openapi.project.IndexNotReadyException]
 * to exercise the race between entering dumb mode and an index query.
 */
fun interface BloodIndexFileProvider {
    fun findBloodFiles(project: Project): Collection<VirtualFile>
}

/**
 * Decides which files belong to the Blood workspace. The index-backed and the
 * index-independent inventory apply the same rules, so entering dumb mode never
 * changes what resolves.
 */
object BloodWorkspaceFiles {

    const val BLOOD_EXTENSION: String = "blood"

    /** Compiler store directory; it holds stored copies of sources, never authored input. */
    const val STORE_DIRECTORY_NAME: String = ".blood"

    /** Where Bloodshot installs its compiler, with a second copy of the packages that the project uses. */
    const val TOOLCHAIN_DIRECTORY_NAME: String = ".toolchain"

    private val SKIPPED_DIRECTORIES = listOf(STORE_DIRECTORY_NAME, TOOLCHAIN_DIRECTORY_NAME)

    /** Whether a directory called [name] holds copies of sources instead of the project's own. */
    fun isSkippedDirectory(name: String): Boolean = SKIPPED_DIRECTORIES.any { it.equals(name, ignoreCase = true) }

    fun isBloodFile(file: VirtualFile): Boolean =
        !file.isDirectory && file.extension?.equals(BLOOD_EXTENSION, ignoreCase = true) == true

    /** Whether [path] is a skipped directory, or lies in one, below the content root [rootPath]. */
    fun isSkippedPath(path: String, rootPath: String): Boolean =
        path.removePrefix(rootPath).split('/').any(::isSkippedDirectory)

    /**
     * Whether [file] is a Blood source of the project: in project content, not
     * excluded by the IDE and not in a compiler store or installed toolchain. Directory names such as
     * `build` or `generated` are ordinary package directories in Blood.
     */
    fun isEligibleProjectFile(file: VirtualFile, fileIndex: ProjectFileIndex): Boolean {
        if (!file.isValid || !isBloodFile(file)) return false
        val root = fileIndex.getContentRootForFile(file) ?: return false
        return !isSkippedPath(file.path, root.path)
    }

    /** Applies [isEligibleProjectFile], drops symlinked duplicates and orders by path. */
    fun eligibleFiles(project: Project, files: Collection<VirtualFile>): List<VirtualFile> {
        val fileIndex = ProjectFileIndex.getInstance(project)
        return files.filter { isEligibleProjectFile(it, fileIndex) }
            .sortedBy { it.path }
            .distinctBy { it.canonicalPath ?: it.path }
    }
}

/**
 * Index-independent workspace walk over the project's content.
 *
 * It relies on [ProjectFileIndex] for exclusion and never touches a file-based
 * index, so it is safe while the IDE is in dumb mode. Because the walk can load
 * unloaded VFS directories from disk, [isSynchronousSafe] is `false`: callers
 * should run it under a read action off the EDT.
 */
class VfsWorkspaceFileProvider : BloodWorkspaceFileProvider {

    override fun collectBloodFiles(project: Project): List<VirtualFile> {
        if (project.isDisposed) return emptyList()
        val found = ArrayList<VirtualFile>()
        ProjectFileIndex.getInstance(project).iterateContent(
            { file ->
                ProgressManager.checkCanceled()
                if (BloodWorkspaceFiles.isBloodFile(file)) found.add(file)
                true
            },
            { file -> !file.isDirectory || !BloodWorkspaceFiles.isSkippedDirectory(file.name) },
        )
        return BloodWorkspaceFiles.eligibleFiles(project, found)
    }
}
