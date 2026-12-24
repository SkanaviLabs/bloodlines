// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.index.BloodCandidateSelection
import org.bloodlang.intellij.index.BloodDeclarationDiagnostics
import org.bloodlang.intellij.index.BloodDeclarationSelector
import org.bloodlang.intellij.index.BloodDeclarationVisibility
import org.bloodlang.intellij.index.BloodDuplicateDeclarationHook
import org.bloodlang.intellij.index.BloodSelectionMode
import org.bloodlang.intellij.index.BloodSelectionReason
import org.bloodlang.intellij.index.DuplicateDeclarationGroup
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.resolve.BloodTopLevelDecl
import java.util.concurrent.atomic.AtomicReference

/**
 * Conservative ambiguity handling and duplicate diagnostics model.
 */
class BloodAmbiguityTest : BloodLightTestCase() {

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

    private fun snapshot(): BloodProjectIndex.Snapshot =
        ReadAction.compute<BloodProjectIndex.Snapshot, RuntimeException> { index.snapshot() }!!

    private fun candidates(qualifiedName: String): List<BloodTopLevelDecl> =
        snapshot().byQualifiedName[qualifiedName] ?: emptyList()

    private fun assertSelection(
        selection: BloodCandidateSelection,
        expected: BloodSelectionReason,
        selectedFile: BloodFile?,
    ) {
        assertEquals("selection reason", expected, selection.reason)
        if (selectedFile == null) {
            assertNull("expected unresolved selection: ${selection.explanation()}", selection.selected)
        } else {
            assertNotNull("expected resolution: ${selection.explanation()}", selection.selected)
            assertSame("selected declaration file", selectedFile, selection.selected!!.file)
        }
    }

    // ------------------------------------------------------------------
    // Duplicate declaration groups / diagnostics model
    // ------------------------------------------------------------------

    fun testDuplicatePublicDeclarationsAreGroupedWithKindVisibilityAndFiles() {
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")

        val snap = snapshot()
        val groups = BloodDeclarationDiagnostics.findDuplicateGroups(snap.byQualifiedName)
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals("dup.clash", group.qualifiedName)
        assertEquals(T.FN_DECL, group.kind)
        assertEquals(BloodDeclarationVisibility.PUBLIC, group.visibility)
        assertTrue(group.isPublic)
        assertEquals(listOf("a.blood", "b.blood"), group.files)
        assertEquals(2, group.filePaths.size)
        assertEquals(2, group.count)
        assertEquals(setOf(fileA, fileB), group.declarations.map { it.file }.toSet())
        // Exposed on both the service and snapshot convenience APIs.
        assertEquals(groups, index.duplicateGroups())
        assertEquals(groups, snap.duplicateGroups())
    }

    fun testDuplicateGroupsIgnoreVisibilityAndKindAndExposeAnnotations() {
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
        addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\npriv fn hidden() -> u64 { 2 }\n")
        addBlood("b.blood", "namespace dup\npub struct clash { x: u64 }\npub fn hidden() -> u64 { 3 }\n")
        addBlood("c.blood", "namespace dup\npriv fn hidden() -> u64 { 4 }\n")

        val groups = index.duplicateGroups()
        assertEquals(listOf("dup.clash", "dup.hidden"), groups.map { it.qualifiedName })
        val (clash, hidden) = groups

        // A package declares a name once, so a function and a struct of one name conflict.
        assertEquals(listOf("a.blood", "b.blood"), clash.files)
        assertNull("kinds differ", clash.kind)
        assertEquals(BloodDeclarationVisibility.PUBLIC, clash.visibility)

        // So do a private and a public declaration.
        assertEquals(listOf("a.blood", "b.blood", "c.blood"), hidden.files)
        assertEquals(T.FN_DECL, hidden.kind)
        assertNull("visibilities differ", hidden.visibility)

        val annotations = BloodDeclarationDiagnostics.annotations(groups)
        assertEquals(5, annotations.size)
        assertEquals("Duplicate public declaration `dup.clash` in a.blood, b.blood", annotations.first().message)
        assertEquals("Duplicate fn declaration `dup.hidden` in a.blood, b.blood, c.blood", annotations.last().message)
        assertTrue(annotations.all { it.element === it.declaration.element })
    }

