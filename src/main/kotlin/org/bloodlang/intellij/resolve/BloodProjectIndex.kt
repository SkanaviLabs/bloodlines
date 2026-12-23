package org.bloodlang.intellij.resolve

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.index.BloodDeclarationDiagnostics
import org.bloodlang.intellij.index.BloodDuplicateDeclarationHook
import org.bloodlang.intellij.index.BloodIndexFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.index.DuplicateDeclarationAnnotation
import org.bloodlang.intellij.index.DuplicateDeclarationGroup
import org.bloodlang.intellij.index.VfsWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import com.intellij.openapi.diagnostic.Logger

/**
 * Project-wide, lazily built and incrementally maintained index of top-level
 * Blood declarations.
 *
 * Design
 * ------
 *  * **Smart mode / index fast path.** [BloodFileType] files are enumerated
 *    through [FileTypeIndex] (an index-backed lookup, not a directory walk).
 *    Successful results are cached and also seed the workspace fallback
 *    inventory so entering dumb mode usually needs no disk scan at all.
 *  * **Dumb / index-not-ready fallback.** When the IDE is in dumb mode, or a
 *    race makes [FileTypeIndex] throw [IndexNotReadyException], the inventory
 *    comes from a [BloodWorkspaceFileProvider]. The production provider walks
 *    project content roots through the VFS, skipping `.blood` stores,
 *    `build`/`out`/`target` output and `generated` directories, respecting
 *    project scope and never touching an index. If such a walk is needed on
 *    the EDT it is deferred to a pooled background thread under a read action;
 *    resolution uses the cached snapshot until the scan completes.
 *  * **Cache safety.** An [IndexNotReadyException] is caught before any
 *    inventory or snapshot is cached: an empty or partial snapshot can never
 *    poison the cache, and the next call retries either the index provider or
 *    the fallback.
 *  * **Incremental invalidation.** Per-file declarations are cached in
 *    [contributions]. A [com.intellij.psi.PsiTreeChangeListener] marks only
 *    the edited Blood file dirty, and a VFS [BulkFileListener] handles
 *    create/delete/rename/move events. Editing one file rebuilds only that
 *    file's contribution; unchanged files' models are never re-read. Project
 *    root changes invalidate the whole cache through
 *    [ProjectRootModificationTracker] and the content-root path list.
 *  * **Mode transitions.** Dumb-mode entry/exit subscribe to
 *    [DumbService.DUMB_MODE]. Contributions are shared between smart and
 *    fallback snapshots, so switching modes reuses the exact same declaration
 *    data and only wraps it with the current [SnapshotSource].
 *
 * Duplicate/ambiguous declarations are never resolved by arbitrary list order.
 * [BloodDeclarationSelector]/[BloodDeclarationDiagnostics] expose deterministic
 * selection rationales and duplicate groups for resolver and annotator use;
 * [duplicateGroups] returns the diagnostics for this project's snapshot.
 */
@Service(Service.Level.PROJECT)
class BloodProjectIndex(private val project: Project) : Disposable {

    enum class SnapshotSource { INDEX, WORKSPACE_FALLBACK }

    class Snapshot(
        val byQualifiedName: Map<String, List<BloodTopLevelDecl>>,
        val byName: Map<String, List<BloodTopLevelDecl>>,
        val byFile: Map<VirtualFile, List<BloodTopLevelDecl>> = emptyMap(),
        val source: SnapshotSource = SnapshotSource.INDEX,
    ) {
        /** All declarations in deterministic file/path order. */
        val declarations: List<BloodTopLevelDecl> = byFile.values.flatten()

        /** Duplicate declaration groups present in this snapshot. */
        fun duplicateGroups(): List<DuplicateDeclarationGroup> =
            BloodDeclarationDiagnostics.findDuplicateGroups(byQualifiedName)
    }

