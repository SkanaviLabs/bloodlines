package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiReference
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Field-label / shorthand-field navigation, Find Usages and Rename.
 *
 * Explicit labels (`Point { x: 1 }`, patterns `Point { x: value }`) stay plain
 * identifier leaves with a field reference; shorthand values (`Point { x }`)
 * keep the ordinary local reference as primary and expose a field reference
 * alongside it; pattern shorthand binders (`Point { x }` in a match arm) expose
 * a field reference on the binder name.
 */
class BloodFieldLabelReferenceTest : BloodLightTestCase() {

    private fun fieldNamed(owner: String, name: String, file: PsiFile = myFixture.file): BloodNamedElementImpl =
        namedElements(file).single {
            it.kind === T.FIELD_DECL && it.name == name && it.memberOwnerName == owner
        }

    private fun referenceAtOffset(offset: Int): PsiReference? {
        val file = myFixture.file
        return ReadAction.compute<PsiReference?, RuntimeException> {
            val leaf = file.findElementAt(offset) ?: return@compute null
            var current: PsiElement? = leaf
            while (current != null && current !is PsiFile) {
                val localOffset = offset - current.textRange.startOffset
                for (ref in current.references) {
                    if (ref.rangeInElement.containsOffset(localOffset)) return@compute ref
                }
                current = current.parent
            }
            null
        }
    }

    private fun resolveReferenceAt(offset: Int): PsiElement? {
        val ref = referenceAtOffset(offset) ?: return null
        return ReadAction.compute<PsiElement?, RuntimeException> { ref.resolve() }
    }

    private fun assertReferenceResolvesTo(offset: Int, expected: PsiElement, message: String = "") {
        val ref = referenceAtOffset(offset)
        assertNotNull("$message: expected a reference at offset $offset", ref)
        val target = ReadAction.compute<PsiElement?, RuntimeException> { ref!!.resolve() }
        assertNotNull("$message: expected reference at offset $offset to resolve", target)
        assertTrue(
            "$message: expected target ${expected.text} @ ${expected.textRange} but got ${target?.text} @ ${target?.textRange}",
            PsiManager.getInstance(project).areElementsEquivalent(target, expected),
        )
        val platformRef = ReadAction.compute<PsiReference?, RuntimeException> {
            myFixture.file.findReferenceAt(offset)
        }
        assertNotNull("$message: expected PsiFile.findReferenceAt at offset $offset", platformRef)
        val platformTarget = ReadAction.compute<PsiElement?, RuntimeException> { platformRef!!.resolve() }
        assertTrue(
            "$message: expected findReferenceAt target ${expected.text} @ ${expected.textRange} but got ${platformTarget?.text} @ ${platformTarget?.textRange}",
            PsiManager.getInstance(project).areElementsEquivalent(platformTarget, expected),
        )
    }

    private fun assertNoReferenceAt(offset: Int, message: String = "") {
        val ref = referenceAtOffset(offset)
        assertNull("$message: expected no reference at offset $offset, got ${ref?.resolve()?.text}", ref)
    }

    private fun offsetOf(snippet: String, plus: Int = 0): Int {
        val index = myFixture.file.text.indexOf(snippet)
        assertTrue("Snippet not found: $snippet", index >= 0)
        return index + plus
    }

    private fun referencesTo(element: PsiElement): List<PsiReference> =
        ReadAction.compute<List<PsiReference>, RuntimeException> {
            ReferencesSearch.search(element, GlobalSearchScope.projectScope(project))
                .findAll()
                .toList()
        }

    private fun usageRanges(references: List<PsiReference>): List<Pair<PsiFile?, com.intellij.openapi.util.TextRange>> =
        references.map { ref ->
            val owner = ref.element
            val start = owner.textRange.startOffset + ref.rangeInElement.startOffset
            val end = owner.textRange.startOffset + ref.rangeInElement.endOffset
            owner.containingFile to com.intellij.openapi.util.TextRange(start, end)
        }

