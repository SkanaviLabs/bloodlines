// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodSemantics

/**
 * Semantic coverage for the conformance AST nodes: MOVE_EXPR, TAGGED_STRING_EXPR,
 * TYPE_APPLICATION_EXPR qualifiers/generic constructors and synthetic comma
 * separators in newline-separated shorthand struct fields.
 */
class BloodAdvancedAstSemanticsTest : BloodLightTestCase() {

    private val patternContainerTypes = setOf(
        T.MATCH_ARM, T.CATCH_ARM, T.IS_EXPR, T.LET_DECL, T.PARAM, T.FOR_EXPR, T.PATTERN,
    )

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val idx = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found: $snippet", idx >= 0)
        return idx + plus
    }

    private fun fieldNamed(owner: String, name: String, file: PsiFile = myFixture.file): BloodNamedElementImpl =
        namedElements(file).single {
            it.kind === T.FIELD_DECL && it.name == name && it.memberOwnerName == owner
        }

    private fun variantNamed(name: String): BloodNamedElementImpl =
        namedElements().single { it.kind === T.VARIANT_DECL && it.name == name }

    private fun bindingType(name: String, kind: com.intellij.psi.tree.IElementType = T.BINDER): String? =
        ReadAction.compute<String?, RuntimeException> {
            val element = namedElements().firstOrNull { it.kind === kind && it.name == name }
                ?: return@compute null
            BloodSemantics.inferBindingType(element)?.displayName()
        }

    private fun assertBindingType(name: String, expected: String) {
        assertEquals("Inferred type of `$name`", expected, bindingType(name))
    }

    private fun inferredTypeAt(offset: Int): String? = ReadAction.compute<String?, RuntimeException> {
        val leaf = myFixture.file.findElementAt(offset) ?: return@compute null
        var element: PsiElement? = leaf
        while (element != null && element !is BloodReferenceExprImpl) element = element.parent
        val ref = element as? BloodReferenceExprImpl ?: return@compute null
        BloodSemantics.inferTypeAt(ref)?.displayName()
    }

    private fun assertResolvesTo(offset: Int, expected: PsiElement, message: String = "") {
        val target = ReadAction.compute<PsiElement?, RuntimeException> { resolveAt(offset) }
        assertNotNull("$message: expected resolution at $offset", target)
        assertTrue(
            "$message: expected ${expected.text} @ ${expected.textRange} but got ${target!!.text} @ ${target.textRange}",
            PsiManager.getInstance(project).areElementsEquivalent(target, expected),
        )
    }

    private fun assertFieldAt(offset: Int, owner: String, field: String) {
        val expected = fieldNamed(owner, field)
        val target = resolveAt(offset)
        assertNotNull("Expected field resolution at $offset", target)
        assertTrue(
            "Expected $owner.$field but got ${target!!.text}",
            PsiManager.getInstance(project).areElementsEquivalent(target, expected),
        )
    }

    private fun labelElementAt(offset: Int): PsiElement {
        val leaf = myFixture.file.findElementAt(offset)
        assertNotNull("Expected a label leaf at $offset", leaf)
        var el: PsiElement = leaf!!
        while (true) {
            val parent = el.parent ?: return el
            if (el.node.elementType === T.REFERENCE_EXPR || el.node.elementType === T.BINDER) return el
            val parentType = parent.node?.elementType
            if (parentType === T.STRUCT_LITERAL || parentType in patternContainerTypes) return el
            el = parent
        }
    }

    private fun assertFieldLabelResolvesAt(offset: Int, expected: BloodNamedElementImpl, message: String = "") {
        val label = labelElementAt(offset)
        val target = ReadAction.compute<PsiElement?, RuntimeException> {
            BloodSemantics.resolveFieldLabelTarget(label)
        }
        assertNotNull("$message: expected field label target at $offset", target)
        assertTrue(
            "$message: expected ${expected.text} but got ${target!!.text}",
            PsiManager.getInstance(project).areElementsEquivalent(target, expected),
        )
    }

    // ------------------------------------------------------------------
    // MOVE_EXPR
    // ------------------------------------------------------------------

    fun testMoveExpressionsInferAndResolveThroughAllForms() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            enum Color { Red, Blue }
            fn consume(p: Point) -> u64 { p.x }
            fn return_point(p: Point) -> Point { return move p }
            fn color() -> Color { return move .Red }
            fn f(x: Point, n: u64) -> u64 {
                let y = move x
                let k = consume(move x)
                let px = (move x).x
                let c: Color = move .Red
                let q = return_point(x)
                let col = color()
                y.x + k + px + n + q.x
            }
            fn g(o: Option<Point>, p: Point) -> u64 {
                let r = match move o {
                    .Some(v) => move v.x,
                    .None => 0,
                }
                let Point { x: px2 } = move p
                r + px2
            }
            """.trimIndent(),
        )
        assertBindingType("y", "Point")
        assertBindingType("k", "u64")
        assertBindingType("px", "u64")
        assertBindingType("c", "Color")
        assertBindingType("q", "Point")
        assertBindingType("col", "Color")
        assertBindingType("r", "u64")
        assertBindingType("v", "Point")
        assertBindingType("px2", "u64")

        // Member access and call chains through move.
        assertFieldAt(offsetOf("(move x).x") + "(move x).".length, "Point", "x")
        assertFieldAt(offsetOf("y.x") + 2, "Point", "x")
        assertFieldAt(offsetOf("q.x") + 2, "Point", "x")
        assertFieldAt(offsetOf("v.x") + 2, "Point", "x")
        assertEquals("u64", inferredTypeAt(offsetOf("(move x).x") + "(move x).".length))

        // Move keeps the operand reference and leading-dot expected types.
        val paramX = namedElements().single { it.kind === T.PARAM && it.name == "x" }
        assertResolvesTo(offsetOf("let y = move x") + "let y = move ".length, paramX, "move x operand")
        assertResolvesTo(offsetOf("let c: Color = move .Red") + "let c: Color = move .".length, variantNamed("Red"), "move .Red")
        assertResolvesTo(offsetOf("fn color() -> Color { return move .Red") + "fn color() -> Color { return move .".length, variantNamed("Red"), "return move .Red")
        assertResolvesTo(
            offsetOf("let Point { x: px2 } = move p") + "let Point { x: px2 } = move ".length,
            namedElements().filter { it.kind === T.PARAM && it.name == "p" }.maxByOrNull { it.textRange.startOffset }!!,
            "move destructuring RHS",
        )
    }

    // ------------------------------------------------------------------
    // TAGGED_STRING_EXPR
    // ------------------------------------------------------------------

    fun testTaggedStringCustomFunctionTypeConstructorAndPostfixChain() {
        configure(
            """
            struct Point { x: u64 }
            struct Query { rows: Vec<u64>, limit: u64 }
            fn sql(s: str) -> Query { Query { rows: [], limit: 0 } }
            fn Query.query_opt<T>(q: Query) -> Option<T> { Option.None }
            fn f(id: u64, p: Point) -> u64 {
                let q = sql"SELECT ${'$'}id"
                let n = q.rows.len()
                let sqlRows = sql"SELECT ${'$'}{p.x}".rows.len()
                let opt = sql"SELECT ${'$'}id".query_opt<u64>()
                let v = sql"SELECT ${'$'}id".query_opt<u64>()?
                let direct = Query"raw"
                n + sqlRows + v
            }
            """.trimIndent(),
        )
        assertBindingType("q", "Query")
        assertBindingType("n", "u64")
        assertBindingType("sqlRows", "u64")
        assertBindingType("opt", "Option<u64>")
        assertBindingType("v", "u64")
        assertBindingType("direct", "Query")

        // Postfix member navigation and companion call chains.
        assertFieldAt(offsetOf("q.rows") + 2, "Query", "rows")
        assertFieldAt(offsetOf("sql\"SELECT ${'$'}{p.x}\".rows") + "sql\"SELECT ${'$'}{p.x}\".".length, "Query", "rows")
        assertResolvesTo(
            offsetOf("let opt = sql\"SELECT ${'$'}id\".query_opt") + "let opt = sql\"SELECT ${'$'}id\".".length,
            namedElements().single { it.kind === T.FN_DECL && it.name == "query_opt" },
            "query_opt companion target",
        )

        // Tag references and hole expressions keep their references/expected types.
        assertResolvesTo(offsetOf("let q = sql") + "let q = ".length, namedElements().single { it.kind === T.FN_DECL && it.name == "sql" }, "sql tag")
        assertResolvesTo(offsetOf("let direct = Query") + "let direct = ".length, namedElements().single { it.kind === T.STRUCT_DECL && it.name == "Query" }, "type tag")
        val idParam = namedElements().single { it.kind === T.PARAM && it.name == "id" }
        assertResolvesTo(offsetOf("sql\"SELECT ${'$'}id\"") + "sql\"SELECT ${'$'}".length, idParam, "tagged string hole id")
        assertFieldAt(offsetOf("SELECT ${'$'}{p.x}") + "SELECT ${'$'}{p.".length, "Point", "x")
        assertNoErrors(myFixture.file)
    }

    fun testTaggedStringDottedStandardBuilderWithDeclarations() {
        val shFile = myFixture.addFileToProject(
            "std/sys/sh.blood",
            """
            namespace std.sys
            pub struct Sh { cmd: str }
            pub fn ShBuilder(s: str) -> Sh { Sh { cmd: s } }
            """.trimIndent(),
        )
        configure(
            """
            fn f(x: u64) -> u64 {
                let b = std.sys.ShBuilder"echo ${'$'}x"
                let b2 = std.sys.ShBuilder"echo ${'$'}x"?
                let n = b.cmd.len()
                n
            }
            """.trimIndent(),
        )
        assertBindingType("b", "Sh")
        assertBindingType("b2", "Sh")
        assertBindingType("n", "u64")
        assertResolvesTo(
            offsetOf("std.sys.ShBuilder") + "std.sys.".length,
            namedElements(shFile).single { it.kind === T.FN_DECL && it.name == "ShBuilder" },
            "ShBuilder tag target",
        )
        assertResolvesTo(
            offsetOf("b.cmd") + 2,
            fieldNamed("Sh", "cmd", shFile),
            "Sh.cmd member target",
        )
        val xParam = namedElements().single { it.kind === T.PARAM && it.name == "x" }
        assertResolvesTo(offsetOf("ShBuilder\"echo ${'$'}x\"") + "ShBuilder\"echo ${'$'}".length, xParam, "ShBuilder hole x")
    }

    fun testUnknownExternalTaggedStringsStayUnknown() {
        configure(
            """
            fn f() -> u64 {
                let a = unknown_tag"payload"
                let b = std.sys.Unknown"payload".run()
                0
            }
            """.trimIndent(),
        )
        assertEquals("Unknown external tag binders must not infer str/Unknown", null, bindingType("a"))
        assertEquals("Unknown external tag postfix chains must stay unknown", null, bindingType("b"))
        assertNull(resolveAt(offsetOf("let a = unknown_tag") + "let a = ".length))
        assertNull(resolveAt(offsetOf("Unknown\"payload\".run") + "Unknown\"payload\".".length))
        assertNull(inferredTypeAt(offsetOf("let a = unknown_tag") + "let a = ".length))
    }

    // ------------------------------------------------------------------
    // TYPE_APPLICATION_EXPR qualifiers and generics
    // ------------------------------------------------------------------

    fun testTypeApplicationOptionVecAndGenericSubstitutions() {
        configure(
            """
            struct Point { x: u64 }
            struct Basket<T> { item: T }
            fn Basket.new<T>(item: T) -> Basket<T> { Basket { item: item } }
            fn id<T>(x: T) -> T { x }
            fn f<T>(p: Point, xs: Vec<T>) -> u64 {
                let none = Option<bool>.None
                let some = Option<bool>.Some(true)
                let someFlag = some.unwrap_or(false)
                let isSome = none.is_some()
                let v = Vec<Point>.new()
                let first = v.get(0)
                let vx = first.x
                let vt = Vec<T>.new()
                let idp = id<Point>(p)
                let idv = id<Vec<Point>>(v)
                let basket = Basket<Point>.new(p)
                let item = basket.item
                item.x
            }
            """.trimIndent(),
        )
        assertBindingType("none", "Option<bool>")
        assertBindingType("some", "Option<bool>")
        assertBindingType("someFlag", "bool")
        assertBindingType("isSome", "bool")
        assertBindingType("v", "Vec<Point>")
        assertBindingType("first", "Point")
        assertBindingType("vx", "u64")
        assertBindingType("vt", "Vec<T>")
        assertBindingType("idp", "Point")
        assertBindingType("idv", "Vec<Point>")
        assertBindingType("basket", "Basket<Point>")
        assertBindingType("item", "Point")

        assertFieldAt(offsetOf("first.x") + 6, "Point", "x")
        assertFieldAt(offsetOf("item.x") + 5, "Point", "x")
        assertFieldAt(offsetOf("basket.item") + "basket.".length, "Basket", "item")
        assertResolvesTo(
            offsetOf("Basket<Point>.new") + "Basket<Point>.".length,
            namedElements().single { it.kind === T.FN_DECL && it.name == "new" },
            "generic companion new target",
        )
    }

    // ------------------------------------------------------------------
    // Generic LBRACE constructs and label rename
    // ------------------------------------------------------------------

    fun testGenericStructLiteralFieldTypesAndLabelResolution() {
        configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            fn f(p: Point) -> u64 {
                let b = Box<Point> { value: p }
                let v = b.value
                v.x
            }
            """.trimIndent(),
        )
        assertBindingType("b", "Box<Point>")
        assertBindingType("v", "Point")
        assertFieldAt(offsetOf("b.value") + 2, "Box", "value")
        assertFieldAt(offsetOf("v.x") + 2, "Point", "x")
        assertFieldLabelResolvesAt(
            offsetOf("Box<Point> { value") + "Box<Point> { ".length,
            fieldNamed("Box", "value"),
            "generic struct literal label",
        )
        val platformRef = ReadAction.compute<com.intellij.psi.PsiReference?, RuntimeException> {
            myFixture.file.findReferenceAt(offsetOf("Box<Point> { value") + "Box<Point> { ".length)
        }
        assertNotNull("Generic struct literal label should expose a platform reference", platformRef)
        val target = ReadAction.compute<PsiElement?, RuntimeException> { platformRef!!.resolve() }
        assertTrue(
            "Platform label reference should resolve to Box.value",
            PsiManager.getInstance(project).areElementsEquivalent(target, fieldNamed("Box", "value")),
        )
    }

    fun testGenericStructLiteralFieldLabelRenameUpdatesLabelAndMemberAccess() {
        configure(
            """
            struct Point { x: u64 }
            struct Box<T> { value: T }
            fn f(p: Point) -> u64 {
                let b = Box<Point> { value: p }
                b.value.x
            }
            """.trimIndent(),
        )
        val field = fieldNamed("Box", "value")
        myFixture.renameElement(field, "payload")
        myFixture.checkResult(
            """
            struct Point { x: u64 }
            struct Box<T> { payload: T }
            fn f(p: Point) -> u64 {
                let b = Box<Point> { payload: p }
                b.payload.x
            }
            """.trimIndent(),
        )
    }

    // ------------------------------------------------------------------
    // Newline shorthand struct fields / synthetic COMMA
    // ------------------------------------------------------------------

    fun testNewlineShorthandStructFieldsWithSyntheticComma() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(x: u64) -> u64 {
                let p = Point { x
                    y: 2 }
                let a = p.x
                let b = p.y
                a + b
            }
            """.trimIndent(),
        )
        assertBindingType("p", "Point")
        assertBindingType("a", "u64")
        assertBindingType("b", "u64")
        assertFieldAt(offsetOf("p.x") + 2, "Point", "x")
        assertFieldAt(offsetOf("p.y") + 2, "Point", "y")
        val shorthandX = offsetOf("let p = Point { x") + "let p = Point { ".length
        assertFieldLabelResolvesAt(shorthandX, fieldNamed("Point", "x"), "newline shorthand field x")
        val explicitY = offsetOf("y: 2 }") + 0
        assertFieldLabelResolvesAt(explicitY, fieldNamed("Point", "y"), "explicit field y after synthetic comma")
        val xParam = namedElements().single { it.kind === T.PARAM && it.name == "x" }
        assertResolvesTo(shorthandX, xParam, "shorthand x value reference")
    }
}
