// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T

/**
 * Agreement with the parser of the supported Blood release. `blood check` accepts the syntax
 * of every sample in [ACCEPTED] and refuses every one in [REFUSED];
 * [BloodCompilerAgreementTest] confirms that with the compiler.
 */
class BloodParserGrammarTest : BloodLightTestCase() {

    private fun nodes(type: IElementType): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(myFixture.file, PsiElement::class.java).filter { it.node.elementType === type }

    private fun errorCount(): Int = PsiTreeUtil.findChildrenOfType(myFixture.file, PsiErrorElement::class.java).size

    fun testAcceptedSamplesHaveNoErrors() {
        for (sample in ACCEPTED + ACCEPTED_DECLARATIONS) {
            val code = sample.trimIndent()
            val file = configure(code)
            val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
            assertNull("`${error?.errorDescription}` at ${error?.textRange} in\n$code", error)
        }
    }

    fun testRefusedSamplesReportErrorsAndKeepLaterDeclarations() {
        for (sample in REFUSED + REFUSED_DECLARATIONS) {
            val code = sample.trimIndent()
            val file = configure("$code\nfn after() -> u64 { 1 }")
            assertTrue("No error in\n$code", errorCount() > 0)
            val after = namedElements(file).singleOrNull { it.name == "after" && it.kind === T.FN_DECL }
            assertNotNull("`after` is lost behind\n$code", after)
            assertNull("The error spills over from\n$code", PsiTreeUtil.findChildOfType(after, PsiErrorElement::class.java))
        }
    }

    fun testUnclosedTypeArgumentsAndAttributesEndWithTheirDeclaration() {
        val file = configure(
            """
            struct A { x: Vec<u8, y: u64 }
            fn b(x: Map<str, u64) -> u64 { 1 }
            @derive(Copy
            struct C { x: u64 }
            fn d() -> u64 { f(1, 2
            }
            fn e() {}
            """.trimIndent(),
        )
        assertEquals(listOf("A", "b", "C", "d", "e"), namedElements(file).filter { it.isTopLevelKind }.map { it.name })
        assertEquals(4, errorCount())
    }

    fun testBodilessOperationsAfterGenericReturnTypesAreKept() {
        val file = configure(
            """
            service S {
                fn a() -> Vec<u64>
                @inline
                fn b() -> Option<Vec<u8>>
                fn c()
            }
            """.trimIndent(),
        )
        assertNoErrors(file)
        val operations = namedElements(file).filter { it.kind === T.OP_DECL }
        assertEquals(listOf("a", "b", "c"), operations.map { it.name })
        assertEquals("fn a() -> Vec<u64>", operations.first().text)
    }

    fun testManifestIsOneConstructedValue() {
        assertNoErrors(configure("// note\nPackage { name: \"a\", caps: [.Fs] }\n"))
        assertEquals(1, nodes(T.CONSTRUCT_EXPR).size)
        configure("Package { name: \"a\" }\nfn f() {}")
        assertEquals(1, errorCount())
    }

    fun testLayerStateAndCleanupAreMembers() {
        val file = configure(
            """
            layer L: S {
                let n: u64 = 1
                defer close(n)
                fn a() -> u64 { n }
            }
            """.trimIndent(),
        )
        assertNoErrors(file)
        assertEquals(T.LAYER_DECL, nodes(T.LET_DECL).single().parent.node.elementType)
        assertEquals(T.LAYER_DECL, nodes(T.DEFER_EXPR).single().parent.node.elementType)
    }

    fun testStatementsOfABraceClosureAreItsChildren() {
        assertNoErrors(configure("fn f(xs: Vec<u64>) { xs.map { x =>\n let y = x\n y } }"))
        val closure = nodes(T.CLOSURE).single()
        assertEquals(closure, nodes(T.LET_DECL).single().parent)
        val use = references().last { it.text == "y" }
        assertNotNull("The closure's `let` is visible in the closure", resolveAt(use.textOffset))
    }

    fun testCatchArmPassesErrorsOnWithAPlainQuestionMark() {
        assertNoErrors(configure("fn f() -> u64 { g() catch { E {} => 0, _ => ? } }"))
        val arm = nodes(T.CATCH_ARM).last()
        assertEquals("_ => ?", arm.text)
        assertEquals(T.QUESTION, arm.lastChild.node.elementType)
        configure("fn f() -> u64 { g() catch { e => ? } }")
        assertEquals(1, errorCount())
    }

