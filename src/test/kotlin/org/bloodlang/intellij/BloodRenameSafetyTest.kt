// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.refactoring.BaseRefactoringProcessor
import com.intellij.refactoring.rename.inplace.MemberInplaceRenameHandler
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/** Rename conflicts, shorthand fields, operation families, raw identifiers and in-place rename. */
class BloodRenameSafetyTest : BloodLightTestCase() {

    private fun rename(code: String, newName: String, expected: String) {
        configure(code.trimIndent())
        myFixture.renameElement(namedElementAtCaret()!!, newName)
        myFixture.checkResult(expected.trimIndent())
        PsiTestUtil.checkFileStructure(myFixture.file)
    }

    private fun conflict(code: String, newName: String, message: String) {
        configure(code.trimIndent())
        val before = myFixture.file.text
        try {
            myFixture.renameElement(namedElementAtCaret()!!, newName)
            fail("Expected a conflict, got: ${myFixture.file.text}")
        } catch (e: BaseRefactoringProcessor.ConflictsInTestsException) {
            assertTrue("Expected `$message` in ${e.messages}", e.messages.any { it.contains(message) })
        }
        assertEquals(before, myFixture.file.text)
    }

    // ------------------------------------------------------------------
    // Shorthand fields
    // ------------------------------------------------------------------

    fun testFieldRenameKeepsShorthandValuesAndBinders() {
        rename(
            """
            struct P { <caret>x: u64, y: u64 }
            fn f(x: u64, y: u64) -> P { P { x, y } }
            fn g(p: P) -> u64 { match p { P { x, y } => x + y } }
            fn h(p: P) -> u64 { let P { x, y: _ } = p
                x }
            """,
            "a",
            """
            struct P { a: u64, y: u64 }
            fn f(x: u64, y: u64) -> P { P { a: x, y } }
            fn g(p: P) -> u64 { match p { P { a: x, y } => x + y } }
            fn h(p: P) -> u64 { let P { a: x, y: _ } = p
                x }
            """,
        )
    }

    fun testLocalRenameKeepsShorthandLabel() {
        rename(
            """
            struct P { x: u64, y: u64 }
            fn f(<caret>x: u64, y: u64) -> P { P { x, y } }
            """,
            "a",
            """
            struct P { x: u64, y: u64 }
            fn f(a: u64, y: u64) -> P { P { x: a, y } }
            """,
        )
    }

    /** Labeled arguments build the struct of the last parameter; they never name parameters. */
    fun testCallLabelsFollowTheOptionsField() {
        rename(
            """
            struct Opts { <caret>gap: u64, pad: u64 = 1 }
            fn row(name: str, o: Opts) -> u64 { name.len() + o.gap }
            fn f(max: u64) -> u64 { row("a", gap: max) }
            """,
            "space",
            """
            struct Opts { space: u64, pad: u64 = 1 }
            fn row(name: str, o: Opts) -> u64 { name.len() + o.space }
            fn f(max: u64) -> u64 { row("a", space: max) }
            """,
        )
        rename(
            """
            struct Opts { gap: u64 }
            fn row(<caret>gap: str, o: Opts) -> u64 { gap.len() + o.gap }
            fn f(max: u64) -> u64 { row("a", gap: max) }
            """,
            "name",
            """
            struct Opts { gap: u64 }
            fn row(name: str, o: Opts) -> u64 { name.len() + o.gap }
            fn f(max: u64) -> u64 { row("a", gap: max) }
            """,
        )
    }

    fun testTypeArgumentsFollowTheType() {
        rename(
            """
            struct <caret>Line { qty: u64 }
            fn f() -> u64 { Vec.with_capacity<Line>(8).len() }
            """,
            "Row",
            """
            struct Row { qty: u64 }
            fn f() -> u64 { Vec.with_capacity<Row>(8).len() }
            """,
        )
    }

    // ------------------------------------------------------------------
    // Conflicts
    // ------------------------------------------------------------------

    fun testLocalConflicts() {
        conflict("fn f(<caret>a: u64, b: u64) -> u64 { a }", "b", "already declared")
        conflict("fn f(<caret>a: u64) -> u64 { let b = 1\n a + b }", "b", "would refer to the variable `b`")
        conflict("fn f(b: u64) -> u64 { let <caret>a = 1\n a + b }", "b", "would refer to the renamed variable")
        conflict("const LIMIT: u64 = 1\nfn f(<caret>a: u64) -> u64 { a + LIMIT }", "LIMIT", "would refer to the renamed parameter")
        conflict("fn f(p: (u64, u64)) -> u64 { let (<caret>a, b) = p\n a }", "b", "already declared")
    }

