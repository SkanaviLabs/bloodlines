package org.bloodlang.intellij

import com.intellij.codeInsight.daemon.impl.AnnotationHolderImpl
import com.intellij.lang.annotation.Annotation
import com.intellij.lang.annotation.AnnotationSession
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.highlighting.BloodDuplicateDeclarationAnnotator
import org.bloodlang.intellij.index.BloodIndexFileProvider
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests for the visible editor annotations produced from the project index's
 * duplicate declaration diagnostics.
 */
class BloodDuplicateDeclarationAnnotatorTest : BloodLightTestCase() {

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

    private fun newHolder(file: BloodFile): AnnotationHolderImpl =
        AnnotationHolderImpl(AnnotationSession(file), true)

    /**
     * Simulates the platform annotator pass by invoking [BloodDuplicateDeclarationAnnotator]
     * on every PSI element of [file], under a read action.
     */
    private fun annotateFile(
        file: BloodFile,
        annotator: BloodDuplicateDeclarationAnnotator = BloodDuplicateDeclarationAnnotator(),
    ): List<Annotation> = ReadAction.compute<List<Annotation>, RuntimeException> {
        val holder = newHolder(file)
        fun visit(element: PsiElement) {
            holder.runAnnotatorWithContext(element, annotator)
            var child = element.firstChild
            while (child != null) {
                visit(child)
                child = child.nextSibling
            }
        }
        visit(file)
        holder.assertAllAnnotationsCreated()
        holder.toList()
    }

    private fun nameRangeOf(file: BloodFile, name: String): TextRange {
        val declarations = namedElementsByName(name, file)
        assertEquals("Expected exactly one declaration named $name in ${file.name}", 1, declarations.size)
        return declarations.single().nameIdentifier!!.textRange
    }

    // ------------------------------------------------------------------
    // Cross-file duplicates
    // ------------------------------------------------------------------

    fun testDuplicatePublicDeclarationsAcrossFilesAreAnnotatedAtNameIdentifier() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")

        val annotationsA = annotateFile(fileA)
        val annotationsB = annotateFile(fileB)