    fun testDuplicateDiagnosticHookReceivesGroupsWhenSnapshotUpdates() {
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
        addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        val received = AtomicReference<List<DuplicateDeclarationGroup>>(emptyList())
        index.setDuplicateDeclarationHook(BloodDuplicateDeclarationHook { groups -> received.set(groups) })

        snapshot()
        val groups = received.get()
        assertEquals(1, groups.size)
        assertEquals("dup.clash", groups.single().qualifiedName)
        assertEquals(listOf("a.blood", "b.blood"), groups.single().files)
    }

    // ------------------------------------------------------------------
    // Deterministic legal resolution
    // ------------------------------------------------------------------

    fun testAmbiguousPublicCrossFileLookupIsUnresolvedWithDiagnosticReason() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        val ref = addBlood("ref.blood", "namespace dup\nfn run() -> u64 { clash() }\n")

        val list = candidates("dup.clash")
        assertEquals(2, list.size)
        val selection = BloodDeclarationSelector.selectSameNamespace(list, ref)
        assertSelection(selection, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES, null)
        assertEquals(list.size, selection.candidates.size)
        assertTrue(selection.explanation().contains("duplicated across files"))
        // Candidate ordering is deterministic by path/offset.
        assertEquals(listOf(fileA, fileB), selection.candidates.map { it.file })
    }

    fun testSameFileDeclarationWinsDeterministicallyOverCrossFileDuplicate() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        val ref = addBlood("ref.blood", "namespace dup\npub fn clash() -> u64 { 3 }\nfn run() -> u64 { clash() }\n")

        val list = candidates("dup.clash")
        assertEquals(3, list.size)
        val selection = BloodDeclarationSelector.selectSameNamespace(list, ref)
        assertSelection(selection, BloodSelectionReason.SAME_FILE_UNIQUE, ref)
        assertTrue(list.map { it.file }.containsAll(listOf(fileA, fileB, ref)))
    }

    fun testQualifiedLookupSelectsSameFileAmongPublicDuplicates() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        val ref = addBlood("ref.blood", "namespace dup\nfn run() -> u64 { 0 }\n")

        val list = candidates("dup.clash")
        // From an unrelated file, duplicate public qualified names stay unresolved.
        assertSelection(
            BloodDeclarationSelector.selectQualified(list, ref),
            BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES,
            null,
        )
        // From a file declaring one of the duplicates, that same-file target is deterministic.
        assertSelection(
            BloodDeclarationSelector.selectQualified(list, fileA),
            BloodSelectionReason.SAME_FILE_AMONG_PUBLIC_DUPLICATES,
            fileA,
        )
        assertSelection(
            BloodDeclarationSelector.selectQualified(list, fileB),
            BloodSelectionReason.SAME_FILE_AMONG_PUBLIC_DUPLICATES,
            fileB,
        )
    }

    fun testUniquePublicQualifiedDeclarationResolves() {
        val fileA = addBlood("a.blood", "namespace shop\npub fn add() -> u64 { 1 }\n")
        val ref = addBlood("ref.blood", "namespace other\nfn run() -> u64 { 0 }\n")
        val list = candidates("shop.add")
        assertEquals(1, list.size)
        val selection = BloodDeclarationSelector.selectQualified(list, ref)
        assertSelection(selection, BloodSelectionReason.PUBLIC_UNIQUE, fileA)
    }

    // ------------------------------------------------------------------
    // Private visibility rules
    // ------------------------------------------------------------------

    fun testUnqualifiedSameNamespacePrivateStaysVisibleButQualifiedPrivateStaysFileLocal() {
        val priv = addBlood("priv.blood", "namespace shop\npriv fn secret() -> u64 { 7 }\n")
        val other = addBlood("other.blood", "namespace shop\nfn run() -> u64 { 0 }\n")
        val list = candidates("shop.secret")
        assertEquals(1, list.size)

        // Unqualified same-namespace private declarations remain visible.
        val unqualified = BloodDeclarationSelector.selectSameNamespace(list, other)
        assertSelection(unqualified, BloodSelectionReason.SAME_NAMESPACE_PRIVATE_UNIQUE, priv)

        // Qualified reference from another file must not expose the private item.
        val qualifiedOther = BloodDeclarationSelector.selectQualified(list, other)
        assertSelection(qualifiedOther, BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE, null)

        // The declaring file may use the qualified name.
        val qualifiedOwn = BloodDeclarationSelector.selectQualified(list, priv)
        assertSelection(qualifiedOwn, BloodSelectionReason.SAME_FILE_PRIVATE, priv)
    }

    fun testDuplicatePrivateDeclarationsDoNotResolveUnqualified() {
        addBlood("p1.blood", "namespace shop\npriv fn secret() -> u64 { 1 }\n")
        addBlood("p2.blood", "namespace shop\npriv fn secret() -> u64 { 2 }\n")
        val ref = addBlood("ref.blood", "namespace shop\nfn run() -> u64 { 0 }\n")

        val list = candidates("shop.secret")
        assertEquals(2, list.size)
        val selection = BloodDeclarationSelector.selectSameNamespace(list, ref)
        assertSelection(selection, BloodSelectionReason.AMBIGUOUS_PRIVATE_DECLARATIONS, null)
    }

    fun testSameFilePrivateDeclarationWinsUnqualifiedOverCrossFilePublic() {
        val other = addBlood("other.blood", "namespace shop\npub fn item() -> u64 { 1 }\n")
        val ref = addBlood("ref.blood", "namespace shop\npriv fn item() -> u64 { 2 }\nfn run() -> u64 { item() }\n")
        val list = candidates("shop.item")
        assertEquals(2, list.size)

        val unqualified = BloodDeclarationSelector.selectSameNamespace(list, ref)
        assertSelection(unqualified, BloodSelectionReason.SAME_FILE_UNIQUE, ref)
        // Qualified lookup prefers the unique public declaration, as before.
        val qualified = BloodDeclarationSelector.selectQualified(list, ref)
        assertSelection(qualified, BloodSelectionReason.PUBLIC_UNIQUE, other)
    }

    fun testPrivateCompanionIsNeverVisibleFromAnotherFile() {
        val declFile = addBlood(
            "decl.blood",
            """
            namespace net
            pub struct Greeter { x: u64 }
            priv fn Greeter.secret() -> u64 { 1 }
            pub fn Greeter.plain() -> u64 { 2 }
            """.trimIndent(),
        )
        val ref = addBlood("ref.blood", "namespace app\nfn run() -> u64 { 0 }\n")
        val snap = snapshot()
        val secretCandidates = snap.byQualifiedName["net.Greeter.secret"] ?: emptyList()
        assertEquals(1, secretCandidates.size)
        assertSelection(
            BloodDeclarationSelector.selectCompanion(secretCandidates, ref),
            BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE,
            null,
        )
        assertSelection(
            BloodDeclarationSelector.selectCompanion(secretCandidates, declFile),
            BloodSelectionReason.COMPANION_SAME_FILE,
            declFile,
        )

        val plainCandidates = snap.byQualifiedName["net.Greeter.plain"] ?: emptyList()
        assertEquals(1, plainCandidates.size)
        assertSelection(
            BloodDeclarationSelector.selectCompanion(plainCandidates, ref),
            BloodSelectionReason.COMPANION_PUBLIC_UNIQUE,
            declFile,
        )
        assertEquals(BloodSelectionMode.COMPANION_MEMBER, BloodDeclarationSelector.selectCompanion(plainCandidates, ref).mode)
    }
}
