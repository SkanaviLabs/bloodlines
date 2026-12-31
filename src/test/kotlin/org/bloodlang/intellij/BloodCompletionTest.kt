// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.testFramework.DumbModeTestUtils
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/** Completion positions, visibility and inserted text. */
class BloodCompletionTest : BloodLightTestCase() {

    /** Lookup strings offered at `<caret>`; a single match is inserted by the platform and reported from the text. */
    private fun complete(code: String): List<String> {
        configure(code)
        myFixture.completeBasic()
        return myFixture.lookupElementStrings ?: error("Completion inserted a single item: ${myFixture.editor.document.text}")
    }

    /** Completes [code], picks [item] when a list is shown, and compares the text with the caret. */
    private fun assertInserted(code: String, item: String, expected: String) {
        configure(code)
        val elements = myFixture.completeBasic()
        if (elements != null) {
            val element = elements.firstOrNull { it.lookupString == item }
                ?: error("No '$item' in ${elements.map { it.lookupString }}")
            myFixture.lookup.currentItem = element
            myFixture.finishLookup('\n')
        }
        myFixture.checkResult(expected)
    }

    private fun assertOffers(offered: List<String>, vararg names: String) {
        for (name in names) assertTrue("Expected '$name' in $offered", name in offered)
    }

    private fun assertOmits(offered: List<String>, vararg names: String) {
        for (name in names) assertFalse("Unexpected '$name' in $offered", name in offered)
    }

    // --- names in scope ---------------------------------------------------

    fun testLocalsRespectLexicalScope() {
        val offered = complete(
            """
            fn f(param: u64) {
                let before = 1
                if param > 0 { let nested = 2 }
                <caret>
                let after = 3
            }
            fn g(other: u64) {}
            """.trimIndent(),
        )
        assertOffers(offered, "param", "before", "f", "g")
        assertOmits(offered, "nested", "after", "other")
    }

    fun testNamespaceDeclarationsAcrossFiles() {
        myFixture.addFileToProject("other.blood", "namespace shop\npub fn sibling() {}\nnamespace else_where\npub fn far() {}\n")
        val offered = complete("namespace shop\npub struct Line { qty: u64 }\nfn Line.total(l: Line) {}\nfn f() {\n    <caret>\n}\n")
        assertOffers(offered, "sibling", "Line", "else_where")
        assertOmits(offered, "far", "total")
    }

    fun testQualifiedNamespacePath() {
        myFixture.addFileToProject(
            "cart.blood",
            "namespace shop.cart\npub struct Line { qty: u64 }\npriv fn hidden() {}\nnamespace shop\npub fn open() {}\n",
        )
        assertOffers(complete("fn f() {\n    shop.<caret>\n}\n"), "cart", "open")
        myFixture.addFileToProject("more.blood", "namespace shop.cart\npub fn make() {}\n")
        val inCart = complete("fn f() {\n    shop.cart.<caret>\n}\n")
        assertOffers(inCart, "Line", "make")
        assertOmits(inCart, "hidden", "open")
    }

    fun testFunctionInsertsParentheses() {
        assertInserted("fn compute(n: u64) {}\nfn f() {\n    comp<caret>\n}\n", "compute", "fn compute(n: u64) {}\nfn f() {\n    compute(<caret>)\n}\n")
        assertInserted("fn compute() {}\nfn f() {\n    comp<caret>\n}\n", "compute", "fn compute() {}\nfn f() {\n    compute()<caret>\n}\n")
    }

    fun testRawIdentifierKeepsItsPrefix() {
        assertOffers(complete("fn f(r#match: u64, other: u64) {\n    <caret>\n}\n"), "r#match")
    }

    // --- members ----------------------------------------------------------

    private val point = """
        struct Point { x: u64, y: u64 }
        trait Scaled { fn scale(p: Self, by: u64) -> Self; }
        impl Scaled for Point { fn scale(p: Point, by: u64) -> Point { p } }
        fn Point.norm(p: Point) -> u64 { p.x }
        fn Point.origin() -> Point { Point { x: 0, y: 0 } }
        fn Other.thing(p: u64) {}
    """.trimIndent()

