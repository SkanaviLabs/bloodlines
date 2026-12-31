// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import org.bloodlang.intellij.refactoring.delete.BloodDeleteTarget
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteOutcome
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteProcessor
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteProcessorDelegate

/**
 * Headless tests for Blood Safe Delete: unreferenced declarations (local, function,
 * field, companion, parameter) are deleted together with their syntactic region,
 * while referenced declarations are refused and their usages reported.
 */
class BloodSafeDeleteTest : BloodLightTestCase() {

    private fun processor(): BloodSafeDeleteProcessor = BloodSafeDeleteProcessor(project)

    private fun targetAtCaret(): BloodDeleteTarget {
        val target = BloodSafeDeleteProcessor.targetAt(myFixture.file, myFixture.caretOffset)
        assertNotNull("Expected a deletable Blood declaration at the caret", target)
        return target!!
    }

    private fun assertRefusedUnchanged(target: BloodDeleteTarget): BloodSafeDeleteOutcome.Refused {
        val before = myFixture.file.text
        val analysis = processor().analyzeTarget(target)
        assertFalse("Expected deletion to be unsafe (${analysis.describeProblems()})", analysis.isSafe)
        assertTrue("Expected at least one conflict message", analysis.conflicts.isNotEmpty())
        val outcome = processor().deleteTarget(target)
        assertTrue("Expected a refused outcome, got $outcome", outcome is BloodSafeDeleteOutcome.Refused)
        assertEquals("A refused Safe Delete must not modify the file", before, myFixture.file.text)
        return outcome as BloodSafeDeleteOutcome.Refused
    }

    // ------------------------------------------------------------------
    // Safe deletions
    // ------------------------------------------------------------------

