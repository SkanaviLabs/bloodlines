// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.refactoring.util.CommonRefactoringUtil
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionHandler
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionProcessor
import org.bloodlang.intellij.refactoring.extract.BloodExtractVariableProcessor
import org.bloodlang.intellij.refactoring.extract.BloodIntroduceVariableHandler
import org.bloodlang.intellij.refactoring.extract.ExtractFunctionResult
import org.bloodlang.intellij.refactoring.extract.ExtractVariableResult

/**
 * Extractions must keep the meaning of the code or refuse. The programs and the
 * expected results pass `blood check` 0.0.21.
 */
class BloodRefactoringSafetyTest : BloodLightTestCase() {

    /** Configures [code] without its `«selection»` marks. */
    private fun select(code: String): TextRange {
        val start = code.indexOf('«')
        val end = code.indexOf('»') - 1
        configure(code.replace("«", "").replace("»", ""))
        return TextRange(start, end)
    }

    private fun variable(code: String, expected: String) {
        val selection = select(code.trimIndent())
        val result = BloodExtractVariableProcessor(project).extractVariable(myFixture.file, selection)
        assertTrue("$result", result is ExtractVariableResult.Success)
        myFixture.checkResult(expected.trimIndent())
        assertNoErrors()
    }

    private fun noVariable(code: String, reason: String) {
        val selection = select(code.trimIndent())
        val before = myFixture.file.text
        val result = BloodExtractVariableProcessor(project).extractVariable(myFixture.file, selection)
        assertTrue("Expected a refusal, got $result", result is ExtractVariableResult.Failure)
        val message = (result as ExtractVariableResult.Failure).message
        assertTrue("Expected `$reason` in: $message", message.contains(reason))
        assertEquals(before, myFixture.file.text)
    }

    private fun function(code: String, expected: String): ExtractFunctionResult.Success {
        val selection = select(code.trimIndent())
        val result = BloodExtractFunctionProcessor(project).extractFunction(myFixture.file, selection)
        assertTrue("$result", result is ExtractFunctionResult.Success)
        myFixture.checkResult(expected.trimIndent())
        assertNoErrors()
        return result as ExtractFunctionResult.Success
    }

    private fun noFunction(code: String, reason: String) {
        val selection = select(code.trimIndent())
        val before = myFixture.file.text
        val result = BloodExtractFunctionProcessor(project).extractFunction(myFixture.file, selection)
        assertTrue("Expected a refusal, got $result", result is ExtractFunctionResult.Failure)
        val message = (result as ExtractFunctionResult.Failure).message
        assertTrue("Expected `$reason` in: $message", message.contains(reason))
        assertEquals(before, myFixture.file.text)
    }

    // ------------------------------------------------------------------
    // One expression
    // ------------------------------------------------------------------

    fun testSelectionMustBeOneOperand() {
        noVariable("fn f(a: u64, b: u64, c: u64) -> u64 { a * «b + c» }", "not one complete expression")
        noVariable("fn f(a: u64, b: u64, c: u64) -> u64 { a - «b + c» }", "not one complete expression")
        noFunction("fn f(a: u64, b: u64, c: u64) -> u64 { let x: u64 = a - «b + c»\n x }", "not one complete expression")
    }

    fun testLineEndingInPropagationEndsTheStatement() {
        variable(
            """
            struct Bad { n: u64 }
            fn g(a: u64) -> u64 fails { Bad } { a }
            fn f(a: u64) -> u64 fails { Bad } {
                let x = g(a)?
                let y = «x + 1»
                y
            }
            """,
            """
            struct Bad { n: u64 }
            fn g(a: u64) -> u64 fails { Bad } { a }
            fn f(a: u64) -> u64 fails { Bad } {
                let x = g(a)?
                let value = x + 1
                let y = value
                y
            }
            """,
        )
    }

    fun testLeadingDotAndListKeepTheirType() {
        variable(
            """
            fn f() -> u64 {
                let xs: Vec<u8> = «[1, 2]»
                xs.len()
            }
            """,
            """
            fn f() -> u64 {
                let value: Vec<u8> = [1, 2]
                let xs: Vec<u8> = value
                xs.len()
            }
            """,
        )
    }

    // ------------------------------------------------------------------
    // Value positions
    // ------------------------------------------------------------------

