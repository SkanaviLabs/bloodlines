// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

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
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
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
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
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

    fun testPublicAndPrivateDeclarationsWithSameNameAreDuplicates() {
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
        val fileA = addBlood("pub.blood", "namespace dup\npub fn mixed() -> u64 { 1 }\n")
        val fileB = addBlood("priv.blood", "namespace dup\npriv fn mixed() -> u64 { 2 }\n")

        for (file in listOf(fileA, fileB)) {
            val annotation = annotateFile(file).single()
            assertEquals(nameRangeOf(file, "mixed"), TextRange(annotation.startOffset, annotation.endOffset))
            assertEquals("Duplicate fn declaration `dup.mixed` in priv.blood, pub.blood", annotation.message)
        }
    }

    fun testCompanionsOfDifferentTypesAreNotDuplicates() {
        val file = addBlood(
            "sides.blood",
            """
            namespace sides
            struct Left { a: u64 }
            struct Right { a: u64 }
            fn Left.get(l: Left) -> u64 { l.a }
            fn Right.get(r: Right) -> u64 { r.a }
            """.trimIndent(),
        )
        assertTrue(annotateFile(file).isEmpty())
    }

    fun testCompanionSpelledWithItsFullPathDuplicatesTheShortSpelling() {
        val file = addBlood(
            "full.blood",
            """
            namespace shop
            struct Line { qty: u64 }
            fn Line.total(l: Line) -> u64 { l.qty }
            namespace other
            fn shop.Line.total(l: shop.Line) -> u64 { l.qty }
            """.trimIndent(),
        )
        assertEquals(2, annotateFile(file).size)
    }

    fun testEqualNamesOfDifferentPackagesAreNotDuplicates() {
        addBlood("one/package.blood", "Package { name: \"one\" }\n")
        addBlood("two/package.blood", "Package { name: \"two\" }\n")
        val one = addBlood(
            "one/a.blood",
            "namespace p\npriv fn helper() -> u64 { 1 }\npriv fn mixed() -> u64 { 1 }\npub fn shared() -> u64 { 1 }\n",
        )
        val two = addBlood(
            "two/b.blood",
            "namespace p\npriv fn helper() -> u64 { 2 }\npub fn mixed() -> u64 { 2 }\npub fn shared() -> u64 { 2 }\n",
        )

        for (file in listOf(one, two)) {
            assertEmpty(annotateFile(file))
        }
    }

    /** Sources without a manifest next to generated packages that hold copies of them. */
    fun testGeneratedPackageCopiesAndLooseProgramsAreNotDuplicates() {
        val runtime = "namespace rt\npub fn call0() -> u64 { 1 }\n"
        val source = addBlood("rt/call.blood", runtime)
        for (copy in listOf("both", "bench")) {
            addBlood("build/$copy/package.blood", "Package { name: \"app\" }\n")
            addBlood("build/$copy/rt/call.blood", runtime)
        }
        val first = addBlood("programs/first/main.blood", "namespace app\npub fn main() -> u64 { rt.call0() }\n")
        val second = addBlood("programs/second/main.blood", "namespace app\npub fn main() -> u64 { 2 }\n")

        for (file in listOf(source, first, second)) assertEmpty(annotateFile(file))
        val target = ReadAction.compute<PsiElement?, RuntimeException> {
            references(first).single { it.text == "call0" }.reference.resolve()
        }
        assertEquals(source, target?.containingFile)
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
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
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
        myFixture.addFileToProject("package.blood", "Package { name: \"app\" }\n")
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
