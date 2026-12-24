// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.DumbModeTestUtils
import org.bloodlang.intellij.index.BloodIndexFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dumb-mode / index-not-ready focused tests.
 *
 * Most tests inject both file providers and simulate dumb mode with
 * [BloodProjectIndex.setDumbModeForTests] so that they exercise the complete
 * fallback and transition logic without depending on real index scheduling.
 */
class BloodDumbModeProjectIndexTest : BloodLightTestCase() {

    private val index: BloodProjectIndex get() = BloodProjectIndex.getInstance(project)

    override fun setUp() {
        super.setUp()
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

    private class Provider(
        private val files: () -> List<VirtualFile>,
    ) : BloodWorkspaceFileProvider {
        val calls = AtomicInteger(0)
        override val isSynchronousSafe: Boolean = true
        override fun collectBloodFiles(project: Project): List<VirtualFile> {
            calls.incrementAndGet()
            return files()
        }
    }

    fun testDumbModeUsesFallbackSnapshotWithCrossFileDeclarations() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 {\n    add()\n}\n")
        val provider = Provider { listOf(fileA.virtualFile, fileB.virtualFile) }
        val indexCalls = AtomicInteger(0)
        index.setWorkspaceFileProviderForTests(provider)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            throw IndexNotReadyException.create()
        })
        index.setDumbModeForTests(true)

        val snap = snapshot()
        assertNotNull("Fallback snapshot must be available in dumb mode", snap)
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, snap!!.source)
        assertEquals(1, provider.calls.get())
        assertEquals("Index provider must not be consulted in dumb mode", 0, indexCalls.get())
        assertTrue(snap.byQualifiedName.containsKey("shop.add"))
        assertTrue(snap.byName.containsKey("run"))
        // Both files are present, not just the current file.
        assertEquals(setOf("a.blood", "b.blood"), snap.declarations.map { it.file.name }.toSet())
    }

    fun testSmartModeUsesTheIndexOnce() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val indexCalls = AtomicInteger(0)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            listOf(fileA.virtualFile, fileB.virtualFile)
        })

        val snap = snapshot()!!
        assertSame(snap, snapshot())
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, snap.source)
        assertEquals(1, indexCalls.get())
        assertTrue(snap.byQualifiedName.containsKey("shop.add"))
    }

    /** The IDE index can lose a file that was moved away and back while the IDE was closed. */
    fun testFileMissingFromTheIndexIsAddedByTheWorkspaceWalk() {
        addBlood("package.blood", "Package { name: \"shop\" }\n")
        val fileA = addBlood("a.blood", "namespace shop\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\npub fn clash() -> u64 { 2 }\n")
        val provider = Provider { listOf(fileA.virtualFile, fileB.virtualFile) }
        index.setWorkspaceFileProviderForTests(provider)
        index.setIndexFileProviderForTests(BloodIndexFileProvider { listOf(fileA.virtualFile) })

        assertEquals("The index answers first", listOf(fileA), snapshot()!!.files)
        PlatformTestUtil.waitWithEventsDispatching("The walk must add the missing file", { snapshot()!!.files.size == 2 }, 10)

        val repaired = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, repaired.source)
        assertEquals(listOf("shop.clash"), repaired.duplicateGroups().map { it.qualifiedName })
        assertEquals("One walk is enough", 1, provider.calls.get())
    }

    fun testIndexNotReadyFailureRetriesIndexAndNeverPoisonsSnapshot() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val provider = Provider { listOf(fileA.virtualFile, fileB.virtualFile) }
        val attempts = AtomicInteger(0)
        index.setWorkspaceFileProviderForTests(provider)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            if (attempts.incrementAndGet() == 1) throw IndexNotReadyException.create()
            listOf(fileA.virtualFile, fileB.virtualFile)
        })

        val fallbackSnapshot = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, fallbackSnapshot.source)
        assertEquals(1, index.cacheStats().indexNotReadyFallbacks)
        assertTrue(fallbackSnapshot.byName.containsKey("add"))

        val indexedSnapshot = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, indexedSnapshot.source)
        assertEquals(2, attempts.get())
        assertEquals(fallbackSnapshot.byQualifiedName.keys, indexedSnapshot.byQualifiedName.keys)

        snapshot()
        assertEquals("Successful index inventory must be cached", 2, attempts.get())
    }

    fun testDumbToSmartTransitionRefreshesSourceAndKeepsDeclarationData() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val provider = Provider { listOf(fileA.virtualFile, fileB.virtualFile) }
        val indexCalls = AtomicInteger(0)
        index.setWorkspaceFileProviderForTests(provider)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            listOf(fileA.virtualFile, fileB.virtualFile)
        })
        index.setDumbModeForTests(true)
        val dumb = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, dumb.source)
        assertEquals(0, indexCalls.get())
        val dumbDecl = dumb.byQualifiedName["shop.add"]!!.single()

        index.setDumbModeForTests(false)
        val smart = snapshot()!!
        assertEquals(BloodProjectIndex.SnapshotSource.INDEX, smart.source)
        assertEquals(1, indexCalls.get())
        val smartDecl = smart.byQualifiedName["shop.add"]!!.single()
        assertSame(dumbDecl.element, smartDecl.element)
    }

    fun testRealDumbModeTaskSelectsWorkspaceFallback() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace shop\nfn run() -> u64 { add() }\n")
        val provider = Provider { listOf(fileA.virtualFile, fileB.virtualFile) }
        index.setWorkspaceFileProviderForTests(provider)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            throw IndexNotReadyException.create()
        })

        val token = DumbModeTestUtils.startEternalDumbModeTask(project)
        try {
            assertTrue(DumbService.getInstance(project).isDumb)
            val snap = snapshot()!!
            assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, snap.source)
            assertTrue(snap.byQualifiedName.containsKey("shop.add"))
            assertEquals(setOf("a.blood", "b.blood"), snap.declarations.map { it.file.name }.toSet())
        } finally {
            index.resetTestOverrides()
            DumbModeTestUtils.endEternalDumbModeTask(token)
        }
    }
}