    fun testAssignmentTargetsAreNotValues() {
        noVariable("fn f(a: u64) -> u64 { let x = a\n «x» = 2\n x }", "assigned to or modified")
        noVariable("fn f(a: u64) -> u64 { let x = a\n «x» += 2\n x }", "assigned to or modified")
        noVariable("struct P { x: u64 }\nfn f(mut p: P) { «p.x» = 2 }", "assigned to or modified")
        noVariable("struct P { x: u64 }\nfn f(mut p: P) { «p».x = 2 }", "assigned to or modified")
        noVariable("fn bump(mut n: u64) { n = n + 1 }\nfn f(a: u64) { let x = a\n bump(mut «x») }", "assigned to or modified")
        noVariable("fn f(mut v: Vec<u64>) { «v».push(1) }", "may modify it")
    }

    fun testShorthandFieldGetsItsLabel() {
        variable(
            """
            struct P { x: u64, y: u64 }
            fn f(x: u64) -> P {
                P { «x», y: 1 }
            }
            """,
            """
            struct P { x: u64, y: u64 }
            fn f(x: u64) -> P {
                let value = x
                P { x: value, y: 1 }
            }
            """,
        )
    }

    fun testNameHoleGetsBraces() {
        variable(
            "fn f(a: u64) -> str {\n    \"${'$'}«a».y\"\n}",
            "fn f(a: u64) -> str {\n    let value = a\n    \"${'$'}{value}.y\"\n}",
        )
        function(
            "fn f(a: u64) -> str {\n    \"n ${'$'}«a».\"\n}",
            "fn f(a: u64) -> str {\n    \"n ${'$'}{extracted(a)}.\"\n}\n\nfn extracted(a: u64) -> u64 {\n    a\n}",
        )
    }

    fun testTypesAndTypeNamesAreNotValues() {
        noVariable("fn f() -> u64 { let v = Vec.new<«u64»>()\n v.len() }", "not one complete expression")
        noVariable("struct P { x: u64 }\nfn f() -> P { «P» { x: 1 } }", "not one complete expression")
        noVariable("struct P { x: u64 }\nfn P.zero() -> u64 { 0 }\nfn f() -> u64 { «P».zero() }", "names a type")
        noVariable("fn f(n: u64) -> u64 { match n { «1» => 2, _ => 3 } }", "not one complete expression")
    }

    fun testProvidedLayersAreNotValues() {
        val clk = "service Clk { fn now() -> u64; }\nlayer Clk.Zero: Clk { fn now() -> u64 { 0 } }\n"
        noVariable("${clk}fn f() -> u64 { provide { «Clk.Zero» } { Clk.now() } }", "names a")
        noFunction("${clk}fn f() -> u64 { provide { Clk = «Clk.Zero» } { Clk.now() } }", "names a")
    }

    fun testFailingCallNeedsItsHandler() {
        val code = "struct Bad { n: u64 }\nfn g(a: u64) -> u64 fails { Bad } { a }\nfn f(a: u64) -> u64 fails { Bad } { «g(a)»? }"
        noVariable(code, "can fail")
        noFunction(code, "can fail")
    }

    // ------------------------------------------------------------------
    // Evaluation
    // ------------------------------------------------------------------

    fun testConditionallyEvaluatedCodeStaysWhereItIs() {
        val g = "fn g(a: u64) -> bool { a > 1 }\n"
        noVariable("${g}fn f(a: u64) -> bool { g(a) && «g(2)» }", "right side of `&&`")
        noVariable("${g}fn f(a: u64) -> bool { g(a) || «g(2)» }", "right side of `||`")
        noVariable("fn h() -> u64 { 1 }\nfn f(a: Option<u64>) -> u64 { a ?? «h()» }", "right side of `??`")
        noVariable("${g}fn f(a: u64) -> u64 { if g(a) { 1 } else if «g(2)» { 2 } else { 3 } }", "else if")
        noVariable("${g}fn f(v: Vec<u64>) -> Vec<bool> { [«g(2)» for e in v] }", "comprehension")
        noVariable("${g}fn f(v: Vec<u64>) -> Vec<u64> { [e for e in v if «g(2)»] }", "comprehension")
        noVariable("${g}fn f(a: u64) -> u64 { match a { 1 if «g(2)» => 1, _ => 2 } }", "arm")
        noVariable("${g}fn f(a: u64) { while «g(2)» { () } }", "while condition")
    }

