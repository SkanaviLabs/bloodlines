// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.util.TextRange
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionProcessor
import org.bloodlang.intellij.refactoring.extract.ExtractFunctionMode
import org.bloodlang.intellij.refactoring.extract.ExtractFunctionResult

/**
 * Headless tests for Blood Extract Function: expression extraction, statement
 * extraction with parameters and return values, companion (member) context,
 * conservative rejection of unsafe transformations, and comment preservation.
 */
class BloodExtractFunctionTest : BloodLightTestCase() {

    private fun processor(): BloodExtractFunctionProcessor = BloodExtractFunctionProcessor(project)

    private fun configureSelection(code: String): Pair<BloodFile, TextRange> {
        val open = code.indexOf("<selection>")
        val close = code.indexOf("</selection>")
        check(open >= 0 && close > open) { "Test code must contain selection markers" }
        val selected = code.substring(open + "<selection>".length, close)
        val clean = code.substring(0, open) + selected + code.substring(close + "</selection>".length)
        val file = configure(clean)
        return file to TextRange(open, open + selected.length)
    }

    private fun extract(
        code: String,
        name: String? = null,
    ): Pair<ExtractFunctionResult, BloodFile> {
        val (file, selection) = configureSelection(code)
        val result = processor().extractFunction(file, selection, name)
        return result to file
    }

    private fun success(result: ExtractFunctionResult): ExtractFunctionResult.Success {
        assertTrue("Expected success, got $result", result is ExtractFunctionResult.Success)
        return result as ExtractFunctionResult.Success
    }

    private fun failure(result: ExtractFunctionResult): ExtractFunctionResult.Failure {
        assertTrue("Expected failure but got $result", result is ExtractFunctionResult.Failure)
        return result as ExtractFunctionResult.Failure
    }

    private fun assertRejected(code: String, expectedMessagePart: String): ExtractFunctionResult.Failure {
        val before = code.replace("<selection>", "").replace("</selection>", "")
        val (result, file) = extract(code)
        val failure = failure(result)
        assertEquals("Rejected extraction must not modify the file", before, file.text)
        assertTrue(
            "Expected message containing `$expectedMessagePart`, got: ${failure.message}",
            failure.message.contains(expectedMessagePart, ignoreCase = true),
        )
        return failure
    }

    // ------------------------------------------------------------------
    // Expression extraction
    // ------------------------------------------------------------------

    fun testLayerStateBecomesAParameter() {
        val (result, file) = extract("layer L: S {\n    fn a() -> u64 {\n        let x = <selection>n + 1</selection>\n        x\n    }\n    let n: u64 = 1\n}\n", "next")
        success(result)
        assertTrue(file.text, file.text.contains("next(n)") && file.text.contains("fn next(n: u64) -> u64"))
    }

