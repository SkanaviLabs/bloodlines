// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Expression-AST tests: precedence/associativity shapes, postfix/call/struct
 * forms, binders and references, and structural invariants that the semantic
 * layers depend on.
 */
class BloodExpressionAstTest : BloodLightTestCase() {

    // ------------------------------------------------------------------
    // AST helpers
    // ------------------------------------------------------------------

    private fun elementsOfType(type: IElementType, root: PsiFile = myFixture.file): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(root, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun elementsOfType(element: PsiElement, type: IElementType): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(element, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun referencesIn(element: PsiElement): List<BloodReferenceExprImpl> =
        PsiTreeUtil.findChildrenOfType(element, BloodReferenceExprImpl::class.java).toList()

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

    /** Direct composite children that are expressions (not plain tokens or contextual-keyword wrappers). */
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

    private fun leftOperand(node: PsiElement): PsiElement = expressionChildren(node).first()

    private fun rightOperand(node: PsiElement): PsiElement = expressionChildren(node).last()

    private fun assertNodeType(node: PsiElement, expected: IElementType) {
        assertEquals("Unexpected node type for `${node.text}`", expected, node.node.elementType)
    }

    private fun assertBinary(node: PsiElement, op: String, left: String, right: String) {
        assertNodeType(node, T.BINARY_EXPR)
        assertEquals("Binary operator of `${node.text}`", op, operatorText(node))
        assertEquals("Left operand of `${node.text}`", left, leftOperand(node).text)
        assertEquals("Right operand of `${node.text}`", right, rightOperand(node).text)
    }

    private fun assertAssign(node: PsiElement, op: String, left: String, right: String) {
        assertNodeType(node, T.ASSIGN_EXPR)
        assertEquals("Assignment operator of `${node.text}`", op, operatorText(node))
        assertEquals("Assignment target of `${node.text}`", left, leftOperand(node).text)
        assertEquals("Assignment value of `${node.text}`", right, rightOperand(node).text)
    }

    private fun assertRange(node: PsiElement, op: String, left: String, right: String) {
        assertNodeType(node, T.RANGE_EXPR)
        assertEquals("Range operator of `${node.text}`", op, operatorText(node))
        assertEquals("Range start of `${node.text}`", left, leftOperand(node).text)
        assertEquals("Range end of `${node.text}`", right, rightOperand(node).text)
    }

    private fun assertUnary(node: PsiElement, op: String, operand: String) {
        assertNodeType(node, T.UNARY_EXPR)
        assertEquals("Unary operator of `${node.text}`", op, operatorText(node))
        assertEquals("Unary operand of `${node.text}`", operand, expressionChildren(node).last().text)
    }

    private fun functionBlock(file: PsiFile, name: String): PsiElement {
        val fn = namedElements(file).firstOrNull { it.name == name && it.kind === T.FN_DECL }
        assertNotNull("Expected fn $name", fn)
        val block = directChildrenOfType(fn!!, T.BLOCK).singleOrNull()
        assertNotNull("FN_DECL $name must have a direct BLOCK child: ${fn.text}", block)
        return block!!
    }

    private fun blockStatements(block: PsiElement): List<PsiElement> =
        significantChildren(block).filter {
            val type = it.node.elementType
            type !== T.LBRACE && type !== T.RBRACE && type !== T.SEMICOLON
        }

    private fun tailExpression(file: PsiFile, name: String): PsiElement {
        val statements = blockStatements(functionBlock(file, name))
        assertTrue("Expected at least one statement in fn $name", statements.isNotEmpty())
        return statements.last()
    }

    private fun letValue(let: PsiElement): PsiElement {
        val eq = let.node.findChildByType(T.EQ)
        assertNotNull("LET_DECL must keep a direct EQ token: ${let.text}", eq)
        val afterEq = significantChildren(let).dropWhile { it.node.startOffset <= eq!!.startOffset }
        return afterEq.firstOrNull { it.node.firstChildNode != null && it.node.elementType !== T.CONTEXTUAL_KEYWORD }
            ?: error("LET_DECL has no value expression: ${let.text}")
    }

    private fun firstCallStarting(file: PsiFile, prefix: String): PsiElement {
        val call = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trimStart().startsWith(prefix) }
        assertNotNull("Expected CALL_EXPR starting with `$prefix`", call)
        return call!!
    }

    // ------------------------------------------------------------------
    // Precedence and associativity
    // ------------------------------------------------------------------

    fun testMultiplicativeBindsTighterThanAdditiveAndAdditiveIsLeftAssociative() {
        val file = configure(
            """
            fn f1(a: u64, b: u64, c: u64) -> u64 { a + b * c }
            fn f2(a: u64, b: u64, c: u64) -> u64 { a * b + c }
            fn f3(a: u64, b: u64, c: u64) -> u64 { a - b - c }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val f1 = tailExpression(file, "f1")
        assertBinary(f1, "+", "a", "b * c")
        assertBinary(rightOperand(f1), "*", "b", "c")

        val f2 = tailExpression(file, "f2")
        assertBinary(f2, "+", "a * b", "c")
        assertBinary(leftOperand(f2), "*", "a", "b")

        // `-` is left-associative: (a - b) - c.
        val f3 = tailExpression(file, "f3")
        assertBinary(f3, "-", "a - b", "c")
        assertBinary(leftOperand(f3), "-", "a", "b")
    }

    fun testUnaryBindsTighterThanMultiplicativeAndLogicalOperators() {
        val file = configure(
            """
            fn f1(a: u64, b: u64) -> u64 { -a * b }
            fn f2(a: u64, b: u64, flag: bool) -> bool { !flag && a == b }
            fn f3(bits: u64, a: u64) -> u64 { ~bits + a }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val f1 = tailExpression(file, "f1")
        assertBinary(f1, "*", "-a", "b")
        assertUnary(leftOperand(f1), "-", "a")

        val f2 = tailExpression(file, "f2")
        assertBinary(f2, "&&", "!flag", "a == b")
        assertUnary(leftOperand(f2), "!", "flag")
        assertBinary(rightOperand(f2), "==", "a", "b")

        val f3 = tailExpression(file, "f3")
        assertBinary(f3, "+", "~bits", "a")
        assertUnary(leftOperand(f3), "~", "bits")
    }

    fun testShiftBitwisePrecedenceChain() {
        val file = configure(
            """
            fn f(a: u64, b: u64, c: u64, d: u64, e: u64) -> u64 {
                a + b << c & d ^ e | a
            }
            fn g(a: u64, b: u64, c: u64) -> u64 { a << b + c }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // | < ^ < & < << < + : a | (b? no) -> ((((a + b) << c) & d) ^ e) | a
        val root = tailExpression(file, "f")
        assertBinary(root, "|", "a + b << c & d ^ e", "a")
        val xor = leftOperand(root)
        assertBinary(xor, "^", "a + b << c & d", "e")
        val and = leftOperand(xor)
        assertBinary(and, "&", "a + b << c", "d")
        val shift = leftOperand(and)
        assertBinary(shift, "<<", "a + b", "c")
        assertBinary(leftOperand(shift), "+", "a", "b")

        // Additive binds tighter than shift on the right too: a << (b + c).
        val g = tailExpression(file, "g")
        assertBinary(g, "<<", "a", "b + c")
        assertBinary(rightOperand(g), "+", "b", "c")
    }

    fun testComparisonEqualityIsAndLogicalPrecedence() {
        val file = configure(
            """
            fn f(a: u64, b: u64, c: u64) -> bool {
                a < b == c > a || a != c && b >= a
            }
            fn g(o: Option<u64>, flag: bool) -> bool {
                if o is .Some(v) && v > 0 { v } else { flag }
            }
            fn h(a: u64, b: u64, c: u64) -> bool { a == b != c }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // || < && < equality < comparison.
        val f = tailExpression(file, "f")
        assertBinary(f, "||", "a < b == c > a", "a != c && b >= a")
        val eq = leftOperand(f)
        assertBinary(eq, "==", "a < b", "c > a")
        assertBinary(leftOperand(eq), "<", "a", "b")
        assertBinary(rightOperand(eq), ">", "c", "a")
        val and = rightOperand(f)
        assertBinary(and, "&&", "a != c", "b >= a")
        assertBinary(leftOperand(and), "!=", "a", "c")
        assertBinary(rightOperand(and), ">=", "b", "a")

        // `==`/`!=` are left-associative.
        val h = tailExpression(file, "h")
        assertBinary(h, "!=", "a == b", "c")
        assertBinary(leftOperand(h), "==", "a", "b")

        // `is` binds tighter than `&&` and its binder scopes over the condition and then-block.
        val gIf = tailExpression(file, "g")
        assertNodeType(gIf, T.IF_EXPR)
        val cond = expressionChildren(gIf).first()
        assertBinary(cond, "&&", "o is .Some(v)", "v > 0")
        val isExpr = leftOperand(cond)
        assertNodeType(isExpr, T.IS_EXPR)
        assertEquals("o", leftOperand(isExpr).text)
        val binders = namedElements(file).filter { it.kind === T.BINDER && it.name == "v" }
        assertEquals("Expected exactly one `is` binder v", 1, binders.size)
        val binder = binders.single()
        assertTrue(
            "The `is` binder must live inside IS_EXPR",
            PsiTreeUtil.isAncestor(isExpr, binder, false),
        )
        val vGuardUse = referencesIn(rightOperand(cond)).first { it.text == "v" }
        val target = resolveAt(vGuardUse.textRange.startOffset)
        assertTrue("Expected guard v to resolve to the is binder: $target", target is BloodNamedElementImpl)
        assertEquals("v", (target as BloodNamedElementImpl).name)
        assertEquals(T.BINDER, target.kind)
        assertEquals(binder.textOffset, target.textOffset)
        val thenBlock = directChildrenOfType(gIf, T.BLOCK).first()
        val vBodyUse = referencesIn(thenBlock).first { it.text == "v" }
        val bodyTarget = resolveAt(vBodyUse.textRange.startOffset)
        assertTrue("Expected then-block v to resolve to the is binder", bodyTarget is BloodNamedElementImpl)
        assertEquals(binder.textOffset, (bodyTarget as BloodNamedElementImpl).textOffset)
    }

    fun testNullishIsRightAssociativeAndBindsLooserThanLogicalOr() {
        val file = configure(
            """
            fn f(a: u64, b: u64, c: u64, d: u64) -> u64 { a ?? b || c && d }
            fn g(a: u64, b: u64, c: u64) -> u64 { a ?? b ?? c }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // ?? < (|| < &&), right-associative.
        val f = tailExpression(file, "f")
        assertBinary(f, "??", "a", "b || c && d")
        val or = rightOperand(f)
        assertBinary(or, "||", "b", "c && d")
        assertBinary(rightOperand(or), "&&", "c", "d")

        val g = tailExpression(file, "g")
        assertBinary(g, "??", "a", "b ?? c")
        assertBinary(rightOperand(g), "??", "b", "c")
    }

    fun testRangePrecedenceInclusiveSpellingAndAssignmentIsLowestAndRightAssociative() {
        val file = configure(
            """
            fn f(a: u64, b: u64, c: u64, n: u64) -> u64 {
                let r = a .. b ?? c
                let s = a ?? b .. c
                let t = a ..= b + c
                let x = 0
                let y = 1
                x = y = 0..n
                x
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val lets = elementsOfType(T.LET_DECL, file)
        val rValue = letValue(lets.first { it.text.trimStart().startsWith("let r") })
        assertRange(rValue, "..", "a", "b ?? c")
        assertBinary(rightOperand(rValue), "??", "b", "c")

        val sValue = letValue(lets.first { it.text.trimStart().startsWith("let s") })
        assertRange(sValue, "..", "a ?? b", "c")
        assertBinary(leftOperand(sValue), "??", "a", "b")

        val tValue = letValue(lets.first { it.text.trimStart().startsWith("let t") })
        assertRange(tValue, "..=", "a", "b + c")
        assertBinary(rightOperand(tValue), "+", "b", "c")

        // Assignment is lowest, right-associative, and accepts a range on its right.
        val assignment = elementsOfType(T.ASSIGN_EXPR, file).first { it.text.trimStart().startsWith("x = y") }
        assertAssign(assignment, "=", "x", "y = 0..n")
        val inner = rightOperand(assignment)
        assertAssign(inner, "=", "y", "0..n")
        assertRange(rightOperand(inner), "..", "0", "n")
        val zero = leftOperand(rightOperand(inner))
        assertNodeType(zero, T.LITERAL_EXPR)
    }

    // ------------------------------------------------------------------
    // Paths, calls, struct literals, tuples, lists, generics
    // ------------------------------------------------------------------

    fun testPathsStayFlatAndFieldAndIndexExprCoverComputedReceivers() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn make() -> Point { Point { x: 1, y: 2 } }
            fn f(xs: Vec<u64>, i: u64) -> u64 {
                let p = std.mem.take()
                let a = make().x
                let pair = (1, 2)
                let b = pair.0
                let c = xs[i]
                let d = make()[0]
                c
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // A dotted path is one flat PATH_EXPR with direct REFERENCE_EXPR segments.
        val paths = elementsOfType(T.PATH_EXPR, file).filter { it.text == "std.mem.take" }
        assertTrue("Expected the flat std.mem.take path", paths.isNotEmpty())
        for (path in paths) {
            val segments = directChildrenOfType(path, T.REFERENCE_EXPR)
            assertEquals(listOf("std", "mem", "take"), segments.map { it.text })
            assertTrue(
                "PATH_EXPR must not nest another PATH_EXPR: ${path.text}",
                elementsOfType(path, T.PATH_EXPR).isEmpty(),
            )
            assertTrue(
                "PATH_EXPR must not split into FIELD_EXPR: ${path.text}",
                elementsOfType(path, T.FIELD_EXPR).isEmpty(),
            )
        }

        // `make().x`: FIELD_EXPR over a CALL_EXPR receiver, with a reference member.
        val field = elementsOfType(T.FIELD_EXPR, file).firstOrNull { it.text == "make().x" }
        assertNotNull("Expected FIELD_EXPR make().x", field)
        assertEquals("make()", leftOperand(field!!).text)
        assertEquals(T.CALL_EXPR, leftOperand(field).node.elementType)
        val property = directChildrenOfType(field, T.REFERENCE_EXPR)
        assertEquals(listOf("x"), property.map { it.text })
        assertTrue("Member x must be a BloodReferenceExprImpl", property.single() is BloodReferenceExprImpl)

        // `pair.0`: tuple index stays on a flat path, not a FIELD_EXPR.
        val tupleIndexPath = elementsOfType(T.PATH_EXPR, file).firstOrNull { it.text == "pair.0" }
        assertNotNull("Expected flat PATH_EXPR pair.0", tupleIndexPath)
        assertEquals(listOf("pair"), directChildrenOfType(tupleIndexPath!!, T.REFERENCE_EXPR).map { it.text })
        assertTrue(
            "pair.0 must not be a FIELD_EXPR",
            elementsOfType(T.FIELD_EXPR, file).none { it.text == "pair.0" },
        )

        // `xs[i]` and `make()[0]` are INDEX_EXPR nodes with object and index expressions.
        val index = elementsOfType(T.INDEX_EXPR, file).firstOrNull { it.text == "xs[i]" }
        assertNotNull("Expected INDEX_EXPR xs[i]", index)
        assertEquals("xs", leftOperand(index!!).text)
        assertEquals("i", rightOperand(index).text)

        val callIndex = elementsOfType(T.INDEX_EXPR, file).firstOrNull { it.text == "make()[0]" }
        assertNotNull("Expected INDEX_EXPR make()[0]", callIndex)
        assertEquals(T.CALL_EXPR, leftOperand(callIndex!!).node.elementType)
        assertEquals(T.LITERAL_EXPR, rightOperand(callIndex).node.elementType)
        assertEquals("0", rightOperand(callIndex).text)
    }

    fun testCallExprArgumentListNamedArgumentsAndNestedCalls() {
        val file = configure(
            """
            fn f(x: u64, y: u64) -> u64 { x + y }
            fn g(value: u64, other: u64) -> u64 { value + other }
            fn run(x: u64, y: u64) -> u64 {
                let a = f(x, y)
                let b = g(value: x, other: y)
                let d = f(g(x, y), f(x, y))
                d
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // Plain call: CALL_EXPR -> callee PATH_EXPR + ARGUMENT_LIST with ARGUMENT wrappers.
        val plain = firstCallStarting(file, "f(x, y)")
        val plainArgs = directChildrenOfType(plain, T.ARGUMENT_LIST)
        assertEquals("One ARGUMENT_LIST per call", 1, plainArgs.size)
        val plainArguments = directChildrenOfType(plainArgs.single(), T.ARGUMENT)
        assertEquals(2, plainArguments.size)
        assertEquals(listOf("x", "y"), plainArguments.map { it.text.trim() })
        assertEquals(listOf("x", "y"), plainArguments.map { elementsOfType(it, T.PATH_EXPR).single().text })

        // Named arguments support `label: value`; labels are plain leaves.
        val named = firstCallStarting(file, "g(value: x, other: y)")
        val namedList = directChildrenOfType(named, T.ARGUMENT_LIST).single()
        val namedArgs = directChildrenOfType(namedList, T.NAMED_ARGUMENT)
        assertEquals(2, namedArgs.size)
        assertEquals(listOf("value", "other"), namedArgs.map { significantChildren(it).first().text })
        for (arg in namedArgs) {
            assertTrue(
                "Named-argument labels must not be REFERENCE_EXPR: ${arg.text}",
                directChildrenOfType(arg, T.REFERENCE_EXPR).isEmpty(),
            )
            assertTrue(
                "Named-argument labels must not be contextual keywords: ${arg.text}",
                directChildrenOfType(arg, T.CONTEXTUAL_KEYWORD).isEmpty(),
            )
            assertTrue(
                "A NAMED_ARGUMENT must carry a value expression: ${arg.text}",
                expressionChildren(arg).any { it.node.elementType === T.PATH_EXPR },
            )
        }
        // Named-argument values (not the callee g) must still be references to parameters.
        val namedRefs = referencesIn(namedList)
        assertEquals("Only the two argument values are references", listOf("x", "y"), namedRefs.map { it.text })
        for (ref in namedRefs) {
            val target = resolveAt(ref.textRange.startOffset)
            assertTrue("Expected ${ref.text} to resolve to a parameter: $target", target is BloodNamedElementImpl)
            assertEquals(T.PARAM, (target as BloodNamedElementImpl).kind)
        }

        // Nested calls: outer ARGUMENT_LIST has two ARGUMENTs containing nested CALL_EXPRs.
        val nested = firstCallStarting(file, "f(g(x, y), f(x, y))")
        val nestedList = directChildrenOfType(nested, T.ARGUMENT_LIST).single()
        val nestedArgs = directChildrenOfType(nestedList, T.ARGUMENT)
        assertEquals(2, nestedArgs.size)
        val firstNestedCalls = elementsOfType(nestedArgs[0], T.CALL_EXPR)
        val secondNestedCalls = elementsOfType(nestedArgs[1], T.CALL_EXPR)
        assertEquals(listOf("g(x, y)"), firstNestedCalls.map { it.text.trim() })
        assertEquals(listOf("f(x, y)"), secondNestedCalls.map { it.text.trim() })
    }

    fun testTrailingClosuresAttachToCallExpr() {
        val file = configure(
            """
            fn f(xs: Vec<u64>, x: u64) -> u64 {
                let a = xs.filter { x => x > 0 }
                let b = retry() { refresh() }
                a + b
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // `xs.filter { x => ... }`: flat path callee, fat-arrow CLOSURE direct child of CALL_EXPR.
        val filterCall = firstCallStarting(file, "xs.filter { x => x > 0 }")
        val filterClosure = directChildrenOfType(filterCall, T.CLOSURE).singleOrNull()
        assertNotNull("Expected CLOSURE directly inside filter CALL_EXPR", filterClosure)
        val filterPath = directChildrenOfType(filterCall, T.PATH_EXPR).single()
        assertEquals("xs.filter", filterPath.text)
        assertEquals(listOf("xs", "filter"), directChildrenOfType(filterPath, T.REFERENCE_EXPR).map { it.text })

        val xBinder = namedElements(file).first { it.kind === T.BINDER && it.name == "x" }
        assertEquals(T.BINDER, xBinder.kind)
        assertTrue(PsiTreeUtil.isAncestor(filterClosure!!, xBinder, false))
        val xUse = referencesIn(filterClosure).first { it.text == "x" }
        val target = resolveAt(xUse.textRange.startOffset)
        assertTrue("Expected closure x to resolve to its binder: $target", target is BloodNamedElementImpl)
        assertEquals(xBinder.textOffset, (target as BloodNamedElementImpl).textOffset)
        assertBinary(elementsOfType(filterClosure, T.BINARY_EXPR).single(), ">", "x", "0")

        // Zero-argument trailing call `retry() { refresh() }` keeps its argument list and closure body.
        val retryCall = firstCallStarting(file, "retry() { refresh() }")
        assertEquals(1, directChildrenOfType(retryCall, T.ARGUMENT_LIST).size)
        val retryClosure = directChildrenOfType(retryCall, T.CLOSURE).singleOrNull()
        assertNotNull("Zero-arg trailing block must be a CLOSURE inside CALL_EXPR", retryClosure)
        val refreshCall = elementsOfType(retryClosure!!, T.CALL_EXPR).singleOrNull { it.text.trim() == "refresh()" }
        assertNotNull("Expected refresh() inside the trailing closure", refreshCall)
    }

    fun testStructLiteralFieldsShorthandAndSpread() {
        val file = configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(old: Point, x: u64) -> u64 {
                let p = Point { x: x, y }
                let q = Point { ..old }
                let r = Point { x: 1, ..old }
                p.x + q.x + r.x
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val constructs = elementsOfType(T.CONSTRUCT_EXPR, file)
        assertEquals("Expected one CONSTRUCT_EXPR per struct literal", 3, constructs.size)
        val literals = constructs.map { construct ->
            assertTrue(
                "Constructor head must stay a direct reference sibling of STRUCT_LITERAL: ${construct.text}",
                directChildrenOfType(construct, T.REFERENCE_EXPR).map { it.text } == listOf("Point"),
            )
            directChildrenOfType(construct, T.STRUCT_LITERAL).singleOrNull()
                ?: error("CONSTRUCT_EXPR must own a direct STRUCT_LITERAL: ${construct.text}")
        }

        val explicit = literals[0]
        // Explicit label `x:` is a plain IDENTIFIER leaf (not a REFERENCE_EXPR or contextual keyword),
        // and its value is a PATH_EXPR reference to the parameter x.
        val directLabels = significantChildren(explicit).filter { it.node.elementType === T.IDENTIFIER }
        assertEquals("Explicit field label must be a direct plain leaf", listOf("x"), directLabels.map { it.text })
        val explicitRefs = referencesIn(explicit)
        assertEquals(listOf("x", "y"), explicitRefs.map { it.text })
        val labelValueRef = explicitRefs.first { it.text == "x" }
        assertEquals(T.PATH_EXPR, labelValueRef.parent.node.elementType)
        val xTarget = resolveAt(labelValueRef.textRange.startOffset)
        assertTrue("Expected field value x to resolve to the parameter x", xTarget is BloodNamedElementImpl)
        assertEquals(T.PARAM, (xTarget as BloodNamedElementImpl).kind)
        assertTrue(
            "Field value x must live in a PATH_EXPR child of STRUCT_LITERAL",
            directChildrenOfType(explicit, T.PATH_EXPR).any { it.text == "x" && elementsOfType(it, T.PATH_EXPR).isEmpty() },
        )

        // Shorthand `y` is a direct REFERENCE_EXPR child of STRUCT_LITERAL (also used for field references).
        val shorthandRef = explicitRefs.first { it.text == "y" }
        assertEquals(
            "Shorthand field must remain a direct REFERENCE_EXPR child of STRUCT_LITERAL",
            T.STRUCT_LITERAL,
            shorthandRef.parent.node.elementType,
        )

        // Spread fields use SPREAD_FIELD with a value expression.
        val spreads = elementsOfType(T.SPREAD_FIELD, file)
        assertEquals(2, spreads.size)
        for (spread in spreads) {
            assertEquals("..old", spread.text.trim())
            val refs = referencesIn(spread)
            assertEquals(listOf("old"), refs.map { it.text })
            val oldTarget = resolveAt(refs.single().textRange.startOffset)
            assertTrue("Expected spread `old` to resolve to the parameter", oldTarget is BloodNamedElementImpl)
            assertEquals(T.PARAM, (oldTarget as BloodNamedElementImpl).kind)
            assertEquals(T.PATH_EXPR, refs.single().parent.node.elementType)
        }

        val mixed = literals[2]
        assertEquals(listOf("x"), significantChildren(mixed).filter { it.node.elementType === T.IDENTIFIER }.map { it.text })
        assertEquals(1, directChildrenOfType(mixed, T.SPREAD_FIELD).size)
        assertTrue("Mixed literal must contain literal value 1", elementsOfType(mixed, T.LITERAL_EXPR).any { it.text == "1" })
    }

    fun testTupleParenAndListExpressionShapes() {
        val file = configure(
            """
            fn f(a: u64, b: u64, x: u64) -> u64 {
                let p = (a)
                let t = (a, b)
                let unit = ()
                let u = (a + b) * x
                let l = [a, b, x]
                let nested = [(a, b), [x]]
                a
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // `(a)` is PAREN_EXPR with a single inner expression.
        val paren = elementsOfType(T.PAREN_EXPR, file).firstOrNull { it.text == "(a)" }
        assertNotNull("Expected PAREN_EXPR (a)", paren)
        assertEquals("a", expressionChildren(paren!!).single().text)

        // `(a, b)` and `()` are TUPLE_EXPR.
        val tuple = elementsOfType(T.TUPLE_EXPR, file).firstOrNull { it.text == "(a, b)" }
        assertNotNull("Expected TUPLE_EXPR (a, b)", tuple)
        assertEquals(listOf("a", "b"), expressionChildren(tuple!!).map { it.text })
        val unit = elementsOfType(T.TUPLE_EXPR, file).firstOrNull { it.text == "()" }
        assertNotNull("Expected unit TUPLE_EXPR ()", unit)
        assertTrue("Unit tuple has no expression children", expressionChildren(unit!!).isEmpty())

        // Parenthesised expression participates in precedence: (a + b) * x.
        val multiplication = elementsOfType(T.BINARY_EXPR, file).firstOrNull { it.text == "(a + b) * x" }
        assertNotNull("Expected (a + b) * x BINARY_EXPR", multiplication)
        assertBinary(multiplication!!, "*", "(a + b)", "x")
        assertNodeType(leftOperand(multiplication), T.PAREN_EXPR)
        assertBinary(expressionChildren(leftOperand(multiplication)).single(), "+", "a", "b")

        // Lists nest tuple/list elements directly.
        val list = elementsOfType(T.LIST_EXPR, file).firstOrNull { it.text == "[a, b, x]" }
        assertNotNull("Expected LIST_EXPR [a, b, x]", list)
        assertEquals(listOf("a", "b", "x"), expressionChildren(list!!).map { it.text })

        val nested = elementsOfType(T.LIST_EXPR, file).firstOrNull { it.text == "[(a, b), [x]]" }
        assertNotNull("Expected nested LIST_EXPR", nested)
        val nestedChildren = expressionChildren(nested!!)
        assertEquals(2, nestedChildren.size)
        assertEquals(T.TUPLE_EXPR, nestedChildren[0].node.elementType)
        assertEquals(T.LIST_EXPR, nestedChildren[1].node.elementType)
        assertEquals("x", expressionChildren(nestedChildren[1]).single().text)
    }

    fun testListComprehensionAstBinderAndReferences() {
        val file = configure(
            """
            fn f(xs: Vec<u64>) -> u64 {
                let doubled = [x * 2 for x in xs if x > 0]
                0
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val comprehension = elementsOfType(T.COMPREHENSION_EXPR, file).singleOrNull()
        assertNotNull("Expected COMPREHENSION_EXPR for the list comprehension", comprehension)
        assertEquals("[x * 2 for x in xs if x > 0]", comprehension!!.text)

        val binders = namedElements(file).filter { it.kind === T.BINDER && it.name == "x" }
        assertEquals("Expected one comprehension binder x", 1, binders.size)
        val binder = binders.single()
        assertTrue("Comprehension binder must live inside COMPREHENSION_EXPR", PsiTreeUtil.isAncestor(comprehension, binder, false))

        val xRefs = referencesIn(comprehension).filter { it.text == "x" }
        assertEquals("Element and filter each reference the binder", 2, xRefs.size)
        assertTrue(xRefs.all { !PsiTreeUtil.isAncestor(binder, it, false) && it.textRange.startOffset != binder.textOffset })
        assertEquals(1, referencesIn(comprehension).count { it.text == "xs" })

        // Both the element and the filter keep their binary-expression AST.
        val binaries = elementsOfType(comprehension, T.BINARY_EXPR)
        assertEquals(setOf("x * 2", "x > 0"), binaries.map { it.text }.toSet())
        val element = binaries.first { it.text == "x * 2" }
        assertBinary(element, "*", "x", "2")
        assertNodeType(rightOperand(element), T.LITERAL_EXPR)
    }

    fun testGenericCallsTurbofishAndTypeArgumentLists() {
        val file = configure(
            """
            fn id<T>(x: T) -> T { x }
            fn show<T>(x: T) -> T { x }
            fn f(x: u64) -> u64 {
                let u64 = 10
                let a = id<u64>(x)
                let b = id<Vec<u64>>(x)
                let c = show::<u64>(x)
                a + b + c
            }
            """.trimIndent(),
        )
        assertErrors(file, "type arguments follow the name directly")

        val genericCall = firstCallStarting(file, "id<u64>(x)")
        assertEquals(listOf("id"), directChildrenOfType(genericCall, T.PATH_EXPR).map { it.text })
        val genericTypeArgs = directChildrenOfType(genericCall, T.TYPE_ARGUMENT_LIST).singleOrNull()
        assertNotNull("Generic call keeps TYPE_ARGUMENT_LIST", genericTypeArgs)
        assertEquals("<u64>", genericTypeArgs!!.text)
        assertEquals(1, directChildrenOfType(genericCall, T.ARGUMENT_LIST).size)

        val nested = firstCallStarting(file, "id<Vec<u64>>(x)")
        val nestedTypeArgs = directChildrenOfType(nested, T.TYPE_ARGUMENT_LIST).singleOrNull()
        assertNotNull("Nested generic call keeps TYPE_ARGUMENT_LIST", nestedTypeArgs)
        assertEquals("<Vec<u64>>", nestedTypeArgs!!.text)
        assertEquals(listOf("x"), directChildrenOfType(directChildrenOfType(nested, T.ARGUMENT_LIST).single(), T.ARGUMENT).map { it.text.trim() })

        val turbofish = firstCallStarting(file, "show::<u64>(x)")
        val turbofishTypeArgs = directChildrenOfType(turbofish, T.TYPE_ARGUMENT_LIST).singleOrNull()
        assertNotNull("Turbofish keeps TYPE_ARGUMENT_LIST", turbofishTypeArgs)
        assertEquals("<u64>", turbofishTypeArgs!!.text)
        assertEquals(listOf("show"), directChildrenOfType(turbofish, T.PATH_EXPR).map { it.text })

        // Type arguments are not value references: `u64` must not resolve to the local binder.
        val typeArgLists = elementsOfType(T.TYPE_ARGUMENT_LIST, file)
        assertEquals(3, typeArgLists.size)
        for (typeArgs in typeArgLists) {
            assertTrue(
                "Expression type arguments must not contain REFERENCE_EXPR: ${typeArgs.text}",
                elementsOfType(typeArgs, T.REFERENCE_EXPR).isEmpty(),
            )
        }
        val typeArgU64 = typeArgLists.first { it.text == "<u64>" }
        val u64Offset = file.text.indexOf("<u64>", typeArgU64.textRange.startOffset) + 1
        val resolved = resolveAt(u64Offset)
        assertFalse(
            "Type argument u64 must not resolve to the local u64 binder: $resolved",
            resolved is BloodNamedElementImpl && resolved.kind === T.BINDER && resolved.name == "u64",
        )

        // Value arguments are still references resolving to the parameter.
        val argX = directChildrenOfType(genericCall, T.ARGUMENT_LIST).single()
            .let { directChildrenOfType(it, T.ARGUMENT).single() }
        val xRef = referencesIn(argX).single { it.text == "x" }
        val xTarget = resolveAt(xRef.textRange.startOffset)
        assertTrue("Generic call value argument must resolve to parameter x", xTarget is BloodNamedElementImpl)
        assertEquals(T.PARAM, (xTarget as BloodNamedElementImpl).kind)
    }

    fun testSpliceQuotePinAndTypedHoleAst() {
        val file = configure(
            """
            fn show<T>(x: T) -> T { x }
            fn compute(x: u64) -> u64 { x }
            fn f(hits: u64, x: u64) -> u64 {
                let u64 = 10
                let a = ${'$'}show::<u64>(${'$'}hits)
                let b = compute@#c4ed1b22(x)
                let h = ?1: u64;
                a
            }
            """.trimIndent(),
        )
        assertErrors(file, "type arguments follow the name directly")

        // Splice callee `$show` and splice argument `$hits` keep SPLICE_EXPR wrappers.
        val spliceCall = firstCallStarting(file, "\$show::<u64>(\$hits)")
        val calleeSplice = directChildrenOfType(spliceCall, T.SPLICE_EXPR).singleOrNull()
        assertNotNull("Expected SPLICE_EXPR callee `\$show`", calleeSplice)
        assertEquals("\$show", calleeSplice!!.text)
        assertEquals(listOf("show"), directChildrenOfType(calleeSplice, T.PATH_EXPR).map { it.text })
        val typeArgs = directChildrenOfType(spliceCall, T.TYPE_ARGUMENT_LIST).single()
        assertEquals("<u64>", typeArgs.text)
        val argList = directChildrenOfType(spliceCall, T.ARGUMENT_LIST).single()
        val argSplice = elementsOfType(argList, T.SPLICE_EXPR).singleOrNull()
        assertNotNull("Expected SPLICE_EXPR argument `\$hits`", argSplice)
        assertEquals("\$hits", argSplice!!.text)
        val hitsRef = referencesIn(argSplice).single { it.text == "hits" }
        val hitsTarget = resolveAt(hitsRef.textRange.startOffset)
        assertTrue("`\$hits` argument must still resolve to parameter hits", hitsTarget is BloodNamedElementImpl)
        assertEquals("hits", (hitsTarget as BloodNamedElementImpl).name)
        assertEquals(T.PARAM, (hitsTarget as BloodNamedElementImpl).kind)
        val showRef = referencesIn(calleeSplice).single { it.text == "show" }
        val showTarget = resolveAt(showRef.textRange.startOffset)
        assertTrue("Splice callee `show` must resolve to fn show", showTarget is BloodNamedElementImpl)
        assertEquals(T.FN_DECL, (showTarget as BloodNamedElementImpl).kind)

        // Pin: PINNED_EXPR wraps the callee path and the PIN leaf; the call still owns its argument list.
        val pinCall = firstCallStarting(file, "compute@#c4ed1b22(x)")
        val pinned = directChildrenOfType(pinCall, T.PINNED_EXPR).singleOrNull()
        assertNotNull("Expected PINNED_EXPR callee", pinned)
        assertEquals("compute@#c4ed1b22", pinned!!.text)
        assertTrue(
            "PIN token must stay a leaf inside PINNED_EXPR",
            significantChildren(pinned).any { it.node.elementType === T.PIN && it.text == "@#c4ed1b22" },
        )
        assertEquals(listOf("compute"), directChildrenOfType(pinned, T.PATH_EXPR).map { it.text })
        val pinArg = directChildrenOfType(directChildrenOfType(pinCall, T.ARGUMENT_LIST).single(), T.ARGUMENT).single()
        val pinArgRef = referencesIn(pinArg).single { it.text == "x" }
        val pinArgTarget = resolveAt(pinArgRef.textRange.startOffset)
        assertTrue("Pinned call argument must resolve to parameter x", pinArgTarget is BloodNamedElementImpl)
        assertEquals(T.PARAM, (pinArgTarget as BloodNamedElementImpl).kind)

        // Typed hole `?1: Type` is a HOLE_EXPR with a TYPE_EXPR child and no value reference for `u64`.
        val hole = elementsOfType(T.HOLE_EXPR, file).singleOrNull()
        assertNotNull("Expected HOLE_EXPR for typed hole", hole)
        assertTrue("Typed hole keeps its annotation as TYPE_EXPR", elementsOfType(hole!!, T.TYPE_EXPR).isNotEmpty())
        assertTrue("Typed hole offset must be ?1: u64", hole.textRange.startOffset == file.text.indexOf("?1: u64"))
    }

    // ------------------------------------------------------------------
    // Control expressions and interpolation
    // ------------------------------------------------------------------

    fun testMatchExprArmsGuardBinderAndBodyValues() {
        val file = configure(
            """
            fn f(o: Option<u64>) -> u64 {
                match o {
                    .Some(v) if v > 0 => v + 1,
                    .None => 0,
                }
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val match = elementsOfType(T.MATCH_EXPR, file).singleOrNull()
        assertNotNull("Expected MATCH_EXPR", match)
        val arms = directChildrenOfType(match!!, T.MATCH_ARM)
        assertEquals("Match arms are direct MATCH_EXPR children", 2, arms.size)

        val first = arms[0]
        assertTrue("First arm text: ${first.text}", first.text.trimStart().startsWith(".Some(v) if v > 0 => v + 1"))
        val vBinder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "v" }
        assertNotNull("Expected arm binder v", vBinder)
        assertTrue("Arm binder v must live inside MATCH_ARM", PsiTreeUtil.isAncestor(first, vBinder!!, false))

        val vRefs = referencesIn(first).filter { it.text == "v" }
        assertEquals("Guard and body each reference v", 2, vRefs.size)
        for (ref in vRefs) {
            val target = resolveAt(ref.textRange.startOffset)
            assertTrue("Arm v must resolve to the arm binder: $target", target is BloodNamedElementImpl)
            assertEquals(vBinder.textOffset, (target as BloodNamedElementImpl).textOffset)
        }
        // Guard and body remain full expressions.
        val guard = elementsOfType(first, T.BINARY_EXPR).firstOrNull { it.text == "v > 0" }
        assertNotNull("Expected guard BINARY_EXPR v > 0", guard)
        assertBinary(guard!!, ">", "v", "0")
        val body = elementsOfType(first, T.BINARY_EXPR).firstOrNull { it.text == "v + 1" }
        assertNotNull("Expected body BINARY_EXPR v + 1", body)
        assertBinary(body!!, "+", "v", "1")

        val second = arms[1]
        assertEquals(".None => 0", second.text.trim())
        assertTrue("Second arm body is a literal expression", elementsOfType(second, T.LITERAL_EXPR).single().text == "0")
        assertTrue("Variant names must not become binders", namedElements(file).none { it.kind === T.BINDER && it.name in setOf("Some", "None") })
    }

    fun testCatchExprTryExprAndArmBinder() {
        val file = configure(
            """
            struct TooBig { n: u64 }
            fn checked(n: u64) -> u64 fails { TooBig } { n }
            fn f(n: u64) -> u64 {
                let a = checked(n) catch { TooBig { n: big } => big }
                let b = try { checked(n)? } catch { TooBig { n: big } => big }
                a
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        // Postfix catch: CATCH_EXPR owns the checked value, the catch keyword wrapper, and the arm.
        val catchExpr = elementsOfType(T.CATCH_EXPR, file).singleOrNull()
        assertNotNull("Expected CATCH_EXPR for checked(n) catch { ... }", catchExpr)
        assertEquals(T.CALL_EXPR, leftOperand(catchExpr!!).node.elementType)
        assertEquals("checked(n)", leftOperand(catchExpr).text)
        val catchArm = directChildrenOfType(catchExpr, T.CATCH_ARM).singleOrNull()
        assertNotNull("Expected CATCH_ARM directly in CATCH_EXPR", catchArm)
        assertTrue("catch keyword must be a CONTEXTUAL_KEYWORD child", directChildrenOfType(catchExpr, T.CONTEXTUAL_KEYWORD).any { it.text == "catch" })

        // try { ... } catch { ... }: TRY_EXPR with direct BLOCK and CATCH_ARM, plus PROPAGATE_EXPR for `?`.
        val tryExpr = elementsOfType(T.TRY_EXPR, file).singleOrNull()
        assertNotNull("Expected TRY_EXPR for try { ... } catch { ... }", tryExpr)
        val tryBlock = directChildrenOfType(tryExpr!!, T.BLOCK).singleOrNull()
        assertNotNull("TRY_EXPR must have a direct BLOCK body", tryBlock)
        assertNotNull("Expected PROPAGATE_EXPR for checked(n)?", elementsOfType(tryBlock!!, T.PROPAGATE_EXPR).singleOrNull())
        assertEquals("checked(n)?", elementsOfType(tryBlock, T.PROPAGATE_EXPR).single().text)
        assertNotNull("TRY_EXPR must own its same-line CATCH_ARM", directChildrenOfType(tryExpr, T.CATCH_ARM).singleOrNull())

        // Each arm binder `big` resolves to its own arm.
        val arms = elementsOfType(T.CATCH_ARM, file)
        assertEquals(2, arms.size)
        for (arm in arms) {
            val binder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "big" && PsiTreeUtil.isAncestor(arm, it, false) }
            assertNotNull("Expected binder big inside arm `${arm.text}`", binder)
            val use = referencesIn(arm).last { it.text == "big" }
            val target = resolveAt(use.textRange.startOffset)
            assertTrue("Arm body big must resolve to its binder", target is BloodNamedElementImpl)
            assertEquals(binder!!.textOffset, (target as BloodNamedElementImpl).textOffset)
        }
    }

    fun testIfExprDirectBlocksElseIfAndLoopStateBindsBody() {
        val file = configure(
            """
            fn f(n: u64, cond: bool) -> u64 {
                let a = if cond { 1 } else if !cond { 2 } else { 3 }
                loop (i: u64 = 0, acc: u64 = 0) {
                    if i > n { break acc }
                    continue(i + 1, acc + i)
                }
                a
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val ifs = elementsOfType(T.IF_EXPR, file)
        assertEquals("Outer if, else-if and the loop body's if", 3, ifs.size)
        val outer = ifs.firstOrNull { it.text.startsWith("if cond") }
            ?: error("Expected the let initializer's outer IF_EXPR, got ${ifs.map { it.text }}")
        val inner = ifs.firstOrNull { it.text.startsWith("if !cond") }
            ?: error("Expected the else-if IF_EXPR, got ${ifs.map { it.text }}")
        val loopIf = ifs.firstOrNull { it.text.startsWith("if i > n") }
            ?: error("Expected the loop body's IF_EXPR, got ${ifs.map { it.text }}")
        val loopIfLoop = generateSequence(loopIf.parent) { it.parent }
            .firstOrNull { it.node.elementType === T.LOOP_EXPR }
        assertNotNull("Loop body's if must live inside LOOP_EXPR", loopIfLoop)
        val outerDirectBlocks = directChildrenOfType(outer, T.BLOCK)
        assertEquals("Outer if then-branch is a direct BLOCK", listOf("{ 1 }"), outerDirectBlocks.map { it.text })
        val nestedIf = directChildrenOfType(outer, T.IF_EXPR).singleOrNull()
        assertNotNull("else-if must be a direct nested IF_EXPR", nestedIf)
        assertEquals(inner, nestedIf!!)
        assertEquals(
            "else-if has direct then and else BLOCK children",
            listOf("{ 2 }", "{ 3 }"),
            directChildrenOfType(inner, T.BLOCK).map { it.text },
        )

        val loop = elementsOfType(T.LOOP_EXPR, file).singleOrNull()
        assertNotNull("Expected LOOP_EXPR", loop)
        val loopBlock = directChildrenOfType(loop!!, T.BLOCK).singleOrNull()
        assertNotNull("LOOP_EXPR must have a direct BLOCK body", loopBlock)
        assertTrue("Loop body must contain the break and continue", loopBlock!!.text.contains("break acc") && loopBlock.text.contains("continue"))

        // Loop state binders i/acc are BINDER named elements visible in the body.
        val iBinder = namedElements(file).first { it.kind === T.BINDER && it.name == "i" }
        val accBinder = namedElements(file).first { it.kind === T.BINDER && it.name == "acc" }
        for (use in referencesIn(loopBlock).filter { it.text == "i" || it.text == "acc" }) {
            val target = resolveAt(use.textRange.startOffset)
            assertTrue("Loop body ${use.text} must resolve to a loop binder: $target", target is BloodNamedElementImpl)
            val expected = if (use.text == "i") iBinder else accBinder
            assertEquals(expected.textOffset, (target as BloodNamedElementImpl).textOffset)
        }

        val breakExpr = elementsOfType(loopBlock, T.BREAK_EXPR).singleOrNull()
        assertNotNull("Expected BREAK_EXPR", breakExpr)
        assertEquals("break acc", breakExpr!!.text.trim())
        assertTrue("break value must be an expression child", expressionChildren(breakExpr).any { it.text == "acc" })

        val continueExpr = elementsOfType(loopBlock, T.CONTINUE_EXPR).singleOrNull()
        assertNotNull("Expected CONTINUE_EXPR", continueExpr)
        val continueArgs = directChildrenOfType(continueExpr!!, T.ARGUMENT_LIST).singleOrNull()
        assertNotNull("continue(...) keeps ARGUMENT_LIST", continueArgs)
        assertEquals(2, directChildrenOfType(continueArgs!!, T.ARGUMENT).size)
        assertEquals(setOf("i + 1", "acc + i"), elementsOfType(continueArgs, T.BINARY_EXPR).map { it.text }.toSet())
    }

    fun testReturnBreakAndPropagateExpressions() {
        val file = configure(
            """
            fn f(x: Option<u64>, n: u64) -> Option<u64> {
                let a = x?
                if n == 0 { return .None }
                loop {
                    break .Some(n)
                }
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val propagate = elementsOfType(T.PROPAGATE_EXPR, file).singleOrNull()
        assertNotNull("Expected PROPAGATE_EXPR for x?", propagate)
        assertTrue("PROPAGATE_EXPR keeps its operand path", expressionChildren(propagate!!).any { it.text == "x" })
        assertTrue("PROPAGATE_EXPR text is x?", propagate.text.trim() == "x?")

        val ret = elementsOfType(T.RETURN_EXPR, file).singleOrNull()
        assertNotNull("Expected RETURN_EXPR", ret)
        assertEquals("return .None", ret!!.text.trim())
        assertTrue("return value is an expression child", expressionChildren(ret).any { it.text == ".None" })

        val breakExpr = elementsOfType(T.BREAK_EXPR, file).singleOrNull()
        assertNotNull("Expected BREAK_EXPR", breakExpr)
        assertEquals("break .Some(n)", breakExpr!!.text.trim())
        val nRef = referencesIn(breakExpr).single { it.text == "n" }
        assertTrue("break value must reference n", nRef.text == "n")
        assertTrue(
            "break value keeps its call-shaped variant expression",
            elementsOfType(breakExpr, T.CALL_EXPR).any { it.text.trim() == ".Some(n)" },
        )
    }

    fun testLetDeclKeepsDirectEqBinderNameAndLiteralAst() {
        val file = configure(
            """
            fn f() -> u64 {
                let x = 1 + 2
                x
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val let = elementsOfType(T.LET_DECL, file).singleOrNull()
        assertNotNull("Expected LET_DECL", let)
        assertNotNull("LET_DECL must keep a direct EQ token", let!!.node.findChildByType(T.EQ))
        val binder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "x" }
        assertNotNull("Expected let binder x", binder)
        assertNotNull("BINDER must keep its NAME child", binder!!.node.findChildByType(T.NAME))
        assertTrue("Binder must live inside LET_DECL", PsiTreeUtil.isAncestor(let, binder, false))

        val value = letValue(let)
        assertBinary(value, "+", "1", "2")
        assertEquals(listOf("1", "2"), elementsOfType(value, T.LITERAL_EXPR).map { it.text })

        val ref = referencesIn(functionBlock(file, "f")).single { it.text == "x" }
        val target = resolveAt(ref.textRange.startOffset)
        assertTrue("Final x must resolve to the let binder", target is BloodNamedElementImpl)
        assertEquals(T.BINDER, (target as BloodNamedElementImpl).kind)
        assertEquals(binder.textOffset, (target as BloodNamedElementImpl).textOffset)
    }

    fun testLiteralExpressionsForNumbersCharsBoolsAndStrings() {
        val file = configure(
            """
            fn f() -> u64 {
                let a = 42
                let b = 1.5
                let c = 'x'
                let d = r"raw"
                let e = b"AB"
                let g = c"hi"
                let h = true
                let s = "plain"
                0
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val literals = elementsOfType(T.LITERAL_EXPR, file)
        val texts = literals.map { it.text }.toSet()
        for (expected in listOf("42", "1.5", "'x'", "r\"raw\"", "b\"AB\"", "c\"hi\"", "true", "\"plain\"")) {
            assertTrue("Expected LITERAL_EXPR for $expected, got $texts", texts.contains(expected))
        }
        val plain = literals.single { it.text == "\"plain\"" }
        val stringLiteral = elementsOfType(plain, T.STRING_LITERAL).singleOrNull()
        assertNotNull("An ordinary string keeps STRING_LITERAL inside LITERAL_EXPR", stringLiteral)
        assertEquals("plain", stringLiteral!!.text.removeSurrounding("\""))
    }

    fun testInterpolationHolesContainExpressionAstAndStayIsolated() {
        val file = configure(
            """
            fn f(x: Option<u64>, ok: bool, y: u64) -> str {
                "value = ${'$'}{x + 1} and ${'$'}{if ok { y } else { 0 }}"
            }
            """.trimIndent(),
        )
        assertNoErrors(file)

        val stringLiteral = elementsOfType(T.STRING_LITERAL, file).singleOrNull()
        assertNotNull("Expected one STRING_LITERAL", stringLiteral)
        val holes = directChildrenOfType(stringLiteral!!, T.STRING_HOLE)
        assertEquals("Both interpolation holes are direct STRING_HOLE children of STRING_LITERAL", 2, holes.size)
        assertEquals(listOf("\${x + 1}", "\${if ok { y } else { 0 }}"), holes.map { it.text })

        val firstBinary = elementsOfType(holes[0], T.BINARY_EXPR).singleOrNull()
        assertNotNull("First hole must contain the normal x + 1 AST", firstBinary)
        assertBinary(firstBinary!!, "+", "x", "1")
        assertTrue("Hole expression must be nested inside STRING_HOLE", PsiTreeUtil.isAncestor(holes[0], firstBinary, false))

        val ifExpr = elementsOfType(holes[1], T.IF_EXPR).singleOrNull()
        assertNotNull("Second hole must contain the if expression AST", ifExpr)
        assertEquals(listOf("{ y }", "{ 0 }"), directChildrenOfType(ifExpr!!, T.BLOCK).map { it.text })

        val holeRefs = referencesIn(stringLiteral).filter { it.text in setOf("x", "ok", "y") }
        assertEquals(setOf("x", "ok", "y"), holeRefs.map { it.text }.toSet())
        for (ref in holeRefs) {
            assertTrue("Each hole reference must sit under a STRING_HOLE", ref.parent != null && hasAncestorType(ref, T.STRING_HOLE))
        }
        assertTrue("Literal string text must not create references", referencesIn(stringLiteral).none { it.text == "value" || it.text == "and" })
    }

    private fun hasAncestorType(element: PsiElement, type: IElementType): Boolean {
        var current = element.parent
        while (current != null && current !is PsiFile) {
            if (current.node.elementType === type) return true
            current = current.parent
        }
        return false
    }
}
