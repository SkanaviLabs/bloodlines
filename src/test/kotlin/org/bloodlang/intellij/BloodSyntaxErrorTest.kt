// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Newline/statement-separation tests plus syntax-error diagnostics and
 * recovery: meaningful PsiErrorElement messages near the faulty token, whole
 * file consumption, and valid functions/arms after an error still parsed.
 */
class BloodSyntaxErrorTest : BloodLightTestCase() {

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun elementsOfType(type: IElementType, root: PsiFile = myFixture.file): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(root, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun elementsOfType(element: PsiElement, type: IElementType): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(element, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun significantChildren(parent: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = parent.firstChild
        while (child != null) {
            val type = child.node.elementType
            if (type !== T.WHITE_SPACE && type !== TokenType.WHITE_SPACE &&
                type !== T.LINE_COMMENT && type !== T.DOC_COMMENT && type !== T.SHEBANG
            ) {
                result.add(child)
            }
            child = child.nextSibling
        }
        return result
    }

    private fun directChildrenOfType(parent: PsiElement, type: IElementType): List<PsiElement> =
        significantChildren(parent).filter { it.node.elementType === type }

    private fun expressionChildren(parent: PsiElement): List<PsiElement> =
        significantChildren(parent).filter {
            it.node.firstChildNode != null && it.node.elementType !== T.CONTEXTUAL_KEYWORD
        }

    private fun operatorText(node: PsiElement): String {
        val leaf = significantChildren(node).firstOrNull {
            it.node.firstChildNode == null && it.text.isNotBlank() && it.node.elementType !== T.NAME
        }
        return leaf?.text?.trim() ?: ""
    }

    private fun letValue(let: PsiElement): PsiElement {
        val eq = let.node.findChildByType(T.EQ)
        assertNotNull("LET_DECL must keep a direct EQ token: ${let.text}", eq)
        val afterEq = significantChildren(let).dropWhile { it.node.startOffset <= eq!!.startOffset }
        return afterEq.firstOrNull { it.node.firstChildNode != null && it.node.elementType !== T.CONTEXTUAL_KEYWORD }
            ?: error("LET_DECL has no value expression: ${let.text}")
    }

    private fun functionBlock(file: PsiFile, name: String): PsiElement {
        val fn = namedElements(file).firstOrNull { it.name == name && it.kind === T.FN_DECL }
        assertNotNull("Expected fn $name", fn)
        val block = directChildrenOfType(fn!!, T.BLOCK).singleOrNull()
        assertNotNull("FN_DECL $name must have a direct BLOCK child", block)
        return block!!
    }

    private fun blockStatements(block: PsiElement): List<PsiElement> =
        significantChildren(block).filter {
            val type = it.node.elementType
            type !== T.LBRACE && type !== T.RBRACE && type !== T.SEMICOLON
        }

    private fun errors(file: PsiFile): List<PsiErrorElement> =
        PsiTreeUtil.findChildrenOfType(file, PsiErrorElement::class.java).toList()

    private fun assertWholeFileConsumed(file: BloodFile, code: String) {
        var leaf = file.node.lastChildNode
        while (leaf?.lastChildNode != null) leaf = leaf.lastChildNode
        assertNotNull("Expected a last leaf", leaf)
        assertEquals("Parser must consume the whole file", code.length, leaf!!.startOffset + leaf.textLength)
        assertEquals("Parser must not rewrite source text", code, file.text)
    }

    private fun assertMeaningfulError(
        file: PsiFile,
        rangeStart: Int,
        rangeEnd: Int,
        keywords: List<String>,
        context: String,
    ): PsiErrorElement {
        val all = errors(file)
        assertTrue("Expected a syntax error for $context, got none", all.isNotEmpty())
        val inRange = all.filter { it.textRange.startOffset in rangeStart..rangeEnd }
        assertTrue(
            "Expected an error near $context (offset $rangeStart..$rangeEnd); got " +
                all.joinToString { "'${it.errorDescription}'@${it.textRange.startOffset}" },
            inRange.isNotEmpty(),
        )
        val matched = inRange.firstOrNull { err ->
            val desc = err.errorDescription
            desc.trim().length >= 4 && keywords.any { desc.contains(it, ignoreCase = true) }
        }
        assertNotNull(
            "Expected a meaningful message for $context containing one of $keywords; got " +
                inRange.joinToString { "'${it.errorDescription}'@${it.textRange.startOffset}" },
            matched,
        )
        return matched!!
    }

    private fun functionRange(file: PsiFile, name: String): IntRange {
        val fn = namedElements(file).firstOrNull { it.name == name && it.kind === T.FN_DECL }
        assertNotNull("Expected fn $name", fn)
        return fn!!.textRange.startOffset..fn.textRange.endOffset
    }

    private fun assertFunctionErrorFree(file: PsiFile, name: String) {
        val range = functionRange(file, name)
        val bad = errors(file).filter { it.textRange.startOffset in range }
        assertTrue(
            "Following valid fn $name must parse without errors: " +
                bad.joinToString { "'${it.errorDescription}'@${it.textRange.startOffset}" },
            bad.isEmpty(),
        )
    }

    // ------------------------------------------------------------------
    // Newline continuation and statement separation
    // ------------------------------------------------------------------

    fun testOperatorAtEndOfLineContinuesExpression() {
        val code = """
            fn f(a: u64, b: u64, c: u64) -> u64 {
                let x = a +
                    b * c
                let y = a &&
                    b > c
                let z = a ?? b +
                    c
                let w = a ==
                    b
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val lets = elementsOfType(T.LET_DECL, file)
        val xValue = letValue(lets.first { it.text.trimStart().startsWith("let x") })
        assertEquals(T.BINARY_EXPR, xValue.node.elementType)
        assertEquals("+", operatorText(xValue))
        assertEquals("a", expressionChildren(xValue).first().text)
        assertEquals("b * c", expressionChildren(xValue).last().text)
        assertEquals("*", operatorText(expressionChildren(xValue).last()))

        val yValue = letValue(lets.first { it.text.trimStart().startsWith("let y") })
        assertEquals(T.BINARY_EXPR, yValue.node.elementType)
        assertEquals("&&", operatorText(yValue))
        val yRight = expressionChildren(yValue).last()
        assertEquals("b > c", yRight.text)
        assertEquals(">", operatorText(yRight))

        val zValue = letValue(lets.first { it.text.trimStart().startsWith("let z") })
        assertEquals(T.BINARY_EXPR, zValue.node.elementType)
        assertEquals("??", operatorText(zValue))
        assertEquals("c", expressionChildren(expressionChildren(zValue).last()).last().text)

        val wValue = letValue(lets.first { it.text.trimStart().startsWith("let w") })
        assertEquals(T.BINARY_EXPR, wValue.node.elementType)
        assertEquals("==", operatorText(wValue))
        assertEquals("b", expressionChildren(wValue).last().text)
    }

    fun testLineLeadingParenAndBracketStartNewStatements() {
        val code = """
            fn f(x: u64, xs: Vec<u64>) -> u64 {
                let a = g()
                (x)
                let b = xs[0]
                [x]
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        // `g()` must not swallow the next line's `(x)` as a call.
        val gCall = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trim() == "g()" }
        assertNotNull("Expected standalone call g()", gCall)
        assertEquals("g()", gCall!!.text.trim())
        assertFalse("g() must not swallow the following (x)", gCall.text.contains("(x)"))

        val paren = elementsOfType(T.PAREN_EXPR, file).firstOrNull { it.text == "(x)" }
        assertNotNull("Expected standalone PAREN_EXPR (x)", paren)
        assertFalse("(x) must not be inside the g() call", PsiTreeUtil.isAncestor(gCall, paren!!, false))
        assertEquals(
            "Line-leading (x) is a direct statement in the function block",
            T.BLOCK,
            paren.parent.node.elementType,
        )

        // Same-line `xs[0]` is an INDEX_EXPR; the next line's `[x]` is a LIST_EXPR statement.
        val index = elementsOfType(T.INDEX_EXPR, file).firstOrNull { it.text == "xs[0]" }
        assertNotNull("Expected INDEX_EXPR xs[0]", index)
        val list = elementsOfType(T.LIST_EXPR, file).firstOrNull { it.text == "[x]" }
        assertNotNull("Expected standalone LIST_EXPR [x]", list)
        assertFalse("[x] must not be an index into the previous line", PsiTreeUtil.isAncestor(index!!, list!!, false))
        assertEquals(
            "Line-leading [x] is a direct statement in the function block",
            T.BLOCK,
            list.parent.node.elementType,
        )
    }

    fun testDotContinuationVersusLeadingDotImplicitVariant() {
        val code = """
            fn f(x: u64) -> u64 {
                let a = x
                    .to_u64()
                .Some(x)
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val calls = elementsOfType(T.CALL_EXPR, file)
        assertEquals("Expected the continued member call plus the .Some call", 2, calls.size)
        val continued = calls[0]
        val someCall = calls[1]
        assertTrue("First call must continue the previous line: `${continued.text}`", continued.text.contains(".to_u64()"))
        assertFalse("First call must not swallow .Some: `${continued.text}`", continued.text.contains(".Some"))
        assertEquals(".Some(x)", someCall.text.trim())
        assertTrue(
            "The .Some call must start after the continued call ends",
            someCall.textRange.startOffset > continued.textRange.endOffset,
        )
        // x.to_u64 stays one flat PATH_EXPR callee.
        val path = directChildrenOfType(continued, T.PATH_EXPR).singleOrNull()
        assertNotNull("Expected flat PATH_EXPR callee for continued call", path)
        assertEquals(listOf("x", "to_u64"), directChildrenOfType(path!!, T.REFERENCE_EXPR).map { it.text })
    }

    fun testTightMinusStartsNewStatementButSpacedMinusContinues() {
        val code = """
            fn f(x: u64, y: u64) -> u64 {
                let a = y
                -x
                let b = y
                - x
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "a line-leading `-` with no space starts a new statement")
        assertWholeFileConsumed(file, code)

        val lets = elementsOfType(T.LET_DECL, file)
        val aValue = letValue(lets.first { it.text.trimStart().startsWith("let a") })
        assertEquals("let a initializer stays just y", "y", aValue.text)
        assertEquals(T.PATH_EXPR, aValue.node.elementType)

        // Tight `-x` is a new UNARY_EXPR statement, not a subtraction from `y`.
        val unary = elementsOfType(T.UNARY_EXPR, file).singleOrNull()
        assertNotNull("Expected tight -x as UNARY_EXPR", unary)
        assertEquals("-x", unary!!.text.trim())
        assertFalse("Tight -x must not be inside let a", PsiTreeUtil.isAncestor(lets.first { it.text.contains("let a") }, unary, false))
        assertEquals("Unary operator is -", "-", operatorText(unary))

        // Spaced `- x` continues the previous let initializer as subtraction.
        val bValue = letValue(lets.first { it.text.trimStart().startsWith("let b") })
        assertEquals(T.BINARY_EXPR, bValue.node.elementType)
        assertEquals("-", operatorText(bValue))
        assertEquals("y", expressionChildren(bValue).first().text)
        assertEquals("x", expressionChildren(bValue).last().text)
        assertTrue("Spaced minus must cross the newline: `${bValue.text}`", bValue.text.contains("\n"))
    }

    fun testCallFollowedByNewlineParenBraceOrCatchStartsNewStatements() {
        val code = """
            fn f(x: u64) -> u64 {
                g()
                (x)
                { x }
                catch { _ => 0 }
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val block = functionBlock(file, "f")
        val statements = blockStatements(block)

        // `g()` ends at its own parens.
        val gCall = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trim() == "g()" }
        assertNotNull("Expected standalone call g()", gCall)
        assertEquals("g()", gCall!!.text.trim())

        // `(x)` is a separate PAREN_EXPR statement.
        val paren = elementsOfType(T.PAREN_EXPR, file).firstOrNull { it.text == "(x)" }
        assertNotNull("Expected PAREN_EXPR (x)", paren)
        assertFalse("(x) must not be part of g()", PsiTreeUtil.isAncestor(gCall, paren!!, false))
        assertTrue("(x) must be a statement in the function block", statements.contains(paren))

        // `{ x }` is a nested block statement, not a trailing closure of g().
        val nestedBlock = statements.firstOrNull {
            it.node.elementType === T.BLOCK && it.text.trim() == "{ x }"
        }
        assertNotNull("Expected nested block statement { x } in ${statements.map { it.text }}", nestedBlock)
        assertFalse("Nested block must not be inside g()", PsiTreeUtil.isAncestor(gCall, nestedBlock!!, false))
        assertTrue("Nested block must be a direct statement in the function block", statements.contains(nestedBlock))
        assertTrue("No CLOSURE should be created for { x }", elementsOfType(T.CLOSURE, file).none { it.text == "{ x }" })

        // Line-leading `catch { _ => 0 }` must not attach to the previous statement as CATCH_EXPR.
        assertTrue("No CATCH_EXPR may span a newline catch", elementsOfType(T.CATCH_EXPR, file).isEmpty())
        val catchCall = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trimStart().startsWith("catch") }
        assertNotNull("Line-leading catch with a brace body is a separate statement, got ${elementsOfType(T.CALL_EXPR, file).map { it.text }}", catchCall)
        assertTrue("Expected catch statement to keep its brace body", catchCall!!.text.contains("{ _ => 0 }"))
        assertTrue("Catch statement must not absorb g()", !catchCall.text.contains("g()"))
    }

    fun testDelimitedListsCallsAndParensSpanLines() {
        val code = """
            fn f(a: u64, b: u64) -> u64 {
                let list = [
                    a,
                    b,
                ]
                let value = g(
                    a,
                    b,
                )
                (a +
                    b)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val list = elementsOfType(T.LIST_EXPR, file).firstOrNull { it.text.contains("[\n") }
        assertNotNull("Expected multiline LIST_EXPR", list)
        assertTrue("List spans all lines: `${list!!.text}`", list.text.contains("a,") && list.text.contains("b,"))

        val call = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trimStart().startsWith("g(") }
        assertNotNull("Expected multiline CALL_EXPR g(...)", call)
        val argList = directChildrenOfType(call!!, T.ARGUMENT_LIST).singleOrNull()
        assertNotNull("Multiline call keeps ARGUMENT_LIST", argList)
        assertEquals(2, directChildrenOfType(argList!!, T.ARGUMENT).size)
        assertTrue("Call must span the newlines: `${call.text}`", call.text.contains("\n"))

        val paren = elementsOfType(T.PAREN_EXPR, file).firstOrNull { it.text.startsWith("(a +") }
        assertNotNull("Expected multiline PAREN_EXPR", paren)
        val binary = elementsOfType(paren!!, T.BINARY_EXPR).singleOrNull()
        assertNotNull("Multiline paren keeps the BINARY_EXPR", binary)
        assertEquals("+", operatorText(binary!!))
        assertEquals(setOf("a", "b"), expressionChildren(binary).map { it.text }.toSet())
    }

    fun testIfShorthandBodyBeforeParenthesizedStatementRegression() {
        val code = """
            fn f(cond: bool, x: u64) -> u64 {
                if cond { x }
                (1)
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val ifExpr = elementsOfType(T.IF_EXPR, file).singleOrNull()
        assertNotNull("Expected IF_EXPR", ifExpr)
        val body = directChildrenOfType(ifExpr!!, T.BLOCK).singleOrNull()
        assertNotNull("IF_EXPR must have one direct BLOCK body", body)
        assertEquals("{ x }", body!!.text)

        val xInBody = references(file).firstOrNull {
            it.text == "x" && body.textRange.containsOffset(it.textRange.startOffset)
        }
        assertNotNull("Expected x inside the if body block", xInBody)
        val target = resolveAt(xInBody!!.textRange.startOffset)
        assertTrue("x in the if body must resolve to parameter x", target is BloodNamedElementImpl)
        assertEquals(T.PARAM, (target as BloodNamedElementImpl).kind)

        val one = elementsOfType(T.PAREN_EXPR, file).firstOrNull { it.text == "(1)" }
        assertNotNull("Expected the next line's (1) as PAREN_EXPR", one)
        assertFalse("The next line's (1) must not be swallowed into IF_EXPR", ifExpr.textRange.containsOffset(one!!.textRange.startOffset))
    }

    // ------------------------------------------------------------------
    // Syntax errors and recovery
    // ------------------------------------------------------------------

    fun testMissingOperandReportsErrorAndRecoversToNextFunction() {
        val code = """
            fn bad(a: u64) -> u64 {
                let x = a +
            }
            fn good() -> u64 { 1 }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val range = functionRange(file, "bad")
        val err = assertMeaningfulError(
            file, range.first, range.last,
            listOf("expected", "right operand", "operand", "expression"),
            "missing right operand after `+`",
        )
        assertTrue("Error must point at the missing operand position near `}`", err.textRange.startOffset >= code.indexOf("a +"))
        assertFunctionErrorFree(file, "good")
    }

    fun testMissingClosersReportErrorsAndRecover() {
        class Case(val code: String, val badName: String, val description: String, val goodAfter: Boolean = true)
        val cases = listOf(
            Case(
                "fn bad(a: u64) -> u64 { let x = f(a\n}\nfn good() -> u64 { 1 }",
                "bad", "missing `)` in call",
            ),
            Case(
                "fn bad() -> u64 { let xs = [1, 2\n 0 }\nfn good() -> u64 { 1 }",
                "bad", "missing `]` in list",
            ),
            Case(
                "fn bad(a: u64) -> u64 { let x = (a + 1\n 0 }\nfn good() -> u64 { 1 }",
                "bad", "missing `)` in parenthesized expression",
            ),
            Case(
                "fn good() -> u64 { 1 }\nfn bad() -> u64 { let x = 1",
                "bad", "missing `}` at end of file", goodAfter = false,
            ),
        )
        val keywords = listOf(")", "]", "}", "expected", "missing", "unclosed")
        for (case in cases) {
            val file = configure(case.code)
            assertWholeFileConsumed(file, case.code)
            val range = functionRange(file, case.badName)
            assertMeaningfulError(file, range.first, range.last, keywords, case.description)
            val goodRange = functionRange(file, "good")
            assertTrue(
                "Preceding/following good fn must stay error-free in ${case.description}",
                errors(file).none { it.textRange.startOffset in goodRange },
            )
        }
    }

    fun testMissingSeparatorsReportErrors() {
        class Case(val code: String, val badName: String, val description: String)
        val cases = listOf(
            Case(
                "fn bad(a: u64, b: u64) -> u64 { f(a b) }\nfn good() -> u64 { 1 }",
                "bad", "missing `,` between call arguments",
            ),
            Case(
                "fn bad() -> u64 { let xs = [1 2]\n 0 }\nfn good() -> u64 { 1 }",
                "bad", "missing `,` between list elements",
            ),
            Case(
                "struct Point { x: u64, y: u64 }\nfn bad() -> u64 { let p = Point { x: 1 y: 2 }\n 0 }\nfn good() -> u64 { 1 }",
                "bad", "missing `,` between struct literal fields",
            ),
        )
        val keywords = listOf(",", "]", "}", "expected", "separator")
        for (case in cases) {
            val file = configure(case.code)
            assertWholeFileConsumed(file, case.code)
            val range = functionRange(file, case.badName)
            assertMeaningfulError(file, range.first, range.last, keywords, case.description)
            assertFunctionErrorFree(file, "good")
        }
    }

    fun testMissingFunctionNameReportsErrorAndFollowingFnParses() {
        val code = """
            fn (x: u64) -> u64 { x }
            fn good() -> u64 { 1 }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val fnOffset = code.indexOf("fn (x")
        assertMeaningfulError(
            file, fnOffset, fnOffset + "fn (x: u64)".length,
            listOf("name", "identifier", "declaration", "expected"),
            "missing function name",
        )
        assertFunctionErrorFree(file, "good")
    }

    fun testMalformedLetDeclarationsReportErrorsAndRecover() {
        class Case(val code: String, val description: String, val keywords: List<String>)
        val commonKeywords = listOf("=", "pattern", "expected", "initializer", "binding")
        val cases = listOf(
            Case("fn bad() -> u64 { let = 1\n 0 }\nfn good() -> u64 { 1 }", "let missing pattern", commonKeywords),
            Case("fn bad() -> u64 { let x 1\n x }\nfn good() -> u64 { 1 }", "let missing =", commonKeywords),
            Case("fn bad() -> u64 { let x =\n}\nfn good() -> u64 { 1 }", "let missing initializer", commonKeywords),
        )
        for (case in cases) {
            val file = configure(case.code)
            assertWholeFileConsumed(file, case.code)
            val range = functionRange(file, "bad")
            assertMeaningfulError(file, range.first, range.last, case.keywords, case.description)
            assertFunctionErrorFree(file, "good")
        }
    }

    fun testMalformedParametersReportErrorsAndRecover() {
        val code = """
            fn bad1(a: u64,, b: u64) -> u64 { 0 }
            fn bad2(, x: u64) -> u64 { 0 }
            fn good(a: u64) -> u64 { a }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val bad1 = functionRange(file, "bad1")
        assertMeaningfulError(
            file, bad1.first, bad1.last,
            listOf(",", ")", "expected", "parameter"),
            "missing parameter between commas",
        )
        val bad2 = functionRange(file, "bad2")
        assertMeaningfulError(
            file, bad2.first, bad2.last,
            listOf(",", "expected", "parameter"),
            "missing parameter before comma",
        )
        assertFunctionErrorFree(file, "good")
    }

    fun testMalformedFieldsReportErrorsAndRecover() {
        val code = """
            struct Bad1 { x u64 }
            struct Bad2 { : u64 }
            struct Good { z: u64 }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val structs = namedElements(file).filter { it.kind === T.STRUCT_DECL }
        val bad1 = structs.first { it.name == "Bad1" }
        assertMeaningfulError(
            file, bad1.textRange.startOffset, bad1.textRange.endOffset,
            listOf(":", "field", "expected"),
            "field missing colon",
        )
        val bad2 = structs.first { it.name == "Bad2" }
        assertMeaningfulError(
            file, bad2.textRange.startOffset, bad2.textRange.endOffset,
            listOf("field", "expected", "declaration"),
            "field missing name",
        )
        val good = structs.first { it.name == "Good" }
        assertTrue(
            "Good struct must parse its field z: ${good.text}",
            namedElements(file).any { it.kind === T.FIELD_DECL && it.name == "z" },
        )
        val goodErrors = errors(file).filter { it.textRange.startOffset in good.textRange.startOffset..good.textRange.endOffset }
        assertTrue("Good struct must be error-free: $goodErrors", goodErrors.isEmpty())
    }

    fun testMalformedMatchArmsReportErrorsAndPreserveFollowingArm() {
        class Case(val code: String, val description: String, val keywords: List<String>)
        val keywords = listOf("pattern", "=>", "arrow", "expected")
        val cases = listOf(
            Case(
                """
                fn bad(o: Option<u64>) -> u64 {
                    match o {
                        => 1,
                        .None => 2,
                    }
                }
                fn good() -> u64 { 1 }
                """.trimIndent(),
                "arm missing pattern",
                keywords,
            ),
            Case(
                """
                fn bad(o: Option<u64>) -> u64 {
                    match o {
                        .Some(v) 1,
                        .None => 2,
                    }
                }
                fn good() -> u64 { 1 }
                """.trimIndent(),
                "arm missing =>",
                keywords,
            ),
        )
        for (case in cases) {
            val file = configure(case.code)
            assertWholeFileConsumed(file, case.code)
            val range = functionRange(file, "bad")
            assertMeaningfulError(file, range.first, range.last, case.keywords, case.description)

            val goodArm = elementsOfType(T.MATCH_ARM, file).firstOrNull { it.text.trim().startsWith(".None => 2") }
            assertNotNull(
                "Following valid arm `.None => 2` must still be parsed in ${case.description}; arms=" +
                    elementsOfType(T.MATCH_ARM, file).map { it.text },
                goodArm,
            )
            val armErrors = errors(file).filter { it.textRange.startOffset in goodArm!!.textRange.startOffset..goodArm.textRange.endOffset }
            assertTrue("Following valid arm must be error-free: $armErrors", armErrors.isEmpty())
            assertFunctionErrorFree(file, "good")
        }
    }

    fun testMalformedPatternInLetReportsErrorAndRecovers() {
        val code = """
            fn bad(o: Option<u64>) -> u64 {
                let = o else { return 0 }
                0
            }
            fn good() -> u64 { 1 }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val range = functionRange(file, "bad")
        assertMeaningfulError(
            file, range.first, range.last,
            listOf("pattern", "expected", "binding"),
            "empty let pattern",
        )
        assertFunctionErrorFree(file, "good")
    }

    fun testChainedRangeIsRejectedWithActionableMessage() {
        val code = """
            fn bad(n: u64) -> u64 {
                let r = 0..n..n
                0
            }
            fn good(n: u64) -> u64 {
                let r = 0..n
                0
            }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val badRange = functionRange(file, "bad")
        val secondRangeOp = code.indexOf("0..n..n") + "0..n".length
        val err = assertMeaningfulError(
            file, secondRangeOp - 2, secondRangeOp + 4,
            listOf("range", "chain", "expected", "operator"),
            "chained range operators",
        )
        assertTrue(
            "Chained-range message should explain the problem: '${err.errorDescription}'",
            err.errorDescription.contains("range", ignoreCase = true) || err.errorDescription.contains("chain", ignoreCase = true),
        )
        assertTrue("Error must sit in the bad function", err.textRange.startOffset in badRange)
        assertFunctionErrorFree(file, "good")

        val goodRange = functionRange(file, "good")
        val goodRanges = elementsOfType(T.RANGE_EXPR, file).filter { it.textRange.startOffset in goodRange }
        assertEquals("Valid single range should still be parsed", listOf("0..n"), goodRanges.map { it.text })
    }

    fun testOldAsCastIsRejectedButAsRemainsIdentifier() {
        val code = """
            fn bad(x: u64) -> u64 {
                let y = x as u64
                y
            }
            fn good(as: u64) -> u64 {
                let as = as + 1
                as
            }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val badRange = functionRange(file, "bad")
        val asOffset = code.indexOf("x as u64") + "x ".length
        assertMeaningfulError(
            file, asOffset - 1, asOffset + "as u64".length,
            listOf("as", "cast", "expected", "newline", "unexpected", "operator"),
            "old `as` cast",
        )
        assertTrue("Cast error must sit in the bad function", asOffset in badRange)
        assertFunctionErrorFree(file, "good")
        val binderAs = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "as" }
        assertNotNull("`as` must remain usable as a local binder in the good function", binderAs)
        val paramAs = namedElements(file).firstOrNull { it.kind === T.PARAM && it.name == "as" }
        assertNotNull("`as` must remain usable as a parameter name", paramAs)
        assertTrue(
            "`as` as a plain identifier must not be wrapped as a contextual keyword",
            elementsOfType(T.CONTEXTUAL_KEYWORD, file).none { it.text == "as" },
        )
    }

    fun testStrayTopLevelTokenReportsErrorAndRecovers() {
        val code = """
            fn before() -> u64 { 1 }
            )
            fn after() -> u64 { 2 }
        """.trimIndent()
        val file = configure(code)
        assertWholeFileConsumed(file, code)

        val stray = code.indexOf("\n)") + 1
        assertMeaningfulError(
            file, stray, stray + 1,
            listOf("declaration", "item", "top-level", "top level", "expected", "unexpected"),
            "stray top-level token",
        )
        assertFunctionErrorFree(file, "before")
        assertFunctionErrorFree(file, "after")
    }

    fun testValidComplexProgramHasNoErrorsAndConsumesWholeFile() {
        val code = """
            struct Point { x: u64, y: u64 }
            fn checked(n: u64) -> u64 { n }
            fn id<T>(x: T) -> T { x }
            fn f(a: u64, b: u64, xs: Vec<u64>, o: Option<u64>, old: Point) -> u64 {
                let c = "hi ${'$'}{a + b}"
                let p = Point { x: a, y: b }
                let q = Point { ..old }
                let r = [i * 2 for i in 0..xs.len() if i > 0]
                let v = id<u64>(xs[0])
                let n = if o is .Some(v) && v > 0 { v } else { 0 }
                let t = checked(n) catch { _ => 0 }
                let s = try { checked(n)? } catch { _ => 0 }
                n + v
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)
        assertEquals("Two struct literals are CONSTRUCT_EXPR/STRUCT_LITERAL pairs", 2, elementsOfType(T.CONSTRUCT_EXPR, file).size)
        assertEquals(2, elementsOfType(T.STRUCT_LITERAL, file).size)
        assertEquals(1, elementsOfType(T.COMPREHENSION_EXPR, file).size)
        assertTrue("Expected calls for checked, xs.len and id", elementsOfType(T.CALL_EXPR, file).size >= 4)
    }
}