    fun testValueMembers() {
        val offered = complete("$point\nfn f(p: Point) {\n    p.<caret>\n}\n")
        assertOffers(offered, "x", "y", "scale", "norm", "clone")
        assertOmits(offered, "thing", "f", "p", "if", "u64")
    }

    fun testMembersAfterACallToASameFileOperation() {
        val offered = complete("$point\nfn f(p: Point) {\n    p.scale(2).<caret>\n}\n")
        assertOffers(offered, "x", "norm")
    }

    fun testMembersWithTypedPrefixAndFollowingStatement() {
        val offered = complete("struct P { alpha: u64, album: u64 }\nfn f(p: P) {\n    let a = p.al<caret>\n    let b = 1\n}\n")
        assertEquals(setOf("alpha", "album"), offered.toSet())
    }

    fun testTypeQualifierMembers() {
        val offered = complete("$point\nfn f() {\n    Point.<caret>\n}\n")
        assertOffers(offered, "norm", "origin")
        assertOmits(offered, "x", "scale")
        assertEquals(
            setOf("Open", "Closed"),
            complete("enum Door { Open, Closed }\nfn f() {\n    Door.<caret>\n}\n").toSet(),
        )
    }

    fun testLayerStateIsOfferedWhereItIsVisible() {
        fun layer(step: String, operation: String) =
            complete("service S { fn a() -> u64 }\nlayer L: S {\n let first: u64 = 1\n $step\n fn a() -> u64 { $operation }\n let last: u64 = 2\n}\n")
        assertOffers(layer("", "<caret>"), "first", "last")
        val step = layer("defer close(<caret>)", "1")
        assertOffers(step, "first")
        assertOmits(step, "last")
    }

    fun testBuiltinMembersResolve() {
        assertOffers(complete("fn f(xs: Vec<u64>) {\n    xs.<caret>\n}\n"), "len", "push", "get_view", "sorted_by_key")
        val option = complete("fn f(x: Option<u64>) {\n    x.<caret>\n}\n")
        assertOffers(option, "is_some", "cloned", "view_of")
        assertOmits(option, "push")
        assertOffers(complete("fn f(b: Box<u64>) {\n    b.<caret>\n}\n"), "view", "into_inner")
        assertOffers(complete("fn f() {\n    let v: Vec<u64> = Vec.<caret>\n}\n"), "new", "with_capacity")
    }

    fun testReceiverIsNotCountedAsAWrittenArgument() {
        assertInserted("$point\nfn f(p: Point) {\n    p.nor<caret>\n}\n", "norm", "$point\nfn f(p: Point) {\n    p.norm()<caret>\n}\n")
    }

    fun testPrivateCompanionOfAnotherFileIsNotOffered() {
        myFixture.addFileToProject("box.blood", "pub struct Box2 { v: u64 }\npriv fn Box2.secret(b: Box2) {}\npub fn Box2.open(b: Box2) {}\n")
        val offered = complete("fn f(b: Box2) {\n    b.<caret>\n}\n")
        assertOffers(offered, "v", "open")
        assertOmits(offered, "secret")
    }

    // --- leading-dot variants ---------------------------------------------

    private val status = "enum Status { Open, Paid { at: u64 }, Moved { from: u64, to: u64 }, Pair(u64, u64) }"

    fun testLeadingDotVariantsFromExpectedType() {
        val all = setOf("Open", "Paid", "Moved", "Pair")
        assertEquals(all, complete("$status\nfn f() {\n    let s: Status = .<caret>\n}\n").toSet())
        assertEquals(all, complete("$status\nfn f(s: Status) {\n    match s { .<caret> }\n}\n").toSet())
        assertEquals(all, complete("$status\nfn g(s: Status) {}\nfn f() {\n    g(.<caret>)\n}\n").toSet())
    }

