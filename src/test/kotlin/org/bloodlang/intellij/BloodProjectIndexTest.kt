package org.bloodlang.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import org.bloodlang.intellij.index.BloodIndexFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.index.VfsWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests for the incremental project declaration snapshot, index-independent
 * workspace fallback and cache invalidation.
 */
class BloodProjectIndexTest : BloodLightTestCase() {

    private val index: BloodProjectIndex get() = BloodProjectIndex.getInstance(project)

    override fun setUp() {
        super.setUp()
        // Ensure each test starts from a clean service state.
        index.resetTestOverrides()
    }

    override fun tearDown() {
        try {
            index.resetTestOverrides()
        } finally {
            super.tearDown()
        }
    }

    private fun addBlood(path: String, code: String): BloodFile =
        myFixture.addFileToProject(path, code) as BloodFile

    private fun snapshot(): BloodProjectIndex.Snapshot? =
        ReadAction.compute<BloodProjectIndex.Snapshot?, RuntimeException> { index.snapshot() }

    private fun appendTo(file: BloodFile, text: String) {
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
        assertNotNull("Expected a document for ${file.name}", document)
        WriteCommandAction.runWriteCommandAction(project) {
            document!!.insertString(document.textLength, text)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }

    private class TestWorkspaceProvider(
        private val files: () -> List<VirtualFile>,
        override val isSynchronousSafe: Boolean = true,
    ) : BloodWorkspaceFileProvider {
        val collectCount = AtomicInteger(0)
        override fun collectBloodFiles(project: Project): List<VirtualFile> {
            collectCount.incrementAndGet()
            return files()
        }
    }

    // ------------------------------------------------------------------
    // Incremental invalidation
    // ------------------------------------------------------------------

    fun testEditingOneFileRebuildsOnlyThatFilesContribution() {
        val fileA = addBlood("a.blood", "namespace shop\nfn a() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn b() -> u64 { 2 }\n")
        index.setIndexFileProviderForTests(BloodIndexFileProvider { listOf(fileA.virtualFile, fileB.virtualFile) })
        index.setWorkspaceFileProviderForTests(TestWorkspaceProvider({ listOf(fileA.virtualFile, fileB.virtualFile) }))

        val first = snapshot()!!
        val statsAfterFirst = index.cacheStats()
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, first.source)
        assertEquals(2, statsAfterFirst.fileContributionBuilds)
        assertTrue(first.byName.containsKey("a"))
        assertTrue(first.byName.containsKey("b"))

        val modelABefore = ReadAction.compute<BloodFileModel, RuntimeException> { BloodFileModel.get(fileA) }
        val aDeclBefore = first.byQualifiedName["shop.a"]!!.single()

        appendTo(fileB, "\nfn b2() -> u64 { 3 }\n")
        val second = snapshot()!!
        val statsAfterEdit = index.cacheStats()

        assertTrue(second.byName.containsKey("b2"))
        assertEquals("Only the edited file may be rebuilt", 3, statsAfterEdit.fileContributionBuilds)
        assertEquals(1, statsAfterEdit.lastRebuiltFiles.size)
        assertTrue(statsAfterEdit.lastRebuiltFiles.single().endsWith("b.blood"))
        assertFalse(statsAfterEdit.lastRebuiltFiles.any { it.endsWith("a.blood") })

        // Unchanged file's model and declaration PSI element are reused.
        val modelAAfter = ReadAction.compute<BloodFileModel, RuntimeException> { BloodFileModel.get(fileA) }
        assertSame("Per-file model for unchanged file must stay cached", modelABefore, modelAAfter)
        val aDeclAfter = second.byQualifiedName["shop.a"]!!.single()
        assertSame("Unchanged declaration contribution must be reused", aDeclBefore.element, aDeclAfter.element)

        // A repeated snapshot without edits is served from cache with no work.
        val third = snapshot()!!
        assertSame(second, third)
        assertEquals(statsAfterEdit.snapshotRebuilds, index.cacheStats().snapshotRebuilds)
        assertEquals(statsAfterEdit.fileContributionBuilds, index.cacheStats().fileContributionBuilds)
    }

    fun testVfsCreateAndDeleteUpdateTheSnapshotIncrementally() {
        val fileA = addBlood("a.blood", "namespace ws\nfn a() -> u64 { 1 }\n")
        val files = mutableListOf(fileA.virtualFile)
        index.setIndexFileProviderForTests(BloodIndexFileProvider { files.toList() })
        index.setWorkspaceFileProviderForTests(TestWorkspaceProvider({ files.toList() }))

        val first = snapshot()!!
        assertTrue(first.byName.containsKey("a"))
        assertEquals(1, index.cacheStats().fileContributionBuilds)

        // Create another Blood file; VFS create event must make the inventory
        // refresh and build only the new file's contribution.
        val fileB = addBlood("b.blood", "namespace ws\nfn b() -> u64 { 2 }\n")
        files.add(fileB.virtualFile)
        val second = snapshot()!!
        assertTrue("Created file declaration must be visible", second.byName.containsKey("b"))
        val statsAfterCreate = index.cacheStats()
        assertEquals(2, statsAfterCreate.fileContributionBuilds)
        assertEquals(1, statsAfterCreate.lastRebuiltFiles.size)
        assertTrue(statsAfterCreate.lastRebuiltFiles.single().endsWith("b.blood"))

        // Delete the file through VFS; stale declarations must disappear.
        files.remove(fileB.virtualFile)
        WriteCommandAction.runWriteCommandAction(project) {
            fileB.virtualFile.delete(this)
        }
        val third = snapshot()!!
        assertFalse("Deleted file declaration must be removed", third.byName.containsKey("b"))
        assertFalse(third.byQualifiedName.containsKey("ws.b"))
        assertTrue(third.byName.containsKey("a"))
        assertEquals("Deleting a file should not rebuild surviving files", 2, index.cacheStats().fileContributionBuilds)
    }