    fun testSafeDeleteUnusedTopLevelFunction() {
        configure(
            """
            fn keep() -> u64 { 1 }
            fn <caret>unused() -> u64 { 2 }
            fn main() -> u64 { keep() }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("unused", target.name)
        val analysis = processor().analyzeTarget(target)
        assertTrue(analysis.describeProblems(), analysis.isSafe)
        assertTrue(analysis.usages.isEmpty())

        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult(
            """
            fn keep() -> u64 { 1 }
            fn main() -> u64 { keep() }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testSafeDeleteUnusedLocalLet() {
        configure(
            """
            fn f() -> u64 {
                let keep = 1
                let <caret>unused = 2
                keep
            }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("unused", target.name)
        val analysis = processor().analyzeTarget(target)
        assertTrue(analysis.describeProblems(), analysis.isSafe)

        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let keep = 1
                keep
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testSafeDeleteUnusedStructField() {
        configure(
            """
            struct Line {
                qty: u64
                <caret>sku: str
            }
            fn f() -> u64 { 0 }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("sku", target.name)
        val analysis = processor().analyzeTarget(target)
        assertTrue(analysis.describeProblems(), analysis.isSafe)

        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult(
            """
            struct Line {
                qty: u64
            }
            fn f() -> u64 { 0 }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testSafeDeleteFieldInCommaSeparatedStruct() {
        configure("struct Point { x: u64, <caret>y: u64, z: u64 }\n")
        val target = targetAtCaret()
        assertEquals("y", target.name)
        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult("struct Point { x: u64, z: u64 }\n")
        assertNoErrors()
    }

    fun testSafeDeleteUnusedCompanionFunction() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.<caret>price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 { l.qty }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("price", target.name)
        assertTrue("Expected a companion target", target.isCompanion)
        val analysis = processor().analyzeTarget(target)
        assertTrue(analysis.describeProblems(), analysis.isSafe)

        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn f(l: Line) -> u64 { l.qty }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testSafeDeleteUnusedParameterWithCommaHandling() {
        configure("fn f(a: u64, <caret>b: u64, c: u64) -> u64 { a + c }\n")
        val target = targetAtCaret()
        assertEquals("b", target.name)
        val analysis = processor().analyzeTarget(target)
        assertTrue(analysis.describeProblems(), analysis.isSafe)

        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult("fn f(a: u64, c: u64) -> u64 { a + c }\n")
        assertNoErrors()
    }

    fun testSafeDeleteSingleParameterLeavesEmptyList() {
        configure("fn f(<caret>only: u64) -> u64 { 7 }\n")
        val target = targetAtCaret()
        assertEquals("only", target.name)
        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        myFixture.checkResult("fn f() -> u64 { 7 }\n")
        assertNoErrors()
    }

    fun testSafeDeleteRemovesAttachedDocCommentAndAttributes() {
        configure(
            """
            fn keep() -> u64 { 1 }

            /// Old helper.
            @inline
            fn <caret>old() -> u64 { 2 }

            fn main() -> u64 { keep() }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("old", target.name)
        val outcome = processor().deleteTarget(target)
        assertTrue("Expected deletion, got $outcome", outcome is BloodSafeDeleteOutcome.Deleted)
        val expected =
            "fn keep() -> u64 { 1 }\n" +
                "\n" +
                "fn main() -> u64 { keep() }"
        assertEquals(expected, myFixture.file.text)
        assertFalse("Doc comment should be removed with the declaration", myFixture.file.text.contains("Old helper"))
        assertNoErrors()
    }

    // ------------------------------------------------------------------
    // Refused deletions
    // ------------------------------------------------------------------

    fun testRefuseDeletingReferencedFunctionAndReportUsages() {
        configure(
            """
            fn <caret>helper(x: u64) -> u64 { x + 1 }
            fn main() -> u64 { helper(1) }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        val refused = assertRefusedUnchanged(target)
        assertTrue("Expected usage list, got ${refused.analysis.usages}", refused.analysis.usages.isNotEmpty())
        assertTrue(
            "Expected a reference conflict message, got ${refused.analysis.conflicts}",
            refused.analysis.conflicts.any { it.contains("referenced") },
        )
        assertTrue(refused.analysis.describeProblems().contains("referenced"))
        assertTrue(
            "Expected the call-site usage to be reported, got ${refused.analysis.usages}",
            refused.analysis.usages.any { it.text.contains("helper") && it.line == 2 },
        )
    }

    fun testRefuseDeletingFunctionReferencedFromAnotherFile() {
        val declFile = myFixture.addFileToProject(
            "shop/decl.blood",
            "namespace shop\npub fn twice(x: u64) -> u64 { x + x }\n",
        )
        configure("namespace shop\npub fn use() -> u64 { twice(2) }\n")
        val target = BloodSafeDeleteProcessor.targetAt(
            declFile,
            declFile.text.indexOf("twice"),
        )
        assertNotNull("Expected the declaration at `twice`", target)
        val analysis = processor().analyzeTarget(target!!)
        assertFalse(
            "Cross-file usage must make deletion unsafe (usages=${analysis.usages.map { it.file?.name }} conflicts=${analysis.conflicts})",
            analysis.isSafe,
        )
        assertTrue(
            "Expected a usage in the current file, got ${analysis.usages.map { it.file?.name }}",
            analysis.usages.any { it.file === myFixture.file },
        )
        val outcome = processor().deleteTarget(target)
        assertTrue(outcome is BloodSafeDeleteOutcome.Refused)
        assertTrue("Declaration must remain", declFile.text.contains("pub fn twice"))
        assertTrue("Usage must remain", myFixture.file.text.contains("twice(2)"))
    }

    fun testRefuseDeletingLocalUsedInNestedBlock() {
        configure(
            """
            fn f() -> u64 {
                let <caret>value = 1
                let z = { value + 1 }
                z
            }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        val refused = assertRefusedUnchanged(target)
        assertTrue(refused.analysis.usages.any { it.resolved })
        assertTrue(
            "Usage must be reported inside the nested block",
            refused.analysis.usages.any { it.text.contains("value") },
        )
    }

    fun testRefuseDeletingLocalUsedByLaterLet() {
        configure(
            """
            fn f() -> u64 {
                let <caret>base = 10
                let derived = base + 1
                derived
            }
            """.trimIndent(),
        )
        val refused = assertRefusedUnchanged(targetAtCaret())
        assertTrue(refused.analysis.usages.isNotEmpty())
    }

    fun testRefuseDeletingFieldWithMemberUsage() {
        configure(
            """
            struct Line {
                <caret>qty: u64
            }
            fn f(l: Line) -> u64 { l.qty }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("qty", target.name)
        val refused = assertRefusedUnchanged(target)
        assertTrue(
            "Expected the `l.qty` usage to be reported, got ${refused.analysis.usages}",
            refused.analysis.usages.isNotEmpty(),
        )
    }

    fun testRefuseDeletingFieldWithStructLiteralLabel() {
        configure(
            """
            struct Line { <caret>qty: u64 }
            fn f() -> Line { Line { qty: 1 } }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("qty", target.name)
        val refused = assertRefusedUnchanged(target)
        assertTrue(
            "A struct-literal field label must count as a usage",
            refused.analysis.usages.isNotEmpty(),
        )
    }

    fun testRefuseDeletingCompanionWithUnresolvedValueReceiverCall() {
        configure(
            """
            struct Line { qty: u64 }
            fn Line.<caret>price(l: Line) -> u64 { l.qty * 3 }
            fn f(l: Line) -> u64 { l.price() }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertTrue(target.isCompanion)
        val refused = assertRefusedUnchanged(target)
        assertTrue(
            "The value-receiver call `l.price()` must block deletion",
            refused.analysis.usages.any { it.text.contains("price") },
        )
    }

    fun testRefuseDeletingUsedParameter() {
        configure("fn f(a: u64, <caret>b: u64) -> u64 { b + 1 }\n")
        val refused = assertRefusedUnchanged(targetAtCaret())
        assertTrue(refused.analysis.usages.isNotEmpty())
    }

    fun testRefuseDeletingDestructuringBinder() {
        configure(
            """
            fn f() -> u64 {
                let (<caret>a, b) = (1, 2)
                b
            }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        assertEquals("a", target.name)
        val analysis = processor().analyzeTarget(target)
        assertFalse(analysis.isSafe)
        assertTrue(
            "Expected a clear message about the destructuring pattern, got ${analysis.conflicts}",
            analysis.conflicts.any { it.contains("destructuring", ignoreCase = true) || it.contains("pattern") },
        )
        val before = myFixture.file.text
        val outcome = processor().deleteTarget(target)
        assertTrue(outcome is BloodSafeDeleteOutcome.Refused)
        assertEquals(before, myFixture.file.text)
    }

    // ------------------------------------------------------------------
    // Files / roots / processor plumbing
    // ------------------------------------------------------------------

    fun testFilesAndProjectRootsAreNeverTargets() {
        configure("fn f() -> u64 { 1 }\n")
        assertNull("A PsiFile must never be a delete target", BloodSafeDeleteProcessor.targetFor(myFixture.file))
        val outcome = processor().delete(myFixture.file)
        assertTrue(outcome is BloodSafeDeleteOutcome.Refused)
        val analysis = processor().analyze(myFixture.file)
        assertFalse(analysis.supported)
        assertFalse(analysis.isSafe)
        myFixture.checkResult("fn f() -> u64 { 1 }\n")
    }

    fun testTargetResolvedFromAUsageReference() {
        configure(
            """
            fn <caret>add(a: u64, b: u64) -> u64 { a + b }
            fn main() -> u64 { add(1, 2) }
            """.trimIndent(),
        )
        // Place the caret on the call-site usage and resolve the target through the reference.
        val usageOffset = myFixture.file.text.indexOf("add(1, 2)")
        val target = BloodSafeDeleteProcessor.targetAt(myFixture.file, usageOffset)
        assertNotNull("Caret on a usage should resolve to its declaration", target)
        assertEquals("add", target!!.name)
    }

    fun testDelegateReportsUsagesAndConflicts() {
        configure(
            """
            fn <caret>helper(x: u64) -> u64 { x + 1 }
            fn main() -> u64 { helper(1) }
            """.trimIndent(),
        )
        val target = targetAtCaret()
        val declaration = target.element
        

        val delegate = BloodSafeDeleteProcessorDelegate()
        assertTrue(delegate.handlesElement(declaration))
        assertFalse(delegate.handlesElement(myFixture.file))

        val usages = ArrayList<com.intellij.usageView.UsageInfo>()
        val info = delegate.findUsages(declaration, arrayOf(declaration), usages)
        assertNotNull(info)
        assertEquals("Delegate should report the call site", 1, usages.size)
        val conflicts = com.intellij.util.containers.MultiMap<com.intellij.psi.PsiElement, String>()
        delegate.findConflicts(declaration, arrayOf(declaration), usages.toTypedArray(), conflicts)
        assertFalse("Delegate should report conflicts", conflicts.isEmpty)
    }

    // ------------------------------------------------------------------
    // Code that depends on a declaration without naming it
    // ------------------------------------------------------------------

    private fun assertRefused(code: String, message: String) {
        configure(code)
        val refused = assertRefusedUnchanged(targetAtCaret())
        assertTrue(
            "Expected `$message` in ${refused.analysis.conflicts}",
            refused.analysis.conflicts.any { it.contains(message) },
        )
    }

    private fun assertDeletes(code: String, expected: String) {
        configure(code)
        val outcome = processor().deleteTarget(targetAtCaret())
        assertTrue("Expected deletion, got ${(outcome as? BloodSafeDeleteOutcome.Refused)?.analysis?.conflicts}", outcome.deleted)
        myFixture.checkResult(expected)
        assertNoErrors()
    }

    fun testLayerState() {
        assertRefused("layer L: S {\n    fn a() -> u64 { n }\n    let <caret>n: u64 = 1\n}\n", "referenced")
        assertDeletes("layer L: S {\n    let <caret>n: u64 = 1\n    fn a() -> u64 { 1 }\n}\n", "layer L: S {\n    fn a() -> u64 { 1 }\n}\n")
    }

    fun testParameterWithArgumentsAtCallSitesIsKept() {
        assertRefused("fn f(a: u64, <caret>b: u64) -> u64 { a }\nfn g() -> u64 { f(1, 2) }\n", "referenced")
        assertRefused("struct L { x: u64 }\nfn L.m(l: L, <caret>b: u64) -> u64 { l.x }\nfn g(l: L) -> u64 { l.m(2) }\n", "referenced")
        assertRefused("fn f(<caret>a: u64) -> u64 { f(1) }\n", "referenced")
        assertDeletes(
            "fn f(a: u64, <caret>b: u64 = 2) -> u64 { a }\nfn g() -> u64 { f(1) }\n",
            "fn f(a: u64) -> u64 { a }\nfn g() -> u64 { f(1) }\n",
        )
    }

    fun testParameterOfAnImplementedOperationIsKept() {
        assertRefused(
            "trait S { fn m(s: Self, k: u64) -> u64; }\nstruct Q { w: u64 }\nimpl S for Q { fn m(s: Q, <caret>k: u64) -> u64 { 1 } }\n",
            "referenced",
        )
    }

    fun testTypeParameterWithExplicitArgumentsIsKept() {
        assertRefused("fn f<<caret>T>(a: u64) -> u64 { a }\nfn g() -> u64 { f<u64>(1) }\n", "referenced")
        assertRefused("struct B<<caret>T> { a: u64 }\nfn g(b: B<u64>) -> u64 { b.a }\n", "referenced")
        assertRefused("fn f<<caret>T>() -> u64 { Vec.new<T>().len() }\n", "referenced")
    }

    fun testLetWithSideEffectsIsKept() {
        assertRefused("fn launch() -> u64 { 1 }\nfn f() -> u64 {\n    let <caret>x = launch()\n    2\n}\n", "side effects")
    }

    fun testOperationsKeepTheirOtherSide() {
        val trait = "trait S { fn m(s: Self) -> u64; fn d(s: Self) -> u64 { 1 } }\nstruct Q { w: u64 }\n"
        assertRefused(trait.replace("fn m", "fn <caret>m") + "impl S for Q { fn m(s: Q) -> u64 { 1 } }\n", "referenced")
        assertRefused(trait + "impl S for Q { fn <caret>m(s: Q) -> u64 { 1 } }\n", "required by `S`")
        assertRefused("struct Q { w: u64 }\nimpl std.Show for Q { fn <caret>show(s: Q) -> u64 { 1 } }\n", "was not found")
        assertDeletes(
            trait + "impl S for Q {\n    fn m(s: Q) -> u64 { 1 }\n    fn <caret>d(s: Q) -> u64 { 2 }\n}\n",
            trait + "impl S for Q {\n    fn m(s: Q) -> u64 { 1 }\n}\n",
        )
    }

    fun testPositionalPayloadIsAUsageOfTheField() {
        assertRefused("enum S { Paid { <caret>at: u64 }, Open }\nfn f() -> S { S.Paid(3) }\n", "referenced")
    }

    fun testUsageRightAfterTheDeletedTextIsFound() {
        assertRefused("fn f() -> u64 { let <caret>x = 1;x }\n", "referenced")
    }

    fun testIndexingRefusesInsteadOfReportingNoUsages() {
        configure("fn <caret>f() -> u64 { 1 }\nfn g() -> u64 { f() }\n")
        val target = targetAtCaret()
        com.intellij.testFramework.DumbModeTestUtils.runInDumbModeSynchronously(project) {
            val analysis = processor().analyzeTarget(target)
            assertFalse(analysis.isSafe)
            assertTrue(analysis.conflicts.single().contains("being indexed"))
        }
    }
}