    /** Diagnostics about cache and provider behaviour, useful for tests and tooling. */
    data class CacheStats(
        val snapshotRebuilds: Long,
        val fileContributionBuilds: Long,
        val lastRebuiltFiles: List<String>,
        val trackedFileCount: Int,
        val dirtyFileCount: Int,
        val smartInventoryCached: Boolean,
        val fallbackInventoryCached: Boolean,
        val fallbackInventoryDirty: Boolean,
        val lastSnapshotSource: SnapshotSource?,
        val indexNotReadyFallbacks: Long,
    )

    private class FileContribution(val declarations: List<BloodTopLevelDecl>)

    private val lock = Any()

    // Shared per-file contributions. They hold parsed declarations (with PSI
    // elements) and are reused across smart/fallback mode and file inventory
    // refresh; only dirty files are rebuilt.
    private val contributions = HashMap<VirtualFile, FileContribution>()
    private val dirtyFiles = LinkedHashSet<VirtualFile>()

    private var cachedSnapshot: Snapshot? = null
    private var cachedFiles: List<VirtualFile> = emptyList()
    private var cachedSource: SnapshotSource? = null
    private var snapshotInvalid = true

    private var smartInventory: List<VirtualFile>? = null
    private var smartInventoryDirty = true

    private var fallbackInventory: List<VirtualFile>? = null
    private var fallbackInventoryDirty = true

    // Bumped by any VFS change that affects the workspace inventory. A
    // background scan captures this and discards its result if it changed.
    private var workspaceMutationCounter = 0L
    private var nextScanId = 0L
    private var activeScanId: Long? = null

    private var rootTrackerSnapshot: Long = -1L
    private var contentRootPathsSnapshot: List<String> = emptyList()

    private var initialized = false
    private var disposed = false

    // Statistics.
    private var totalSnapshotRebuilds = 0L
    private var totalFileContributionBuilds = 0L
    private var lastRebuiltFiles: List<String> = emptyList()
    private var indexNotReadyFallbackCount = 0L

    // Diagnostic hook.
    private var duplicateHook: BloodDuplicateDeclarationHook? = null
    private var lastDuplicateSignature: String? = null

    // Injectable providers for tests (and deterministic simulation).
    @Volatile
    private var dumbOverride: Boolean? = null

    @Volatile
    private var indexFileProviderOverride: BloodIndexFileProvider? = null

    @Volatile
    private var workspaceFileProviderOverride: BloodWorkspaceFileProvider? = null