    fun testFirstConditionCanBeExtracted() {
        variable(
            """
            fn g(a: u64) -> bool { a > 1 }
            fn f(a: u64) -> u64 {
                if «g(a)» && a > 2 { 1 } else { 2 }
            }
            """,
            """
            fn g(a: u64) -> bool { a > 1 }
            fn f(a: u64) -> u64 {
                let g_result = g(a)
                if g_result && a > 2 { 1 } else { 2 }
            }
            """,
        )
    }

    fun testEarlierSideEffectsKeepTheirOrder() {
        noVariable("fn a() -> u64 { 1 }\nfn b() -> u64 { 2 }\nfn f() -> u64 { a() + «b()» }", "runs before the selection")
        noVariable("fn a() -> u64 { 1 }\nfn f(x: u64) -> u64 { let y = x\n a() + «y» }", "runs before the selection")
    }

    fun testIdenticalOccurrenceAfterAChangeIsKept() {
        val selection = select(
            """
            fn f(a: u64) -> u64 {
                let n = a
                let x = «n + 1»
                n = 5
                let y = n + 1
                x + y
            }
            """.trimIndent(),
        )
        val result = BloodExtractVariableProcessor(project)
            .extractVariable(myFixture.file, selection, replaceAdditionalIdentical = true) as ExtractVariableResult.Success
        assertEquals(0, result.extraOccurrencesReplaced)
        assertTrue(myFixture.file.text.contains("let y = n + 1"))
    }

    // ------------------------------------------------------------------
    // Signatures of extracted functions
    // ------------------------------------------------------------------

    fun testInferredTypesAreWritten() {
        function(
            """
            struct Line { qty: u32 }
            fn f(l: Line) -> u32 {
                let q = l.qty
                let r = «q * 2»
                r
            }
            """,
            """
            struct Line { qty: u32 }
            fn f(l: Line) -> u32 {
                let q = l.qty
                let r = extracted(q)
                r
            }

            fn extracted(q: u32) -> u32 {
                q * 2
            }
            """,
        )
    }

    fun testTypeOfHandledFailureIsKnown() {
        val bad = "struct Bad { n: u64 }\nfn g(a: u64) -> u64 fails { Bad } { a }\n"
        function(
            "${bad}fn f(a: u64) -> u64 {\n    let x = «g(a) ?? 7»\n    x\n}",
            "${bad}fn f(a: u64) -> u64 {\n    let x = extracted(a)\n    x\n}\n\nfn extracted(a: u64) -> u64 {\n    g(a) ?? 7\n}",
        )
        function(
            "${bad}fn f(a: u64) -> u64 {\n    let x = «try { g(a)? } catch { Bad { n } => 1 }»\n    x\n}",
            "${bad}fn f(a: u64) -> u64 {\n    let x = extracted(a)\n    x\n}\n\n" +
                "fn extracted(a: u64) -> u64 {\n    try { g(a)? } catch { Bad { n } => 1 }\n}",
        )
    }

    fun testUnknownTypeIsRefused() {
        noFunction("fn f() -> u8 { let n = 1\n let m: u8 = n\n let k = «n»\n k }", "type")
    }

    fun testFailuresAndServicesAreDeclared() {
        function(
            """
            struct Bad { n: u64 }
            struct Worse { n: u64 }
            service Clk { fn now() -> u64; }
            fn g(a: u64) -> u64 needs { Clk } fails { Bad } { Clk.now() + a }
            fn f(a: u64) -> u64 needs { Clk } fails { Bad, Worse } {
                let x = «g(a)? + 1»
                x
            }
            """,
            """
            struct Bad { n: u64 }
            struct Worse { n: u64 }
            service Clk { fn now() -> u64; }
            fn g(a: u64) -> u64 needs { Clk } fails { Bad } { Clk.now() + a }
            fn f(a: u64) -> u64 needs { Clk } fails { Bad, Worse } {
                let x = extracted(a)?
                x
            }

            fn extracted(a: u64) -> u64 needs { Clk } fails { Bad } {
                g(a)? + 1
            }
            """,
        )
    }

    fun testOptionPropagationIsControlFlow() {
        noFunction("fn g(a: u64) -> Option<u64> { .Some(a) }\nfn f(a: u64) -> Option<u64> { let x = «g(a)? + 1»\n .Some(x) }", "control flow")
    }