    fun testPreludeVariants() {
        assertEquals(setOf("Some", "None"), complete("fn f() {\n    let s: Option<u64> = .<caret>\n}\n").toSet())
    }

    fun testLeadingDotWithoutExpectedTypeOffersNothing() {
        configure("$status\nfn f() {\n    .<caret>\n}\n")
        assertEmpty(myFixture.completeBasic())
    }

    fun testVariantPayloadInsertion() {
        fun check(prefix: String, item: String, inserted: String) = assertInserted(
            "$status\nfn f() {\n    let s: Status = .$prefix<caret>\n}\n",
            item,
            "$status\nfn f() {\n    let s: Status = .$inserted\n}\n",
        )
        check("Op", "Open", "Open<caret>")
        check("Pai", "Pair", "Pair(<caret>)")
        // A single named field is written positionally, several keep their braces.
        check("Pai", "Paid", "Paid(<caret>)")
        check("Mo", "Moved", "Moved { <caret> }")
    }

    // --- field labels -----------------------------------------------------

    fun testStructLiteralLabels() {
        assertEquals(setOf("x", "y"), complete("$point\nfn f() {\n    Point { <caret> }\n}\n").toSet())
        assertInserted(
            "$point\nfn f() {\n    Point { x: 1, <caret> }\n}\n",
            "y",
            "$point\nfn f() {\n    Point { x: 1, y: <caret> }\n}\n",
        )
    }

    fun testAliasOfAStruct() {
        val alias = "struct P { ab: u64, ac: u64 }\nfn P.go(p: P) {}\ntype Q = P\n"
        assertEquals(setOf("ab", "ac"), complete("${alias}fn f() {\n    Q { <caret> }\n}\n").toSet())
        assertOffers(complete("${alias}fn f(q: Q) {\n    q.<caret>\n}\n"), "ab", "ac", "go")
    }

    fun testFieldValueIsAnExpression() {
        val offered = complete("$point\nfn f(input: u64) {\n    Point { x: <caret> }\n}\n")
        assertOffers(offered, "input")
        assertOmits(offered, "y")
    }

    fun testPatternFieldLabels() {
        val offered = complete("$status\nfn f(s: Status) -> u64 {\n    match s { .Moved { <caret> } => 1, _ => 0 }\n}\n")
        assertEquals(setOf("from", "to"), offered.toSet())
        val arm = "$status\nfn f(s: Status) -> u64 {\n    match s { .Moved { from, %s, .. } => 1, _ => 0 }\n}\n"
        assertInserted(arm.format("t<caret>"), "to", arm.format("to<caret>"))
        val let = complete("$point\nfn f(p: Point) {\n    let Point { <caret> } = p\n}\n")
        assertEquals(setOf("x", "y"), let.toSet())
    }

    // --- types ------------------------------------------------------------

    fun testTypePositions() {
        for (code in listOf(
            "$point\nfn f<T>(p: <caret>) {}\n",
            "$point\nfn f<T>() -> <caret> {}\n",
            "$point\nfn f<T>() {\n    let p: <caret> = 1\n}\n",
        )) {
            val offered = complete(code)
            assertOffers(offered, "Point", "T", "u64", "Vec", "view")
            assertOmits(offered, "f", "if", "p", "let")
        }
    }

    // --- keywords ---------------------------------------------------------

    fun testTopLevelKeywords() {
        val offered = complete("<caret>\nfn g() {}\n")
        assertOffers(offered, "namespace", "pub", "fn", "struct", "test", "impl")
        assertOmits(offered, "let", "if", "g", "return")
        assertOmits(complete("pub <caret>\n"), "pub", "namespace", "test")
        assertEquals(setOf("struct", "enum"), complete("linear <caret>\n").toSet())
    }