    private val defaultIndexFileProvider = BloodIndexFileProvider { p ->
        FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(p)).toList()
    }

    private val defaultWorkspaceFileProvider = VfsWorkspaceFileProvider()

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    /**
     * Returns the current declaration snapshot, or `null` only when neither a
     * cached snapshot nor a synchronous fallback is available yet (a VFS
     * fallback scan is scheduled in the background in that case).
     */
    fun snapshot(): Snapshot? {
        if (project.isDisposed || disposed) return null
        val app = ApplicationManager.getApplication()
        if (!app.isReadAccessAllowed) {
            return ReadAction.compute<Snapshot?, RuntimeException> { snapshotInReadAction() }
        }
        return snapshotInReadAction()
    }

    /** Duplicate declaration groups for the current project snapshot. */
    fun duplicateGroups(): List<DuplicateDeclarationGroup> = snapshot()?.duplicateGroups() ?: emptyList()

    /** Annotator-model diagnostics for every duplicated declaration element. */
    fun duplicateAnnotations(): List<DuplicateDeclarationAnnotation> =
        BloodDeclarationDiagnostics.annotations(duplicateGroups())

    /**
     * Registers a hook notified whenever a newly rebuilt snapshot has a
     * different duplicate declaration group set. The hook is diagnostic only:
     * exceptions it throws are logged and never affect resolution.
     */
    fun setDuplicateDeclarationHook(hook: BloodDuplicateDeclarationHook?) {
        synchronized(lock) {
            duplicateHook = hook
            lastDuplicateSignature = null
        }
        if (hook != null) {
            val existing = synchronized(lock) { cachedSnapshot }
            if (existing != null) {
                val groups = existing.duplicateGroups()
                val signature = duplicateSignature(groups)
                synchronized(lock) {
                    if (duplicateHook === hook) {
                        lastDuplicateSignature = signature
                        try {
                            hook.onDuplicates(groups)
                        } catch (e: Exception) {
                            LOG.warn("Blood duplicate declaration hook failed", e)
                        }
                    }
                }
            }
        }
    }

    /** Exposes cache/provider diagnostics. Never triggers a disk scan. */
    fun cacheStats(): CacheStats {
        ensureInitialized()
        synchronized(lock) {
            return CacheStats(
                snapshotRebuilds = totalSnapshotRebuilds,
                fileContributionBuilds = totalFileContributionBuilds,
                lastRebuiltFiles = lastRebuiltFiles,
                trackedFileCount = contributions.size,
                dirtyFileCount = dirtyFiles.size,
                smartInventoryCached = !smartInventoryDirty && smartInventory != null,
                fallbackInventoryCached = !fallbackInventoryDirty && fallbackInventory != null,
                fallbackInventoryDirty = fallbackInventoryDirty,
                lastSnapshotSource = cachedSnapshot?.source,
                indexNotReadyFallbacks = indexNotReadyFallbackCount,
            )
        }
    }

    /**
     * Schedules the index-independent workspace inventory scan in the
     * background if it is not already cached. Safe to call from the EDT (for
     * example from a post-startup activity); it never blocks.
     */
    fun precomputeWorkspaceFallback() {
        ensureInitialized()
        if (project.isDisposed || disposed) return
        scheduleFallbackScanIfNeeded()
    }

    // ---------------------------------------------------------------------
    // Test / simulation hooks
    // ---------------------------------------------------------------------

    /**
     * Replaces the index fast-path file provider. Passing `null` restores the
     * production [FileTypeIndex] provider. Invalidates cached inventory and
     * snapshot wrapper but keeps parsed per-file contributions.
     */
    fun setIndexFileProviderForTests(provider: BloodIndexFileProvider?) {
        ensureInitialized()
        synchronized(lock) {
            indexFileProviderOverride = provider
            smartInventory = null
            smartInventoryDirty = true
            invalidateSnapshotWrapperLocked()
        }
    }

    /**
     * Replaces the index-independent workspace provider. Passing `null`
     * restores the production VFS walk. Clears the fallback inventory and
     * snapshot wrapper; parsed contributions are retained.
     */
    fun setWorkspaceFileProviderForTests(provider: BloodWorkspaceFileProvider?) {
        ensureInitialized()
        synchronized(lock) {
            workspaceFileProviderOverride = provider
            fallbackInventory = null
            fallbackInventoryDirty = true
            workspaceMutationCounter++
            activeScanId = null
            invalidateSnapshotWrapperLocked()
        }
    }

    /**
     * Forces dumb-mode selection without starting a real indexing task. Passing
     * `null` restores [DumbService.isDumb]. Simulates the dumb-mode transition
     * deterministically for tests.
     */
    fun setDumbModeForTests(dumb: Boolean?) {
        ensureInitialized()
        synchronized(lock) {
            dumbOverride = dumb
            smartInventoryDirty = true
            invalidateSnapshotWrapperLocked()
        }
    }

    /** Clears all test overrides, caches and statistics for test isolation. */
    fun resetTestOverrides() {
        synchronized(lock) {
            dumbOverride = null
            indexFileProviderOverride = null
            workspaceFileProviderOverride = null
            contributions.clear()
            dirtyFiles.clear()
            smartInventory = null
            smartInventoryDirty = true
            fallbackInventory = null
            fallbackInventoryDirty = true
            workspaceMutationCounter++
            activeScanId = null
            lastDuplicateSignature = null
            totalSnapshotRebuilds = 0L
            totalFileContributionBuilds = 0L
            lastRebuiltFiles = emptyList()
            indexNotReadyFallbackCount = 0L
            invalidateSnapshotWrapperLocked()
        }
    }

    // ---------------------------------------------------------------------
    // Snapshot computation
    // ---------------------------------------------------------------------

    private fun snapshotInReadAction(): Snapshot? {
        if (project.isDisposed || disposed) return null
        ensureInitialized()
        synchronized(lock) {
            checkRootTrackerLocked()
        }

        val dumb = isDumbMode()
        if (!dumb) {
            try {
                val files = loadSmartFiles()
                synchronized(lock) {
                    return buildSnapshotLocked(files, SnapshotSource.INDEX)
                }
            } catch (_: IndexNotReadyException) {
                // Deliberately do not cache anything on failure: the next call
                // retries the index provider once the index is ready, and this
                // call uses the fallback below instead of the current file.
                synchronized(lock) { indexNotReadyFallbackCount++ }
            }
        }
        return fallbackSnapshot()
    }

    private fun isDumbMode(): Boolean = dumbOverride ?: DumbService.getInstance(project).isDumb

    private fun loadSmartFiles(): List<VirtualFile> {
        synchronized(lock) {
            if (!smartInventoryDirty && smartInventory != null) return smartInventory!!
        }

        val provider = indexFileProviderOverride ?: defaultIndexFileProvider
        val found = provider.findBloodFiles(project)
            .filter { it.isValid }
            .distinctBy { it.path }
            .sortedBy { it.path }

        synchronized(lock) {
            smartInventory = found
            smartInventoryDirty = false
            // Seed the fallback inventory from the index result in production.
            // When a test workspace provider is installed, leave the fallback
            // inventory for that provider so tests observe its use.
            if (workspaceFileProviderOverride == null &&
                (fallbackInventory == null || fallbackInventoryDirty)
            ) {
                val eligible = try {
                    BloodWorkspaceFiles.filterEligible(project, found)
                } catch (_: IndexNotReadyException) {
                    null
                }
                if (eligible != null) {
                    fallbackInventory = eligible
                    fallbackInventoryDirty = false
                }
            }
            return found
        }
    }

    private fun fallbackSnapshot(): Snapshot? {
        val provider = workspaceFileProviderOverride ?: defaultWorkspaceFileProvider
        val cachedInventory = synchronized(lock) {
            if (!fallbackInventoryDirty) fallbackInventory else null
        }
        if (cachedInventory != null) {
            synchronized(lock) {
                return buildSnapshotLocked(cachedInventory, SnapshotSource.WORKSPACE_FALLBACK)
            }
        }

        val app = ApplicationManager.getApplication()
        val synchronouslySafe = provider.isSynchronousSafe || !app.isDispatchThread
        if (synchronouslySafe) {
            val collected = collectWorkspaceFiles(provider)
            synchronized(lock) {
                if (disposed || project.isDisposed) return null
                fallbackInventory = collected
                fallbackInventoryDirty = false
                return buildSnapshotLocked(collected, SnapshotSource.WORKSPACE_FALLBACK)
            }
        }

        // On the EDT with a VFS provider, never run a potentially disk-touching
        // recursive walk. Schedule it in the background and keep serving the
        // last cached snapshot until the scan finishes.
        scheduleFallbackScan(provider)
        return synchronized(lock) { cachedSnapshot }
    }

    private fun collectWorkspaceFiles(provider: BloodWorkspaceFileProvider): List<VirtualFile> {
        val compute = {
            provider.collectBloodFiles(project)
                .filter { it.isValid }
                .distinctBy { it.path }
                .sortedBy { it.path }
        }
        val app = ApplicationManager.getApplication()
        return if (app.isReadAccessAllowed) {
            compute()
        } else {
            ReadAction.compute<List<VirtualFile>, RuntimeException> { compute() }
        }
    }

    private fun scheduleFallbackScanIfNeeded() {
        val provider = workspaceFileProviderOverride ?: defaultWorkspaceFileProvider
        val needed = synchronized(lock) {
            disposed || project.isDisposed || activeScanId != null ||
                (!fallbackInventoryDirty && fallbackInventory != null)
        }
        if (needed) return
        scheduleFallbackScan(provider)
    }

    private fun scheduleFallbackScan(provider: BloodWorkspaceFileProvider) {
        val scanId: Long
        val mutationAtStart: Long
        synchronized(lock) {
            if (disposed || project.isDisposed) return
            if (activeScanId != null) return
            if (!fallbackInventoryDirty && fallbackInventory != null) return
            scanId = ++nextScanId
            activeScanId = scanId
            mutationAtStart = workspaceMutationCounter
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            var result: List<VirtualFile>? = null
            try {
                result = ReadAction.compute<List<VirtualFile>, RuntimeException> {
                    if (project.isDisposed || disposed) {
                        emptyList()
                    } else {
                        provider.collectBloodFiles(project)
                            .filter { it.isValid }
                            .distinctBy { it.path }
                            .sortedBy { it.path }
                    }
                }
            } catch (_: ProcessCanceledException) {
                result = null
            } catch (e: Throwable) {
                LOG.warn("Blood workspace fallback scan failed", e)
            } finally {
                synchronized(lock) {
                    val collected = result
                    if (collected != null &&
                        !disposed &&
                        !project.isDisposed &&
                        activeScanId == scanId &&
                        workspaceMutationCounter == mutationAtStart
                    ) {
                        fallbackInventory = collected
                        fallbackInventoryDirty = false
                    }
                    if (activeScanId == scanId) activeScanId = null
                }
            }
        }
    }

    private fun buildSnapshotLocked(files: List<VirtualFile>, source: SnapshotSource): Snapshot {
        val existing = cachedSnapshot
        if (existing != null &&
            !snapshotInvalid &&
            cachedSource == source &&
            dirtyFiles.isEmpty() &&
            (cachedFiles === files || cachedFiles == files)
        ) {
            return existing
        }

        val validFiles = files.asSequence()
            .filter { it.isValid && BloodWorkspaceFiles.isBloodFile(it) }
            .distinctBy { it.path }
            .sortedBy { it.path }
            .toList()

        // Opportunistically prune contributions of deleted/invalid files.
        if (contributions.isNotEmpty()) {
            val iterator = contributions.keys.iterator()
            while (iterator.hasNext()) {
                if (!iterator.next().isValid) iterator.remove()
            }
        }

        val rebuilt = ArrayList<VirtualFile>()
        for (file in validFiles) {
            val wasDirty = dirtyFiles.remove(file)
            if (wasDirty || !contributions.containsKey(file)) {
                contributions[file] = buildFileContribution(file)
                rebuilt.add(file)
                totalFileContributionBuilds++
            }
        }
        // Dirty markers for files outside the current inventory can be discarded.
        dirtyFiles.clear()

        val byQualified = HashMap<String, MutableList<BloodTopLevelDecl>>()
        val byName = HashMap<String, MutableList<BloodTopLevelDecl>>()
        val byFile = LinkedHashMap<VirtualFile, List<BloodTopLevelDecl>>()
        for (file in validFiles) {
            val decls = contributions[file]?.declarations ?: continue
            if (decls.isEmpty()) continue
            byFile[file] = decls
            for (decl in decls) {
                byQualified.getOrPut(decl.qualifiedName) { ArrayList() }.add(decl)
                byName.getOrPut(decl.name) { ArrayList() }.add(decl)
            }
        }

        val snapshot = Snapshot(
            byQualifiedName = byQualified,
            byName = byName,
            byFile = byFile,
            source = source,
        )
        cachedSnapshot = snapshot
        cachedFiles = validFiles
        cachedSource = source
        snapshotInvalid = false
        totalSnapshotRebuilds++
        lastRebuiltFiles = rebuilt.map { it.path }

        notifyDuplicateHookLocked(byQualified)
        return snapshot
    }

    private fun buildFileContribution(virtualFile: VirtualFile): FileContribution {
        val psiFile = try {
            PsiManager.getInstance(project).findFile(virtualFile)
        } catch (_: ProcessCanceledException) {
            null
        }
        val declarations = if (psiFile is BloodFile) {
            BloodFileModel.get(psiFile).topLevel.toList()
        } else {
            emptyList()
        }
        return FileContribution(declarations)
    }

    private fun notifyDuplicateHookLocked(byQualified: Map<String, List<BloodTopLevelDecl>>) {
        val hook = duplicateHook ?: return
        val groups = BloodDeclarationDiagnostics.findDuplicateGroups(byQualified)
        val signature = duplicateSignature(groups)
        if (signature == lastDuplicateSignature) return
        lastDuplicateSignature = signature
        try {
            hook.onDuplicates(groups)
        } catch (e: Exception) {
            LOG.warn("Blood duplicate declaration hook failed", e)
        }
    }

    private fun duplicateSignature(groups: List<DuplicateDeclarationGroup>): String =
        groups.joinToString("|") { group ->
            "${group.qualifiedName}:${group.kind}:${group.visibility}:${group.filePaths.joinToString(",")}"
        }

    private fun invalidateSnapshotWrapperLocked() {
        snapshotInvalid = true
        cachedSnapshot = null
        cachedFiles = emptyList()
        cachedSource = null
    }

    // ---------------------------------------------------------------------
    // Root tracking
    // ---------------------------------------------------------------------

    private fun checkRootTrackerLocked(): Boolean {
        val trackerCount = try {
            ProjectRootModificationTracker.getInstance(project).modificationCount
        } catch (_: Exception) {
            rootTrackerSnapshot
        }
        val contentRoots = try {
            ProjectRootManager.getInstance(project).contentRoots
                .map { it.path }
                .sorted()
        } catch (_: Exception) {
            contentRootPathsSnapshot
        }

        if (rootTrackerSnapshot < 0L) {
            rootTrackerSnapshot = trackerCount
            contentRootPathsSnapshot = contentRoots
            return false
        }
        if (trackerCount != rootTrackerSnapshot || contentRoots != contentRootPathsSnapshot) {
            rootTrackerSnapshot = trackerCount
            contentRootPathsSnapshot = contentRoots
            resetAllCachesLocked()
            return true
        }
        return false
    }

    private fun resetAllCachesLocked() {
        contributions.clear()
        dirtyFiles.clear()
        smartInventory = null
        smartInventoryDirty = true
        fallbackInventory = null
        fallbackInventoryDirty = true
        cachedSnapshot = null
        cachedFiles = emptyList()
        cachedSource = null
        snapshotInvalid = true
        lastDuplicateSignature = null
        workspaceMutationCounter++
        activeScanId = null
    }

    // ---------------------------------------------------------------------
    // Listeners
    // ---------------------------------------------------------------------

    private fun ensureInitialized() {
        if (initialized || disposed || project.isDisposed) return
        synchronized(lock) {
            if (initialized || disposed || project.isDisposed) return
            initialized = true
            rootTrackerSnapshot = ProjectRootModificationTracker.getInstance(project).modificationCount
            contentRootPathsSnapshot = ProjectRootManager.getInstance(project).contentRoots
                .map { it.path }
                .sorted()

            val connection = project.messageBus.connect(this)
            connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (disposed) return
                    synchronized(lock) {
                        for (event in events) handleVfsEventLocked(event)
                    }
                }
            })
            connection.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
                override fun enteredDumbMode() {
                    synchronized(lock) {
                        smartInventoryDirty = true
                        invalidateSnapshotWrapperLocked()
                    }
                    scheduleFallbackScanIfNeeded()
                }

                override fun exitDumbMode() {
                    synchronized(lock) {
                        smartInventoryDirty = true
                        invalidateSnapshotWrapperLocked()
                    }
                }
            })
            PsiManager.getInstance(project).addPsiTreeChangeListener(psiListener, this)
        }
    }

    private val psiListener = object : PsiTreeChangeAdapter() {
        override fun childAdded(event: PsiTreeChangeEvent) = psiFileChanged(event)
        override fun childRemoved(event: PsiTreeChangeEvent) = psiFileChanged(event)
        override fun childReplaced(event: PsiTreeChangeEvent) = psiFileChanged(event)
        override fun childMoved(event: PsiTreeChangeEvent) = psiFileChanged(event)
        override fun childrenChanged(event: PsiTreeChangeEvent) = psiFileChanged(event)
        override fun propertyChanged(event: PsiTreeChangeEvent) = psiFileChanged(event)

        private fun psiFileChanged(event: PsiTreeChangeEvent) {
            if (disposed) return
            val psiFile = event.file
                ?: event.child?.containingFile
                ?: event.element?.containingFile
                ?: return
            val virtualFile = psiFile.virtualFile ?: return
            if (!BloodWorkspaceFiles.isBloodFile(virtualFile)) return
            synchronized(lock) {
                dirtyFiles.add(virtualFile)
            }
        }
    }

    private fun handleVfsEventLocked(event: VFileEvent) {
        val path = event.path
        if (!isPathInContentRootsLocked(path)) return
        val fileFromEvent = event.file
        val bloodPath = path.endsWith(".blood", ignoreCase = true) ||
            (fileFromEvent != null && BloodWorkspaceFiles.isBloodFile(fileFromEvent))
        val isDirectory = event is VFileCreateEvent && event.isDirectory ||
            (fileFromEvent != null && fileFromEvent.isDirectory)

        // Ignore changes inside excluded/tool/build/generated directories.
        // Directory events include the directory's own name in the check.
        if (BloodWorkspaceFiles.isPathUnderExcludedDirectory(
                if (isDirectory) "$path/placeholder" else path,
                contentRootPathsSnapshot,
            )
        ) {
            return
        }

        when (event) {
            is VFileContentChangeEvent -> {
                if (bloodPath && fileFromEvent != null) {
                    dirtyFiles.add(fileFromEvent)
                }
            }

            is VFileCreateEvent -> {
                if (event.isDirectory) {
                    markStructuralChangeLocked()
                } else if (bloodPath && fileFromEvent != null) {
                    workspaceMutationCounter++
                    smartInventoryDirty = true
                    dirtyFiles.add(fileFromEvent)
                    val inventory = fallbackInventory
                    if (inventory != null && !fallbackInventoryDirty) {
                        if (inventory.none { it.path == fileFromEvent.path }) {
                            fallbackInventory = (inventory + fileFromEvent).sortedBy { it.path }
                        }
                    } else if (inventory == null) {
                        fallbackInventoryDirty = true
                    }
                    invalidateSnapshotWrapperLocked()
                }
            }

            is VFileDeleteEvent -> {
                val directoryEvent = isDirectory || hasTrackedUnderPathLocked(path)
                if (directoryEvent) {
                    workspaceMutationCounter++
                    smartInventoryDirty = true
                    removeContributionsUnderPathLocked(path)
                    val inventory = fallbackInventory
                    if (inventory != null && !fallbackInventoryDirty) {
                        fallbackInventory = inventory.filterNot { it.path == path || it.path.startsWith("$path/") }
                    } else {
                        fallbackInventoryDirty = true
                    }
                    invalidateSnapshotWrapperLocked()
                } else if (bloodPath) {
                    workspaceMutationCounter++
                    smartInventoryDirty = true
                    removeContributionsAtPathLocked(path)
                    val inventory = fallbackInventory
                    if (inventory != null && !fallbackInventoryDirty) {
                        fallbackInventory = inventory.filterNot { it.path == path }
                    } else {
                        fallbackInventoryDirty = true
                    }
                    invalidateSnapshotWrapperLocked()
                }
            }

            is VFileMoveEvent -> {
                if (bloodPath || isDirectory || hasTrackedUnderPathLocked(event.oldPath)) {
                    workspaceMutationCounter++
                    smartInventoryDirty = true
                    removeContributionsUnderPathLocked(event.oldPath)
                    fallbackInventoryDirty = true
                    activeScanId = null
                    invalidateSnapshotWrapperLocked()
                }
            }

            is VFilePropertyChangeEvent -> {
                if (event.isRename) {
                    val oldPath = event.oldPath
                    val oldBlood = oldPath.endsWith(".blood", ignoreCase = true)
                    if (bloodPath || oldBlood || isDirectory || hasTrackedUnderPathLocked(oldPath)) {
                        workspaceMutationCounter++
                        smartInventoryDirty = true
                        removeContributionsAtPathLocked(oldPath)
                        if (isDirectory || hasTrackedUnderPathLocked(oldPath)) {
                            removeContributionsUnderPathLocked(oldPath)
                        }
                        fallbackInventoryDirty = true
                        activeScanId = null
                        invalidateSnapshotWrapperLocked()
                    }
                }
            }

            is VFileCopyEvent -> {
                if (bloodPath || isDirectory) {
                    workspaceMutationCounter++
                    smartInventoryDirty = true
                    fallbackInventoryDirty = true
                    activeScanId = null
                    invalidateSnapshotWrapperLocked()
                }
            }
        }
    }

    private fun markStructuralChangeLocked() {
        workspaceMutationCounter++
        smartInventoryDirty = true
        fallbackInventoryDirty = true
        activeScanId = null
        invalidateSnapshotWrapperLocked()
    }

    private fun isPathInContentRootsLocked(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        for (root in contentRootPathsSnapshot) {
            val normalizedRoot = root.replace('\\', '/').trimEnd('/')
            if (normalized == normalizedRoot || normalized.startsWith("$normalizedRoot/")) return true
        }
        return false
    }

    private fun removeContributionsAtPathLocked(path: String) {
        val iterator = contributions.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().path == path) iterator.remove()
        }
        val dirtyIterator = dirtyFiles.iterator()
        while (dirtyIterator.hasNext()) {
            if (dirtyIterator.next().path == path) dirtyIterator.remove()
        }
    }

    private fun hasTrackedUnderPathLocked(path: String): Boolean {
        val prefix = if (path.endsWith("/")) path else "$path/"
        if (contributions.keys.any { it.path.startsWith(prefix) }) return true
        val inventory = fallbackInventory
        return inventory != null && inventory.any { it.path.startsWith(prefix) }
    }

    private fun removeContributionsUnderPathLocked(path: String) {
        val prefix = if (path.endsWith("/")) path else "$path/"
        val iterator = contributions.keys.iterator()
        while (iterator.hasNext()) {
            val current = iterator.next()
            if (current.path == path || current.path.startsWith(prefix)) iterator.remove()
        }
        val dirtyIterator = dirtyFiles.iterator()
        while (dirtyIterator.hasNext()) {
            val current = dirtyIterator.next()
            if (current.path == path || current.path.startsWith(prefix)) dirtyIterator.remove()
        }
    }

    override fun dispose() {
        synchronized(lock) {
            disposed = true
            contributions.clear()
            dirtyFiles.clear()
            smartInventory = null
            fallbackInventory = null
            cachedSnapshot = null
            activeScanId = null
        }
    }

    companion object {
        private val LOG = Logger.getInstance(BloodProjectIndex::class.java)

        fun getInstance(project: Project): BloodProjectIndex = project.getService(BloodProjectIndex::class.java)
    }
}