    private fun usageTexts(references: List<PsiReference>): List<String> =
        references.map { ref ->
            val file = ref.element.containingFile
            val start = ref.element.textRange.startOffset + ref.rangeInElement.startOffset
            val end = ref.element.textRange.startOffset + ref.rangeInElement.endOffset
            file.text.substring(start, end)
        }

    // ------------------------------------------------------------------
    // Go to declaration
    // ------------------------------------------------------------------

    fun testGoToExplicitStructLiteralFieldLabel() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f() -> Point {
                Point { x: 1, y: 2 }
            }
            """.trimIndent(),
        )
        val x = fieldNamed("Point", "x")
        val y = fieldNamed("Point", "y")
        assertReferenceResolvesTo(offsetOf("Point { x: 1") + "Point { ".length, x, "explicit x label")
        assertReferenceResolvesTo(offsetOf("x: 1, y: 2") + "x: 1, ".length, y, "explicit y label")
    }

    fun testGoToStructPatternShorthandAndExplicitLabels() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(p: Point) -> u64 {
                let Point { x, y: yy } = p
                match p {
                    Point { x: px, y } => x + y + yy + px,
                }
            }
            """.trimIndent(),
        )
        val x = fieldNamed("Point", "x")
        val y = fieldNamed("Point", "y")
        // Let pattern shorthand.
        assertReferenceResolvesTo(offsetOf("let Point { x") + "let Point { ".length, x, "let shorthand")
        // Match pattern explicit label and shorthand.
        assertReferenceResolvesTo(offsetOf("Point { x: px") + "Point { ".length, x, "pattern explicit x")
        val shorthandY = offsetOf("x: px, y") + "x: px, ".length
        assertReferenceResolvesTo(shorthandY, y, "match pattern shorthand y")
    }

    fun testGoToEnumStructVariantFieldLabels() {
        configure(
            """
            enum Shape {
                Empty,
                Rect { w: u64, h: u64 },
            }
            fn f(s: Shape) -> u64 {
                let r: Shape = Shape.Rect { w: 1, h: 2 }
                let q: Shape = .Rect { w: 3, h: 4 }
                match s {
                    .Rect { w, h: hh } => w + hh,
                    .Empty => 0,
                }
            }
            """.trimIndent(),
        )
        val w = fieldNamed("Rect", "w")
        val h = fieldNamed("Rect", "h")
        assertReferenceResolvesTo(offsetOf("Shape.Rect { w: 1") + "Shape.Rect { ".length, w, "qualified variant literal w")
        assertReferenceResolvesTo(offsetOf("Shape.Rect { w: 1, h: 2") + "Shape.Rect { w: 1, ".length, h, "qualified variant literal h")
        assertReferenceResolvesTo(offsetOf(".Rect { w: 3") + ".Rect { ".length, w, "leading-dot variant literal w")
        assertReferenceResolvesTo(offsetOf(".Rect { w, h: hh") + ".Rect { ".length, w, "variant pattern shorthand w")
        assertReferenceResolvesTo(offsetOf(".Rect { w, h: hh") + ".Rect { w, ".length, h, "variant pattern explicit h")
    }

    fun testGoToCatchPatternFieldLabelAndShorthand() {
        configure(
            """
            struct TooBig { point: u64, n: u64 }
            fn risky() -> u64 fails { TooBig } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    TooBig { point, n: count } => point + count,
                }
            }
            """.trimIndent(),
        )
        val point = fieldNamed("TooBig", "point")
        val n = fieldNamed("TooBig", "n")
        assertReferenceResolvesTo(offsetOf("TooBig { point,") + "TooBig { ".length, point, "catch shorthand field")
        assertReferenceResolvesTo(offsetOf("point, n: count") + "point, ".length, n, "catch explicit label")
    }

    fun testGoToCrossFileStructFieldLabel() {
        val other = myFixture.addFileToProject(
            "geo/point.blood",
            "namespace geo\npub struct Point { x: u64, y: u64 }\n",
        )
        configure(
            """
            namespace geo
            fn f() -> u64 {
                let p = Point { x: 1, y: 2 }
                p.x + p.y
            }
            """.trimIndent(),
        )
        val x = fieldNamed("Point", "x", other)
        val y = fieldNamed("Point", "y", other)
        assertReferenceResolvesTo(offsetOf("Point { x: 1") + "Point { ".length, x, "cross-file explicit label x")
        assertReferenceResolvesTo(offsetOf("Point { x: 1, y: 2") + "Point { x: 1, ".length, y, "cross-file explicit label y")
    }

    // ------------------------------------------------------------------
    // Find Usages
    // ------------------------------------------------------------------

    fun testFieldFindUsagesIncludesExplicitLabelsShorthandAndMemberAccess() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(p: Point) -> u64 {
                let x = 1
                let q = Point { x: x, y }
                let r = Point { x }
                p.x + q.x + r.x + x
            }
            """.trimIndent(),
        )
        val xField = fieldNamed("Point", "x")
        val refs = referencesTo(xField)
        val texts = usageTexts(refs)
        assertEquals("Expected explicit label, shorthand and three member accesses", 5, refs.size)
        assertTrue(texts.all { it == "x" })
        val starts = usageRanges(refs).map { it.second.startOffset }.toSet()
        assertTrue("Missing explicit label", starts.contains(offsetOf("Point { x: x") + "Point { ".length))
        assertTrue("Missing shorthand field", starts.contains(offsetOf("Point { x }") + "Point { ".length))
        assertTrue("Missing member access", starts.contains(offsetOf("p.x + q.x") + 2))
        assertTrue("Missing member access", starts.contains(offsetOf("q.x + r.x") + 2))
        assertTrue("Missing member access", starts.contains(offsetOf("r.x + x") + 2))
    }

    fun testFieldFindUsagesIncludesStructLiteralShorthandWithoutReplacingLocalReference() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f() -> u64 {
                let x = 1
                let p = Point { x }
                p.x + x
            }
            """.trimIndent(),
        )
        val xField = fieldNamed("Point", "x")
        val local = namedElementsByName("x").single { it.kind === T.BINDER }
        val fieldRefs = referencesTo(xField)
        val fieldStarts = usageRanges(fieldRefs).map { it.second.startOffset }.toSet()
        assertTrue("Explicit member access p.x must be a field usage", fieldStarts.contains(offsetOf("p.x") + 2))
        assertTrue(
            "Shorthand struct-literal field must be a field usage",
            fieldStarts.contains(offsetOf("Point { x }") + "Point { ".length),
        )
        // The same shorthand identifier remains a local value usage.
        val localRefs = referencesTo(local)
        val localStarts = usageRanges(localRefs).map { it.second.startOffset }.toSet()
        assertTrue(
            "Shorthand value must still be a local usage",
            localStarts.contains(offsetOf("Point { x }") + "Point { ".length),
        )
        assertTrue("Trailing local use must remain", localStarts.contains(offsetOf("p.x + x") + "p.x + ".length))
    }

    fun testPatternShorthandFieldIsFindableFromField() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f(p: Point) -> u64 {
                match p {
                    Point { x } => x,
                }
            }
            """.trimIndent(),
        )
        val xField = fieldNamed("Point", "x")
        val refs = referencesTo(xField)
        val starts = usageRanges(refs).map { it.second.startOffset }.toSet()
        assertTrue(
            "Pattern shorthand must be a field usage",
            starts.contains(offsetOf("Point { x }") + "Point { ".length),
        )
    }

    // ------------------------------------------------------------------
    // Rename
    // ------------------------------------------------------------------

    fun testFieldRenameUpdatesExplicitLabelsShorthandAndValueAccesses() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            fn f() -> u64 {
                let x = 1
                let y = 2
                let p = Point { x: x, y }
                p.x + p.y + x + y
            }
            """.trimIndent(),
        )
        val xField = fieldNamed("Point", "x")
        myFixture.renameElement(xField, "a")
        myFixture.checkResult(
            """
            struct Point { a: u64, y: u64 }
            fn f() -> u64 {
                let x = 1
                let y = 2
                let p = Point { a: x, y }
                p.a + p.y + x + y
            }
            """.trimIndent(),
        )

        val yField = fieldNamed("Point", "y")
        myFixture.renameElement(yField, "height")
        myFixture.checkResult(
            """
            struct Point { a: u64, height: u64 }
            fn f() -> u64 {
                let x = 1
                let y = 2
                let p = Point { a: x, height }
                p.a + p.height + x + y
            }
            """.trimIndent(),
        )
    }

    fun testLocalRenameStillUpdatesShorthandValueUse() {
        configure(
            """
            struct Point { x: u64 }
            fn f() -> u64 {
                let x = 1
                let p = Point { x }
                p.x + x
            }
            """.trimIndent(),
        )
        val local = namedElementsByName("x").single { it.kind === T.BINDER }
        assertEquals(2, referencesTo(local).size)
        myFixture.renameElement(local, "value")
        myFixture.checkResult(
            """
            struct Point { x: u64 }
            fn f() -> u64 {
                let value = 1
                let p = Point { value }
                p.x + value
            }
            """.trimIndent(),
        )
    }

    fun testPatternShorthandBinderRenameKeepsBodyUses() {
        configure(
            """
            struct Point { x: u64 }
            fn f(p: Point) -> u64 {
                match p {
                    Point { x } => x + 1,
                }
            }
            """.trimIndent(),
        )
        val binder = namedElementsByName("x").single { it.kind === T.BINDER }
        myFixture.renameElement(binder, "coord")
        myFixture.checkResult(
            """
            struct Point { x: u64 }
            fn f(p: Point) -> u64 {
                match p {
                    Point { coord } => coord + 1,
                }
            }
            """.trimIndent(),
        )
    }

    fun testRawFieldLabelNavigationAndRename() {
        configure(
            """
            struct Line { r#type: u64 }
            fn f() -> u64 {
                let r#type = 1
                let l = Line { r#type: 2 }
                l.r#type + r#type
            }
            """.trimIndent(),
        )
        val field = fieldNamed("Line", "type")
        assertReferenceResolvesTo(offsetOf("Line { r#type: 2") + "Line { ".length, field, "raw explicit label")
        myFixture.renameElement(field, "kind")
        myFixture.checkResult(
            """
            struct Line { kind: u64 }
            fn f() -> u64 {
                let r#type = 1
                let l = Line { kind: 2 }
                l.kind + r#type
            }
            """.trimIndent(),
        )
    }

    // ------------------------------------------------------------------
    // Negative cases
    // ------------------------------------------------------------------

    fun testAmbiguousCatchFieldLabelDoesNotResolve() {
        configure(
            """
            enum ErrA { Same { n: u64 } }
            enum ErrB { Same { n: str } }
            fn risky() -> u64 fails { ErrA, ErrB } { 1 }
            fn f() -> u64 {
                try { risky()? } catch {
                    .Same { n: v } => 0,
                }
            }
            """.trimIndent(),
        )
        val labelOffset = offsetOf(".Same { n: v") + ".Same { ".length
        val ref = referenceAtOffset(labelOffset)
        assertNotNull("Explicit label leaf still owns a field reference", ref)
        val target = ReadAction.compute<PsiElement?, RuntimeException> { ref!!.resolve() }
        assertNull("Ambiguous catch field label must stay unresolved", target)
    }

    fun testNamedArgumentLabelsAndNamedArgBlocksRemainUnreferenced() {
        configure(
            """
            struct Config { max_concurrency: u64 }
            fn connect(max_concurrency: u64) -> u64 { max_concurrency }
            fn f() -> u64 {
                let cfg = Config { max_concurrency: connect(max_concurrency: 2) }
                connect(max_concurrency: cfg.max_concurrency)
                scope(max_concurrency = 4)
                all {
                    hit = 1
                }
                cfg.max_concurrency
            }
            """.trimIndent(),
        )
        assertNoReferenceAt(offsetOf("connect(max_concurrency: 2") + "connect(".length, "nested named argument label")
        assertNoReferenceAt(offsetOf("connect(max_concurrency: cfg") + "connect(".length, "named argument label")
        assertNoReferenceAt(offsetOf("scope(max_concurrency = 4") + "scope(".length, "equals named argument label")
        assertNoReferenceAt(offsetOf("hit = 1") , "named argument block label")
        // Outer struct label still navigates correctly.
        val field = fieldNamed("Config", "max_concurrency")
        assertReferenceResolvesTo(offsetOf("Config { max_concurrency: connect") + "Config { ".length, field, "outer struct label")
    }

    fun testDeclarationNamesAndAttributesHaveNoFieldReference() {
        configure(
            """
            struct Point { x: u64, y: u64 }
            @doc(note: "point")
            fn f(p: Point) -> u64 {
                let x = 1
                p.x + x
            }
            """.trimIndent(),
        )
        // Field declaration names are declarations, not labels.
        assertNoReferenceAt(offsetOf("struct Point { x") + "struct Point { ".length, "struct field declaration name x")
        assertNoReferenceAt(offsetOf("struct Point { x: u64, y") + "struct Point { x: u64, ".length, "struct field declaration name y")
        // Attribute arguments are balanced leaves outside label containers.
        assertNoReferenceAt(offsetOf("@doc(note:") + "@doc(".length, "attribute argument")
    }

    fun testUnrelatedSameNamedTypeDoesNotMisresolve() {
        configure(
            """
            struct Point { x: u64 }
            struct Other { x: str }
            fn f(o: Other) -> Point {
                Other { x: "s" }
                Point { x: 1 }
            }
            """.trimIndent(),
        )
        val pointX = fieldNamed("Point", "x")
        val otherX = fieldNamed("Other", "x")
        assertReferenceResolvesTo(offsetOf("Other { x: \"s\"") + "Other { ".length, otherX, "Other label")
        assertReferenceResolvesTo(offsetOf("Point { x: 1") + "Point { ".length, pointX, "Point label")
    }

    // ------------------------------------------------------------------
    // Interpolation-wrapped literals
    // ------------------------------------------------------------------

    fun testFieldLabelInsideInterpolationHoleResolves() {
        configure(
            """
            struct Point { x: u64 }
            fn f() -> str {
                let p = Point { x: 1 }
                "${'$'}{Point { x: 2 }.x} ${'$'}p.x ${'$'}{match p { Point { x } => x }}"
            }
            """.trimIndent(),
        )
        val x = fieldNamed("Point", "x")
        assertReferenceResolvesTo(offsetOf("{Point { x: 2") + "{Point { ".length, x, "literal label in interpolation hole")
        val patternShorthand = offsetOf("match p { Point { x }") + "match p { Point { ".length
        assertReferenceResolvesTo(patternShorthand, x, "pattern shorthand inside interpolation hole")
    }

    // ------------------------------------------------------------------
    // Shorthand reference primary/secondary split
    // ------------------------------------------------------------------

    fun testShorthandExpressionKeepsLocalAsPrimaryAndExposesFieldReference() {
        configure(
            """
            struct Point { x: u64 }
            fn f() -> u64 {
                let x = 1
                let p = Point { x }
                x
            }
            """.trimIndent(),
        )
        val offset = offsetOf("Point { x }") + "Point { ".length
        val leaf = myFixture.file.findElementAt(offset)!!
        var expr: PsiElement? = leaf
        while (expr != null && expr !is BloodReferenceExprImpl) expr = expr.parent
        assertNotNull("Shorthand must be wrapped in REFERENCE_EXPR", expr)
        val references = expr!!.references
        assertEquals("Shorthand exposes value and field references", 2, references.size)
        val local = namedElementsByName("x").single { it.kind === T.BINDER }
        val field = fieldNamed("Point", "x")
        ReadAction.run<RuntimeException> {
            assertSame("Ordinary local reference must be primary", expr.reference, references[0])
            assertTrue("Primary reference must resolve to the local", references[0].isReferenceTo(local))
            assertTrue("Secondary reference must resolve to the field", references[1].isReferenceTo(field))
        }
    }
}