    fun testStatementAndExpressionKeywords() {
        val statement = complete("fn f() {\n    <caret>\n}\n")
        assertOffers(statement, "let", "if", "match", "assert", "defer", "return")
        assertOmits(statement, "struct", "break", "needs", "self")
        val value = complete("fn f() {\n    let a = <caret>\n}\n")
        assertOffers(value, "if", "match", "try")
        assertOmits(value, "let", "assert")
        assertOffers(complete("fn f() {\n    while true {\n        <caret>\n    }\n}\n"), "break", "continue")
    }

    fun testSignatureKeywords() {
        assertEquals(setOf("needs", "fails", "requires", "ensures"), complete("fn f() -> u64 <caret> { 1 }\n").toSet())
        assertEquals(setOf("needs", "fails", "requires", "ensures"), complete("fn f() <caret> { 1 }\n").toSet())
        assertOffers(complete("struct Oops {}\nfn f() fails { <caret> } { 1 }\n"), "Oops")
    }

    fun testMemberKeywords() {
        val inTrait = complete("trait T {\n    <caret>\n}\n")
        assertOffers(inTrait, "fn", "pub")
        assertOmits(inTrait, "let", "struct")
        val inLayer = complete("layer S.L: S {\n    <caret>\n}\n")
        assertOffers(inLayer, "fn", "let", "defer")
        assertOmits(inLayer, "pub", "priv")
        assertEquals(setOf("fn"), complete("impl T for P {\n    <caret>\n}\n").toSet())
        assertEquals(setOf("pub", "priv"), complete("struct P {\n    p<caret>\n}\n").toSet())
        assertEquals(setOf("mut", "move"), complete("fn f(m<caret>) {}\n").toSet())
    }

    fun testInfixKeywords() {
        assertEquals(setOf("is", "catch"), complete("fn f(x: u64) {\n    x <caret>\n}\n").toSet())
        assertOffers(complete("fn f(x: bool) {\n    if x { 1 } <caret>\n}\n"), "else")
        assertInserted("fn f(xs: Vec<u64>) {\n    for x <caret> xs {}\n}\n", "in", "fn f(xs: Vec<u64>) {\n    for x in <caret>xs {}\n}\n")
    }

    // --- strings, comments, new names --------------------------------------

    fun testInterpolationHoles() {
        val braced = complete("fn helper() {}\nfn f(count: u64) {\n    \"\${<caret>}\"\n}\n")
        assertOffers(braced, "count", "helper")
        val short = complete("const LIMIT: u64 = 1\nfn helper() {}\nfn f(count: u64) {\n    \"$<caret>\"\n}\n")
        assertOffers(short, "count", "LIMIT")
        // `$name` takes a plain name, so a call or keyword would become text.
        assertOmits(short, "helper", "if")
    }

    fun testNoDeclarationsInTextCommentsOrDeclaredNames() {
        // The platform may still offer plain words in text and comments, but never declarations.
        for (code in listOf(
            "fn f(count: u64, cost: u64) {\n    \"co<caret>\"\n}\n",
            "fn f(count: u64, cost: u64) {\n    // co<caret>\n}\n",
            "struct count {}\nstruct cost {}\nfn co<caret>() {}\n",
            "fn f(count: u64, cost: u64) {\n    let co<caret> = 1\n}\n",
        )) {
            configure(code)
            val declarations = myFixture.completeBasic().orEmpty().filter { it.psiElement is BloodNamedElementImpl }
            assertEmpty(code, declarations)
        }
    }

    // --- dumb mode --------------------------------------------------------

    fun testCompletionWorksInDumbMode() {
        myFixture.addFileToProject("other.blood", "pub fn sibling() {}\n")
        configure("$point\nfn f(p: Point) {\n    p.<caret>\n}\n")
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertOffers(myFixture.completeBasic().map { it.lookupString }, "x", "scale", "norm")
        }
        configure("fn f() {\n    <caret>\n}\n")
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertOffers(myFixture.completeBasic().map { it.lookupString }, "sibling", "let")
        }
    }
}