    fun testLayerStateRenames() {
        rename(
            "layer L: S {\n fn a() -> u64 { count }\n let <caret>count: u64 = 0\n fn count() -> u64 { count }\n}",
            "total",
            "layer L: S {\n fn a() -> u64 { total }\n let total: u64 = 0\n fn count() -> u64 { total }\n}",
        )
        // An operation keeps its name apart from the state's.
        rename(
            "layer L: S {\n let <caret>n: u64 = 0\n fn count() -> u64 { n }\n}",
            "count",
            "layer L: S {\n let count: u64 = 0\n fn count() -> u64 { count }\n}",
        )
    }

    fun testLayerStateConflicts() {
        conflict("layer L: S {\n fn a(x: u64) -> u64 { n + x }\n let <caret>n: u64 = 0\n}", "x", "would refer to")
        conflict("layer L: S {\n let <caret>n: u64 = 0\n fn a(x: u64) -> u64 { n + x }\n}", "x", "would refer to")
        conflict("layer L(x: u64): S {\n fn a() -> u64 { x }\n let <caret>n: u64 = 0\n}", "x", "would refer to")
        conflict("layer L: S {\n let <caret>n: u64 = 0\n let m: u64 = 1\n}", "m", "is already declared")
    }

    fun testShadowingThatChangesNothingIsAllowed() {
        rename(
            "fn f(<caret>a: u64) -> u64 { let c = a\n    let b = 1\n    b + c }",
            "b",
            "fn f(b: u64) -> u64 { let c = b\n    let b = 1\n    b + c }",
        )
    }

    fun testDeclarationConflicts() {
        conflict("fn <caret>a() -> u64 { 1 }\nstruct b { x: u64 }", "b", "already declared")
        conflict("fn <caret>a() -> u64 { 1 }\nfn f(b: u64) -> u64 { a() + b }", "b", "would hide")
        conflict("struct <caret>Row { x: u64 }\nfn f(v: Vec<u64>) -> u64 { 1 }", "Vec", "would refer to the renamed struct")
        conflict("struct P { <caret>x: u64, y: u64 }", "y", "already declared")
        conflict("enum E { <caret>A, B }", "B", "already declared")
        conflict("enum E { <caret>A }\nfn E.b() -> u64 { 1 }", "b", "already declared")
        conflict("struct L { x: u64 }\nfn L.<caret>a(l: L) -> u64 { 1 }\nfn L.b(l: L) -> u64 { 2 }", "b", "already declared")
        conflict("trait S { fn <caret>a(s: Self) -> u64; fn b(s: Self) -> u64; }", "b", "already declared")
    }

    fun testTestTitlesOccupyNames() {
        conflict("fn <caret>a() -> u64 { 1 }\ntest \"x\" { assert a() == 1 }", "x", "A test named `x`")
    }

    fun testUnresolvedMemberThatMayBeAUsageIsAConflict() {
        conflict("trait S { fn <caret>m(s: Self) -> u64; }\nfn f() -> u64 { unknown().m() }", "n", "did not resolve")
    }

    fun testDuplicateInAnotherFileIsAConflict() {
        myFixture.addFileToProject("other.blood", "namespace shop\npub fn taken() -> u64 { 1 }\n")
        conflict("namespace shop\nfn <caret>mine() -> u64 { 1 }", "taken", "other.blood")
    }

    // ------------------------------------------------------------------
    // Operation families
    // ------------------------------------------------------------------

    fun testOperationRenamesWithItsImplementations() {
        val code = """
            trait Shape { fn %sarea(s: Self) -> u64; }
            trait Other { fn area(s: Self) -> u64; }
            struct Sq { w: u64 }
            impl Shape for Sq { fn %sarea(s: Sq) -> u64 { s.w } }
            impl Other for Sq { fn area(s: Sq) -> u64 { 1 } }
        """
        val expected = """
            trait Shape { fn size(s: Self) -> u64; }
            trait Other { fn area(s: Self) -> u64; }
            struct Sq { w: u64 }
            impl Shape for Sq { fn size(s: Sq) -> u64 { s.w } }
            impl Other for Sq { fn area(s: Sq) -> u64 { 1 } }
        """
        rename(code.format("<caret>", ""), "size", expected)
        rename(code.format("", "<caret>"), "size", expected)
    }

