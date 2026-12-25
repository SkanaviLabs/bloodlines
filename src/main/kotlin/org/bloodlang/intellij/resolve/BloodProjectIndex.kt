// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.resolve

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.roots.ProjectFileIndex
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
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.index.BloodDeclarationDiagnostics
import org.bloodlang.intellij.index.BloodDuplicateDeclarationHook
import org.bloodlang.intellij.index.BloodIndexFileProvider
import org.bloodlang.intellij.index.BloodPackageCopies
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.index.DuplicateDeclarationAnnotation
import org.bloodlang.intellij.index.DuplicateDeclarationGroup
import org.bloodlang.intellij.index.VfsWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.semantics.BloodFileSemantics
import org.bloodlang.intellij.semantics.BloodImplRecord
import org.bloodlang.intellij.semantics.BloodSemanticFileModel
import java.util.concurrent.ConcurrentHashMap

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
 *    the project content through the VFS and never touches an index. Both
 *    inventories pass through [BloodWorkspaceFiles.eligibleFiles], so they hold
 *    the same files. If such a walk is needed on
 *    the EDT it is deferred to a pooled background thread under a read action;
 *    resolution uses the cached snapshot until the scan completes.
 *  * **Cross-check.** The same walk runs once in the background in smart mode and
 *    adds files that the index misses, see [addFilesMissedByIndex].
 *  * **Cache safety.** An [IndexNotReadyException] is caught before any
 *    inventory or snapshot is cached: an empty or partial snapshot can never
 *    poison the cache, and the next call retries either the index provider or
 *    the fallback.
 *  * **Incremental invalidation.** Per-file declarations are cached in
 *    [contributions]. A [com.intellij.psi.PsiTreeChangeListener] marks only
 *    the edited Blood file dirty, and a VFS [BulkFileListener] handles
 *    create/delete/rename/move events. Editing one file rebuilds only that
 *    file's contribution; unchanged files' models are never re-read. Files are
 *    parsed outside [lock], and a cancelled rebuild leaves its files dirty.
 *    Every edit yields a new [Snapshot] instance, so results derived from a
 *    snapshot stay valid for exactly as long as it is current. Project root
 *    changes invalidate the whole cache through [ProjectRootModificationTracker].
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
        val byFile: Map<VirtualFile, List<BloodTopLevelDecl>>,
        val source: SnapshotSource,
        /** Every Blood file of the workspace, including files without declarations. */
        val files: List<BloodFile>,
        private val duplicates: Lazy<Map<PsiElement, DuplicateDeclarationAnnotation>> = lazy(LazyThreadSafetyMode.PUBLICATION) {
            BloodDeclarationDiagnostics.annotations(BloodDeclarationDiagnostics.findDuplicateGroups(byQualifiedName))
                .associateBy { it.element }
        },
        private val copies: Lazy<BloodPackageCopies> = lazy(LazyThreadSafetyMode.PUBLICATION) { BloodPackageCopies.find(files) },
    ) {
        /** All declarations in deterministic file/path order. */
        val declarations: List<BloodTopLevelDecl> get() = byFile.values.flatten()

        /** The declarations of [qualifiedName] that code in [file] sees: a copy of a package does not compete with it. */
        fun declarationsNamed(qualifiedName: String, file: PsiFile): List<BloodTopLevelDecl> =
            visibleFrom(file, byQualifiedName[qualifiedName].orEmpty())

        fun visibleFrom(file: PsiFile, declarations: List<BloodTopLevelDecl>): List<BloodTopLevelDecl> =
            copies.value.visibleFrom(file, declarations) { it.file }

        /** Whether [file] belongs to a copy of a package that the workspace lists. */
        fun isInPackageCopy(file: PsiFile): Boolean = copies.value.isCopy(file)

        /** `impl` blocks by the last segment of their target path. */
        internal val implsByTargetName: Map<String, List<BloodImplRecord>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            files.flatMap { BloodSemanticFileModel.get(it).impls }.groupBy { it.targetPath.last() }
        }

        private val semantics = ConcurrentHashMap<BloodFile, BloodFileSemantics>()

        /** Resolution results of [file] against this snapshot. */
        internal fun semanticsOf(file: BloodFile): BloodFileSemantics =
            semantics.compute(file) { _, existing ->
                existing?.takeIf { it.isCurrent } ?: BloodFileSemantics(file, this)
            }!!

        /** A new snapshot for an edit that left every declaration in place. */
        internal fun afterBodyEdit(): Snapshot = Snapshot(byQualifiedName, byName, byFile, source, files, duplicates, copies)

        /** The duplicate diagnostic of a top-level declaration, if it conflicts with another one. */
        fun duplicateAnnotation(declaration: PsiElement): DuplicateDeclarationAnnotation? = duplicates.value[declaration]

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

    private class FileContribution(val file: BloodFile?, val declarations: List<BloodTopLevelDecl>) {
        fun declaresSameAs(other: FileContribution): Boolean =
            file === other.file && declarations.size == other.declarations.size &&
                declarations.indices.all { i ->
                    val a = declarations[i]
                    val b = other.declarations[i]
                    a.element === b.element && a.qualifiedName == b.qualifiedName &&
                        a.namespace == b.namespace && a.isPrivate == b.isPrivate
                }
    }

    private val lock = Any()

    // Shared per-file contributions. They hold parsed declarations (with PSI
    // elements) and are reused across smart/fallback mode and file inventory
    // refresh; only dirty files are rebuilt.
    private val contributions = HashMap<VirtualFile, FileContribution>()
    private val dirtyFiles = LinkedHashSet<VirtualFile>()

    private var cachedSnapshot: Snapshot? = null
    private var cachedInventory: List<VirtualFile>? = null

    /** Whether [contributions] hold declarations that [cachedSnapshot] does not. */
    private var declarationsChanged = false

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

    @Volatile
    private var initialized = false

    @Volatile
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
        BloodWorkspaceFiles.eligibleFiles(p, FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(p)))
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
            return ReadAction.computeBlocking<Snapshot?, RuntimeException> { snapshotInReadAction() }
        }
        return snapshotInReadAction()
    }

    /** Duplicate declaration groups for the current project snapshot. */
    fun duplicateGroups(): List<DuplicateDeclarationGroup> = snapshot()?.duplicateGroups() ?: emptyList()

    /**
     * Registers a hook notified whenever a newly rebuilt snapshot has a
     * different duplicate declaration group set.
     */
    fun setDuplicateDeclarationHook(hook: BloodDuplicateDeclarationHook?) {
        synchronized(lock) {
            duplicateHook = hook
            lastDuplicateSignature = null
        }
        synchronized(lock) { cachedSnapshot }?.let { notifyDuplicateHook(it) }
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
        checkRootTracker()

        if (!isDumbMode()) {
            try {
                return buildSnapshot(loadSmartFiles(), SnapshotSource.INDEX)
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
            smartInventory?.takeIf { !smartInventoryDirty }?.let { return it }
        }

        val provider = indexFileProviderOverride ?: defaultIndexFileProvider
        val indexed = provider.findBloodFiles(project)
        // An index override alone says which files exist; there is no walk to compare it with.
        val crossCheck = indexFileProviderOverride == null || workspaceFileProviderOverride != null

        val inventory = synchronized(lock) {
            val walked = fallbackInventory.takeIf { crossCheck && !fallbackInventoryDirty }.orEmpty()
            normalizedInventory(indexed + walked).also {
                smartInventory = it
                smartInventoryDirty = false
            }
        }
        if (crossCheck) scheduleFallbackScanIfNeeded()
        return inventory
    }

    /**
     * Adds [walked] files that the index does not list. The IDE can lose track of a file that was
     * moved while it was closed, and keeps missing it after a restart; asking for a reindex
     * repairs Find Usages and search as well.
     */
    private fun addFilesMissedByIndex(walked: List<VirtualFile>) {
        val missed = synchronized(lock) {
            val known = smartInventory?.takeIf { !smartInventoryDirty }?.toHashSet() ?: return
            walked.filter { it !in known }.also {
                if (it.isEmpty()) return
                smartInventoryDirty = true
                invalidateSnapshotWrapperLocked()
            }
        }
        LOG.info("Blood files missing from the file type index: ${missed.size}")
        ReadAction.nonBlocking<Unit> {
            missed.filter { it.isValid && it.fileType === BloodFileType }.forEach(FileBasedIndex.getInstance()::requestReindex)
            DaemonCodeAnalyzer.getInstance(project).restart("Blood files missing from the file type index")
        }.expireWith(this).executeSynchronously()
    }

    private fun normalizedInventory(files: Collection<VirtualFile>): List<VirtualFile> =
        files.filter { it.isValid && BloodWorkspaceFiles.isBloodFile(it) }
            .sortedBy { it.path }.distinctBy { it.canonicalPath ?: it.path }

    private fun fallbackSnapshot(): Snapshot? {
        val provider = workspaceFileProviderOverride ?: defaultWorkspaceFileProvider
        val cached = synchronized(lock) { fallbackInventory.takeIf { !fallbackInventoryDirty } }
        if (cached != null) return buildSnapshot(cached, SnapshotSource.WORKSPACE_FALLBACK)

        if (provider.isSynchronousSafe || !ApplicationManager.getApplication().isDispatchThread) {
            val collected = normalizedInventory(provider.collectBloodFiles(project))
            synchronized(lock) {
                fallbackInventory = collected
                fallbackInventoryDirty = false
            }
            return buildSnapshot(collected, SnapshotSource.WORKSPACE_FALLBACK)
        }

        // On the EDT with a VFS provider, never run a potentially disk-touching
        // recursive walk. Schedule it in the background and keep serving the
        // last cached snapshot until the scan finishes.
        scheduleFallbackScan(provider)
        return synchronized(lock) { cachedSnapshot }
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
            var accepted: List<VirtualFile>? = null
            var result: List<VirtualFile>? = null
            try {
                result = ReadAction.nonBlocking<List<VirtualFile>> {
                    normalizedInventory(provider.collectBloodFiles(project))
                }.expireWith(this).executeSynchronously()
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
                        accepted = collected
                    }
                    if (activeScanId == scanId) activeScanId = null
                }
            }
            try {
                accepted?.let(::addFilesMissedByIndex)
            } catch (_: ProcessCanceledException) {
                // The project is closing.
            }
        }
    }

    /**
     * Builds the snapshot for [files]. Runs under a read action, so no file can
     * turn dirty while its contribution is being built.
     */
    private fun buildSnapshot(files: List<VirtualFile>, source: SnapshotSource): Snapshot {
        val outdated = synchronized(lock) {
            if (dirtyFiles.isEmpty()) currentSnapshotLocked(files, source)?.let { return it }
            files.filter { file ->
                val contribution = contributions[file]
                contribution == null || file in dirtyFiles || contribution.file?.isValid == false
            }
        }

        val rebuilt = LinkedHashMap<VirtualFile, FileContribution>()
        try {
            for (file in outdated) {
                ProgressManager.checkCanceled()
                rebuilt[file] = buildFileContribution(file)
            }
        } finally {
            // Keep what a cancelled build finished; the remaining files stay outdated.
            synchronized(lock) {
                // Manifests decide which packages are copies.
                if (rebuilt.keys.any { it.name in BloodPackages.MANIFESTS }) declarationsChanged = true
                for ((file, contribution) in rebuilt) {
                    if (contributions[file]?.declaresSameAs(contribution) == true) continue
                    contributions[file] = contribution
                    declarationsChanged = true
                }
                dirtyFiles.removeAll(rebuilt.keys)
                totalFileContributionBuilds += rebuilt.size
            }
        }

        val snapshot = synchronized(lock) {
            val inventory = files.toHashSet()
            // Dirty markers for files outside the current inventory can be discarded.
            dirtyFiles.retainAll(inventory)
            contributions.keys.removeIf { !it.isValid }

            totalSnapshotRebuilds++
            lastRebuiltFiles = rebuilt.keys.map { it.path }
            if (!declarationsChanged) {
                currentSnapshotLocked(files, source)?.let { current ->
                    return@synchronized current.afterBodyEdit().also { cachedSnapshot = it }
                }
            }

            val byQualified = HashMap<String, MutableList<BloodTopLevelDecl>>()
            val byName = HashMap<String, MutableList<BloodTopLevelDecl>>()
            val byFile = LinkedHashMap<VirtualFile, List<BloodTopLevelDecl>>()
            val psiFiles = ArrayList<BloodFile>(files.size)
            for (file in files) {
                val contribution = contributions[file] ?: continue
                contribution.file?.let { psiFiles.add(it) }
                if (contribution.declarations.isEmpty()) continue
                byFile[file] = contribution.declarations
                for (decl in contribution.declarations) {
                    byQualified.getOrPut(decl.qualifiedName) { ArrayList() }.add(decl)
                    byName.getOrPut(decl.name) { ArrayList() }.add(decl)
                }
            }
            cachedInventory = files
            declarationsChanged = false
            Snapshot(byQualified, byName, byFile, source, psiFiles).also { cachedSnapshot = it }
        }
        notifyDuplicateHook(snapshot)
        return snapshot
    }

    private fun currentSnapshotLocked(files: List<VirtualFile>, source: SnapshotSource): Snapshot? =
        cachedSnapshot?.takeIf { it.source == source && cachedInventory === files }

    private fun buildFileContribution(virtualFile: VirtualFile): FileContribution {
        val psiFile = PsiManager.getInstance(project).findFile(virtualFile) as? BloodFile
        return FileContribution(psiFile, psiFile?.let { BloodFileModel.get(it).topLevel }.orEmpty())
    }

    private fun notifyDuplicateHook(snapshot: Snapshot) {
        val hook = synchronized(lock) { duplicateHook } ?: return
        val groups = snapshot.duplicateGroups()
        val signature = duplicateSignature(groups)
        synchronized(lock) {
            if (duplicateHook !== hook || signature == lastDuplicateSignature) return
            lastDuplicateSignature = signature
        }
        hook.onDuplicates(groups)
    }

    private fun duplicateSignature(groups: List<DuplicateDeclarationGroup>): String =
        groups.joinToString("|") { group ->
            "${group.qualifiedName}:${group.kind}:${group.visibility}:${group.filePaths.joinToString(",")}"
        }

    private fun invalidateSnapshotWrapperLocked() {
        cachedSnapshot = null
        cachedInventory = null
    }

    // ---------------------------------------------------------------------
    // Root tracking
    // ---------------------------------------------------------------------

    private fun checkRootTracker() {
        val current = ProjectRootModificationTracker.getInstance(project).modificationCount
        synchronized(lock) {
            if (current == rootTrackerSnapshot) return
            rootTrackerSnapshot = current
            contentRootPathsSnapshot = contentRootPaths()
            resetAllCachesLocked()
        }
    }

    private fun contentRootPaths(): List<String> =
        ProjectRootManager.getInstance(project).contentRoots.map { it.path.trimEnd('/') }

    private fun resetAllCachesLocked() {
        contributions.clear()
        dirtyFiles.clear()
        smartInventory = null
        smartInventoryDirty = true
        fallbackInventory = null
        fallbackInventoryDirty = true
        invalidateSnapshotWrapperLocked()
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
            rootTrackerSnapshot = ProjectRootModificationTracker.getInstance(project).modificationCount
            contentRootPathsSnapshot = contentRootPaths()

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
            initialized = true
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
        val file = event.file
        when (event) {
            is VFileContentChangeEvent -> if (BloodWorkspaceFiles.isBloodFile(event.file)) dirtyFiles.add(event.file)

            is VFileCreateEvent -> {
                if (!isWorkspacePathLocked(event.path, event.isDirectory)) return
                if (event.isDirectory || file == null) {
                    markStructuralChangeLocked()
                } else {
                    val eligible = BloodWorkspaceFiles.isEligibleProjectFile(file, ProjectFileIndex.getInstance(project))
                    updateInventoryLocked { inventory ->
                        val others = inventory.filterNot { it.path == file.path }
                        if (eligible) (others + file).sortedBy { it.path } else others
                    }
                }
            }

            is VFileDeleteEvent -> {
                if (!isWorkspacePathLocked(event.path, event.file.isDirectory)) return
                removeContributionsUnderPathLocked(event.path)
                updateInventoryLocked { inventory -> inventory.filterNot { isUnderPath(it.path, event.path) } }
            }

            is VFileMoveEvent -> relocateLocked(event.oldPath, event.newPath, event.file.isDirectory)

            is VFilePropertyChangeEvent ->
                if (event.isRename) relocateLocked(event.oldPath, event.newPath, event.file.isDirectory)

            is VFileCopyEvent ->
                if (isWorkspacePathLocked(event.path, event.file.isDirectory)) markStructuralChangeLocked()
        }
    }

    /** A move or rename can enter or leave the workspace, so either end being in it matters. */
    private fun relocateLocked(oldPath: String, newPath: String, isDirectory: Boolean) {
        if (!isWorkspacePathLocked(oldPath, isDirectory) && !isWorkspacePathLocked(newPath, isDirectory)) return
        // The event arrives after the change: contribution keys already report the new path.
        removeContributionsUnderPathLocked(newPath)
        markStructuralChangeLocked()
    }

    private fun markStructuralChangeLocked() {
        workspaceMutationCounter++
        smartInventoryDirty = true
        fallbackInventoryDirty = true
        activeScanId = null
        invalidateSnapshotWrapperLocked()
    }

    /** Applies a single-file change to the fallback inventory without a rescan. */
    private fun updateInventoryLocked(update: (List<VirtualFile>) -> List<VirtualFile>) {
        val inventory = fallbackInventory.takeIf { !fallbackInventoryDirty }
        markStructuralChangeLocked()
        if (inventory != null) {
            fallbackInventory = update(inventory)
            fallbackInventoryDirty = false
        }
    }

    /** Whether [path] can hold workspace sources: a Blood file or a directory in project content. */
    private fun isWorkspacePathLocked(path: String, isDirectory: Boolean): Boolean =
        (isDirectory || path.endsWith(".${BloodWorkspaceFiles.BLOOD_EXTENSION}", ignoreCase = true)) &&
            contentRootPathsSnapshot.any { isUnderPath(path, it) && !BloodWorkspaceFiles.isStorePath(path, it) }

    private fun isUnderPath(path: String, ancestor: String): Boolean =
        path == ancestor || path.startsWith("$ancestor/")

    private fun removeContributionsUnderPathLocked(path: String) {
        contributions.keys.removeIf { isUnderPath(it.path, path) }
        dirtyFiles.removeIf { isUnderPath(it.path, path) }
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
