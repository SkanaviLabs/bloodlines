// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lang.ASTNode
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Parser/PSI tests for string interpolation: STRING_LITERAL / STRING_HOLE AST
 * shape, references inside `$name` and `${expr}`, nested/multiline/block
 * strings, opaque raw/byte/C strings and escapes, lookahead isolation, and
 * tolerant recovery for unterminated input.
 */
class BloodInterpolationParserTest : BloodLightTestCase() {

    private fun nodes(root: ASTNode, type: IElementType): List<ASTNode> {
        val out = ArrayList<ASTNode>()
        fun walk(node: ASTNode) {
            if (node.elementType === type) out.add(node)
            var child = node.firstChildNode
            while (child != null) {
                walk(child)
                child = child.treeNext
            }
        }
        walk(root)
        return out
    }

    private fun nodesInFile(file: PsiFile, type: IElementType): List<ASTNode> = nodes(file.node, type)

    private fun referencesInsideHoles(file: PsiFile): List<BloodReferenceExprImpl> =
        references(file).filter { ref ->
            var parent = ref.parent
            var inHole = false
            while (parent != null && parent !is PsiFile) {
                if (parent.node.elementType === T.STRING_HOLE) {
                    inHole = true
                    break
                }
                parent = parent.parent
            }
            inHole
        }

    private fun assertWholeFileConsumed(file: PsiFile) {
        var node: ASTNode? = file.node
        while (node?.lastChildNode != null) node = node.lastChildNode
        assertNotNull("Expected a last leaf", node)
        assertEquals(
            "Parser must consume the whole file",
            file.text.length,
            node!!.startOffset + node.textLength,
        )
    }

    // ------------------------------------------------------------------
    // AST shape
    // ------------------------------------------------------------------

