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
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFieldReference

/**
 * Parser conformance regressions from the AST audit: closure binders and
 * bodies, `move` expressions, generic type applications, contextual `view`,
 * tagged strings, `fail` as an identifier vs expression, deep nesting bounds,
 * `is ... == true`, newline-separated struct-literal shorthand, and the
 * generic/angle heuristics.
 */
class BloodParserConformanceTest : BloodLightTestCase() {

    // ------------------------------------------------------------------
    // Helpers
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

    private fun assertBinary(node: PsiElement, op: String, leftText: String, rightText: String) {
        assertNodeType(node, T.BINARY_EXPR)
        assertEquals("Binary operator of `${node.text}`", op, operatorText(node))
        assertEquals("Left operand of `${node.text}`", leftText, leftOperand(node).text)
        assertEquals("Right operand of `${node.text}`", rightText, rightOperand(node).text)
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

    private fun firstCallStarting(file: PsiFile, prefix: String): PsiElement {
        val call = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.trimStart().startsWith(prefix) }
        assertNotNull("Expected CALL_EXPR starting with `$prefix`, got ${elementsOfType(T.CALL_EXPR, file).map { it.text }}", call)
        return call!!
    }

    private fun assertResolvesTo(offset: Int, kind: IElementType, expectedName: String): BloodNamedElementImpl {
        val target = resolveAt(offset)
        assertTrue(
            "Expected reference at $offset to resolve to $kind $expectedName, got " +
                "${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals("Resolved name at $offset", expectedName, named.name)
        assertEquals("Resolved kind at $offset", kind, named.kind)
        return named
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
    // Closures
    // ------------------------------------------------------------------

    fun testPipeClosureInCallBindsParameterAndKeepsClosingParenAndNextStatement() {
        val code = """
            struct Row { origins: Vec<u64> }
            fn f(rows: Vec<Row>, x: u64) -> bool {
                let has = rows.any(|r| r.origins.len() != 0u64)
                let after = x + 1
                has
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val call = firstCallStarting(file, "rows.any(")
        assertEquals(
            "rows.any(|r| r.origins.len() != 0u64)",
            call.text.trim(),
        )
        val argList = directChildrenOfType(call, T.ARGUMENT_LIST).singleOrNull()
            ?: error("rows.any call must keep its ARGUMENT_LIST")
        val arg = directChildrenOfType(argList, T.ARGUMENT).singleOrNull()
            ?: error("Closure argument must be wrapped in ARGUMENT")
        val closure = elementsOfType(arg, T.CLOSURE).singleOrNull()
            ?: error("Expected the pipe closure inside the call argument")
        assertTrue("Closure text must keep its binder and body: `${closure.text}`", closure.text.trim().startsWith("|r| r.origins.len() != 0u64"))

        val binder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "r" }
            ?: error("Expected closure binder r")
        assertTrue("Closure binder r must live under CLOSURE", PsiTreeUtil.isAncestor(closure, binder, false))
        val rRefs = referencesIn(closure).filter { it.text == "r" }
        assertEquals("Body must reference the closure binder once", 1, rRefs.size)
        val target = assertResolvesTo(rRefs.single().textRange.startOffset, T.BINDER, "r")
        assertEquals("r must resolve to the closure binder, not another scope", binder.textOffset, target.textOffset)
        assertTrue(
            "Body keeps a flat path through r.origins.len",
            elementsOfType(closure, T.PATH_EXPR).any { it.text == "r.origins.len" },
        )
        val bodyBinary = elementsOfType(closure, T.BINARY_EXPR).singleOrNull()
            ?: error("Expected the != 0u64 body binary")
        assertBinary(bodyBinary, "!=", "r.origins.len()", "0u64")

        // Closing paren is consumed by the call; the following statement remains separate.
        val block = functionBlock(file, "f")
        val statements = blockStatements(block)
        val hasLet = statements.firstOrNull { it.text.trimStart().startsWith("let has") }
            ?: error("Expected let has statement")
        val afterLet = statements.firstOrNull { it.text.trimStart().startsWith("let after") }
            ?: error("Expected let after statement")
        assertEquals("let has value is the call", call, letValue(hasLet))
        assertFalse("Call must not swallow the next let statement", call.text.contains("let after"))
        assertBinary(letValue(afterLet), "+", "x", "1")
        assertResolvesTo(
            referencesIn(letValue(afterLet)).single { it.text == "x" }.textRange.startOffset,
            T.PARAM,
            "x",
        )
    }

    fun testMultiParamPipeClosureBindsBothParametersAndShadowsOuterParams() {
        val code = """
            fn f(x: u64, y: u64) -> u64 {
                call(|x, y| x + y)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val call = firstCallStarting(file, "call(")
        val closure = elementsOfType(call, T.CLOSURE).singleOrNull()
            ?: error("Expected pipe closure in call(|x, y| x + y)")
        assertEquals("|x, y| x + y", closure.text.trim())

        val closureBinders = namedElements(file).filter {
            it.kind === T.BINDER && PsiTreeUtil.isAncestor(closure, it, false)
        }
        assertEquals("Both closure parameters must be BINDERs under CLOSURE", listOf("x", "y"), closureBinders.map { it.name })
        val xBinder = closureBinders.first { it.name == "x" }
        val yBinder = closureBinders.first { it.name == "y" }

        val body = elementsOfType(closure, T.BINARY_EXPR).singleOrNull()
            ?: error("Expected x + y body binary")
        assertBinary(body, "+", "x", "y")
        val refs = referencesIn(closure)
        assertEquals(listOf("x", "y"), refs.map { it.text })
        val xTarget = assertResolvesTo(refs[0].textRange.startOffset, T.BINDER, "x")
        val yTarget = assertResolvesTo(refs[1].textRange.startOffset, T.BINDER, "y")
        assertEquals("Closure x shadows the outer parameter", xBinder.textOffset, xTarget.textOffset)
        assertEquals("Closure y shadows the outer parameter", yBinder.textOffset, yTarget.textOffset)
    }

    fun testMutPipeClosureBinderAndBlockBodyResolve() {
        val code = """
            fn apply(v: u64) -> u64 { v }
            fn f(x: u64) -> u64 {
                let a = apply(|mut x| { x })
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val call = firstCallStarting(file, "apply(")
        val closure = elementsOfType(call, T.CLOSURE).singleOrNull()
            ?: error("Expected |mut x| closure")
        assertEquals("|mut x| { x }", closure.text.trim())
        val closureBinders = namedElements(file).filter {
            it.kind === T.BINDER && PsiTreeUtil.isAncestor(closure, it, false)
        }
        assertEquals("Only x is a closure binder; mut is a modifier", listOf("x"), closureBinders.map { it.name })
        val binder = closureBinders.single()

        val bodyBlock = directChildrenOfType(closure, T.BLOCK).singleOrNull()
            ?: error("Block body { x } must stay intact under CLOSURE")
        assertEquals("{ x }", bodyBlock.text.trim())
        val xRef = referencesIn(bodyBlock).singleOrNull { it.text == "x" }
            ?: error("Body block must reference x")
        val target = assertResolvesTo(xRef!!.textRange.startOffset, T.BINDER, "x")
        assertEquals("Body x must resolve to the closure binder", binder.textOffset, target.textOffset)
    }

    fun testTypedPipeClosureBindsOnlyParameterNameAndKeepsTypeAndBody() {
        val code = """
            fn apply(v: u64) -> u64 { v }
            fn f() -> u64 {
                let a = apply(|x: u64| -> u64 { x })
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val call = firstCallStarting(file, "apply(")
        val closure = elementsOfType(call, T.CLOSURE).singleOrNull()
            ?: error("Expected typed pipe closure")
        assertEquals("|x: u64| -> u64 { x }", closure.text.trim())
        val closureBinders = namedElements(file).filter {
            it.kind === T.BINDER && PsiTreeUtil.isAncestor(closure, it, false)
        }
        assertEquals("Type annotation u64 must not become a binder", listOf("x"), closureBinders.map { it.name })
        assertTrue(
            "No binder may be named u64",
            namedElements(file).none { it.kind === T.BINDER && it.name == "u64" },
        )
        val binder = closureBinders.single()
        val xRef = referencesIn(closure).singleOrNull { it.text == "x" }
            ?: error("Closure body must reference x")
        val target = assertResolvesTo(xRef.textRange.startOffset, T.BINDER, "x")
        assertEquals("Body x must resolve to typed closure binder", binder.textOffset, target.textOffset)
    }

    fun testZeroArgPipeClosureArgumentDoesNotSwallowFollowingStatements() {
        val code = """
            fn g() -> u64 { 1 }
            fn h(v: u64) -> u64 { v }
            fn f(x: u64) -> u64 {
                let a = h(|| { g() })
                let b = x + 1
                b
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val call = firstCallStarting(file, "h(")
        assertEquals("h(|| { g() })", call.text.trim())
        val argList = directChildrenOfType(call, T.ARGUMENT_LIST).singleOrNull()
            ?: error("h(|| ...) must keep ARGUMENT_LIST")
        val closure = elementsOfType(argList, T.CLOSURE).singleOrNull()
            ?: error("Expected zero-arg | | closure inside ARGUMENT_LIST")
        assertEquals("|| { g() }", closure.text.trim())
        assertTrue(
            "Zero-arg closure must not bind a parameter",
            namedElements(file).none { it.kind === T.BINDER && PsiTreeUtil.isAncestor(closure, it, false) },
        )
        val gCall = elementsOfType(closure, T.CALL_EXPR).singleOrNull { it.text.trim() == "g()" }
        assertNotNull("Closure body must keep the g() call", gCall)

        val block = functionBlock(file, "f")
        val statements = blockStatements(block)
        val letA = statements.firstOrNull { it.text.trimStart().startsWith("let a") }
            ?: error("Expected let a")
        val letB = statements.firstOrNull { it.text.trimStart().startsWith("let b") }
            ?: error("Expected let b after the closure call")
        assertEquals("let a value is the h(...) call", call, letValue(letA))
        assertFalse("Call must not swallow the following let b", call.text.contains("let b"))
        assertBinary(letValue(letB), "+", "x", "1")
    }

    // ------------------------------------------------------------------
    // move expressions
    // ------------------------------------------------------------------

    fun testMatchMoveScrutineeAndMoveArmBodyKeepArmsAndBinders() {
        val code = """
            struct P { a: u64, b: u64 }
            fn f(x: Option<P>) -> u64 {
                let r = match move x {
                    .Some(v) => move v.a,
                    .None => 0,
                }
                r
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val moveExprs = elementsOfType(T.MOVE_EXPR, file)
        assertEquals("Scrutinee and arm body each keep a MOVE_EXPR", 2, moveExprs.size)
        assertTrue("MOVE_EXPR texts: ${moveExprs.map { it.text }}", moveExprs.any { it.text.trim() == "move x" })
        assertTrue("MOVE_EXPR texts: ${moveExprs.map { it.text }}", moveExprs.any { it.text.trim() == "move v.a" })

        val match = elementsOfType(T.MATCH_EXPR, file).singleOrNull()
            ?: error("Expected MATCH_EXPR")
        val arms = directChildrenOfType(match, T.MATCH_ARM)
        assertEquals("Both match arms must stay intact", 2, arms.size)
        assertTrue("First arm: `${arms[0].text}`", arms[0].text.trimStart().startsWith(".Some(v) => move v.a"))
        assertEquals(".None => 0", arms[1].text.trim())

        val scrutineeMove = moveExprs.first { it.text.trim() == "move x" }
        assertTrue("Scrutinee MOVE_EXPR must live inside MATCH_EXPR", PsiTreeUtil.isAncestor(match, scrutineeMove, false))
        val xRef = referencesIn(scrutineeMove).singleOrNull { it.text == "x" }
            ?: error("move x must keep reference x")
        assertResolvesTo(xRef.textRange.startOffset, T.PARAM, "x")

        val vBinder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "v" }
            ?: error("Expected arm binder v")
        assertTrue("Arm binder v must live inside the first MATCH_ARM", PsiTreeUtil.isAncestor(arms[0], vBinder, false))
        val armMove = moveExprs.first { it.text.trim() == "move v.a" }
        assertTrue("Arm body MOVE_EXPR must live inside first MATCH_ARM", PsiTreeUtil.isAncestor(arms[0], armMove, false))
        val vRef = referencesIn(armMove).singleOrNull { it.text == "v" }
            ?: error("move v.a must keep reference v")
        val vTarget = assertResolvesTo(vRef.textRange.startOffset, T.BINDER, "v")
        assertEquals("Arm v must resolve to the arm binder", vBinder.textOffset, vTarget.textOffset)
        assertTrue("move must never become a value binder", namedElements(file).none { it.name == "move" })
    }

    fun testLetDestructuringWithMoveInitializerKeepsBinderAndMoveOperand() {
        val code = """
            struct P { a: u64, b: u64 }
            fn f(v: P) -> u64 {
                let P { a } = move v
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val let = elementsOfType(T.LET_DECL, file).singleOrNull()
            ?: error("Expected LET_DECL")
        assertNotNull("LET_DECL must keep direct EQ", let.node.findChildByType(T.EQ))
        val move = elementsOfType(let, T.MOVE_EXPR).singleOrNull()
            ?: error("let P { a } = move v must keep MOVE_EXPR as initializer")
        assertEquals("move v", move.text.trim())
        assertEquals("MOVE_EXPR must be the let initializer", move, letValue(let))

        val vRef = referencesIn(move).singleOrNull { it.text == "v" }
            ?: error("move v must reference parameter v")
        assertResolvesTo(vRef.textRange.startOffset, T.PARAM, "v")

        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Only pattern binder a is expected", listOf("a"), binders.map { it.name })
        val aBinder = binders.single()
        assertTrue("Binder a must live inside LET_DECL", PsiTreeUtil.isAncestor(let, aBinder, false))
        val aRef = referencesIn(functionBlock(file, "f")).lastOrNull { it.text == "a" }
            ?: error("Expected final reference a")
        val target = assertResolvesTo(aRef.textRange.startOffset, T.BINDER, "a")
        assertEquals("Final a must resolve to destructured binder", aBinder.textOffset, target.textOffset)
    }

    fun testTupleListAndReturnMoveKeepMoveExprAndOperands() {
        val code = """
            fn f(x: u64) -> u64 {
                let t = (move x, 1)
                let l = [move x, 2]
                return move x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val moves = elementsOfType(T.MOVE_EXPR, file)
        assertEquals("Tuple, list and return each keep MOVE_EXPR", 3, moves.size)
        for (move in moves) {
            assertEquals("move x", move.text.trim())
            val xRef = referencesIn(move).singleOrNull { it.text == "x" }
                ?: error("Each move x must reference parameter x")
            assertResolvesTo(xRef.textRange.startOffset, T.PARAM, "x")
        }

        val tuple = elementsOfType(T.TUPLE_EXPR, file).firstOrNull { it.text.startsWith("(move x") }
            ?: error("Expected tuple with move x")
        assertEquals(1, directChildrenOfType(tuple, T.MOVE_EXPR).size)
        assertTrue("Tuple must keep the sibling literal 1", elementsOfType(tuple, T.LITERAL_EXPR).any { it.text == "1" })

        val list = elementsOfType(T.LIST_EXPR, file).firstOrNull { it.text.startsWith("[move x") }
            ?: error("Expected list with move x")
        assertEquals(1, directChildrenOfType(list, T.MOVE_EXPR).size)
        assertTrue("List must keep the sibling literal 2", elementsOfType(list, T.LITERAL_EXPR).any { it.text == "2" })

        val ret = elementsOfType(T.RETURN_EXPR, file).singleOrNull()
            ?: error("Expected RETURN_EXPR")
        val retMove = directChildrenOfType(ret, T.MOVE_EXPR).singleOrNull()
            ?: error("return move x must keep MOVE_EXPR as its value")
        assertEquals("move x", retMove.text.trim())
    }

    // ------------------------------------------------------------------
    // Generic type applications
    // ------------------------------------------------------------------

    fun testGenericTypeApplicationNoneFieldSomeAndNewCalls() {
        val code = """
            struct Vec<T> { n: u64 }
            fn f(x: u64) -> u64 {
                let bool = 1
                let T = 2
                let a = Option<bool>.None
                let b = Option<bool>.Some(x)
                let c = Vec<T>.new()
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        // Generic type application is not a chain of comparison binaries.
        assertTrue(
            "Option<bool>.None / Some / Vec<T>.new must not create comparison BINARY_EXPRs: " +
                elementsOfType(T.BINARY_EXPR, file).map { it.text },
            elementsOfType(T.BINARY_EXPR, file).isEmpty(),
        )

        // Local binders named bool and T exist, but type arguments are not value references.
        val binders = namedElements(file).filter { it.kind === T.BINDER }.mapNotNull { it.name }
        assertTrue("Expected local binders bool and T, got $binders", binders.containsAll(listOf("bool", "T")))
        assertTrue(
            "Type arguments bool/T must not become REFERENCE_EXPRs: " +
                references(file).filter { it.text == "bool" || it.text == "T" }.map { it.text },
            references(file).none { it.text == "bool" || it.text == "T" },
        )

        val typeApps = elementsOfType(T.TYPE_APPLICATION_EXPR, file)
        assertEquals("One TYPE_APPLICATION_EXPR per applied type", 3, typeApps.size)
        assertEquals(listOf("Option<bool>", "Option<bool>", "Vec<T>"), typeApps.map { it.text.trim() })
        assertEquals(
            listOf("<bool>", "<bool>", "<T>"),
            typeApps.map { directChildrenOfType(it, T.TYPE_ARGUMENT_LIST).singleOrNull()?.text },
        )
        for (app in typeApps) {
            val typeArgs = directChildrenOfType(app, T.TYPE_ARGUMENT_LIST).singleOrNull()
                ?: error("TYPE_APPLICATION_EXPR must own a direct TYPE_ARGUMENT_LIST: `${app.text}`")
            assertTrue(
                "TYPE_ARGUMENT_LIST must not contain value REFERENCE_EXPR: `${typeArgs.text}`",
                elementsOfType(typeArgs, T.REFERENCE_EXPR).isEmpty(),
            )
            assertTrue(
                "TYPE_APPLICATION_EXPR must keep its type path: `${app.text}`",
                elementsOfType(app, T.PATH_EXPR).any { it.text == "Option" || it.text == "Vec" },
            )
        }

        // Member access keeps FIELD_EXPR over the applied type; calls wrap that FIELD_EXPR.
        val fields = elementsOfType(T.FIELD_EXPR, file)
        assertEquals(3, fields.size)
        assertEquals(
            listOf("Option<bool>.None", "Option<bool>.Some", "Vec<T>.new"),
            fields.map { it.text.trim() },
        )
        for (field in fields) {
            assertNotNull(
                "FIELD_EXPR must wrap its TYPE_APPLICATION_EXPR object: `${field.text}`",
                directChildrenOfType(field, T.TYPE_APPLICATION_EXPR).singleOrNull(),
            )
            val property = directChildrenOfType(field, T.REFERENCE_EXPR)
            assertEquals("FIELD_EXPR keeps a single reference member", 1, property.size)
            assertTrue("Member must be a BloodReferenceExprImpl", property.single() is BloodReferenceExprImpl)
        }

        val calls = elementsOfType(T.CALL_EXPR, file)
        assertEquals("Some(x) and new() are CALL_EXPRs; .None is not", 2, calls.size)
        val someCall = calls.firstOrNull { it.text.trim() == "Option<bool>.Some(x)" }
            ?: error("Expected Option<bool>.Some(x) CALL_EXPR, got ${calls.map { it.text }}")
        val someField = directChildrenOfType(someCall, T.FIELD_EXPR).single()
        assertEquals("Option<bool>.Some", someField.text.trim())
        val someArgs = directChildrenOfType(someCall, T.ARGUMENT_LIST).single()
        val someArg = directChildrenOfType(someArgs, T.ARGUMENT).single()
        val xRef = referencesIn(someArg).singleOrNull { it.text == "x" }
            ?: error("Some(x) must keep reference x")
        assertResolvesTo(xRef.textRange.startOffset, T.PARAM, "x")

        val newCall = calls.firstOrNull { it.text.trim() == "Vec<T>.new()" }
            ?: error("Expected Vec<T>.new() CALL_EXPR")
        val newField = directChildrenOfType(newCall, T.FIELD_EXPR).single()
        assertEquals("Vec<T>.new", newField.text.trim())
        val newArgs = directChildrenOfType(newCall, T.ARGUMENT_LIST).single()
        assertTrue("Vec<T>.new() must have an empty argument list", directChildrenOfType(newArgs, T.ARGUMENT).isEmpty())
    }

    // ------------------------------------------------------------------
    // `view` as identifier vs type prefix
    // ------------------------------------------------------------------

    fun testViewRemainsIdentifierForLocalParamClosureAndFunctionName() {
        val code = """
            fn f(v: u64) -> u64 { v }
            fn view() -> u64 { 1 }
            fn use_param(view: u64) -> u64 { view }
            fn use_local(xs: Vec<u64>) -> u64 {
                let view = xs
                view.len()
            }
            fn use_closure() -> u64 {
                f(|view| view)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        assertTrue(
            "`view` in identifier positions must not be wrapped as CONTEXTUAL_KEYWORD: ${contextualTexts(file)}",
            contextualTexts(file).isEmpty(),
        )
        val namedView = namedElements(file).filter { it.name == "view" }
        assertEquals("fn view, param view, local binder view and closure binder view", 1, namedView.count { it.kind === T.FN_DECL })
        assertEquals(1, namedView.count { it.kind === T.PARAM })
        assertEquals(2, namedView.count { it.kind === T.BINDER })
        val param = namedView.first { it.kind === T.PARAM }
        // Locate binders by function range instead of offset ordering.
        val localRange = functionRange(file, "use_local")
        val closureRange = functionRange(file, "use_closure")
        val localBinderInRun = namedView.first { it.kind === T.BINDER && it.textRange.startOffset in localRange }
        val closureBinder = namedView.first { it.kind === T.BINDER && it.textRange.startOffset in closureRange }

        val paramBlock = functionBlock(file, "use_param")
        val paramRef = referencesIn(paramBlock).single { it.text == "view" }
        val paramTarget = assertResolvesTo(paramRef.textRange.startOffset, T.PARAM, "view")
        assertEquals(param.textOffset, paramTarget.textOffset)

        val localBlock = functionBlock(file, "use_local")
        val localPath = elementsOfType(localBlock, T.PATH_EXPR).singleOrNull { it.text == "view.len" }
            ?: error("Expected flat PATH_EXPR view.len in use_local")
        assertEquals(listOf("view", "len"), directChildrenOfType(localPath, T.REFERENCE_EXPR).map { it.text })
        val localViewRef = referencesIn(localPath).single { it.text == "view" }
        val localTarget = assertResolvesTo(localViewRef.textRange.startOffset, T.BINDER, "view")
        assertEquals("view.len receiver must resolve to local binder view", localBinderInRun.textOffset, localTarget.textOffset)
        assertTrue("local binder must not be the closure binder", localBinderInRun.textOffset != closureBinder.textOffset)

        val closureBlock = functionBlock(file, "use_closure")
        val call = firstCallStarting(file, "f(")
        val closure = elementsOfType(call, T.CLOSURE).singleOrNull()
            ?: error("Expected |view| view closure")
        val bodyRef = referencesIn(closure).singleOrNull { it.text == "view" }
            ?: error("Closure body must reference view")
        val closureTarget = assertResolvesTo(bodyRef.textRange.startOffset, T.BINDER, "view")
        assertEquals("Closure body view must resolve to closure binder", closureBinder.textOffset, closureTarget.textOffset)
        assertTrue(
            "Closure binder must live inside CLOSURE",
            PsiTreeUtil.isAncestor(closure, closureBinder, false),
        )
        assertTrue("Expected closure in use_closure block", PsiTreeUtil.isAncestor(closureBlock, closure, false))
    }

    fun testViewTypePrefixIsNotValueReferenceOrBinder() {
        val code = """
            struct Holder { data: view str }
            fn use_type(s: view str) -> u64 { 0 }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val param = namedElements(file).single { it.kind === T.PARAM && it.name == "s" }
        assertEquals("view str", param.typeText)
        val field = namedElements(file).single { it.kind === T.FIELD_DECL && it.name == "data" }
        assertEquals("view str", field.typeText)

        assertTrue(
            "`view` as a type prefix must not be a value REFERENCE_EXPR: " +
                references(file).filter { it.text == "view" }.map { it.text },
            references(file).none { it.text == "view" },
        )
        assertTrue(
            "`view` as a type prefix must not create a binder",
            namedElements(file).none { it.kind === T.BINDER && it.name == "view" },
        )
        assertTrue(
            "Expected str type references in both type positions",
            references(file).count { it.text == "str" } == 2,
        )
    }

    // ------------------------------------------------------------------
    // Tagged strings
    // ------------------------------------------------------------------

    fun testTaggedStringQueryChainKeepsTaggedStringHoleRefsAndPostfixChain() {
        val code = """
            fn f<T>(id: u64, x: u64) -> u64 {
                let a = sql"SELECT ${'$'}id".query_opt<T>()?
                let b = std.sys.ShBuilder"echo ${'$'}x"?
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val tagged = elementsOfType(T.TAGGED_STRING_EXPR, file)
        assertEquals("Expected two TAGGED_STRING_EXPR nodes", 2, tagged.size)

        // First: sql"SELECT $id".query_opt<T>()?
        val lets = elementsOfType(T.LET_DECL, file)
        val valueA = letValue(lets.first { it.text.trimStart().startsWith("let a") })
        assertNodeType(valueA, T.PROPAGATE_EXPR)
        assertEquals("sql\"SELECT \$id\".query_opt<T>()?", valueA.text.trim())

        val firstTagged = elementsOfType(valueA, T.TAGGED_STRING_EXPR).singleOrNull()
            ?: error("First let keeps its sql tagged string")
        assertEquals("sql\"SELECT \$id\"", firstTagged.text.trim())
        val firstHole = elementsOfType(firstTagged, T.STRING_HOLE).singleOrNull()
            ?: error("Tagged string keeps STRING_HOLE for \$id")
        assertEquals("\$id", firstHole.text)
        val idRef = referencesIn(firstHole).singleOrNull { it.text == "id" }
            ?: error("Tagged string hole must keep reference id")
        assertResolvesTo(idRef.textRange.startOffset, T.PARAM, "id")

        val queryCall = elementsOfType(valueA, T.CALL_EXPR).singleOrNull { it.text.contains("query_opt<T>()") }
            ?: error("Expected query_opt<T>() call in postfix chain")
        assertTrue("query call must stay inside the propagated chain", PsiTreeUtil.isAncestor(valueA, queryCall, false))
        val queryTypeArgs = elementsOfType(valueA, T.TYPE_ARGUMENT_LIST).singleOrNull()
            ?: error("query_opt<T>() keeps TYPE_ARGUMENT_LIST")
        assertEquals("<T>", queryTypeArgs.text)
        assertTrue(
            "Type argument T must not be a value reference",
            elementsOfType(queryTypeArgs, T.REFERENCE_EXPR).isEmpty(),
        )
        val queryField = elementsOfType(valueA, T.FIELD_EXPR).singleOrNull { it.text.contains(".query_opt") }
            ?: error("query_opt<T>() keeps its FIELD_EXPR callee")
        assertEquals("query_opt callee must sit in the chain", T.FIELD_EXPR, queryField.node.elementType)

        // Second: std.sys.ShBuilder"echo $x"?
        val valueB = letValue(lets.first { it.text.trimStart().startsWith("let b") })
        assertNodeType(valueB, T.PROPAGATE_EXPR)
        assertEquals("std.sys.ShBuilder\"echo \$x\"?", valueB.text.trim())
        val secondTagged = elementsOfType(valueB, T.TAGGED_STRING_EXPR).singleOrNull()
            ?: error("Second let keeps its dotted tagged string")
        assertEquals("std.sys.ShBuilder\"echo \$x\"", secondTagged.text.trim())
        val secondHole = elementsOfType(secondTagged, T.STRING_HOLE).singleOrNull()
            ?: error("Tagged string keeps STRING_HOLE for \$x")
        assertEquals("\$x", secondHole.text)
        val xRef = referencesIn(secondHole).singleOrNull { it.text == "x" }
            ?: error("Tagged string hole must keep reference x")
        assertResolvesTo(xRef.textRange.startOffset, T.PARAM, "x")
    }

    // ------------------------------------------------------------------
    // `fail`: identifier vs failure expression
    // ------------------------------------------------------------------

    fun testFailIdentifierInEqualityAndLogicalExpressionsIsNotFailExpr() {
        val code = """
            fn f(n: u64) -> u64 {
                let fail = n
                let a = fail == 2
                let b = fail && fail
                let c = fail || fail
                n
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val failBinder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "fail" }
            ?: error("let fail = n must create BINDER fail")
        assertTrue(
            "fail == 2 / fail && fail / fail || fail must not create FAIL_EXPR: " +
                elementsOfType(T.FAIL_EXPR, file).map { it.text },
            elementsOfType(T.FAIL_EXPR, file).isEmpty(),
        )

        val lets = elementsOfType(T.LET_DECL, file)
        val aVal = letValue(lets.first { it.text.trimStart().startsWith("let a") })
        assertBinary(aVal, "==", "fail", "2")
        val bVal = letValue(lets.first { it.text.trimStart().startsWith("let b") })
        assertBinary(bVal, "&&", "fail", "fail")
        val cVal = letValue(lets.first { it.text.trimStart().startsWith("let c") })
        assertBinary(cVal, "||", "fail", "fail")

        val failRefs = references(file).filter { it.text == "fail" }
        assertEquals("Five fail identifier uses in the three expressions", 5, failRefs.size)
        for (ref in failRefs) {
            val target = assertResolvesTo(ref.textRange.startOffset, T.BINDER, "fail")
            assertEquals("fail identifier must resolve to local binder fail", failBinder.textOffset, target.textOffset)
        }
    }

    fun testRealFailExpressionStillBuildsFailExprWhileBareFailStaysIdentifier() {
        val code = """
            struct Oops { n: u64 }
            fn f(n: u64, cond: bool) -> u64 {
                let fail = n
                if cond { fail Oops { n: fail } } else { fail }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val failExpr = elementsOfType(T.FAIL_EXPR, file).singleOrNull()
            ?: error("Expected exactly one real FAIL_EXPR for `fail Oops { n: fail }`")
        assertEquals("fail Oops { n: fail }", failExpr.text.trim())
        val construct = elementsOfType(failExpr, T.CONSTRUCT_EXPR).singleOrNull()
            ?: error("FAIL_EXPR operand must keep CONSTRUCT_EXPR Oops")
        assertEquals("Oops { n: fail }", construct.text.trim())

        val failBinder = namedElements(file).firstOrNull { it.kind === T.BINDER && it.name == "fail" }
            ?: error("Expected local fail binder")
        val constructRefs = referencesIn(construct).filter { it.text == "fail" }
        assertEquals("Field value fail must be an identifier reference", 1, constructRefs.size)
        val fieldTarget = assertResolvesTo(constructRefs.single().textRange.startOffset, T.BINDER, "fail")
        assertEquals(failBinder.textOffset, fieldTarget.textOffset)

        val ifExpr = elementsOfType(T.IF_EXPR, file).singleOrNull()
            ?: error("Expected IF_EXPR")
        val blocks = directChildrenOfType(ifExpr, T.BLOCK)
        assertEquals("then and else blocks stay intact", 2, blocks.size)
        val elseRefs = referencesIn(blocks[1]).filter { it.text == "fail" }
        assertEquals("Bare `fail` in else is an identifier reference, not FAIL_EXPR", 1, elseRefs.size)
        val elseTarget = assertResolvesTo(elseRefs.single().textRange.startOffset, T.BINDER, "fail")
        assertEquals(failBinder.textOffset, elseTarget.textOffset)
        assertTrue("Only the Oops form is a FAIL_EXPR", elementsOfType(blocks[1], T.FAIL_EXPR).isEmpty())
    }

    // ------------------------------------------------------------------
    // Deep nesting bounds
    // ------------------------------------------------------------------

    private fun assertBoundedNesting(code: String, context: String) {
        val file = configure(code)
        assertWholeFileConsumed(file, code)
        val all = errors(file)
        assertTrue("Expected a bounded-nesting diagnostic for $context, got none", all.isNotEmpty())
        val keywords = listOf("nest", "deep", "depth", "limit", "recursion", "stack", "too many", "complex")
        val diag = all.firstOrNull { err ->
            keywords.any { err.errorDescription.contains(it, ignoreCase = true) }
        }
        assertNotNull(
            "Expected a nesting-limit diagnostic for $context, got " +
                all.take(10).joinToString { "'${it.errorDescription}'@${it.textRange.startOffset}" },
            diag,
        )
        assertFunctionErrorFree(file, "good")
    }

    fun testDeeplyNestedParenthesesAreBoundedAndReported() {
        val depth = 10_000
        val code = "fn f() -> u64 { let x = " + "(".repeat(depth) + "0" + ")".repeat(depth) +
            "\n    0\n}\nfn good() -> u64 { 1 }"
        assertBoundedNesting(code, "10,000 nested parentheses")
    }

    fun testDeeplyNestedBracketsAreBoundedAndReported() {
        val depth = 10_000
        val code = "fn f() -> u64 { let xs = " + "[".repeat(depth) + "0" + "]".repeat(depth) +
            "\n    0\n}\nfn good() -> u64 { 1 }"
        assertBoundedNesting(code, "10,000 nested brackets")
    }

    fun testDeeplyNestedPrefixMinusIsBoundedAndReported() {
        val depth = 10_000
        val code = "fn f() -> u64 { let x = " + "-".repeat(depth) + "1" +
            "\n    0\n}\nfn good() -> u64 { 1 }"
        assertBoundedNesting(code, "10,000 nested prefix minus")
    }

    fun testDeeplyNestedStringHolesAreBoundedAndReported() {
        val depth = 10_000
        val open = "\"${'$'}{"
        val close = "}\""
        val nested = open.repeat(depth) + "0" + close.repeat(depth)
        val code = "fn f() -> str { $nested }\nfn good() -> u64 { 1 }"
        assertBoundedNesting(code, "10,000 nested string holes")
    }

    // ------------------------------------------------------------------
    // `is ... == true` and newline-separated struct shorthand
    // ------------------------------------------------------------------

    fun testIsPatternComparedToTrueBuildsBinaryOverIsExpr() {
        val code = """
            enum P { A }
            fn f(x: P) -> bool {
                let r = x is P == true
                if x is P == true { r } else { false }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val isExprs = elementsOfType(T.IS_EXPR, file)
        assertEquals("Both conditions keep IS_EXPR", 2, isExprs.size)
        for (isExpr in isExprs) {
            assertEquals("Pattern P must not absorb == true", "x is P", isExpr.text.trim())
        }

        val eqExprs = elementsOfType(T.BINARY_EXPR, file).filter { operatorText(it) == "==" }
        assertEquals("Both occurrences parse as equality over the is-result", 2, eqExprs.size)
        for (eq in eqExprs) {
            assertBinary(eq, "==", "x is P", "true")
            assertNodeType(leftOperand(eq), T.IS_EXPR)
            assertNodeType(rightOperand(eq), T.LITERAL_EXPR)
            assertEquals("true", rightOperand(eq).text)
        }

        val lets = elementsOfType(T.LET_DECL, file)
        val rValue = letValue(lets.single())
        assertEquals(T.BINARY_EXPR, rValue.node.elementType)
        assertEquals("let r value is the equality binary", eqExprs[0], rValue)

        val ifExpr = elementsOfType(T.IF_EXPR, file).single()
        assertEquals("if condition is the equality binary", eqExprs[1], expressionChildren(ifExpr).first())
        assertEquals(listOf("{ r }", "{ false }"), directChildrenOfType(ifExpr, T.BLOCK).map { it.text })

        val xRefs = referencesIn(functionBlock(file, "f")).filter { it.text == "x" }
        assertEquals("Each is-expression references parameter x", 2, xRefs.size)
        for (ref in xRefs) {
            assertResolvesTo(ref.textRange.startOffset, T.PARAM, "x")
        }
        assertTrue("Pattern P must not become a binder", namedElements(file).none { it.kind === T.BINDER && it.name == "P" })
    }

    fun testShorthandStructFieldBeforeNewlineFieldRetainsFieldReferenceShape() {
        val code = """
            struct Point { x: u64, y: u64 }
            fn f(x: u64) -> u64 {
                let p = Point { x
                    y: 2 }
                p.x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        val construct = elementsOfType(T.CONSTRUCT_EXPR, file).singleOrNull()
            ?: error("Point { x\\n y: 2 } must be a CONSTRUCT_EXPR")
        assertTrue("Constructor head stays Point: `${construct.text}`", construct.text.trimStart().startsWith("Point"))
        val literal = directChildrenOfType(construct, T.STRUCT_LITERAL).singleOrNull()
            ?: error("CONSTRUCT_EXPR must own a direct STRUCT_LITERAL")

        // Shorthand x stays a direct REFERENCE_EXPR child of STRUCT_LITERAL, before the explicit y field.
        val directRefs = directChildrenOfType(literal, T.REFERENCE_EXPR)
        assertEquals("Shorthand field x stays a direct REFERENCE_EXPR child", listOf("x"), directRefs.map { it.text })
        val xRef = directRefs.single()
        assertEquals(T.STRUCT_LITERAL, xRef.parent.node.elementType)
        assertTrue(
            "Shorthand field x must retain its secondary BloodFieldReference",
            xRef.references.any { it is BloodFieldReference },
        )
        val xTarget = assertResolvesTo(xRef.textRange.startOffset, T.PARAM, "x")
        assertTrue("Shorthand x resolves to parameter x", xTarget.kind === T.PARAM)

        // Explicit label y stays a plain direct leaf; its value is a normal literal expression.
        val directLabels = significantChildren(literal).filter { it.node.elementType === T.IDENTIFIER }.map { it.text }
        assertEquals(listOf("y"), directLabels)
        val yValue = elementsOfType(literal, T.LITERAL_EXPR).singleOrNull()
            ?: error("Explicit y value must remain LITERAL_EXPR 2")
        assertEquals("2", yValue.text)
        assertTrue("Explicit label y must not be a value REFERENCE_EXPR", referencesIn(literal).none { it.text == "y" })

        // Following member access p.x remains a flat path.
        val memberPath = elementsOfType(T.PATH_EXPR, file).firstOrNull { it.text == "p.x" }
            ?: error("Expected flat PATH_EXPR p.x")
        assertEquals(listOf("p", "x"), directChildrenOfType(memberPath, T.REFERENCE_EXPR).map { it.text })
    }

    // ------------------------------------------------------------------
    // Generic call vs comparison heuristics
    // ------------------------------------------------------------------

    fun testNestedGenericCallAndSpacedComparisonHeuristicsRemainDistinct() {
        val code = """
            fn f<T>(x: T) -> T { x }
            fn g(a: u64, b: u64, c: u64) -> u64 {
                let buf = 1
                let u8 = 2
                let x = 3
                let first = f<buf<u8>>(x)
                let second = a < b >= (c)
                a
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertWholeFileConsumed(file, code)

        // f<buf<u8>>(x) stays a generic CALL_EXPR with TYPE_ARGUMENT_LIST; type args are not value refs.
        val genericCall = firstCallStarting(file, "f<buf<u8>>(x)")
        assertEquals("f<buf<u8>>(x)", genericCall.text.trim())
        val typeArgs = directChildrenOfType(genericCall, T.TYPE_ARGUMENT_LIST).singleOrNull()
            ?: error("Nested generic call keeps TYPE_ARGUMENT_LIST")
        assertEquals("<buf<u8>>", typeArgs.text)
        assertTrue(
            "Type arguments must not contain value REFERENCE_EXPR: `${typeArgs.text}`",
            elementsOfType(typeArgs, T.REFERENCE_EXPR).isEmpty(),
        )
        assertTrue(
            "buf is a contextual type head inside expression type arguments",
            elementsOfType(typeArgs, T.CONTEXTUAL_KEYWORD).any { it.text == "buf" },
        )
        assertTrue(
            "Type argument buf/u8 must not become value references",
            references(file).none { it.text == "buf" || it.text == "u8" },
        )
        val genericArg = directChildrenOfType(directChildrenOfType(genericCall, T.ARGUMENT_LIST).single(), T.ARGUMENT).single()
        val xRef = referencesIn(genericArg).singleOrNull { it.text == "x" }
            ?: error("Generic call value argument keeps reference x")
        val xTarget = assertResolvesTo(xRef.textRange.startOffset, T.BINDER, "x")
        assertEquals(file.text.indexOf("let x") + "let ".length, xTarget.textOffset)

        // a < b >= (c) stays a comparison chain, not a generic call.
        val lets = elementsOfType(T.LET_DECL, file)
        val secondValue = letValue(lets.first { it.text.trimStart().startsWith("let second") })
        assertBinary(secondValue, ">=", "a < b", "(c)")
        assertBinary(leftOperand(secondValue), "<", "a", "b")
        val compareParen = rightOperand(secondValue)
        assertNodeType(compareParen, T.PAREN_EXPR)
        assertEquals("c", expressionChildren(compareParen).single().text)
        val secondRefs = referencesIn(secondValue)
        assertEquals(setOf("a", "b", "c"), secondRefs.map { it.text }.toSet())
        for (ref in secondRefs) {
            assertResolvesTo(ref.textRange.startOffset, T.PARAM, ref.text)
        }
        assertTrue(
            "Spaced comparison must not create a second TYPE_ARGUMENT_LIST",
            elementsOfType(T.TYPE_ARGUMENT_LIST, file).size == 1,
        )
    }

    private fun contextualTexts(file: PsiFile): List<String> =
        elementsOfType(T.CONTEXTUAL_KEYWORD, file).map { it.text.trim() }
}