    fun testConstantWithoutATypeKeepsItsInitializer() {
        assertErrors(configure("const A = 1 + 2\nfn f() {}"), "expected `:`")
        assertEquals("1 + 2", nodes(T.BINARY_EXPR).single().text)
    }

    fun testLeadingDotVariantInBlockIsNoStructLiteral() {
        assertNoErrors(configure("fn f(x: u64) -> C { match x { 0 => { .Green }, _ => .Red } }"))
        assertTrue(nodes(T.STRUCT_LITERAL).isEmpty())
        assertTrue(nodes(T.BLOCK).any { it.text == "{ .Green }" })
    }

    fun testClosingAnglesAreSplitInTypesAndJoinedInExpressions() {
        assertNoErrors(configure("fn f(x: Vec<Vec<u8>>, a: u64) {\n let b: Vec<u8>= x\n a >>= 1\n let c = a >> 2 >= 3\n}"))
        assertEquals(listOf(">>"), nodes(T.SHR).map { it.text })
        assertEquals(listOf(">="), nodes(T.GE).map { it.text })
        assertEquals(listOf(">>="), nodes(T.SHR_EQ).map { it.text })
        assertEquals(3, nodes(T.GT).size)
    }

    fun testLongChainsParseWithoutADepthLimit() {
        assertNoErrors(configure("fn f() -> u64 { " + "a ?? ".repeat(3_000) + "1 }"))
        assertNoErrors(configure("fn f() -> u64 { " + "a + ".repeat(5_000) + "1 }"))
        assertNoErrors(configure("fn f() -> u64 { " + "if a { 1 } else ".repeat(3_000) + "{ 2 } }"))
    }

    fun testBraceAfterATestedVariantIsItsBodyBeforeABlockOnTheNextLine() {
        assertNoErrors(configure("fn f(m: Mode) {\n if m is .Idle { step() }\n { stop() }\n}"))
        assertEquals(listOf("m is .Idle"), nodes(T.IS_EXPR).map { it.text })
        assertEquals("if m is .Idle { step() }", nodes(T.IF_EXPR).single().text)
        assertNoErrors(configure("fn f(m: Mode) {\n if m is .Idle {}\n { stop() }\n}"))
        assertEquals("if m is .Idle {}", nodes(T.IF_EXPR).single().text)
        assertNoErrors(configure("fn f(m: Mode) {\n if m is .Paid { at }\n { stop(at) }\n}"))
        assertEquals(listOf("m is .Paid { at }"), nodes(T.IS_EXPR).map { it.text })
    }

    fun testBracesOfAlternativesInAConditionHoldTheirFields() {
        for (header in listOf("if", "while")) {
            assertNoErrors(configure("fn f(w: W) { $header w is .Create { id } | .Copy { id } { use(id) } }"))
            assertEquals(listOf("w is .Create { id } | .Copy { id }"), nodes(T.IS_EXPR).map { it.text })
            assertEquals(2, nodes(T.BINDER).count { it.text == "id" })
        }
    }

    fun testBracesWithAFieldMarkerBelongToTheTestedPattern() {
        for (header in listOf("if", "while")) {
            for (after in listOf("== true", "!= false", "is true", "< true")) {
                assertNoErrors(configure("fn f(d: Door) { $header d is .Open { since: s } $after { use(s) } }"))
                assertTrue(nodes(T.IS_EXPR).any { it.text == "d is .Open { since: s }" })
                assertEquals(listOf("s"), nodes(T.BINDER).map { it.text })
            }
        }
        assertNoErrors(configure("fn f(d: Door, x: ()) -> bool { if d is .Open { x } == () }"))
        assertEquals(listOf("d is .Open"), nodes(T.IS_EXPR).map { it.text })
    }

    fun testDefaultValuesOfServiceOperationsAreParsed() {
        assertNoErrors(configure("const N: u64 = 1\nservice S { fn a(x: u64 = N, y: u64 = 2) -> u64 }"))
        assertEquals(1, nodes(T.OP_DECL).size)
        assertEquals(T.CONST_DECL, resolveAt(myFixture.file.text.indexOf("N, y"))?.node?.elementType)
    }

    fun testNamesBetweenAlternativesOfALetAreVariants() {
        assertNoErrors(configure("fn f(x: O) -> u64 { let None | Some(_) = x else { return 0 }\n let .Got(n) | .Kept(n) = x\n n }"))
        assertEquals(listOf("n", "n"), nodes(T.BINDER).map { it.text })
        assertTrue(references().map { it.text }.containsAll(listOf("None", "Some")))
    }