    fun testOwnershipOfCapturedLocals() {
        noFunction("fn f(mut v: Vec<u64>) { «v.push(1)» }", "may modify or consume")
        noFunction("fn bump(mut n: u64) { n = n + 1 }\nfn f(a: u64) -> u64 { let x = a\n «bump(mut x)»\n x }", "modifies `x`")
        noFunction("fn take(move v: Vec<u64>) -> u64 { v.len() }\nfn f(move v: Vec<u64>) -> u64 { «take(move v)» }", "moves `v`")
        noFunction("fn take(move v: Vec<u64>) -> u64 { v.len() }\nfn f(move v: Vec<u64>) -> u64 { «take(v)» }", "ownership")
        noFunction("struct L { name: str }\nfn f(l: L) -> u64 { let n = «l.name»\n n.len() }", "ownership")
    }

    fun testReadBorrowsCanBeCaptured() {
        function(
            """
            fn size(v: Vec<u64>) -> u64 { v.len() }
            fn f(v: Vec<u64>) -> u64 {
                let n = «size(v) + v.len()»
                n
            }
            """,
            """
            fn size(v: Vec<u64>) -> u64 { v.len() }
            fn f(v: Vec<u64>) -> u64 {
                let n = extracted(v)
                n
            }

            fn extracted(v: Vec<u64>) -> u64 {
                size(v) + v.len()
            }
            """,
        )
    }

    fun testDiscardedLastValueIsNotReturned() {
        function(
            """
            fn compute(a: u64) -> u64 { a }
            fn f(a: u64) -> u64 {
                «compute(a)»
                a
            }
            """,
            """
            fn compute(a: u64) -> u64 { a }
            fn f(a: u64) -> u64 {
                extracted(a)
                a
            }

            fn extracted(a: u64) {
                compute(a)
                ()
            }
            """,
        )
    }

    fun testOverflowModeMovesWithTheArithmetic() {
        function(
            """
            @overflow(wrap)
            fn f(a: u64) -> u64 {
                let x = «a * 3»
                x
            }
            """,
            """
            @overflow(wrap)
            fn f(a: u64) -> u64 {
                let x = extracted(a)
                x
            }

            @overflow(wrap)
            fn extracted(a: u64) -> u64 {
                a * 3
            }
            """,
        )
    }

    fun testLoopWithItsBreakCanMove() {
        function(
            """
            fn f(a: u64) -> u64 {
                «for i in 0..a {
                    if i > 3 { break }
                }»
                a
            }
            """,
            """
            fn f(a: u64) -> u64 {
                extracted(a)
                a
            }

            fn extracted(a: u64) {
                for i in 0..a {
                    if i > 3 { break }
                }
            }
            """,
        )
    }

    // ------------------------------------------------------------------
    // Documents and handlers
    // ------------------------------------------------------------------

    fun testUncommittedTypingIsCommittedFirst() {
        configure("fn f(a: u64) -> u64 { a + 1 }")
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// note\n") }
        assertFalse(PsiDocumentManager.getInstance(project).isCommitted(document))
        val start = document.text.indexOf("a + 1")
        val result = BloodExtractVariableProcessor(project).extractVariable(myFixture.file, TextRange.from(start, 5))
        assertTrue("$result", result is ExtractVariableResult.Success)
        assertEquals("// note\nfn f(a: u64) -> u64 { let value = a + 1\n    value }", document.text)
    }

    fun testHandlersReportRefusalsAndGoToTheNewName() {
        val refused = select("fn f(a: u64, b: u64, c: u64) -> u64 { a * «b + c» }")
        myFixture.editor.selectionModel.setSelection(refused.startOffset, refused.endOffset)
        try {
            BloodIntroduceVariableHandler().invoke(project, myFixture.editor, myFixture.file, null)
            fail("Expected a refusal")
        } catch (e: CommonRefactoringUtil.RefactoringErrorHintException) {
            assertTrue(e.message!!.contains("not one complete expression"))
        }

        val selection = select("fn f(a: u64) -> u64 {\n    let x = «a + 1»\n    x\n}")
        myFixture.editor.selectionModel.setSelection(selection.startOffset, selection.endOffset)
        BloodExtractFunctionHandler().invoke(project, myFixture.editor, myFixture.file, null)
        val document = myFixture.editor.document
        assertTrue(document.text.startsWith("extracted(a: u64)", myFixture.caretOffset))
    }
}
