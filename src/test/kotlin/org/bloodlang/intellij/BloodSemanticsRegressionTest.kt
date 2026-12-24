// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.testFramework.DumbModeTestUtils
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.index.BloodWorkspaceFileProvider
import org.bloodlang.intellij.index.VfsWorkspaceFileProvider
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.semantics.BloodSemantics

/** Regression tests for name lookup, member resolution and inference. */
class BloodSemanticsRegressionTest : BloodLightTestCase() {

    override fun tearDown() {
        try {
            BloodProjectIndex.getInstance(project).resetTestOverrides()
        } finally {
            super.tearDown()
        }
    }

    private fun add(path: String, code: String): BloodFile =
        myFixture.addFileToProject(path, code.trimIndent()) as BloodFile

    private fun code(text: String): BloodFile = configure(text.trimIndent())

    /** Offset of `snippet` with the `|` marker removed, at the marker. */
    private fun at(marked: String): Int {
        val index = myFixture.file.text.indexOf(marked.replace("|", ""))
        assertTrue("Missing `$marked`", index >= 0)
        return index + marked.indexOf('|')
    }

    private fun target(marked: String): PsiElement? = resolveAt(at(marked))

    /** `Owner.member` or `name` of the target, with the file name when it is another file. */
    private fun assertTarget(expected: String?, marked: String) {
        val target = target(marked) as? BloodNamedElementImpl
        val actual = target?.let {
            val path = (it.memberOwnerPath.takeIf { _ -> it.isMemberDeclaration } ?: it.ownerSegments) + it.name
            val file = it.containingFile.name.takeIf { name -> name != myFixture.file.name }
            (file?.let { name -> "$name:" } ?: "") + path.joinToString(".")
        }
        assertEquals(marked, expected, actual)
    }

    private fun assertLabel(expected: String, marked: String) {
        val field = ReadAction.computeBlocking<PsiElement?, RuntimeException> {
            BloodSemantics.resolveFieldLabelTarget(myFixture.file.findElementAt(at(marked))!!)
        } as? BloodNamedElementImpl
        assertEquals(marked, expected, field?.let { (it.memberOwnerPath + it.name).joinToString(".") })
    }

    private fun typeOf(name: String): String? = ReadAction.computeBlocking<String?, RuntimeException> {
        val binding = namedElements().single { it.name == name && (it.kind === T.BINDER || it.kind === T.PARAM) }
        BloodSemantics.inferBindingType(binding)?.displayName()
    }

    private fun assertTypes(vararg expected: Pair<String, String?>) {
        for ((name, type) in expected) assertEquals("type of `$name`", type, typeOf(name))
    }

    // Recursion and cost

    fun testCyclicConstantsAliasesAndLayersStayUnresolved() {
        code(
            """
            const A = B
            const B = A
            type X = Y
            type Y = X
            service S { fn hi() -> u64; }
            layer S.Loop: S.Loop { fn hi() -> u64 { 1 } }
            fn f(g: S.Loop, x: X) {
                A.foo
                X.bar()
                x.baz
                g.nope()
            }
            """,
        )
        assertTarget(null, "A.|foo")
        assertTarget(null, "X.|bar")
        assertTarget(null, "x.|baz")
        assertTarget(null, "g.|nope")
    }

    fun testLongRunOfShadowingLetsIsInferred() {
        code("fn f(x: u64) {\n" + "    let x = x + 1\n".repeat(4000) + "    let last = x\n}")
        assertTypes("last" to "u64")
    }

    fun testLongLeadingDotCallChainResolvesInLinearTime() {
        val calls = 60
        code(
            "enum Color { Red, Blue }\nstruct Pen { width: u64 }\nfn Pen.set(p: Pen, c: Color) -> Pen { p }\n" +
                "fn f(p: Pen) { p" + ".set(.Red)".repeat(calls) + ".width }",
        )
        assertTarget("Pen.width", ").|width }")
        val last = myFixture.file.text.lastIndexOf("Red")
        assertEquals("Red", (resolveAt(last) as BloodNamedElementImpl).name)
    }

    // Patterns

    fun testNestedPatternsAreTypedByTheirOwnSlot() {
        code(
            """
            enum Color { Red, Blue }
            struct Pt { x: u64 }
            struct Row { x: str, pos: Pt }
            enum Ev { Two(u64, Row), One { row: Row }, Opt(Option<Row>, Pt) }
            fn f(r: Row, e: Ev, t: (Option<Row>, Pt), c: (Color, u64)) {
                match r { Row { pos: Pt { x: a1 } } => a1, _ => 0 }
                match e {
                    .Two(0, b1) => 1
                    .One(Row { x: c1, .. }) => 2
                    .Opt(.Some(d1), d2) => 3
                    _ => 0
                }
                match t { (.Some(e1), e2) => 1, _ => 0 }
                match c { (.Red, g1) | (.Blue, g1) => 1 }
                let h = e is .Two(_, i1)
            }
            """,
        )
        assertTypes("a1" to "u64", "b1" to "Row", "c1" to "str", "d1" to "Row", "d2" to "Pt")
        assertTypes("e1" to "Row", "e2" to "Pt", "i1" to "Row")
        assertTarget("Color.Red", "(.|Red, g1)")
        assertTarget("Color.Blue", "(.|Blue, g1)")
        assertLabel("Pt.x", "Pt { |x: a1")
    }

