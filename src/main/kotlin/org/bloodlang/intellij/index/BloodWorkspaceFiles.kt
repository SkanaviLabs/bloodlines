package org.bloodlang.intellij.index

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import org.bloodlang.intellij.BloodFileType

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

/** Shared Blood workspace file classification and scope helpers. */
object BloodWorkspaceFiles {

    const val BLOOD_EXTENSION: String = "blood"

    /**
     * Directory names skipped while walking project content roots for the
     * index-independent fallback. These are package/tool stores, build output
     * and generated source directories, never authored Blood workspace input.
     */
    val EXCLUDED_DIRECTORY_NAMES: Set<String> = setOf(
        ".blood",
        ".git",
        ".gradle",
        ".idea",
        ".intellijplatform",
        ".kotlin",
        "build",
        "out",
        "target",
        "generated",
        "generated-sources",
        "gensrc",
        ".generated",
        "node_modules",
    )

    fun isBloodFile(file: VirtualFile): Boolean =
        !file.isDirectory && file.extension?.equals(BLOOD_EXTENSION, ignoreCase = true) == true

    fun isExcludedDirectory(
        directory: VirtualFile,
        excludedNames: Set<String> = EXCLUDED_DIRECTORY_NAMES,
    ): Boolean = directory.isDirectory && directory.name.lowercase() in excludedNames

    /**
     * Whether [file] is a Blood source file inside [project]'s source scope:
     * in project content, not excluded, not library code and not generated.
     */
    fun isEligibleProjectFile(
        project: Project,
        file: VirtualFile,
        fileIndex: ProjectFileIndex = ProjectFileIndex.getInstance(project),
    ): Boolean {
        if (file.isDirectory || !file.isValid || !isBloodFile(file)) return false
        if (!fileIndex.isInProject(file)) return false
        if (fileIndex.isExcluded(file)) return false
        if (fileIndex.isInLibraryClasses(file) || fileIndex.isInLibrarySource(file)) return false
        if (fileIndex.isInGeneratedSources(file)) return false
        val contentRoot = fileIndex.getContentRootForFile(file)
        if (isUnderExcludedDirectory(file, contentRoot)) return false
        return true
    }

    /**
     * Checks the directory chain between [file] and [contentRoot] (or the
     * filesystem root when no content root is known) for excluded directory
     * names such as `.blood`, `build` and `generated`.
     */
    fun isUnderExcludedDirectory(
        file: VirtualFile,
        contentRoot: VirtualFile? = null,
        excludedNames: Set<String> = EXCLUDED_DIRECTORY_NAMES,
    ): Boolean {
        var current = file.parent
        while (current != null && current !== contentRoot) {
            if (current.name.lowercase() in excludedNames) return true
            current = current.parent
        }
        return false
    }

    /**
     * Applies the project-source eligibility filter to a collection of files
     * obtained from any provider. Preserves deterministic path ordering.
     */
    fun filterEligible(project: Project, files: Collection<VirtualFile>): List<VirtualFile> {
        val fileIndex = ProjectFileIndex.getInstance(project)
        return files.asSequence()
            .filter { it.isValid && isEligibleProjectFile(project, it, fileIndex) }
            .sortedBy { it.path }
            .toList()
    }

    /**
     * Path-only variant of [isUnderExcludedDirectory], used from VFS listeners
     * where reading VFS file metadata may be undesirable. [rootPaths] are the
     * current project content root paths.
     */
    fun isPathUnderExcludedDirectory(
        path: String,
        rootPaths: Collection<String>,
        excludedNames: Set<String> = EXCLUDED_DIRECTORY_NAMES,
    ): Boolean {
        val normalized = path.replace('\\', '/')
        for (root in rootPaths) {
            val normalizedRoot = root.replace('\\', '/').trimEnd('/')
            if (normalized == normalizedRoot) return false
            if (!normalized.startsWith("$normalizedRoot/")) continue
            val relative = normalized.substring(normalizedRoot.length + 1)
            val segments = relative.split('/')
            // The last segment may be the file itself (e.g. `foo.blood`); only
            // directory segments are considered for exclusion.
            val directorySegments = if (segments.isEmpty()) emptyList() else segments.dropLast(1)
            if (directorySegments.any { it.lowercase() in excludedNames }) return true
            return false
        }
        return false
    }
}

/**
 * Index-independent workspace walk over the project's content roots.
 *
 * The walk is iterative, skips [EXCLUDED_DIRECTORY_NAMES], ignores excluded /
 * library / generated locations, deduplicates canonical directories (via
 * `visited` paths) and never follows symlinked directories. It does not touch
 * any IntelliJ index, so it is safe while the IDE is in dumb mode. Because
 * [VirtualFile.children] can load unloaded VFS content from disk,
 * [isSynchronousSafe] is `false`: callers should run it under a read action off
 * the EDT (the project index schedules this in a pooled thread).
 */
class VfsWorkspaceFileProvider(
    private val excludedDirectoryNames: Set<String> = BloodWorkspaceFiles.EXCLUDED_DIRECTORY_NAMES,
) : BloodWorkspaceFileProvider {

    override val isSynchronousSafe: Boolean get() = false

    override fun collectBloodFiles(project: Project): List<VirtualFile> {
        if (project.isDisposed) return emptyList()
        val roots = ProjectRootManager.getInstance(project).contentRoots
        val fileIndex = ProjectFileIndex.getInstance(project)
        val result = ArrayList<VirtualFile>()
        val visited = HashSet<String>()
        val stack = ArrayDeque<VirtualFile>()

        for (root in roots.sortedBy { it.path }) {
            if (root.isValid && root.isDirectory && !BloodWorkspaceFiles.isExcludedDirectory(root, excludedDirectoryNames)) {
                stack.addLast(root)
            }
        }

        while (stack.isNotEmpty()) {
            val directory = stack.removeLast()
            if (!directory.isValid) continue
            val key = try {
                directory.canonicalPath ?: directory.path
            } catch (_: Exception) {
                directory.path
            }
            if (!visited.add(key)) continue

            val children = try {
                directory.children
            } catch (_: Exception) {
                continue
            }
            for (child in children) {
                if (!child.isValid) continue
                if (child.isDirectory) {
                    if (child.`is`(VFileProperty.SYMLINK)) continue
                    if (BloodWorkspaceFiles.isExcludedDirectory(child, excludedDirectoryNames)) continue
                    if (fileIndex.isExcluded(child) || fileIndex.isInLibrary(child)) continue
                    stack.addLast(child)
                } else {
                    if (!BloodWorkspaceFiles.isBloodFile(child)) continue
                    if (!BloodWorkspaceFiles.isEligibleProjectFile(project, child, fileIndex)) continue
                    result.add(child)
                }
            }
        }

        result.sortBy { it.path }
        return result
    }
}