    fun testTryAndProvideWithoutAnOperandNameValues() {
        val code = "fn f(try: u64, provide: bool) -> u64 { if provide { try + 1 } else { g(try) } }"
        assertNoErrors(configure(code))
        assertTrue(nodes(T.TRY_EXPR).isEmpty() && nodes(T.PROVIDE_EXPR).isEmpty())
        for (use in listOf("provide {", "try + 1", "try) }")) {
            val target = resolveAt(code.indexOf(use))
            assertEquals("Target of `$use`", T.PARAM, target?.node?.elementType)
        }
        assertNoErrors(configure("fn f() -> u64 { if provide { L } { ok() } { 1 } else { 2 } }"))
        assertEquals("provide { L } { ok() }", nodes(T.PROVIDE_EXPR).single().text)
    }

    fun testLineLeadingCallOfIsEndsTheStatementBeforeIt() {
        assertNoErrors(configure("fn f(a: u64) {\n let b = a + 1\n is(b, 2)\n}"))
        assertTrue(nodes(T.IS_EXPR).isEmpty())
        assertEquals("is(b, 2)", nodes(T.CALL_EXPR).single().text)
        assertNoErrors(configure("fn f(a: P) -> bool {\n a\n  is (1, 2)\n}"))
        assertEquals(1, nodes(T.IS_EXPR).size)
    }

    fun testLineLeadingLabelNamedIsEndsTheValueBeforeIt() {
        assertNoErrors(configure("fn f(x: u64) -> S {\n S {\n  a: x\n  is: 3\n }\n}"))
        assertTrue(nodes(T.IS_EXPR).isEmpty())
    }

    fun testComprehensionMovesItsSource() {
        assertNoErrors(configure("fn f(xs: Vec<u64>) { [x for x in move xs] }"))
        assertTrue(nodes(T.MOVE_EXPR).isEmpty())
        val source = references().last()
        assertEquals("xs", source.text)
        assertEquals(T.PARAM, resolveAt(source.textOffset)?.node?.elementType)
    }

    fun testShorthandPatternFieldNeverNamesAConstant() {
        val code = "const LIMIT: u64 = 3\nstruct P { LIMIT: u64 }\n" +
            "fn f(p: P) -> u64 { match p { P { LIMIT } => LIMIT + 1 } }\n" +
            "fn g(p: P) -> bool { p is P { LIMIT: LIMIT } }"
        assertNoErrors(configure(code))
        assertEquals(listOf("LIMIT"), nodes(T.BINDER).map { it.text })
        assertEquals(T.BINDER, resolveAt(code.indexOf("LIMIT + 1"))?.node?.elementType)
        assertEquals(T.CONST_DECL, resolveAt(code.lastIndexOf("LIMIT"))?.node?.elementType)
    }

    fun testContextualWordsTagStrings() {
        assertNoErrors(configure("fn f() { g(from\"a\", sql.where\"b\", view\"c\") }"))
        assertEquals(listOf("from\"a\"", "sql.where\"b\"", "view\"c\""), nodes(T.TAGGED_STRING_EXPR).map { it.text })
        assertErrors(configure("fn f() { g(view \"c\") }"), "`view` is not a call-argument modifier")
    }

    fun testDeepNestingIsBoundedInTypesAndPatterns() {
        val deep = 10_000
        for (code in listOf(
            "fn f(x: ${"(".repeat(deep)}u8${")".repeat(deep)}) {}",
            "fn f(x: ${"Vec<".repeat(deep)}u8${">".repeat(deep)}) {}",
            "fn f() { match x { ${"(".repeat(deep)}a${")".repeat(deep)} => 1 } }",
            "fn f() { match x { ${"-".repeat(deep)}1 => 1 } }",
            "fn f() { ${"{ ".repeat(deep)}${"} ".repeat(deep)} }",
        )) {
            configure("$code\nfn after() {}")
            assertTrue(errorCount() > 0)
        }
    }

    /** Headers used to be scanned to their closing brace again for every token of every enclosing body. */
    fun testNestedBodiesParseInLinearTime() {
        val body = "if a { let b = P { c: g(d) }\n".repeat(20) + "h(a, b)\n".repeat(20_000) + "}\n".repeat(20)
        val start = System.nanoTime()
        assertNoErrors(configure("fn f() {\n$body}"))
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue("Took $seconds s", seconds < 20)
    }