    fun testRenamingAFieldLeavesTheSameNamedOuterFieldAlone() {
        code(
            """
            struct Pt { <caret>x: u64 }
            struct Row { x: str, pos: Pt }
            fn f(r: Row) -> u64 { match r { Row { pos: Pt { x: a1 } } => a1 } }
            """,
        )
        myFixture.renameElementAtCaret("left")
        val text = myFixture.editor.document.text
        assertTrue(text, "struct Pt { left: u64 }" in text && "Pt { left: a1 }" in text && "struct Row { x: str" in text)
    }

    fun testUnresolvedTypeKeepsItsPlaceInATuple() {
        code(
            """
            struct Pt { x: u64 }
            fn load() -> Option<(Missing, Pt)> { .None }
            fn f() { let .Some((a, b)) = load() else { return } }
            """,
        )
        assertTypes("a" to null, "b" to "Pt")
    }

    fun testBareVariantPatternPrefersTheMatchedType() {
        code(
            """
            enum Level { Low, High(u64) }
            const Low: u64 = 3
            fn f(l: Level, n: u64) {
                match l { Low => 1, High(v) => v }
                match n { Low => 1, _ => 2 }
            }
            """,
        )
        assertTarget("Level.Low", "match l { |Low")
        assertTarget("Level.High", "|High(v)")
        assertTarget("Low", "match n { |Low")
        assertTypes("v" to "u64")
    }

    fun testAnnotationTypesADestructuringLet() {
        code("struct Pt { x: u64 }\nfn f() { let Pt { x: a }: Pt = unknown() }")
        assertTypes("a" to "u64")
        assertLabel("Pt.x", "let Pt { |x: a")
    }

    // Aliases and refinements

    fun testAliasIsFollowedWhereAValueIsTakenApart() {
        code(
            """
            struct Pt { x: u64 }
            type Pts = Vec<Pt>
            type Pair = (Pt, u64)
            type P = Pt
            type Maybe = Option<Pt>
            fn f(ps: Pts, pair: Pair, m: Maybe) {
                let a = ps[0]
                for b in ps { b }
                let c = pair.0
                let d = m ?? P { x: 1 }
                let e = P { x: 1 }
            }
            """,
        )
        assertTypes("a" to "Pt", "b" to "Pt", "c" to "Pt", "d" to "Pt", "e" to "Pt")
    }

    fun testRefinementKeepsItsOwnMembersOnly() {
        code(
            """
            struct Line { qty: u64 }
            type Small = Line where self.qty < 3
            type Percent = u64 where self <= 100
            fn Percent.half(p: Percent) -> u64 { p / 2 }
            fn f(s: Small, p: Percent) {
                s.qty
                p.half()
                let sum = p + p
                let made = Percent(3)
                let checked = Percent.check(3)
            }
            """,
        )
        assertTarget(null, "s.|qty\n")
        assertTarget("Percent.half", "p.|half()")
        assertTypes("sum" to "u64", "made" to "Percent", "checked" to "Option<Percent>")
    }

    // Lookup across files

    fun testConstantOfAnotherFileIsInferredInThatFile() {
        add(
            "geo.blood",
            """
            namespace geo
            pub struct Point { x: u64 }
            pub fn make() -> Point { Point { x: 1 } }
            pub const ORIGIN = make()
            """,
        )
        code(
            """
            namespace app
            struct Other { x: str }
            fn make() -> Other { Other { x: "a" } }
            fn f() { let v = geo.ORIGIN }
            """,
        )
        assertTypes("v" to "Point")
    }

    fun testNamespacePathsAreRelativeFirstThenAbsoluteAndNeverSearchParents() {
        add("one.blood", "namespace shop.cart\npub struct Line { near: u64 }\npub fn add() -> u64 { 1 }")
        add("two.blood", "namespace cart\npub struct Line { far: u64 }\npub struct Only { x: u64 }")
        code(
            """
            namespace shop
            fn f(l: cart.Line, o: cart.Only) { l.near; o.x; cart.add() }
            namespace shop.deep
            fn g(l: cart.Line) { l.far }
            """,
        )
        assertTarget("one.blood:Line", "l: cart.|Line, o")
        assertTarget("one.blood:Line.near", "l.|near")
        assertTarget("two.blood:Only.x", "o.|x")
        assertTarget("one.blood:add", "cart.|add")
        assertTarget("two.blood:Line.far", "l.|far")
    }