    fun testOrdinaryStringAstShapeWithNameAndBracedHoles() {
        val code = """
            fn greet(name: str) -> str {
                "hi ${'$'}name and ${'$'}{name}!"
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val literals = nodesInFile(file, T.STRING_LITERAL)
        assertEquals("One STRING_LITERAL node", 1, literals.size)
        assertEquals("\"hi \$name and \${name}!\"", literals.single().text)

        val holes = nodesInFile(file, T.STRING_HOLE)
        assertEquals("Two STRING_HOLE nodes", 2, holes.size)
        assertEquals("\$name", holes[0].text)
        assertEquals("\${name}", holes[1].text)

        // Signature type names such as `str` are references too; isolate the hole references.
        val refs = referencesInsideHoles(file)
        assertEquals("Only the two hole identifiers are hole references", 2, refs.size)
        assertEquals(listOf("name", "name"), refs.map { it.text })

        val nameInShortHole = code.indexOf("\$name") + 1
        val nameInBracedHole = code.indexOf("\${name}") + 2
        assertEquals(nameInShortHole, refs[0].textRange.startOffset)
        assertEquals(nameInShortHole + "name".length, refs[0].textRange.endOffset)
        assertEquals(nameInBracedHole, refs[1].textRange.startOffset)
        assertEquals(nameInBracedHole + "name".length, refs[1].textRange.endOffset)

        // The `$` / `${` / `}` delimiters are outside the REFERENCE_EXPR.
        for (ref in refs) {
            assertEquals(T.REFERENCE_EXPR, ref.node.elementType)
            assertEquals("name", ref.text)
            val hole = ref.parent
            assertEquals(T.STRING_HOLE, hole.node.elementType)
            assertEquals(T.STRING_LITERAL, hole.parent.node.elementType)
        }
        // Text pieces (`hi`, `and`) create no references and no bogus elements.
        assertTrue(references(file).none { it.text == "hi" || it.text == "and" })
        assertEquals(setOf("greet", "name"), namedElements(file).mapNotNull { it.name }.toSet())
    }

    fun testBracedHoleBuildsNormalExpressionAndNestedString() {
        val code = """
            fn f(x: Option<u64>) -> str {
                match x {
                    .Some(v) => "value ${'$'}{v + 1} and ${'$'}{if v > 0 { "yes ${'$'}{v}" } else { "no" }}",
                    .None => "none",
                }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertEquals("Three interpolation holes", 3, nodesInFile(file, T.STRING_HOLE).size)
        // Plain strings are also wrapped, so: arm string, "yes ${v}", "no", "none" = 4.
        assertEquals(4, nodesInFile(file, T.STRING_LITERAL).size)
        assertTrue("Expected a CONTEXTUAL/normal if keyword inside a hole", nodesInFile(file, T.IF_EXPR).isNotEmpty())

        // The nested "yes ${v}" string literal lives inside the enclosing `${if ...}` hole.
        val stringLiterals = nodesInFile(file, T.STRING_LITERAL)
        val nestedString = stringLiterals.first { it.text.startsWith("\"yes") }
        var ancestor: ASTNode? = nestedString.treeParent
        var parentIsHole = false
        while (ancestor != null) {
            if (ancestor.elementType === T.STRING_HOLE) {
                parentIsHole = true
                break
            }
            ancestor = ancestor.treeParent
        }
        assertTrue("Nested string literal must be inside the outer STRING_HOLE", parentIsHole)

        val holeRefs = referencesInsideHoles(file)
        assertEquals(3, holeRefs.size)
        assertTrue(holeRefs.all { it.text == "v" })
        assertTrue(references(file).any { it.text == "x" })
        assertTrue(holeRefs.none { it.text.contains("\$") })
    }

    fun testMultilineBlockStringAndNestedStrings() {
        val code = """
            fn f(x: u64) -> str {
                ""${'"'}
                outer ${'$'}{ "inner ${'$'}{x}" } tail
                plain ${'$'}x line
                ""${'"'}
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val literals = nodesInFile(file, T.STRING_LITERAL)
        assertEquals("Outer block string plus one nested ordinary string", 2, literals.size)
        val outer = literals.first { it.text.startsWith("\"\"\"") }
        val nested = literals.first { it.text == "\"inner \${x}\"" }
        assertTrue(outer.text.contains("plain \$x line"))

        val holes = nodesInFile(file, T.STRING_HOLE)
        assertEquals("Outer braced hole, nested braced hole, block \$x hole", 3, holes.size)
        val outerHole = holes.first { it.text.startsWith("\${") }
        assertTrue(
            "Nested string literal must be inside the outer hole",
            nodes(outerHole, T.STRING_LITERAL).contains(nested),
        )
        val nestedHole = holes.first { it.text == "\${x}" }
        assertEquals(T.STRING_LITERAL, nestedHole.treeParent.elementType)

        val holeRefs = referencesInsideHoles(file)
        assertEquals(listOf("x", "x"), holeRefs.map { it.text })
        val blockHoleRef = holeRefs.first { it.parent.text == "\$x" }
        assertEquals(T.STRING_HOLE, blockHoleRef.parent.node.elementType)
        assertEquals(outer, blockHoleRef.parent.parent.node)
    }

    fun testDoubleDollarEscapesRawByteCAndTextCreateNoReferences() {
        val code = """
            fn f() -> str {
                let raw = r#"raw ${'$'}x ${'$'}{y}"#
                let bytes = b"${'$'}x ${'$'}{y}"
                let cstr = c"${'$'}x ${'$'}{y}"
                let text = "${'$'}${'$'}who ${'$'}5 ${'$'}{5} \"escaped\" no ${'$'} hole"
                "done"
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertTrue(referencesInsideHoles(file).isEmpty())
        assertTrue(
            "Raw/b/C content, \$\$ and text must create no x/y/who references",
            references(file).none { it.text == "x" || it.text == "y" || it.text == "who" },
        )
        assertEquals("Only \${5} is an interpolation hole", 1, nodesInFile(file, T.STRING_HOLE).size)
        // `text` and `"done"` are interpolated ordinary strings; raw/b/c are opaque.
        assertEquals(2, nodesInFile(file, T.STRING_LITERAL).size)
        assertEquals(1, nodesInFile(file, T.RAW_STRING).size)
        assertEquals(1, nodesInFile(file, T.BYTE_STRING).size)
        assertEquals(1, nodesInFile(file, T.C_STRING).size)
        assertEquals(setOf("f", "raw", "bytes", "cstr", "text"), namedElements(file).mapNotNull { it.name }.toSet())
    }

    fun testStringLiteralsInTitlesConstDefaultsAndAttributes() {
        val code = """
            @derive("${'$'}{derived}")
            const NAME: str = "name ${'$'}{NAME}"
            test "greeting ${'$'}{NAME}" {
                assert true
            }
            prop "p ${'$'}{NAME}" {
                assert true
            }
            fn f(arg: str = "default ${'$'}{NAME}") -> str { "${'$'}{arg}" }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertEquals(6, nodesInFile(file, T.STRING_LITERAL).size)
        // A `$` in the title of a test or property is plain text.
        assertEquals(4, nodesInFile(file, T.STRING_HOLE).size)
        assertEquals(2, nodesInFile(file, T.TEST_DECL).size)

        val holeRefs = referencesInsideHoles(file)
        assertEquals(
            listOf("derived", "NAME", "NAME", "arg"),
            holeRefs.map { it.text },
        )
        val named = namedElements(file).mapNotNull { it.name }.toSet()
        assertTrue(named.containsAll(setOf("NAME", "f", "arg")))
    }

    fun testSemicolonLessAndBlockStringSlotsInTypeAndAttributeContexts() {
        val code = """
            struct Holder<T> { value: T }
            fn f(x: Holder<u64> = Holder { value: "${'$'}{defaultName}" }) -> str {
                "${'$'}{x.value}"
            }
            @derive("${'$'}{derived}")
            struct Other { a: u64 }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val holeRefs = referencesInsideHoles(file)
        assertEquals(listOf("defaultName", "x", "value", "derived"), holeRefs.map { it.text })
        // The string inside the struct-literal default is parsed structurally.
        assertEquals(3, nodesInFile(file, T.STRING_LITERAL).size)
        assertEquals(3, nodesInFile(file, T.STRING_HOLE).size)
        assertTrue(references(file).none { it.text == "name" })
    }

    fun testStringTextCreatesNoBogusNamedElements() {
        val code = """
            fn f(real: u64) -> str {
                let ghost = 1
                let s = "let bogus = 1 fn nope() {} ${'$'}{real}"
                s
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val names = namedElements(file).mapNotNull { it.name }.toSet()
        assertEquals(setOf("f", "real", "ghost", "s"), names)
        assertEquals(listOf("real"), referencesInsideHoles(file).map { it.text })
    }

    // ------------------------------------------------------------------
    // Lookahead isolation
    // ------------------------------------------------------------------

    fun testFatArrowInsideHoleDoesNotTurnBlockIntoClosure() {
        val code = """
            fn f() -> str {
                { "${'$'}{x => x}" }
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "expected one expression in interpolation hole")

        assertTrue(
            "A `=>` inside an interpolation hole must not classify the surrounding brace as a closure",
            nodesInFile(file, T.CLOSURE).isEmpty(),
        )
        val innerBrace = code.indexOf("{ \"\${x => x}\" }")
        assertTrue(
            "The inner brace must be parsed as a BLOCK",
            nodesInFile(file, T.BLOCK).any { it.startOffset == innerBrace },
        )
        assertEquals(listOf("x", "x"), referencesInsideHoles(file).map { it.text })
    }

    fun testFatArrowInsideHoleDoesNotTurnIfBodyIntoHeaderClosure() {
        val code = """
            fn g(cond: bool) -> str {
                if cond { "${'$'}{a => b}" } else { "no" }
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "expected one expression in interpolation hole")
        assertTrue(nodesInFile(file, T.CLOSURE).isEmpty())
        assertEquals(1, nodesInFile(file, T.IF_EXPR).size)
        val bodyBrace = code.indexOf("{ \"\${a => b}\" }")
        assertTrue(nodesInFile(file, T.BLOCK).any { it.startOffset == bodyBrace })
    }

    fun testFatArrowInsideHoleDoesNotTurnStructLiteralIntoClosure() {
        val code = """
            struct Note { msg: str }
            fn h() -> str {
                Note { msg: "${'$'}{a => b}" }.msg
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "expected one expression in interpolation hole")
        assertTrue(nodesInFile(file, T.CLOSURE).isEmpty())
        val literal = nodesInFile(file, T.STRUCT_LITERAL)
        assertEquals(1, literal.size)
        assertTrue(literal.single().text.contains("msg:"))
        assertTrue(literal.single().text.contains("\${a => b}"))
        assertEquals(listOf("a", "b"), referencesInsideHoles(file).map { it.text })
    }

    fun testBracesAndAnglesInsideHolesDoNotBreakHeadersOrTypes() {
        val code = """
            fn f(cond: bool) -> str {
                if "${'$'}{ { a > b } }".len() > 0 { "yes" } else { "no" }
            }
            fn g(x: str = "${'$'}{NAME > OTHER}") -> u64 { 0 }
            fn h() -> u64 {
                let z = foo<u8, u8>("${'$'}{a > b}")
                z
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        assertEquals(1, nodesInFile(file, T.IF_EXPR).size)
        // Three interpolation holes across the header string, the default value and the generic call.
        assertEquals(3, nodesInFile(file, T.STRING_HOLE).size)
        val holeRefs = referencesInsideHoles(file)
        assertEquals(listOf("a", "b", "NAME", "OTHER", "a", "b"), holeRefs.map { it.text })
        // No closure/struct literal should be invented in the `if` header.
        assertTrue(nodesInFile(file, T.CLOSURE).isEmpty())
    }

    // ------------------------------------------------------------------
    // Tolerant recovery
    // ------------------------------------------------------------------

    fun testUnterminatedStringsAndHolesReportErrorsAndConsumeWholeFile() {
        val inputs = listOf(
            "fn f() -> str { \"oops \${x",
            "fn f() -> str { \"a \${ f(\"inner",
            "fn f() -> str { \"\"\"\nline \${x + 1",
            "fn f() -> str { \"a \${ f( }",
            "fn f() -> str { r#\"raw \$x",
        )
        for (code in inputs) {
            val file = configure(code)
            val errors = PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiErrorElement::class.java)
            assertTrue("Malformed string/hole input should report a syntax error: $code", errors.isNotEmpty())
            assertWholeFileConsumed(file)
            assertEquals(code, file.text)
        }
    }

    fun testMalformedHoleStillClosesOuterString() {
        // The hole contains an unclosed paren; INTERP_END must still close the
        // hole at the right place and the trailing `tail` must stay string text.
        val code = "fn f() -> str { \"a \${ f( } tail\" + after }"
        val file = configure(code)
        val errors = PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiErrorElement::class.java)
        assertTrue("Unclosed parenthesis in a hole should report a syntax error", errors.isNotEmpty())
        assertEquals(1, nodesInFile(file, T.STRING_HOLE).size)
        val literal = nodesInFile(file, T.STRING_LITERAL)
        assertEquals(1, literal.size)
        assertTrue(literal.single().text.startsWith("\"a \${ f( } tail\""))
        // `after` is real code again and becomes a reference.
        assertTrue(references(file).any { it.text == "after" })
        assertWholeFileConsumed(file)
    }
}