    internal companion object {
        const val D = '$'

        val ACCEPTED = listOf(
        """
        struct P { x: u64 }
        fn f(p: P) -> u64 { if !(p is P { x }) { 1 } else { 2 } }
        """,
        """
        struct S { pub type: str, pub: u64, view: u64
         default: bool }
        """,
        """
        enum P { Paid { at: u64 }, B }
        fn f(p: P) -> u64 { if (p is .Paid { at }) && at > 1 { at } else { 2 } }
        """,
        """
        fn f(all: Vec<u64>) -> u64 { let n: u64 = 0
         for x: u64 in all { n = n + x }
         match all.len() { 0 => 1, _ => n } }
        """,
        """
        fn g() { }
        fn f() { defer { g() }
         errdefer { g() }
         defer g()
         g() }
        """,
        """
        service S { fn a() -> u64 }
        layer L: S {
          let n: u64 = 1
          let
            m: u64 = 2
          fn a() -> u64 { n + m }
        }
        """,
        """
        fn f(xs: Vec<u64>) -> Vec<u64> { xs.map { x =>
          let y = x + 1
          y * 2
        } }
        """,
        """
        struct V { view: u64 }
        fn make() -> V { V { view: 1 } }
        fn f() -> u64 { make().view }
        """,
        """
        struct E1 {}
        fn g() -> u64 fails { E1 } { fail E1 {} }
        fn h() -> u64 fails { E1 } { try { g()? }
          catch { _ => ? } }
        fn f() -> u64 { g() catch { E1 {} => 0 } }
        """,
        """
        enum C { Green, Red }
        fn f(x: u64) -> C { match x { 0 => { .Green }, _ => .Red } }
        """,
        """
        fn f() -> Vec<Vec<u8>> { let a: Vec<u8>= []
         let b: Vec<Vec<u8>>= [a]
         b }
        """,
        """
        fn f(a: u64, b: u64) -> bool { a < b || a > (b) }
        """,
        """
        fn f(a: u64, b: u64) -> u64 { a
          + b
          - 1 }
        """,
        """
        fn f(a: u64) -> u64 { a
          .to_u64() }
        """,
        """
        fn f() -> [u8; 4] { [0u8; 4] }
        """,
        """
        fn f(n: u64) -> Vec<u64> { [i * 2 for i: u64 in 0..=n if i > 1] }
        """,
        """
        fn f(x: Option<Option<u64>>) -> u64 { x ?? .None ?? 1 }
        """,
        """
        fn f(o: Option<u64>) -> u64 { let .Some(v) = o else { return 0 }
         let assert .Some(w) = o
         v + w }
        """,
        """
        fn f(x: u64) -> u64 requires x > 0 ensures { r => r > 0 } { x }
        """,
        """
        const RAW: str = r#"a "quoted"
          line"#
        fn f() -> str { RAW }
        """,
        """
        fn f(a: u64) -> bool { a is 1 | 2 == true }
        """,
        """
        @derive(Copy)
        struct A<T = u64> { t: u64 = 1 }
        """,
        """
        trait Named { fn name(x: Self) -> str }
        struct P { n: str }
        impl Named for P { fn name(x: P) -> str { x.n.clone() } }
        fn show<T: Named>(x: T) -> str { x.name() }
        """,
        """
        fn apply(f: |u64| -> u64, x: u64) -> u64 { f(x) }
        fn f() -> u64 { apply(|x: u64| -> u64 { x + 1 }, 2) + apply(x: 1) { y => y } }
        """,
        """
        fn f(fail: u64, assert: u64) -> u64 { fail + assert }
        """,
        """
        test "with ${D}{NAME} and ${D}if" { assert 1 + 1 == 2 }
        """,
        """
        type Percent = u64 where self <= 100
        """,
        """
        fn f() -> u64 { loop (i: u64 = 0, n = 1u64) { if i > 3 { break n }
         continue(i + 1, n * 2) } }
        """,
        """
        fn f(a: u64) -> str { "a ${D}{if a > 1 { "x ${D}{a}" } else { "y" }} ${D}a" }
        """,
        """
        fn f(x: u64) -> u64 { let y = if x > 1 { x } else if x == 0 { 1 } else { 2 }
         while y < 10 { y += 1 }
         y }
        """,
        """
        fn f(a: u64, b: u64) requires a > 0 requires b > 0 {}
        """,
        """
        fn f(xs: Vec<u64>, i: u64) { xs[i + 1] += 1 }
        """,
        """
        struct P { x: u64 }
        fn f(p: P) { p.x += 1
         p.x = 2 }
        """,
        """
        fn f() { scope(max_concurrency = 4u32) { () } }
        """,
        """
        struct O { gap: u64 = 0, pad: u64 = 0 }
        fn g(n: u64, o: O) -> u64 { n + o.gap + o.pad }
        fn f(o: O) -> u64 { g(1, gap: 2, ..o) + g(1, gap: 2
         ..o,
        ) }
        """,
        """
        fn g(f: (u64, u64) -> u64, h: () -> u64) -> u64 { f(1, h()) }
        fn f() -> u64 { g({ (a: u64, b: u64) -> u64 => a + b }, { => 2 }) }
        """,
        """
        enum M { Idle, Busy }
        fn g() {}
        fn f(m: M) {
          if m is .Idle {}
          { g() }
          while m is .Idle { return }
          { g() }
        }
        """,
        """
        enum M { A { x: u64 }, B }
        fn f(m: M) -> u64 {
          if m is .A { x }
          { x } else { 0 }
        }
        """,
        """
        enum W { Create { id: u64 }, Copy { id: u64 }, Move(u64) }
        fn f(w: W) -> u64 { if w is .Create { id } | .Copy { id } && id > 0 { id } else { 0 } }
        fn g(w: W) -> u64 { match w is .Create { id } | .Move(id) { true => 1, false => 0 } }
        """,
        """
        enum E { A, B }
        fn f(x: E) {
          if x is .A {}
          |y: u64| y
        }
        """,
        """
        fn f(try: u64, provide: u64) -> u64 { try + provide * 2 }
        fn g(try: bool, provide: bool) -> u64 {
          if try
          { 1 }
          if provide { 2 } else { match provide { true => 3, false => 4 } }
        }
        """,
        """
        fn f(mut try: u64, mut fail: u64, mut assert: u64) {
          try = 1
          try += 1
          fail -= 1
          fail |= 1
          assert -= 1
        }
        """,
        """
        fn f(try: Option<u64>) -> u64 { let .Some(v) = try else { return 0 }
          match v { _ if try is .None => 1, _ => v } }
        fn g(try: Result<u64, u64>) -> u64 { let _ = try?
          0 }
        fn h(try: bool, ok: bool) -> bool requires try requires ok { try || ok }
        fn i(xs: Vec<u64>, try: u64) { for x in try..=xs[try] {}
          k(try, [try]) }
        """,
        """
        fn f() { let a = try g()
          let b = try || -> u64 1
          let c = try .Some(1)
          let d = try { g()? } catch { _ => 1 }
          fail || -> u64 1 }
        """,
        """
        fn f() -> u64 { if provide { L } { ok() } { 1 } else { 2 } }
        fn g() -> u64 { match provide { L } { ok() } { .A => 1, _ => 2 } }
        fn h() -> bool { if provide { L } { xs.any { x => x > 0 } } != true { true } else { false } }
        """,
        """
        fn f(provide: bool) { if provide { a() }
          { b() } }
        fn g(provide: u64) -> u64 { match match provide { x if x < 1 => 1, _ => 2 } { 1 => 3, _ => 4 } }
        """,
        """
        fn f() { quote { if provide { L } { ..${D}stmts; ok } { 1 } } }
        fn g() { quote { if match provide { ..${D}arms } { 1 } else { 0 } } }
        """,
        """
        fn port(text: str) -> u64 {
          parse_u64(text) ??
            parse_u64("1") ?? // the default
            8080
        }
        """,
        """
        fn f(a: Vec<u64>) {
          let n = a.len() + 2
          is(n, 3)
          if P { x: 1 } is .None {}
          is(1, 2)
        }
        fn g(x: (u64, u64)) -> bool {
          x
            is (1, 2)
        }
        """,
        """
        fn f(x: O) -> u64 { let None | Some(_) = x else { return 0 }
          let A | B: E = x else { return 0 }
          let A
            | B = x
          1 }
        """,
        """
        fn f(s: S) { let default.S { x } = s
          let scope { y } = s
          let type.A(z) = s else { return }
          let view.S { v } = s
          let buf.S { b } = s
          let default: u64 = 1
          let view = s }
        """,
        """
        fn f(a: dyn default.T, b: dyn view, c: dyn buf.T, d: dyn simd.T, e: dyn scope) {}
        fn g() { h<dyn type.T>(0)
          h<dyn view.T>(0)
          h<view dyn is.T>(0)
          h<fn(dyn is.T) -> u64>(0) }
        """,
        """
        fn f(a: buf.S, b: buf, c: buf.S<u8>, d: buf<u8>) -> buf { h<buf>(a)
          h<buf.S<u8>>(b)
          h<buf<u8>>(d) }
        """,
        """
        fn f<T: buf.T + simd.U, U: scope.T, V: ?buf.Discard, W: view.T>(x: T) {}
        """,
        """
        fn f(a: u64, x: u64, b: u64, dyn: O) -> bool { g(a < x, dyn is .None, b > (x + 1)) }
        """,
        """
        fn f(t: ((u64, u64), u64)) -> u64 { let a = t. 0.0
          let b = t. // outer
            0.0
          let c = t.
            // first
            0.1
          a + b + c + t.0.1 }
        """,
        """
        fn f(id: u64) { let a = from"users"
          let b = sql.where"id = ${D}id"
          let c = view"v"
          let d = sql.if"k"
          let e = buf"b"
          prop"p"
          g(view"v", view"w".len()) }
        """,
        """
        priv struct r#Self.Payload { pub n: u8 }
        """,
        """
        struct S {
          /// before
          @align(16)
          /// after
          pub a: u64
        }
        """,
        """
        fn f(xs: Vec<u64>) -> Vec<u64> { [x for x: u64 in move xs if x > 1] }
        fn g() -> Vec<u64> { [x for x in move 0..=10] }
        fn h(a: S) { [x for x in move move a.xs]
          [x for x in (move xs)] }
        """,
        """
        struct S { a: u64 = 1
          is: u64 = 2 }
        fn f(a: u64
          is: u64) -> S {
          f(a: 1
            is: 3)
          S {
            a: a
              is .None
            is: is
          }
        }
        """,
        """
        fn f(a: S, x: u64) {
          if a.is && P { x } is P { .. } { 1 }
          if a.is() && P { x } is P { .. } { 1 }
          if a.is { x } is a.is { .. } { 1 }
          if a.is && scope { 1 } is 1 { 2 }
          if a.is { x } else { 2 }
        }
        """,
        """
        bundle Both = {
          A.One
          B.Two // second
          C.Three, D.Four
        }
        layer Old = {
          A.One
          B.Two
        }
        """,
        """
        fn f(t: u64, v: str, p: u64, x: u64) {
          quote { match x { ${D}t.${D}v(val) => val, ${D}t.Some(a, b) => a, ${D}(t).${D}(v)(${D}p) => 0, _ => 1 } }
          quote { if x is ${D}t.${D}v(val) { val } }
          quote {
            let ok = x is ${D}t.${D}v
            (ok)
          }
        }
        """,
        """
        service S { fn r#fn() -> u64; fn clone(x: u64) -> u64 }
        fn S.total() -> u64 { 1 }
        """,
        """
        service S { fn a(x: u64 = 1, y: str = "b") -> u64; fn b(x: u64) }
        """,
        """
        layer L: S {
          let count: u64 = 0
          fn count() -> u64 { count }
        }
        """,
        """
        fn f(d: Door, mask: bool) -> u64 {
          if d is .Open { since: 42 } == true { () }
          while d is .Open { since: 42 } is false { break }
          match d is .Open { since: 42 } & mask { _ => 0 }
        }
        fn g() { if get()? is .Open { since: 42 } catch { _ => false } { () } }
        fn h(d: Door) requires d is .Open { since: 42 }
        requires d is .Open { .. } { () }
        prop "p"(d: Door) where d is .Open { since: 42 } provide { L } { true }
        """,
        """
        fn f(d: Door, x: ()) {
          if d is .Open { x }
          provide { L } { () }
        }
        fn g(d: Door) -> bool { match d is .Open { true => 1, false => 0 } == 1 }
        """,
        )

        val REFUSED = listOf(
        """
        const A = 1
        fn f() {}
        """,
        """
        fn f(x: ) {}
        """,
        """
        fn f() { let a: = 5 }
        """,
        """
        struct S { a: }
        """,
        """
        fn g {}
        """,
        """
        fn f() { 1 2 ) ] 3 }
        """,
        """
        1 2 ) ] 3
        """,
        """
        struct P { x: u64 }
        trait T { fn mk() -> Self }
        impl T for P { fn mk() -> Self { Self { x: 1 } } }
        """,
        """
        fn f(x: u64) -> u64 { let y = x else { return 0 }
         y }
        """,
        """
        fn f(c: bool) -> u64 { if c { 1 } else 2 }
        """,
        """
        fn f() -> u64 { ; 1 }
        """,
        """
        fn f(x: u64) { x..2 = 3 }
        """,
        """
        fn g() -> Option<u64> { .None }
        fn f() { g?() }
        """,
        """
        fn f(x: Vec<u8) {}
        """,
        """
        @derive(Copy
        struct A { x: u64 }
        """,
        """
        fn f(x: u64) -> u64 { match x { } }
        """,
        """
        fn f(x: u64) -> u64 { match x { 1..2 => 1, _ => 2 } }
        """,
        """
        fn f(x: u64) -> u64 { x as u32 }
        """,
        """
        fn f(x: u64) { let mut y = x }
        """,
        """
        struct A(u64)
        """,
        """
        type A<T> = Vec<T>
        """,
        """
        fn f(a: u64 = 1, b: u64) {}
        """,
        """
        fn f() -> u64 { let a = "${D}{}"
         1 }
        """,
        """
        fn f(x: u64) -> u64 { x ?? }
        """,
        """
        fn f(x: u64) { all { x } }
        """,
        """
        fn f() -> str { "${D}if" }
        """,
        """
        fn f(x: mut u64) {}
        """,
        """
        fn f(o: u64) -> u64 { match o { 1 => 2) } }
        """,
        """
        fn g(x: u64) {}
        fn f(x: u64) { g(view x) }
        """,
        """
        service S { fn a() }
        layer L: S { .. fn a() {} }
        """,
        """
        impl P { fn f() {} }
        """,
        """
        fn f(x: u64) -> u64 { x
         -1
         2 }
        """,
        """
        fn f(a: u64, b: u64) requires a > 0, b > 0 {}
        """,
        """
        fn g() -> Vec<u64> { [1] }
        fn f() { g()[0] += 1 }
        """,
        """
        fn f(x: Vec<u64>) { x[0..1] += 1 }
        """,
        """
        const LIMIT: u64 = 2
        fn f() { scope(max_concurrency = LIMIT) { () } }
        """,
        """
        fn f() { scope(max_concurrency = 2.5) { () } }
        """,
        """
        fn f(g: (u64) => u64) {}
        """,
        """
        struct S { g: () => u64 }
        """,
        """
        struct O { gap: u64 = 0 }
        fn g(n: u64, o: O) {}
        fn f(o: O) { g(1, ..o) }
        """,
        """
        struct O { gap: u64 = 0, pad: u64 = 0 }
        fn g(n: u64, o: O) {}
        fn f(o: O) { g(1, gap: 2, ..o, pad: 3) }
        """,
        """
        enum M { Idle, Busy }
        fn f(m: M) -> u64 {
          if m is .Idle {}
          { 1 } else { 0 }
        }
        """,
        """
        fn f() -> u64 { a ??
        }
        """,
        """
        fn f() { g(a ??, b) }
        """,
        """
        fn f() { provide { L } }
        """,
        """
        fn f() { [try
          { 1 }] }
        """,
        """
        fn f() { try
          || -> u64 1 }
        """,
        """
        fn f() { quote { provide { L } { ..${D}stmts } } }
        """,
        """
        fn f(x: dyn simd<u8, 4>) {}
        """,
        """
        fn f(x: dyn buf<u8>) {}
        """,
        """
        fn f(x: dyn dyn T) {}
        """,
        """
        fn f(x: dyn String) {}
        """,
        """
        fn f<T: dyn Shape>(x: T) {}
        """,
        """
        fn f<T: buf<u8>>(x: T) {}
        """,
        """
        fn f(e: E) -> u64 { let A | = e else { return 0 }
         1 }
        """,
        """
        pub struct Self { pub x: u64 }
        """,
        """
        type Self = u64 where self > 0
        """,
        """
        fn f() { let x = view "v" }
        """,
        """
        fn f() { g(view "v") }
        """,
        """
        struct S { x: mut u64 }
        """,
        """
        fn f(xs: Vec<u64>) { [x for x in mut xs] }
        """,
        """
        fn f() { _ = 5 }
        """,
        """
        bundle Both = { A.One B.Two }
        """,
        """
        service S { fn S.a() -> u64 }
        """,
        """
        trait T { fn T.run() }
        """,
        """
        impl T for P { fn T.run() {} }
        """,
        """
        layer L: S { fn S.a() -> u64 { 1 } }
        """,
        """
        fn f(t: u64, v: str, x: u64) { quote { match x { ${D}t.${D}v() => 0, _ => 1 } } }
        """,
        """
        fn f(t: u64, v: str, x: u64) { quote { match x { ${D}t.${D}v(a, ..) => 0, _ => 1 } } }
        """,
        """
        fn f(p: u64, x: u64) { quote { match x { ${D}p(a) => 0, _ => 1 } } }
        """,
        """
        test "" { assert false }
        """,
        """
        test r"" { assert false }
        """,
        """
        prop "" { false }
        """,
        """
        service S { fn m(a: i32 = 1, g: || -> ()); }
        """,
        """
        extern service E { fn m(a: i32 = 1) = "m"; }
        """,
        """
        layer L: S { fn m(a: i32 = 1) {} }
        """,
        """
        fn f(d: Door) { if d is .Open { x := 1 } }
        """,
        """
        fn f(d: Door) { if d is .Open { since: 42 } }
        """,
        """
        const _: u64 = 1
        """,
        """
        fn f() needs { Store<u64> } {}
        """,
        """
        fn f(v: u64) { let x @ 1..=9 = v else { return } }
        """,
        """
        fn f(x: O) { if x is .Some(_) as v {} }
        """,
        """
        fn f(x: u64) -> u64 { match x { n when n > 0 => n, _ => 0 } }
        """,
        """
        fn f() { let x: u64 }
        """,
        """
        struct S { fn m(p: S) {} }
        """,
        """
        enum E { init(x: u64) }
        """,
        """
        fn f(o: O) { if (o) |v| { g(v) } }
        """,
        )

        /** Accepted by the rules on modifiers and attributes that the compiler checks once every file parses. */
        val ACCEPTED_DECLARATIONS = listOf(
        """
        @sealed
        pub struct Token { pub id: u64 }
        """,
        """
        @sealed pub trait Marker {}
        """,
        """
        @sealed priv service Clock { fn now() -> u64 }
        """,
        """
        @sealed pub shareable service Clock { fn now() -> u64 }
        """,
        """
        @derive(Eq) @sealed
        struct Token { id: u64 }
        """,
        """
        trait T { pub fn a(x: Self) -> u64; }
        """,
        """
        struct P {}
        trait T {}
        priv impl T for P {}
        """,
        """
        struct P { x: u64 }
        @derive priv impl Eq for P;
        """,
        )

        /** Refused by the same rules; each has a syntax error although it parses. */
        val REFUSED_DECLARATIONS = listOf(
        """
        struct P {}
        trait T {}
        pub impl T for P {}
        """,
        """
        struct P { x: u64 }
        @derive pub impl Eq for P;
        """,
        """
        struct P {}
        trait T { fn a(x: Self) -> u64; }
        impl T for P { pub fn a(x: Self) -> u64 { 1 } }
        """,
        """
        struct P {}
        trait T { fn a(x: Self) -> u64; }
        impl T for P { priv fn a(x: Self) -> u64 { 1 } }
        """,
        """
        service S { fn a() -> u64 }
        layer L: S { pub fn a() -> u64 { 1 } }
        """,
        """
        service S { fn a() -> u64 }
        layer L: S { priv fn a() -> u64 { 1 } }
        """,
        """
        @sealed() pub struct A {}
        """,
        """
        @sealed(k: 1) pub trait A {}
        """,
        """
        @sealed @sealed pub struct A {}
        """,
        """
        @sealed pub enum E { A }
        """,
        """
        @sealed pub fn f() {}
        """,
        """
        @sealed pub const C: u64 = 1
        """,
        """
        @sealed type N = u64 where self > 0
        """,
        """
        @sealed pub extern service E { fn f() -> u64 = "f"; }
        """,
        """
        pub struct A { @sealed pub x: u64 }
        """,
        """
        pub enum E { @sealed A }
        """,
        """
        pub trait T { @sealed fn f(x: Self) -> u64; }
        """,
        """
        fn f(@sealed x: u64) -> u64 { x }
        """,
        )
    }
}