    fun testCompanionsSeeTheirSiblingsByBareName() {
        code(
            """
            struct Line { qty: u64 }
            fn Line.price(l: Line) -> u64 { l.qty }
            fn Line.total(l: Line) -> u64 { price(l) }
            fn free(l: Line) -> u64 { price(l) }
            """,
        )
        assertTarget("Line.price", "total(l: Line) -> u64 { |price")
        assertTarget(null, "free(l: Line) -> u64 { |price")
    }

    fun testCompanionDeclaredByFullPathOrInItsTypesNamespace() {
        code(
            """
            namespace shop
            struct Line { qty: u64 }
            namespace shop.Line
            fn sum(l: shop.Line) -> u64 { l.qty }
            namespace other
            fn shop.Line.total(l: shop.Line) -> u64 { l.qty }
            fn f(l: shop.Line) { l.sum(); l.total(); shop.Line.total(l) }
            """,
        )
        assertTarget("sum", "l.|sum()")
        assertTarget("shop.Line.total", "l.|total(); shop")
        assertTarget("shop.Line.total", "shop.Line.|total(l) }")
    }

    fun testPrivateNamesStayInTheirPackage() {
        add("one/package.blood", "Package { name: \"one\" }")
        add("two/package.blood", "Package { name: \"two\" }")
        add("one/a.blood", "namespace p\npriv fn helper() -> u64 { 1 }")
        val sibling = add("one/b.blood", "namespace p\nfn f() -> u64 { helper() }")
        val foreign = add("two/c.blood", "namespace p\nfn g() -> u64 { helper() }")
        fun resolved(file: BloodFile) = ReadAction.computeBlocking<PsiElement?, RuntimeException> {
            references(file).single { it.text == "helper" }.reference.resolve()
        }
        assertNotNull(resolved(sibling))
        assertNull(resolved(foreign))
    }

    fun testOwnPrivateNameWinsOverAnotherPackagesExport() {
        add("one/package.blood", "Package { name: \"one\" }")
        add("two/package.blood", "Package { name: \"two\" }")
        val own = add("one/a.blood", "namespace p\npriv fn helper() -> u64 { 1 }")
        add("two/c.blood", "namespace p\npub fn helper() -> u64 { 2 }")
        val user = add("one/b.blood", "namespace p\nfn f() -> u64 { helper() }")
        val target = ReadAction.computeBlocking<PsiElement?, RuntimeException> {
            references(user).single { it.text == "helper" }.reference.resolve()
        }
        assertSame(own, target?.containingFile)
    }

    // Impls and companions

    fun testImplBelongsToTheDeclarationItsPathResolvesTo() {
        add("root.blood", "pub struct Point { x: u64 }")
        add(
            "shop.blood",
            """
            namespace shop
            pub struct Point { y: u64 }
            trait Show { fn show(p: Self) -> str; }
            impl Show for Point { fn show(p: Self) -> str { "s" } }
            """,
        )
        code("fn f(p: Point, q: shop.Point) { p.show(); q.show() }")
        assertTarget(null, "p.|show")
        assertNotNull(target("q.|show"))
    }

    fun testImplIsChosenByTypeArguments() {
        code(
            """
            struct Bx<T> { v: T }
            trait Get { fn get(b: Self) -> u64; }
            impl Get for Bx<u64> { fn get(b: Self) -> u64 { 1 } }
            impl Get for Bx<str> { fn get(b: Self) -> u64 { 2 } }
            fn f(b: Bx<str>, c: Bx<bool>) { b.get(); c.get() }
            """,
        )
        val target = target("b.|get(); c")!!
        assertTrue(target.textRange.startOffset > at("|impl Get for Bx<str>"))
        assertTarget(null, "c.|get()")
    }

    fun testCompanionWinsOverTraitOperation() {
        code(
            """
            struct Line { qty: u64 }
            trait Get { fn get(l: Self) -> u64; }
            impl Get for Line { fn get(l: Self) -> u64 { 1 } }
            fn Line.get(l: Line) -> str { "" }
            fn f(l: Line) { let v = l.get() }
            """,
        )
        assertTypes("v" to "str")
    }