    fun testExtractExpressionIntoFunctionWithTypedParametersAndReturnType() {
        val (result, _) = extract(
            """
            fn f(a: u64, b: u64) -> u64 {
                let sum = <selection>a + b</selection>
                sum * 2
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.EXPRESSION, ok.mode)
        assertEquals("extracted", ok.name)
        assertEquals("extracted", ok.qualifiedName)
        assertEquals("extracted(a, b)", ok.callText)
        assertEquals(2, ok.parameters.size)
        assertEquals("a", ok.parameters[0].name)
        assertEquals("u64", ok.parameters[0].typeText)
        assertEquals("b", ok.parameters[1].name)
        assertEquals("u64", ok.parameters[1].typeText)
        assertEquals("u64", ok.returnType)
        assertEquals("fn extracted(a: u64, b: u64) -> u64 {\n    a + b\n}", ok.functionText)

        myFixture.checkResult(
            """
            fn f(a: u64, b: u64) -> u64 {
                let sum = extracted(a, b)
                sum * 2
            }

            fn extracted(a: u64, b: u64) -> u64 {
                a + b
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractExpressionSeesOnlyLocalsAsParametersNotGlobals() {
        val (result, _) = extract(
            """
            const LIMIT: u64 = 100
            fn f(a: u64) -> u64 {
                let x = <selection>a + LIMIT</selection>
                x
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("Only the local `a` is a parameter; `LIMIT` is a top-level constant", 1, ok.parameters.size)
        assertEquals("a", ok.parameters[0].name)
        assertEquals("u64", ok.parameters[0].typeText)
        assertEquals("u64", ok.returnType)
        assertEquals("extracted(a)", ok.callText)

        myFixture.checkResult(
            """
            const LIMIT: u64 = 100
            fn f(a: u64) -> u64 {
                let x = extracted(a)
                x
            }

            fn extracted(a: u64) -> u64 {
                a + LIMIT
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractCallExpressionInheritsReturnTypeFromCallee() {
        val (result, _) = extract(
            """
            fn compute(x: u64) -> u64 { x * 2 }
            fn f(a: u64) -> u64 {
                let y = <selection>compute(a)</selection>
                y
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("u64", ok.returnType)
        assertEquals("extracted(a)", ok.callText)
        assertEquals("fn extracted(a: u64) -> u64 {\n    compute(a)\n}", ok.functionText)
        myFixture.checkResult(
            """
            fn compute(x: u64) -> u64 { x * 2 }
            fn f(a: u64) -> u64 {
                let y = extracted(a)
                y
            }

            fn extracted(a: u64) -> u64 {
                compute(a)
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractExpressionWithNoParametersAndStringReturnType() {
        val (result, _) = extract(
            """
            fn f() -> str {
                let text = <selection>"hello"</selection>
                text
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(0, ok.parameters.size)
        assertEquals("str", ok.returnType)
        assertEquals("extracted()", ok.callText)
        myFixture.checkResult(
            """
            fn f() -> str {
                let text = extracted()
                text
            }

            fn extracted() -> str {
                "hello"
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractExpressionPreservesRawStringVerbatim() {
        val raw = "r#\"raw // not a comment\"#"
        val (result, _) = extract(
            "fn f() -> str {\n" +
                "    let text = <selection>$raw</selection>\n" +
                "    text\n" +
                "}\n",
        )
        val ok = success(result)
        assertEquals("str", ok.returnType)
        assertTrue(
            "Raw string must stay verbatim inside the extracted function",
            ok.functionText.contains(raw),
        )
        assertTrue(myFixture.file.text.contains("let text = extracted()"))
        assertNoErrors()
    }

    // ------------------------------------------------------------------
    // Statement extraction
    // ------------------------------------------------------------------

    fun testExtractTailExpressionStatementAsFunction() {
        val (result, _) = extract(
            """
            fn f(a: u64, b: u64) -> u64 {
                <selection>a * b</selection>
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.STATEMENTS, ok.mode)
        assertEquals("extracted(a, b)", ok.callText)
        assertEquals("u64", ok.returnType)
        assertEquals("fn extracted(a: u64, b: u64) -> u64 {\n    a * b\n}", ok.functionText)
        myFixture.checkResult(
            """
            fn f(a: u64, b: u64) -> u64 {
                extracted(a, b)
            }

            fn extracted(a: u64, b: u64) -> u64 {
                a * b
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementBlockWithParametersAndReturnValue() {
        val (result, _) = extract(
            """
            fn compute(x: u64, y: u64) -> u64 {
                <selection>let sum = x + y
                sum * 2</selection>
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.STATEMENTS, ok.mode)
        assertEquals(2, ok.parameters.size)
        assertEquals("x", ok.parameters[0].name)
        assertEquals("y", ok.parameters[1].name)
        assertEquals("u64", ok.returnType)
        assertEquals("extracted(x, y)", ok.callText)
        assertEquals(
            "fn extracted(x: u64, y: u64) -> u64 {\n    let sum = x + y\n    sum * 2\n}",
            ok.functionText,
        )
        myFixture.checkResult(
            """
            fn compute(x: u64, y: u64) -> u64 {
                extracted(x, y)
            }

            fn extracted(x: u64, y: u64) -> u64 {
                let sum = x + y
                sum * 2
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementsReturningEscapingLetBinding() {
        val (result, _) = extract(
            """
            fn f(a: u64, b: u64) -> u64 {
                <selection>let sum = a + b
                let doubled: u64 = sum * 2</selection>
                doubled + 1
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.STATEMENTS, ok.mode)
        assertEquals("u64", ok.returnType)
        assertEquals("extracted(a, b)", ok.callText)
        assertEquals(
            "fn extracted(a: u64, b: u64) -> u64 {\n" +
                "    let sum = a + b\n" +
                "    let doubled: u64 = sum * 2\n" +
                "    doubled\n" +
                "}",
            ok.functionText,
        )
        myFixture.checkResult(
            """
            fn f(a: u64, b: u64) -> u64 {
                let doubled: u64 = extracted(a, b)
                doubled + 1
            }

            fn extracted(a: u64, b: u64) -> u64 {
                let sum = a + b
                let doubled: u64 = sum * 2
                doubled
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementsFromMiddleOfBlockReturningEscapingBinding() {
        val (result, _) = extract(
            """
            fn f(a: u64) -> u64 {
                let x: u64 = a + 1
                <selection>let y: u64 = x * 2
                let z: u64 = y + 3</selection>
                z
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.STATEMENTS, ok.mode)
        assertEquals("x", ok.parameters.single().name)
        assertEquals("u64", ok.parameters.single().typeText)
        assertEquals("u64", ok.returnType)
        assertEquals("extracted(x)", ok.callText)
        assertEquals(
            "fn extracted(x: u64) -> u64 {\n    let y: u64 = x * 2\n    let z: u64 = y + 3\n    z\n}",
            ok.functionText,
        )
        myFixture.checkResult(
            """
            fn f(a: u64) -> u64 {
                let x: u64 = a + 1
                let z: u64 = extracted(x)
                z
            }

            fn extracted(x: u64) -> u64 {
                let y: u64 = x * 2
                let z: u64 = y + 3
                z
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementsPreservesInternalComment() {
        val (result, _) = extract(
            """
            fn f(a: u64) -> u64 {
                <selection>let x = a + 1
                // adjust the value
                let y: u64 = x * 2</selection>
                y
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("u64", ok.returnType)
        assertTrue("The internal comment must move with the statements", ok.functionText.contains("// adjust the value"))
        myFixture.checkResult(
            """
            fn f(a: u64) -> u64 {
                let y: u64 = extracted(a)
                y
            }

            fn extracted(a: u64) -> u64 {
                let x = a + 1
                // adjust the value
                let y: u64 = x * 2
                y
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementsWithoutEscapingBindingHasNoReturn() {
        val (result, _) = extract(
            """
            fn f(a: u64) -> u64 {
                <selection>let x: u64 = a + 1
                let y: u64 = x * 2</selection>
                99
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals(ExtractFunctionMode.STATEMENTS, ok.mode)
        assertEquals("The last selected statement is a let, not a tail expression", null, ok.returnType)
        assertEquals("extracted(a)", ok.callText)
        assertEquals(
            "fn extracted(a: u64) {\n    let x: u64 = a + 1\n    let y: u64 = x * 2\n}",
            ok.functionText,
        )
        myFixture.checkResult(
            """
            fn f(a: u64) -> u64 {
                extracted(a)
                99
            }

            fn extracted(a: u64) {
                let x: u64 = a + 1
                let y: u64 = x * 2
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    // ------------------------------------------------------------------
    // Companion / member context
    // ------------------------------------------------------------------

    fun testExtractExpressionInsideCompanionGeneratesCompanionHelper() {
        val (result, _) = extract(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line, factor: u64) -> u64 {
                let total = <selection>factor * factor</selection>
                total + l.qty
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("extracted", ok.name)
        assertEquals("Line.extracted", ok.qualifiedName)
        assertEquals("Line.extracted(factor)", ok.callText)
        assertEquals("factor", ok.parameters.single().name)
        assertEquals("u64", ok.returnType)
        assertEquals(
            "fn Line.extracted(factor: u64) -> u64 {\n    factor * factor\n}",
            ok.functionText,
        )
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line, factor: u64) -> u64 {
                let total = Line.extracted(factor)
                total + l.qty
            }

            fn Line.extracted(factor: u64) -> u64 {
                factor * factor
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractStatementsInsideCompanionGenerateCompanionHelper() {
        val (result, _) = extract(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 {
                <selection>let qty = l.qty
                qty * 3</selection>
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("Line.extracted", ok.qualifiedName)
        assertEquals("Line.extracted(l)", ok.callText)
        assertEquals("l", ok.parameters.single().name)
        assertEquals("Line", ok.parameters.single().typeText)
        assertEquals("u64", ok.returnType)
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 {
                Line.extracted(l)
            }

            fn Line.extracted(l: Line) -> u64 {
                let qty = l.qty
                qty * 3
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractInsideImplOperationGeneratesFreeFunction() {
        val (result, _) = extract(
            """
            struct Line { qty: u64 }
            impl Doubles for Line {
                fn doubled(x: u64) -> u64 {
                    let r = <selection>x * 2</selection>
                    r
                }
            }
            """.trimIndent(),
        )
        val ok = success(result)
        assertEquals("extracted", ok.qualifiedName)
        assertEquals("extracted(x)", ok.callText)
        assertTrue("A free function is generated after the impl", ok.functionText.startsWith("fn extracted(x: u64)"))
        // The unsuffixed literal takes the type of the other operand.
        assertEquals("u64", ok.returnType)
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            impl Doubles for Line {
                fn doubled(x: u64) -> u64 {
                    let r = extracted(x)
                    r
                }
            }

            fn extracted(x: u64) -> u64 {
                x * 2
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    // ------------------------------------------------------------------
    // Naming and function text overrides
    // ------------------------------------------------------------------

    fun testExplicitFunctionNameAndCollisionHandling() {
        val (result, _) = extract(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>a + a</selection>
                x
            }
            """.trimIndent(),
            name = "plus_one",
        )
        val ok = success(result)
        assertEquals("plus_one", ok.name)
        assertEquals("plus_one(a)", ok.callText)
        assertTrue(myFixture.file.text.contains("fn plus_one(a: u64) -> u64"))

        // A name that already exists in the same namespace is rejected.
        val (file, selection) = configureSelection(
            """
            fn helper() -> u64 { 1 }
            fn f(a: u64) -> u64 {
                let x = <selection>a + 1</selection>
                x
            }
            """.trimIndent(),
        )
        val collision = processor().extractFunction(file, selection, name = "helper")
        assertTrue(collision is ExtractFunctionResult.Failure)
        assertTrue((collision as ExtractFunctionResult.Failure).message.contains("already exists"))

        val invalid = processor().extractFunction(file, selection, name = "fn")
        assertTrue(invalid is ExtractFunctionResult.Failure)
        assertTrue((invalid as ExtractFunctionResult.Failure).message.contains("not a valid Blood identifier"))
    }

    fun testSuggestedNameAvoidsExistingDeclarations() {
        val (file, selection) = configureSelection(
            """
            fn extracted() -> u64 { 1 }
            fn f(a: u64) -> u64 {
                let x = <selection>a + a</selection>
                x
            }
            """.trimIndent(),
        )
        val suggested = processor().suggestName(file, selection)
        assertEquals("extracted_1", suggested)
        val result = processor().extractFunction(file, selection)
        val ok = success(result)
        assertEquals("extracted_1", ok.name)
        assertTrue(file.text.contains("fn extracted_1(a: u64) -> u64"))
    }

    // ------------------------------------------------------------------
    // Conservative rejection
    // ------------------------------------------------------------------

    fun testRejectControlFlowReturn() {
        val failure = assertRejected(
            """
            fn f(a: u64) -> u64 {
                <selection>let x = a + 1
                return x</selection>
            }
            """.trimIndent(),
            expectedMessagePart = "return",
        )
        assertTrue(failure.message.contains("control flow"))
    }

    fun testRejectBreakAndContinue() {
        assertRejected(
            """
            fn f(a: u64) -> u64 {
                <selection>let x = a + 1
                break</selection>
            }
            """.trimIndent(),
            expectedMessagePart = "break",
        )
        assertRejected(
            """
            fn f(a: u64) -> u64 {
                <selection>let x = a + 1
                continue</selection>
            }
            """.trimIndent(),
            expectedMessagePart = "continue",
        )
    }

    fun testRejectAssignmentToOuterLocal() {
        val failure = assertRejected(
            """
            fn f(a: u64, b: u64) -> u64 {
                let count = 0
                <selection>count = a + b</selection>
                count
            }
            """.trimIndent(),
            expectedMessagePart = "count",
        )
        assertTrue(failure.message.contains("declared outside", ignoreCase = true))
    }

    fun testRejectMultipleEscapingBindings() {
        val failure = assertRejected(
            """
            fn f(a: u64) -> u64 {
                <selection>let x: u64 = a + 1
                let y: u64 = a + 2</selection>
                x + y
            }
            """.trimIndent(),
            expectedMessagePart = "at most one",
        )
        assertTrue(failure.message.contains("x"))
        assertTrue(failure.message.contains("y"))
    }

    fun testRejectSelfReference() {
        assertRejected(
            """
            fn f() -> u64 {
                let x = <selection>self.value</selection>
                x
            }
            """.trimIndent(),
            expectedMessagePart = "self",
        )
    }

    fun testRejectDestructuringLetStatements() {
        val failure = assertRejected(
            """
            fn f() -> u64 {
                <selection>let (a, b) = (1, 2)
                a + b</selection>
            }
            """.trimIndent(),
            expectedMessagePart = "destructuring",
        )
        assertTrue(failure.message.contains("let"))
    }

    fun testRejectSelfTypeReference() {
        assertRejected(
            """
            fn f() -> u64 {
                let x = <selection>Self.zero()</selection>
                x
            }
            """.trimIndent(),
            expectedMessagePart = "Self",
        )
    }

    fun testRejectIncompleteExpressionOrPartialStatement() {
        val incomplete = assertRejected(
            """
            fn f(a: u64, b: u64) -> u64 {
                let x = <selection>a +</selection> b
                x
            }
            """.trimIndent(),
            expectedMessagePart = "complete expression",
        )
        assertTrue(incomplete.message.contains("ends with"))

        // A non-expression fragment of a statement is not silently treated as complete statements.
        assertRejected(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>x =</selection> a + 1
                x
            }
            """.trimIndent(),
            expectedMessagePart = "complete",
        )
    }

    fun testCanExtractIsFalseForIncompleteSelection() {
        val (file, selection) = configureSelection(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>a +</selection> 1
                x
            }
            """.trimIndent(),
        )
        assertFalse(processor().canExtract(file, selection))
    }
}
