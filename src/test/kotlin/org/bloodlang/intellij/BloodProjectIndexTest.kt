// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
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

    fun testWorkspaceProviderFindsSourcesInAnyDirectoryButTheStore() {
        val sources = listOf("src/main", "build/b", "generated/g", "out/o", "target/t")
            .map { addBlood("$it.blood", "fn f() -> u64 { 0 }\n").virtualFile.path }
        addBlood(".blood/store.blood", "fn inStore() -> u64 { 3 }\n")
        myFixture.addFileToProject("src/readme.txt", "not blood\n")

        val found = ReadAction.computeBlocking<List<VirtualFile>, RuntimeException> {
            VfsWorkspaceFileProvider().collectBloodFiles(project)
        }
        assertEquals(sources.sorted(), found.map { it.path })
    }

    /** A workspace that lists `pkg/motion`, with a second copy of that package in [copy]. */
    private fun addCopiedPackage(copy: String, members: String = "\"pkg/*\", \"src\"") {
        myFixture.addFileToProject("workspace.blood", "Workspace { members: [$members] }\n")
        for (root in listOf("pkg/motion", copy)) {
            myFixture.addFileToProject("$root/package.blood", "Package { name: \"motion\" }\n")
            addBlood("$root/ease.blood", "namespace motion\npub struct Curve { k: f32 }\nimpl Curve { fn at(c: Curve) -> f32 { c.k } }\npub fn ease(x: f32) -> f32 { x }\n")
        }
        myFixture.addFileToProject("src/package.blood", "Package { name: \"film\" }\n")
    }

    private fun targetOf(file: BloodFile, name: String): String? =
        file.findReferenceAt(file.text.lastIndexOf(name))?.resolve()?.containingFile?.virtualFile?.path

    private val useOfMotion = "namespace film\npub fn main(c: motion.Curve) { let a = motion.ease(1.0); let b = c.at() }\n"

    fun testCodeSeesTheListedPackageAndNotItsCopy() {
        for (copy in listOf("vendor/motion", ".toolchain/blood-0.0.23/pkg/motion")) {
            addCopiedPackage(copy)
            val film = addBlood("src/film.blood", useOfMotion)
            for (name in listOf("Curve", "ease", "at")) assertEquals("$copy: $name", "/src/pkg/motion/ease.blood", targetOf(film, name))
            assertFalse(snapshot()!!.isInPackageCopy(film))
            WriteCommandAction.runWriteCommandAction(project) {
                for (path in listOf("workspace.blood", "pkg", "src", copy.substringBefore('/'))) myFixture.findFileInTempDir(path).delete(this)
            }
        }
    }

    fun testCodeInACopySeesTheCopies() {
        addCopiedPackage("vendor/motion")
        for (root in listOf("pkg/ui", "vendor/ui")) myFixture.addFileToProject("$root/package.blood", "Package { name: \"ui\" }\n")
        val copy = addBlood("vendor/ui/a.blood", useOfMotion.replace("film", "ui"))
        for (name in listOf("Curve", "ease", "at")) assertEquals(name, "/src/vendor/motion/ease.blood", targetOf(copy, name))
        assertTrue(snapshot()!!.isInPackageCopy(copy))
    }

    /** Neither package is the workspace's own, so nothing tells which one is meant. */
    fun testUnlistedPackagesOfOneNameStayAmbiguous() {
        addCopiedPackage("vendor/motion", members = "\"src\"")
        assertNull(targetOf(addBlood("src/film.blood", useOfMotion), "ease"))
    }

    fun testUnlistedPackageWithoutTwinIsVisible() {
        addCopiedPackage("vendor/motion")
        myFixture.addFileToProject("extra/package.blood", "Package { name: \"extra\" }\n")
        addBlood("extra/e.blood", "namespace extra\npub fn more() {}\n")
        val film = addBlood("src/film.blood", "namespace film\npub fn main() { extra.more() }\n")
        assertEquals("/src/extra/e.blood", targetOf(film, "more"))
    }

    fun testEditedMembersDecideAgain() {
        addCopiedPackage("vendor/motion", members = "\"src\"")
        val film = addBlood("src/film.blood", useOfMotion)
        assertNull(targetOf(film, "ease"))
        val workspace = myFixture.findFileInTempDir("workspace.blood")
        val document = FileDocumentManager.getInstance().getDocument(workspace)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText("Workspace { members: [\"src\", \"vendor/motion\"] }\n")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        assertEquals("/src/vendor/motion/ease.blood", targetOf(film, "ease"))
    }

    private fun declared(name: String): Boolean = snapshot()!!.byName.containsKey(name)

    fun testSmartAndDumbModeCoverTheSameFiles() {
        addBlood("build/a.blood", "fn in_build() -> u64 { 1 }\n")
        addBlood(".blood/s.blood", "fn in_store() -> u64 { 1 }\n")
        for (dumb in listOf(false, true)) {
            index.resetTestOverrides()
            index.setWorkspaceFileProviderForTests(
                TestWorkspaceProvider({ VfsWorkspaceFileProvider().collectBloodFiles(project) }),
            )
            index.setDumbModeForTests(dumb)
            assertTrue("dumb=$dumb", declared("in_build"))
            assertFalse("dumb=$dumb", declared("in_store"))
        }
    }

    fun testExcludedDirectoryIsNotCovered() {
        val excluded = addBlood("skipped/a.blood", "fn skipped() -> u64 { 1 }\n").virtualFile.parent
        PsiTestUtil.addExcludedRoot(module, excluded)
        try {
            assertFalse(declared("skipped"))
            assertTrue(
                ReadAction.computeBlocking<List<VirtualFile>, RuntimeException> {
                    VfsWorkspaceFileProvider().collectBloodFiles(project)
                }.isEmpty(),
            )
        } finally {
            PsiTestUtil.removeExcludedRoot(module, excluded)
        }
    }

    fun testFileCreatedInGeneratedDirectoryAfterTheFirstSnapshotIsSeen() {
        addBlood("m.blood", "fn m() -> u64 { 1 }\n")
        assertTrue(declared("m"))
        val created = addBlood("generated/b.blood", "fn generated_b() -> u64 { 1 }\n").virtualFile
        assertTrue(declared("generated_b"))
        WriteAction.runAndWait<Exception> { created.delete(this) }
        assertFalse(declared("generated_b"))
    }

    fun testFileMovedOutOfTheContentRootIsForgotten() {
        val file = addBlood("sub/d.blood", "fn moved_d() -> u64 { 1 }\n").virtualFile
        assertTrue(declared("moved_d"))
        val sub = file.parent
        val outside = WriteAction.computeAndWait<VirtualFile, Exception> {
            sub.parent.parent.createChildDirectory(this, "outside_content")
        }
        try {
            WriteAction.runAndWait<Exception> { file.move(this, outside) }
            assertFalse(declared("moved_d"))
            WriteAction.runAndWait<Exception> { file.move(this, sub) }
            assertTrue(declared("moved_d"))
        } finally {
            WriteAction.runAndWait<Exception> { outside.delete(this) }
        }
    }

    fun testCancelledRebuildIsRetried() {
        val file = addBlood("e.blood", "fn old_e() -> u64 { 1 }\n")
        assertTrue(declared("old_e"))
        appendTo(file, "fn new_e() -> u64 { 1 }\n")
        val indicator = EmptyProgressIndicator()
        try {
            ProgressManager.getInstance().runProcess({
                indicator.cancel()
                snapshot()
            }, indicator)
            fail("Expected the rebuild to be cancelled")
        } catch (_: ProcessCanceledException) {
        }
        assertTrue(declared("new_e"))
    }

    fun testBodyEditKeepsDeclarationsButYieldsANewSnapshot() {
        val file = addBlood("f.blood", "fn f() -> u64 { 1 }")
        val before = snapshot()!!
        val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(file.text.indexOf('1'), file.text.indexOf('1') + 1, "2")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        val after = snapshot()!!
        assertNotSame(before, after)
        assertSame(before.byQualifiedName, after.byQualifiedName)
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