    // ------------------------------------------------------------------
    // Index-independent workspace discovery
    // ------------------------------------------------------------------

    fun testVfsWorkspaceProviderFindsBloodSourcesAndSkipsStoreBuildAndGeneratedDirectories() {
        val keptMain = addBlood("src/main.blood", "fn main() -> u64 { 0 }\n")
        val keptUtil = addBlood("pkg/nested/util.blood", "fn util() -> u64 { 1 }\n")
        addBlood("build/generated.blood", "fn inBuild() -> u64 { 2 }\n")
        addBlood(".blood/store.blood", "fn inStore() -> u64 { 3 }\n")
        addBlood("generated/code.blood", "fn inGenerated() -> u64 { 4 }\n")
        addBlood("generated-sources/gs.blood", "fn inGeneratedSources() -> u64 { 5 }\n")
        addBlood("out/out.blood", "fn inOut() -> u64 { 6 }\n")
        addBlood("target/target.blood", "fn inTarget() -> u64 { 7 }\n")
        myFixture.addFileToProject("src/readme.txt", "not blood\n")

        val found = ReadAction.compute<List<VirtualFile>, RuntimeException> {
            VfsWorkspaceFileProvider().collectBloodFiles(project)
        }
        assertEquals(
            listOf(keptMain.virtualFile.path, keptUtil.virtualFile.path).sorted(),
            found.map { it.path },
        )
    }

    fun testFallbackProviderIsUsedInDumbModeAndSwitchBackReusesDeclarationData() {
        val fileA = addBlood("a.blood", "namespace shop\nfn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val workspace = TestWorkspaceProvider({ listOf(fileA.virtualFile, fileB.virtualFile) })
        val indexCalls = AtomicInteger(0)
        index.setWorkspaceFileProviderForTests(workspace)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            error("Index provider must not be consulted while dumb")
        })
        index.setDumbModeForTests(true)

        val dumbSnapshot = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, dumbSnapshot.source)
        assertEquals(1, workspace.collectCount.get())
        assertTrue("Cross-file declaration must be visible in dumb mode", dumbSnapshot.byName.containsKey("add"))
        assertEquals(0, indexCalls.get())
        val dumbDecl = dumbSnapshot.byQualifiedName["shop.add"]!!.single()

        // Repeated resolutions use the cached workspace snapshot; no rescan.
        assertSame(dumbSnapshot, snapshot())
        assertEquals(1, workspace.collectCount.get())

        // Transition to smart mode: index file list is consulted, but the
        // declaration data (same PSI contribution) is reused.
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            listOf(fileA.virtualFile, fileB.virtualFile)
        })
        index.setDumbModeForTests(false)
        val smartSnapshot = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, smartSnapshot.source)
        assertEquals(1, indexCalls.get())
        val smartDecl = smartSnapshot.byQualifiedName["shop.add"]!!.single()
        assertSame("Dumb and smart snapshots must share declaration data", dumbDecl.element, smartDecl.element)
        assertEquals(dumbSnapshot.byQualifiedName.keys, smartSnapshot.byQualifiedName.keys)
    }

    fun testIndexNotReadyExceptionFallsBackWithoutPoisoningCache() {
        val fileA = addBlood("a.blood", "namespace shop\nfn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val fallback = TestWorkspaceProvider({ listOf(fileA.virtualFile, fileB.virtualFile) })
        val attempts = AtomicInteger(0)
        index.setWorkspaceFileProviderForTests(fallback)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) throw IndexNotReadyException.create()
            listOf(fileA.virtualFile, fileB.virtualFile)
        })

        val first = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, first.source)
        assertEquals(1, index.cacheStats().indexNotReadyFallbacks)
        assertEquals(1, fallback.collectCount.get())
        assertTrue("Fallback snapshot must still contain cross-file declarations", first.byName.containsKey("add"))

        val second = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, second.source)
        assertEquals(2, attempts.get())
        assertEquals(1, fallback.collectCount.get())
        assertTrue(second.byName.containsKey("add"))

        // Successful index inventory is now cached; no extra provider call.
        snapshot()
        assertEquals(2, attempts.get())
    }

    fun testUnsafeWorkspaceScanIsDeferredFromEdtToBackground() {
        val fileA = addBlood("a.blood", "namespace ws\nfn a() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace ws\nfn b() -> u64 { 2 }\n")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val provider = object : BloodWorkspaceFileProvider {
            override val isSynchronousSafe: Boolean = false
            override fun collectBloodFiles(project: Project): List<VirtualFile> {
                calls.incrementAndGet()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return listOf(fileA.virtualFile, fileB.virtualFile)
            }
        }
        index.setWorkspaceFileProviderForTests(provider)
        index.setDumbModeForTests(true)
        assertTrue("Test is expected to run on the EDT", ApplicationManager.getApplication().isDispatchThread)

        val startNanos = System.nanoTime()
        val first = snapshot()
        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000
        assertNull("Initial fallback snapshot is unavailable until the background scan completes", first)
        assertTrue("Calling snapshot on the EDT must not block on a VFS scan (took ${elapsedMillis}ms)", elapsedMillis < 1_500)

        assertTrue("Background workspace scan must start", started.await(10, TimeUnit.SECONDS))
        release.countDown()
        PlatformTestUtil.waitWithEventsDispatching(
            "Background fallback scan completes",
            { index.cacheStats().fallbackInventoryCached },
            10_000,
        )

        val second = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, second.source)
        assertTrue(second.byName.containsKey("a"))
        assertTrue(second.byName.containsKey("b"))
        assertEquals("Background scan should run once", 1, calls.get())
    }
}