    fun testServiceOperationRenamesInLayersOfOtherFiles() {
        val layer = myFixture.addFileToProject(
            "layer.blood",
            "namespace app\nlayer Clk.Zero: Clk { fn now() -> u64 { 0 } }\nfn use() -> u64 needs { Clk } { Clk.now() }\n",
        )
        rename(
            "namespace app\npub service Clk { fn <caret>now() -> u64; }",
            "ticks",
            "namespace app\npub service Clk { fn ticks() -> u64; }",
        )
        assertEquals(
            "namespace app\nlayer Clk.Zero: Clk { fn ticks() -> u64 { 0 } }\nfn use() -> u64 needs { Clk } { Clk.ticks() }\n",
            layer.text,
        )
    }

    fun testImplementationOfAnUnknownTraitIsAConflict() {
        conflict("struct Sq { w: u64 }\nimpl std.Show for Sq { fn <caret>show(s: Sq) -> u64 { 1 } }", "print", "was not found in the project")
    }

    fun testAlternativePatternsRenameTogether() {
        rename(
            """
            enum E { A { n: u64 }, B { n: u64 } }
            fn f(e: E) -> u64 { match e { .A(<caret>x) | .B(x) => x } }
            """,
            "y",
            """
            enum E { A { n: u64 }, B { n: u64 } }
            fn f(e: E) -> u64 { match e { .A(y) | .B(y) => y } }
            """,
        )
    }

    // ------------------------------------------------------------------
    // Raw identifiers
    // ------------------------------------------------------------------

    fun testReservedNamesGetTheRawPrefix() {
        rename(
            "fn f(<caret>a: u64) -> str { \"${'$'}a and ${'$'}{a}\" }",
            "r#if",
            "fn f(r#if: u64) -> str { \"${'$'}{r#if} and ${'$'}{r#if}\" }",
        )
        rename(
            "fn <caret>a(x: u64) -> u64 { x }\nfn f() -> u64 { a(1) }",
            "assert",
            "fn r#assert(x: u64) -> u64 { x }\nfn f() -> u64 { r#assert(1) }",
        )
        rename("struct P { <caret>a: u64 }\nfn f(p: P) -> u64 { p.a }", "scope", "struct P { scope: u64 }\nfn f(p: P) -> u64 { p.scope }")
        rename("fn f(<caret>r#if: u64) -> u64 { r#if + 1 }", "x", "fn f(x: u64) -> u64 { x + 1 }")
    }

    // ------------------------------------------------------------------
    // In-place rename
    // ------------------------------------------------------------------

    private fun inplace(code: String, newName: String, expected: String) {
        configure(code.trimIndent())
        CodeInsightTestUtil.doInlineRename(MemberInplaceRenameHandler(), newName, myFixture)
        myFixture.checkResult(expected.trimIndent())
    }

    fun testInplaceRenameGoesThroughTheProcessor() {
        inplace(
            "struct P { x: u64 }\nfn f(<caret>x: u64) -> P { P { x } }",
            "a",
            "struct P { x: u64 }\nfn f(a: u64) -> P { P { x: a } }",
        )
        inplace(
            "fn <caret>twice(x: u64) -> u64 { x + x }\nfn f() -> u64 { twice(1) }",
            "double",
            "fn double(x: u64) -> u64 { x + x }\nfn f() -> u64 { double(1) }",
        )
        inplace(
            "struct P { <caret>x: u64 }\nfn f(p: P, x: u64) -> P { P { x } }",
            "a",
            "struct P { a: u64 }\nfn f(p: P, x: u64) -> P { P { a: x } }",
        )
    }

    fun testExpandedPatternStillBindsTheLocal() {
        configure("struct P { x: u64 }\nfn g(p: P) -> u64 { match p { P { <caret>x } => x } }")
        myFixture.renameElement(namedElementAtCaret()!!, "a")
        val binder = namedElements().single { it.kind === T.BINDER } as BloodNamedElementImpl
        assertEquals("a", binder.name)
        assertEquals(1, myFixture.findUsages(binder).size)
        myFixture.renameElement(binder, "b")
        myFixture.checkResult("struct P { x: u64 }\nfn g(p: P) -> u64 { match p { P { x: b } => b } }")
    }
}