    fun testCallTakesTheMethodAndReadTakesTheFieldOfTheSameName() {
        code(
            """
            struct Line { price: u64 }
            fn Line.price(l: Line) -> str { "" }
            fn mk() -> Line { Line { price: 1 } }
            fn f(l: Line) {
                let called = l.price()
                let read = l.price
                mk().price()
                l.price.clone()
            }
            """,
        )
        assertEquals(T.FN_DECL, (target("called = l.|price") as BloodNamedElementImpl).kind)
        assertEquals(T.FIELD_DECL, (target("read = l.|price") as BloodNamedElementImpl).kind)
        assertEquals(T.FIELD_DECL, (target("l.|price.clone()") as BloodNamedElementImpl).kind)
        assertEquals(T.FN_DECL, (target("mk().|price") as BloodNamedElementImpl).kind)
        assertTypes("called" to "str", "read" to "u64")
    }

    fun testCrossFileImplResolvesInDumbMode() {
        add("a.blood", "namespace shop\npub struct Point { x: u64 }\ntrait Show { fn show(p: Self) -> str; }")
        add("b.blood", "namespace shop\nimpl Show for Point { fn show(p: Self) -> str { \"\" } }")
        code("namespace shop\nfn f(p: Point) { p.show() }")
        val index = BloodProjectIndex.getInstance(project)
        index.setWorkspaceFileProviderForTests(object : BloodWorkspaceFileProvider by VfsWorkspaceFileProvider() {
            override val isSynchronousSafe: Boolean get() = true
        })
        val token = DumbModeTestUtils.startEternalDumbModeTask(project)
        try {
            assertNotNull(target("p.|show"))
        } finally {
            DumbModeTestUtils.endEternalDumbModeTask(token)
        }
    }

    fun testCachedTargetsFollowEditsInOtherFiles() {
        val other = add("a.blood", "namespace shop\npub struct Point { x: u64 }")
        code("namespace shop\nfn f(p: Point) { p.<caret>y }")
        assertUnresolved()
        val document = PsiDocumentManager.getInstance(project).getDocument(other)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(document.text.indexOf("x:"), document.text.indexOf("x:") + 1, "y")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        assertResolvesToName("y")
    }

    // Expressions

    fun testIndexingCallsLiteralsAndLabels() {
        code(
            """
            struct Line { qty: u64 }
            struct Opt { gap: u64, line: Line }
            fn pick<A, B>(first: A, second: B) -> A { first }
            fn f(m: Map<str, Line>, v: Vec<Line>, cb: fn(u64) -> Line, l: Line, small: u8) {
                let a = m["k"]
                let b = v[0]
                let c = cb(1)
                let d = l(1)
                let e = 0xFFu8
                let g = pick(l, gap: 1)
                let h = pick(gap: 1)
                let i = small + 1
                let j = v.len()
                let k = small << 2
            }
            """,
        )
        assertTypes("a" to null, "b" to "Line", "c" to "Line", "d" to null, "e" to "u8")
        assertTypes("g" to "Line", "i" to "u8", "j" to "u64", "k" to "u8")
        assertFalse("A label must not bind the first parameter", typeOf("h") == "u64")
    }

    fun testDivergingBranchesDoNotHideTheResultType() {
        code(
            """
            struct Line { qty: u64 }
            fn f(o: Option<Line>, c: bool, l: Line) -> u64 fails { Line } {
                let a = match o { .Some(x) => x, .None => return 1 }
                let b = if c { l } else { return 1 }
                let d = if c { fail l } else { l }
                let e = loop { if c { break l }; return 2 }
                for i in 0..3 {
                    let g = if c { continue } else { l }
                    let h = if c { break } else { l }
                }
                let j = try { l } catch { _ => ? }
                let k = if c { return 1 } else { return 2 }
                1
            }
            """,
        )
        for (name in listOf("a", "b", "d", "e", "g", "h", "j")) assertTypes(name to "Line")
        assertTypes("k" to null)
    }

    fun testLeadingDotTakesTheTypeOfItsPosition() {
        code(
            """
            enum Color { Red, Green }
            const C: Color = .Red
            struct Style { fg: Color = .Red }
            fn paint(c: Color = .Red) -> Color { c }
            fn with(f: Color -> Color) -> u64 { 0 }
            fn f(c: Color, o: Option<Color>) -> Color {
                let a = c == .Red
                let b: Vec<Color> = [.Green, .Red]
                let d: (u64, Color) = (1, .Red)
                let e = o ?? .Red
                let g: Color = match c { .Red => { let z = 1; .Green }, .Green => .Red }
                with { x => .Red }
                .Green
            }
            """,
        )
        for (marked in listOf(
            "C: Color = .|Red", "fg: Color = .|Red", "c: Color = .|Red", "== .|Red", "[.Green, .|Red",
            "(1, .|Red", "?? .|Red", "x => .|Red",
        )) assertTarget("Color.Red", marked)
        assertTarget("Color.Green", "z = 1; .|Green }")
        assertTarget("Color.Green", "    .|Green\n}")
    }
}