        assertEquals(1, annotationsA.size)
        assertEquals(1, annotationsB.size)
        for ((file, annotations) in listOf(fileA to annotationsA, fileB to annotationsB)) {
            val annotation = annotations.single()
            val expectedRange = nameRangeOf(file, "clash")
            assertEquals("Annotation must start at the declaration name", expectedRange.startOffset, annotation.startOffset)
            assertEquals("Annotation must end at the declaration name", expectedRange.endOffset, annotation.endOffset)
            assertEquals("clash", file.text.substring(annotation.startOffset, annotation.endOffset))
            assertEquals(HighlightSeverity.ERROR, annotation.severity)
            val message = annotation.message
            assertNotNull(message)
            assertTrue("Message must include the qualified name: $message", message!!.contains("dup.clash"))
            assertTrue("Message must include the declaring file: $message", message.contains("a.blood"))
            assertTrue("Message must include the conflicting file: $message", message.contains("b.blood"))
        }
    }

    fun testUniqueDeclarationProducesNoDuplicateAnnotation() {
        val file = addBlood("unique.blood", "namespace unique\npub fn only() -> u64 { 1 }\n")

        assertTrue("Unique declaration must not be annotated", annotateFile(file).isEmpty())
    }

    // ------------------------------------------------------------------
    // Visibility semantics
    // ------------------------------------------------------------------

    fun testDuplicatePrivateDeclarationsAreAnnotated() {
        val fileA = addBlood("p1.blood", "namespace dup\npriv fn hidden() -> u64 { 1 }\n")
        val fileB = addBlood("p2.blood", "namespace dup\npriv fn hidden() -> u64 { 2 }\n")

        val annotationsA = annotateFile(fileA)
        val annotationsB = annotateFile(fileB)

        for ((file, annotations) in listOf(fileA to annotationsA, fileB to annotationsB)) {
            val annotation = annotations.single()
            assertEquals(nameRangeOf(file, "hidden"), TextRange(annotation.startOffset, annotation.endOffset))
            assertEquals(HighlightSeverity.ERROR, annotation.severity)
            val message = annotation.message!!
            assertTrue("Private duplicate message must include the qualified name: $message", message.contains("dup.hidden"))
            assertTrue("Private duplicate message must mention private visibility: $message", message.contains("private"))
            assertTrue(message.contains("p1.blood") && message.contains("p2.blood"))
        }
    }

    fun testPublicAndPrivateDeclarationsWithSameNameAreNotDuplicates() {
        val fileA = addBlood("pub.blood", "namespace dup\npub fn mixed() -> u64 { 1 }\n")
        val fileB = addBlood("priv.blood", "namespace dup\npriv fn mixed() -> u64 { 2 }\n")

        assertTrue("Public declaration alone in its visibility bucket is not a duplicate", annotateFile(fileA).isEmpty())
        assertTrue("Private declaration alone in its visibility bucket is not a duplicate", annotateFile(fileB).isEmpty())
    }

    // ------------------------------------------------------------------
    // Same-file duplicates and annotation idempotence
    // ------------------------------------------------------------------

    fun testSameFileDuplicateDeclarationsAnnotateBothNameIdentifiers() {
        val file = addBlood(
            "same.blood",
            "namespace dup\npub fn twice() -> u64 { 1 }\npub fn twice() -> u64 { 2 }\n",
        )
        val annotations = annotateFile(file)
        assertEquals(2, annotations.size)

        val declarations = namedElementsByName("twice", file)
        assertEquals(2, declarations.size)
        val expectedRanges = declarations.map { it.nameIdentifier!!.textRange }.toSet()
        val actualRanges = annotations.map { TextRange(it.startOffset, it.endOffset) }.toSet()
        assertEquals(expectedRanges, actualRanges)
        assertTrue(
            "Each annotation must cover only the identifier, not the whole declaration",
            annotations.all { it.endOffset - it.startOffset == "twice".length },
        )
        assertTrue(annotations.all { it.severity == HighlightSeverity.ERROR })
        assertTrue(
            annotations.all {
                val message = it.message!!
                message.contains("dup.twice") && message.contains("same.blood")
            },
        )
    }

    fun testRepeatedAnnotationOnSameElementInOneSessionIsNotDuplicated() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        // Ensure the project snapshot contains both files before the direct calls.
        index.snapshot()

        val declaration = namedElementsByName("clash", fileA).single()
        val holder = newHolder(fileA)
        val annotator = BloodDuplicateDeclarationAnnotator()
        ReadAction.compute<Unit, RuntimeException> {
            holder.runAnnotatorWithContext(declaration, annotator)
            holder.runAnnotatorWithContext(declaration, annotator)
        }
        holder.assertAllAnnotationsCreated()

        assertEquals("Same element must not receive duplicate annotations in one session", 1, holder.size)
        assertEquals(declaration.nameIdentifier!!.textRange.startOffset, holder.single().startOffset)
        assertEquals(declaration.nameIdentifier!!.textRange.endOffset, holder.single().endOffset)
        assertNotNull(fileB)
    }

    // ------------------------------------------------------------------
    // Index access and dumb-mode safety
    // ------------------------------------------------------------------

    fun testNonDeclarationElementsDoNotQueryProjectIndex() {
        val file = addBlood(
            "plain.blood",
            "namespace plain\npub fn only() -> u64 {\n    let value = 1\n    value\n}\n",
        )
        val calls = AtomicInteger(0)
        // Override the index provider before any snapshot exists; annotating a
        // non-declaration element must not reach the index at all.
        index.resetTestOverrides()
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            calls.incrementAndGet()
            listOf(file.virtualFile)
        })

        val localLeaf = file.findElementAt(file.text.indexOf("value"))!!
        assertTrue("Test fixture is expected to start on a local identifier leaf", localLeaf !is BloodNamedElementImpl)
        val holder = newHolder(file)
        val annotator = BloodDuplicateDeclarationAnnotator()
        ReadAction.compute<Unit, RuntimeException> { holder.runAnnotatorWithContext(localLeaf, annotator) }
        holder.assertAllAnnotationsCreated()

        assertTrue(holder.isEmpty())
        assertEquals("Non-declaration elements must not force index or fallback work", 0, calls.get())
    }

    fun testDumbModeAnnotationsUseFallbackSnapshotWithoutSmartIndexCalls() {
        val fileA = addBlood("a.blood", "namespace dup\npub fn clash() -> u64 { 1 }\n")
        val fileB = addBlood("b.blood", "namespace dup\npub fn clash() -> u64 { 2 }\n")
        val indexCalls = AtomicInteger(0)
        val workspaceCalls = AtomicInteger(0)
        index.setIndexFileProviderForTests(BloodIndexFileProvider {
            indexCalls.incrementAndGet()
            throw IndexNotReadyException.create()
        })
        index.setWorkspaceFileProviderForTests(object : BloodWorkspaceFileProvider {
            override val isSynchronousSafe: Boolean = true
            override fun collectBloodFiles(project: Project): List<VirtualFile> {
                workspaceCalls.incrementAndGet()
                return listOf(fileA.virtualFile, fileB.virtualFile)
            }
        })
        index.setDumbModeForTests(true)

        val annotationsA = annotateFile(fileA)
        val annotationsB = annotateFile(fileB)

        assertEquals(1, annotationsA.size)
        assertEquals(1, annotationsB.size)
        assertEquals("Smart index provider must not be consulted in dumb mode", 0, indexCalls.get())
        assertEquals("Workspace fallback inventory is cached across annotations", 1, workspaceCalls.get())
        val snapshot = ReadAction.compute<BloodProjectIndex.Snapshot?, RuntimeException> { index.snapshot() }!!
        assertEquals(BloodProjectIndex.SnapshotSource.WORKSPACE_FALLBACK, snapshot.source)
    }
}
