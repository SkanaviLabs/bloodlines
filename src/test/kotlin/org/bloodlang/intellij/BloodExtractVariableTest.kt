// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.util.TextRange
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.refactoring.BloodNamesValidator
import org.bloodlang.intellij.refactoring.extract.BloodExtractVariableProcessor
import org.bloodlang.intellij.refactoring.extract.ExtractVariableResult

/**
 * Headless tests for Blood Extract Variable.
 */
class BloodExtractVariableTest : BloodLightTestCase() {

    private fun processor(): BloodExtractVariableProcessor = BloodExtractVariableProcessor(project)

    /** Replaces `<selection>` / `</selection>` markers with a configured file and the selected range. */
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
        replaceAdditional: Boolean = false,
    ): Pair<ExtractVariableResult, BloodFile> {
        val (file, selection) = configureSelection(code)
        val result = processor().extractVariable(file, selection, name, replaceAdditional)
        return result to file
    }

    private fun assertFailure(code: String, name: String? = null, replaceAdditional: Boolean = false): ExtractVariableResult.Failure {
        val before = code.replace("<selection>", "").replace("</selection>", "")
        val (result, file) = extract(code, name, replaceAdditional)
        assertTrue("Expected failure but got $result", result is ExtractVariableResult.Failure)
        assertEquals("Failed extraction must not modify the file", before, file.text)
        return result as ExtractVariableResult.Failure
    }

    // ------------------------------------------------------------------
    // Basic extraction and placement
    // ------------------------------------------------------------------

    fun testExtractSimpleExpressionInsideLetInitializer() {
        val (result, _) = extract(
            """
            fn f(a: u64, b: u64) -> u64 {
                let sum = <selection>a + b</selection>
                sum
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        result as ExtractVariableResult.Success
        assertEquals("value", result.name)
        assertEquals("let value = a + b", result.declarationText)
        assertEquals(1, result.replacedRanges.size)
        assertEquals(0, result.extraOccurrencesReplaced)
        myFixture.checkResult(
            """
            fn f(a: u64, b: u64) -> u64 {
                let value = a + b
                let sum = value
                sum
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractExpressionFromFunctionArgument() {
        val (result, _) = extract(
            """
            fn check(x: u64) -> u64 { x }
            fn f(a: u64, b: u64) -> u64 {
                check(<selection>a * b + 1</selection>)
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            fn check(x: u64) -> u64 { x }
            fn f(a: u64, b: u64) -> u64 {
                let value = a * b + 1
                check(value)
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testInsertedInCorrectEnclosingBlockForNestedStatement() {
        val (result, _) = extract(
            """
            fn f(x: u64) -> u64 {
                if x > 0 {
                    let y = <selection>x * 2</selection>
                    y + 1
                } else {
                    0
                }
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            fn f(x: u64) -> u64 {
                if x > 0 {
                    let value = x * 2
                    let y = value
                    y + 1
                } else {
                    0
                }
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractInsideNestedBlockRespectsShadowedScope() {
        val (result, _) = extract(
            """
            fn f() -> u64 {
                let y = 1
                let z = {
                    let y = 10
                    <selection>y + 1</selection>
                }
                z + y
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let y = 1
                let z = {
                    let y = 10
                    let value = y + 1
                    value
                }
                z + y
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testExtractInSingleLineBlock() {
        val (result, _) = extract("fn f(a: u64) -> u64 { <selection>a + 1</selection> }\n")
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult("fn f(a: u64) -> u64 { let value = a + 1\n    value }\n")
        assertNoErrors()
    }

    fun testExtractCallExpressionSuggestsCalleeBasedName() {
        val (result, _) = extract(
            """
            fn compute(x: u64) -> u64 { x * 2 }
            fn f(a: u64) -> u64 {
                <selection>compute(a)</selection>
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        result as ExtractVariableResult.Success
        assertEquals("compute_result", result.name)
        myFixture.checkResult(
            """
            fn compute(x: u64) -> u64 { x * 2 }
            fn f(a: u64) -> u64 {
                let compute_result = compute(a)
                compute_result
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    // ------------------------------------------------------------------
    // Naming
    // ------------------------------------------------------------------

    fun testSuggestNameFromMemberAccess() {
        val (file, selection) = configureSelection(
            """
            struct Line { qty: u64 }
            fn f(l: Line) -> u64 {
                let x = <selection>l.qty</selection>
                x
            }
            """.trimIndent(),
        )
        val suggested = processor().suggestName(file, selection)
        assertEquals("qty", suggested)
        val result = processor().extractVariable(file, selection)
        assertTrue(result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            struct Line { qty: u64 }
            fn f(l: Line) -> u64 {
                let qty = l.qty
                let x = qty
                x
            }
            """.trimIndent(),
        )
    }

    fun testSuggestedNameAvoidsExistingBindingAndIsValid() {
        val (file, selection) = configureSelection(
            """
            fn f() -> u64 {
                let value = 1
                let x = <selection>2 + 3</selection>
                x + value
            }
            """.trimIndent(),
        )
        val suggested = processor().suggestName(file, selection)
        assertNotNull(suggested)
        assertEquals("value_1", suggested)
        assertTrue(BloodNamesValidator().isIdentifier(suggested!!, project))
        assertFalse("Suggested name must not be a hard keyword", BloodNamesValidator().isKeyword(suggested, project))
        val result = processor().extractVariable(file, selection)
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        assertEquals("value_1", (result as ExtractVariableResult.Success).name)
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let value = 1
                let value_1 = 2 + 3
                let x = value_1
                x + value
            }
            """.trimIndent(),
        )
    }

    fun testExplicitNameIsValidatedAndCollisionRejected() {
        val keywordFailure = assertFailure(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>a + 1</selection>
                x
            }
            """.trimIndent(),
            name = "let",
        )
        assertTrue(keywordFailure.message.contains("not a valid Blood identifier"))

        val (file, selection) = configureSelection(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>a + 1</selection>
                x
            }
            """.trimIndent(),
        )
        val collision = processor().extractVariable(file, selection, name = "x")
        assertTrue(collision is ExtractVariableResult.Failure)
        assertTrue((collision as ExtractVariableResult.Failure).message.contains("already visible"))

        val invalid = processor().extractVariable(file, selection, name = "1bad")
        assertTrue(invalid is ExtractVariableResult.Failure)
    }

    // ------------------------------------------------------------------
    // Comments / raw strings preserved
    // ------------------------------------------------------------------

    fun testExtractPreservesTrailingComment() {
        val (result, _) = extract(
            """
            fn f() -> u64 {
                let x = <selection>1 + 2</selection> // keep this note
                x
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            fn f() -> u64 {
                let value = 1 + 2
                let x = value // keep this note
                x
            }
            """.trimIndent(),
        )
        assertTrue(myFixture.file.text.contains("// keep this note"))
        assertNoErrors()
    }

    fun testExtractPreservesRawAndBlockStringsVerbatim() {
        val raw = "r#\"raw \\\"quotes\\\" and // not a comment\"#"
        val (result, _) = extract(
            "fn f() -> str {\n" +
                "    // preceding comment stays\n" +
                "    let text = <selection>$raw</selection>\n" +
                "    text\n" +
                "}\n",
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        assertTrue(
            "Raw string must stay verbatim in the let declaration",
            myFixture.file.text.contains("let value = $raw"),
        )
        assertTrue("Raw string must stay verbatim at the use site", myFixture.file.text.contains("let text = value"))
        assertTrue("Preceding comment must be preserved", myFixture.file.text.contains("// preceding comment stays"))
        assertNoErrors()
    }

    fun testExtractPreservesBlockStringVerbatim() {
        val code = "fn f() -> str {\n" +
            "    let note = <selection>\"\"\"\n" +
            "line one\n" +
            "line two\n" +
            "\"\"\"</selection>\n" +
            "    note\n" +
            "}\n"
        val (file, selection) = configureSelection(code)
        val result = processor().extractVariable(file, selection)
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        val expected = "fn f() -> str {\n" +
            "    let value = \"\"\"\n" +
            "line one\n" +
            "line two\n" +
            "\"\"\"\n" +
            "    let note = value\n" +
            "    note\n" +
            "}\n"
        assertEquals(expected, file.text)
        assertNoErrors()
    }

    fun testCaretInsideStringLiteralExpandsToWholeLiteral() {
        val file = configure(
            "fn f() -> str {\n" +
                "    let text = \"hello\"\n" +
                "    text\n" +
                "}\n",
        )
        val offset = file.text.indexOf("hello")
        val result = processor().extractVariable(file, TextRange(offset, offset), name = "value")
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        assertEquals(
            "fn f() -> str {\n" +
                "    let value = \"hello\"\n" +
                "    let text = value\n" +
                "    text\n" +
                "}\n",
            file.text,
        )
    }

    fun testExtractPreservesInterpolatedStringText() {
        val (result, _) = extract(
            """
            fn f(who: str) -> str {
                let greeting = <selection>"hi ${'$'}who"</selection>
                greeting
            }
            """.trimIndent(),
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        myFixture.checkResult(
            """
            fn f(who: str) -> str {
                let value = "hi ${'$'}who"
                let greeting = value
                greeting
            }
            """.trimIndent(),
        )
    }

    // ------------------------------------------------------------------
    // Incomplete / invalid selections
    // ------------------------------------------------------------------

    fun testNoExtractionFromIncompleteExpression() {
        val trailingOperator = assertFailure(
            """
            fn f(a: u64, b: u64) -> u64 {
                let x = <selection>a +</selection> b
                x
            }
            """.trimIndent(),
        )
        assertTrue(
            "Expected a clear incomplete-expression message, got ${trailingOperator.message}",
            trailingOperator.message.contains("complete expression"),
        )

        val unclosedParen = assertFailure(
            """
            fn f(a: u64, b: u64) -> u64 {
                let x = <selection>(a + b</selection>)
                x
            }
            """.trimIndent(),
        )
        assertTrue(unclosedParen.message.contains("unclosed") || unclosedParen.message.contains("complete"))

        val leadingOperator = assertFailure(
            """
            fn f(a: u64, b: u64) -> u64 {
                let x = a <selection>* b</selection>
                x
            }
            """.trimIndent(),
        )
        assertTrue(leadingOperator.message.contains("complete expression"))

        val partialToken = assertFailure(
            """
            fn f(alpha: u64) -> u64 {
                let x = al<selection>pha</selection>
                x
            }
            """.trimIndent(),
        )
        assertTrue(partialToken.message.contains("middle of a token") || partialToken.message.contains("token boundary"))
    }

    fun testNoExtractionOfStatementOrPatternOrType() {
        // A whole let statement is not an expression.
        val letFailure = assertFailure(
            """
            fn f(a: u64) -> u64 {
                <selection>let x = a + 1</selection>
                x
            }
            """.trimIndent(),
        )
        assertTrue(letFailure.message.contains("statement keyword") || letFailure.message.contains("keyword"))

        // A type annotation inside a let is not an expression.
        val typeFailure = assertFailure(
            """
            fn f() -> u64 {
                let x: <selection>u64</selection> = 1
                x
            }
            """.trimIndent(),
        )
        assertTrue(typeFailure.message.contains("type annotation") || typeFailure.message.contains("pattern"))

        // A declaration name is not an expression.
        val nameFailure = assertFailure(
            """
            fn f() -> u64 {
                let <selection>value</selection> = 1
                value
            }
            """.trimIndent(),
        )
        assertTrue(nameFailure.message.contains("declaration or binding name"))
    }

    fun testNoExtractionFromClosureBodyBecauseEvaluationWouldChange() {
        val failure = assertFailure(
            """
            fn f(a: u64) -> u64 {
                let c = { x => <selection>x + a</selection> }
                c(1)
            }
            """.trimIndent(),
        )
        assertTrue(
            "Expected closure message, got ${failure.message}",
            failure.message.contains("closure", ignoreCase = true),
        )
    }

    fun testNoExtractionOfMemberSegmentOrCalleeAlone() {
        val member = assertFailure(
            """
            struct Line { qty: u64 }
            fn f(l: Line) -> u64 {
                let x = l.<selection>qty</selection>
                x
            }
            """.trimIndent(),
        )
        assertTrue(member.message.contains("member"))

        val callee = assertFailure(
            """
            fn g(x: u64) -> u64 { x }
            fn f() -> u64 {
                let y = <selection>g</selection>(1)
                y
            }
            """.trimIndent(),
        )
        assertTrue(callee.message.contains("callee") || callee.message.contains("complete expression"))
    }

    fun testSelectionSpanningMultipleStatementsRejected() {
        val failure = assertFailure(
            """
            fn f(a: u64) -> u64 {
                <selection>a + 1
                a + 2</selection>
            }
            """.trimIndent(),
        )
        assertTrue(
            "Expected multi-line/statement rejection, got ${failure.message}",
            failure.message.contains("statement") || failure.message.contains("lines") || failure.message.contains("multiple"),
        )
    }

    // ------------------------------------------------------------------
    // Optional identical-occurrence replacement
    // ------------------------------------------------------------------

    fun testReplaceAdditionalIdenticalOccurrencesWhenSafe() {
        val (result, _) = extract(
            """
            fn f(a: u64, b: u64) -> u64 {
                let x = <selection>a + b</selection>
                let y = a + b
                x + y
            }
            """.trimIndent(),
            replaceAdditional = true,
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        result as ExtractVariableResult.Success
        assertEquals(1, result.extraOccurrencesReplaced)
        assertEquals(2, result.replacedRanges.size)
        myFixture.checkResult(
            """
            fn f(a: u64, b: u64) -> u64 {
                let value = a + b
                let x = value
                let y = value
                x + y
            }
            """.trimIndent(),
        )
        assertNoErrors()
    }

    fun testAdditionalIdenticalOccurrencesSkipNestedShadowedBlock() {
        val (result, _) = extract(
            """
            fn f(a: u64) -> u64 {
                let x = <selection>a + 1</selection>
                let z = {
                    let a = 5
                    a + 1
                }
                x + z
            }
            """.trimIndent(),
            replaceAdditional = true,
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        result as ExtractVariableResult.Success
        assertEquals("The nested block occurrence must not be replaced", 0, result.extraOccurrencesReplaced)
        myFixture.checkResult(
            """
            fn f(a: u64) -> u64 {
                let value = a + 1
                let x = value
                let z = {
                    let a = 5
                    a + 1
                }
                x + z
            }
            """.trimIndent(),
        )
    }

    fun testAdditionalOccurrencesNotReplacedForImpureExpression() {
        val (result, _) = extract(
            """
            fn g(x: u64) -> u64 { x }
            fn f(a: u64) -> u64 {
                let x = <selection>g(a)</selection>
                let y = g(a)
                x + y
            }
            """.trimIndent(),
            replaceAdditional = true,
        )
        assertTrue("Expected success, got $result", result is ExtractVariableResult.Success)
        result as ExtractVariableResult.Success
        assertEquals("Calls may have side effects and must not be duplicated", 0, result.extraOccurrencesReplaced)
        assertTrue(
            "A warning should explain why additional occurrences were kept",
            result.warnings.any { it.contains("side effects") },
        )
        myFixture.checkResult(
            """
            fn g(x: u64) -> u64 { x }
            fn f(a: u64) -> u64 {
                let g_result = g(a)
                let x = g_result
                let y = g(a)
                x + y
            }
            """.trimIndent(),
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
