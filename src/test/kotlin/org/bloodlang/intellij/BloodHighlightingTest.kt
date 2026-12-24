// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.highlighting.BloodColorSettingsPage
import org.bloodlang.intellij.highlighting.BloodSyntaxHighlighter
import org.bloodlang.intellij.highlighting.BloodTextAttributes

/**
 * Smoke tests for the syntax highlighter, colour settings page and contextual
 * keyword annotator.
 */
class BloodHighlightingTest : BloodLightTestCase() {

    fun testHighlighterMapsTokenKinds() {
        val highlighter = BloodSyntaxHighlighter()
        assertEquals(listOf(BloodTextAttributes.KEYWORD), highlighter.getTokenHighlights(T.KEYWORD).toList())
        assertEquals(listOf(BloodTextAttributes.IDENTIFIER), highlighter.getTokenHighlights(T.IDENTIFIER).toList())
        assertEquals(listOf(BloodTextAttributes.LINE_COMMENT), highlighter.getTokenHighlights(T.LINE_COMMENT).toList())
        assertEquals(listOf(BloodTextAttributes.DOC_COMMENT), highlighter.getTokenHighlights(T.DOC_COMMENT).toList())
        assertEquals(listOf(BloodTextAttributes.NUMBER), highlighter.getTokenHighlights(T.INTEGER).toList())
        assertEquals(listOf(BloodTextAttributes.NUMBER), highlighter.getTokenHighlights(T.FLOAT).toList())
        assertEquals(listOf(BloodTextAttributes.PIN), highlighter.getTokenHighlights(T.PIN).toList())
        assertEquals(listOf(BloodTextAttributes.CHARACTER), highlighter.getTokenHighlights(T.CHAR).toList())
        for (type in listOf(T.STRING, T.BLOCK_STRING, T.BYTE_STRING, T.C_STRING)) {
            assertEquals("Wrong highlight for $type", listOf(BloodTextAttributes.STRING), highlighter.getTokenHighlights(type).toList())
        }
        for (type in listOf(
            T.STRING_START, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
            T.STRING_INTERP_START, T.STRING_NAME_START, T.STRING_INTERP_END,
        )) {
            assertEquals(
                "Wrong highlight for $type",
                listOf(BloodTextAttributes.STRING),
                highlighter.getTokenHighlights(type).toList(),
            )
        }
        assertEquals(listOf(BloodTextAttributes.RAW_STRING), highlighter.getTokenHighlights(T.RAW_STRING).toList())
        assertEquals(listOf(BloodTextAttributes.ATTRIBUTE), highlighter.getTokenHighlights(T.AT).toList())
        assertEquals(listOf(BloodTextAttributes.PARENTHESES), highlighter.getTokenHighlights(T.LPAREN).toList())
        assertEquals(listOf(BloodTextAttributes.BRACES), highlighter.getTokenHighlights(T.LBRACE).toList())
        assertEquals(listOf(BloodTextAttributes.BRACKETS), highlighter.getTokenHighlights(T.LBRACKET).toList())
        assertEquals(listOf(BloodTextAttributes.PUNCTUATION), highlighter.getTokenHighlights(T.DOT).toList())
        for (type in listOf(T.ARROW, T.FAT_ARROW, T.QQ, T.DOTDOT, T.DOTDOT_EQ, T.ELLIPSIS, T.DOLLAR, T.EQEQ, T.AMPAMP, T.PIPE_PIPE, T.SHL_EQ, T.PLUS_EQ)) {
            assertEquals("Wrong highlight for $type", listOf(BloodTextAttributes.OPERATOR), highlighter.getTokenHighlights(type).toList())
        }
        assertEquals(listOf(HighlighterColors.BAD_CHARACTER), highlighter.getTokenHighlights(T.BAD_CHARACTER).toList())
        assertTrue(highlighter.getTokenHighlights(T.WHITE_SPACE).isEmpty())
    }

    fun testHighlighterLexerWalksRealisticCode() {
        val highlighter = BloodSyntaxHighlighter()
        val text = "/// doc\npub fn f(x: u64) -> u64 fails { E } {\n    let s = r#\"raw\"#\n    x + 1\n}\n"
        val lexer = highlighter.highlightingLexer
        lexer.start(text)
        val keyed = HashMap<TextAttributesKey, Int>()
        var sawKeyword = false
        var sawRawString = false
        var sawDocComment = false
        while (lexer.tokenType != null) {
            val type = lexer.tokenType!!
            for (key in highlighter.getTokenHighlights(type)) {
                keyed[key] = (keyed[key] ?: 0) + 1
            }
            if (type === T.KEYWORD) sawKeyword = true
            if (type === T.RAW_STRING) sawRawString = true
            if (type === T.DOC_COMMENT) sawDocComment = true
            lexer.advance()
        }
        assertTrue(sawKeyword)
        assertTrue(sawDocComment)
        assertTrue(sawRawString)
        // `fn` and `let` are hard keywords; `pub` and `fails` are contextual
        // identifiers and are highlighted by the annotator, not the lexer.
        assertTrue((keyed[BloodTextAttributes.KEYWORD] ?: 0) >= 2)
        assertTrue((keyed[BloodTextAttributes.IDENTIFIER] ?: 0) >= 5)
        // The only numeric literal in the sample is `1`; `u64` is an identifier
        // (type name), not a number token.
        assertTrue((keyed[BloodTextAttributes.NUMBER] ?: 0) >= 1)
        assertTrue((keyed[BloodTextAttributes.OPERATOR] ?: 0) >= 3)
    }

    fun testHighlighterLexerWalksDollarPinAndEllipsis() {
        val highlighter = BloodSyntaxHighlighter()
        val text = "let a = \$x\nlet b = \$(x)\nlet c = f@#c4ed1b22(1)\nlet d = ...\n"
        val lexer = highlighter.highlightingLexer
        lexer.start(text)
        val types = ArrayList<IElementType>()
        val keyed = HashMap<TextAttributesKey, Int>()
        while (lexer.tokenType != null) {
            val type = lexer.tokenType!!
            types.add(type)
            for (key in highlighter.getTokenHighlights(type)) {
                keyed[key] = (keyed[key] ?: 0) + 1
            }
            lexer.advance()
        }
        assertTrue("Expected DOLLAR tokens", types.count { it === T.DOLLAR } >= 2)
        assertTrue("Expected one PIN token", types.count { it === T.PIN } == 1)
        assertTrue("Expected one ELLIPSIS token", types.count { it === T.ELLIPSIS } == 1)
        assertTrue("Valid $ / pin / ellipsis syntax must not produce bad characters", types.none { it === T.BAD_CHARACTER })
        assertTrue((keyed[BloodTextAttributes.PIN] ?: 0) == 1)
        assertTrue((keyed[BloodTextAttributes.OPERATOR] ?: 0) >= 2)
    }

    fun testHighlighterLexerColorsCodeInsideInterpolationHoles() {
        val highlighter = BloodSyntaxHighlighter()
        val text = "let s = \"hi \$name \${n + 1} \$\$\"\n" +
            "let t = \"a \${f(\"inner \${x}\")} b\"\n" +
            "let raw = r#\"\$x \${n + 1}\"#\n" +
            "let bytes = b\"\$x\"\n"
        val lexer = highlighter.highlightingLexer
        lexer.start(text)
        data class Seen(val text: String, val type: IElementType, val attrs: List<TextAttributesKey>)
        val seen = ArrayList<Seen>()
        val keyed = HashMap<TextAttributesKey, Int>()
        while (lexer.tokenType != null) {
            val type = lexer.tokenType!!
            val attrs = highlighter.getTokenHighlights(type).toList()
            for (key in attrs) keyed[key] = (keyed[key] ?: 0) + 1
            seen.add(Seen(text.substring(lexer.tokenStart, lexer.tokenEnd), type, attrs))
            lexer.advance()
        }

        fun only(tokenText: String, occurrence: Int = 0): Seen {
            val matches = seen.filter { it.text == tokenText }
            assertTrue("Expected token '$tokenText' in ${seen.map { it.text }}", matches.size > occurrence)
            return matches[occurrence]
        }

        // String structure is highlighted as string.
        assertEquals(listOf(BloodTextAttributes.STRING), only("\"").attrs)
        assertEquals(listOf(BloodTextAttributes.STRING), only("\${").attrs)
        assertEquals(listOf(BloodTextAttributes.STRING), only("\$").attrs)
        assertEquals(listOf(BloodTextAttributes.STRING), only("}").attrs)
        assertEquals(listOf(BloodTextAttributes.STRING), only("\$\$").attrs)

        // Code inside `${...}` and `$name` uses normal code colours, not string colours.
        assertEquals(T.IDENTIFIER, only("name").type)
        assertEquals(listOf(BloodTextAttributes.IDENTIFIER), only("name").attrs)
        assertEquals(T.IDENTIFIER, only("n").type)
        assertEquals(listOf(BloodTextAttributes.IDENTIFIER), only("n").attrs)
        assertEquals(T.PLUS, only("+").type)
        assertEquals(listOf(BloodTextAttributes.OPERATOR), only("+").attrs)
        assertEquals(T.INTEGER, only("1").type)
        assertEquals(listOf(BloodTextAttributes.NUMBER), only("1").attrs)
        // Nested string inside a hole returns to string colours, and its own hole is code again.
        assertEquals(T.STRING_TEXT, only("inner ").type)
        assertEquals(listOf(BloodTextAttributes.STRING), only("inner ").attrs)
        assertEquals(T.IDENTIFIER, only("x").type)
        assertEquals(listOf(BloodTextAttributes.IDENTIFIER), only("x").attrs)

        // Raw and byte strings stay opaque: no interpolation structure from their contents.
        val raw = only("r#\"\$x \${n + 1}\"#")
        assertEquals(T.RAW_STRING, raw.type)
        assertEquals(listOf(BloodTextAttributes.RAW_STRING), raw.attrs)
        val bytes = only("b\"\$x\"")
        assertEquals(T.BYTE_STRING, bytes.type)
        assertEquals(listOf(BloodTextAttributes.STRING), bytes.attrs)

        // No `$` inside strings leaked out as the code DOLLAR operator.
        assertTrue("No DOLLAR token expected in interpolation-only text", seen.none { it.type === T.DOLLAR })
        assertTrue("No BAD_CHARACTER expected", seen.none { it.type === T.BAD_CHARACTER })
        assertTrue((keyed[BloodTextAttributes.STRING] ?: 0) >= 8)
        assertTrue((keyed[BloodTextAttributes.IDENTIFIER] ?: 0) >= 5)
    }

    fun testColorSettingsPageMetadata() {
        val page = BloodColorSettingsPage()
        assertEquals("Blood", page.displayName)
        assertTrue(page.highlighter is BloodSyntaxHighlighter)
        assertTrue("Expected attribute descriptors", page.attributeDescriptors.size >= 10)
        assertEquals(BloodTextAttributes.CONTEXTUAL_KEYWORD, page.additionalHighlightingTagToDescriptorMap["ck"])
        assertEquals(BloodTextAttributes.ATTRIBUTE, page.additionalHighlightingTagToDescriptorMap["attr"])
        assertTrue(page.colorDescriptors.isEmpty())

        val descriptors = page.attributeDescriptors.map { it.key }.toSet()
        for (key in listOf(
            BloodTextAttributes.KEYWORD, BloodTextAttributes.CONTEXTUAL_KEYWORD, BloodTextAttributes.IDENTIFIER,
            BloodTextAttributes.ATTRIBUTE, BloodTextAttributes.NUMBER, BloodTextAttributes.PIN, BloodTextAttributes.STRING,
            BloodTextAttributes.RAW_STRING, BloodTextAttributes.CHARACTER, BloodTextAttributes.LINE_COMMENT,
            BloodTextAttributes.DOC_COMMENT, BloodTextAttributes.OPERATOR, BloodTextAttributes.PUNCTUATION,
            BloodTextAttributes.PARENTHESES, BloodTextAttributes.BRACES, BloodTextAttributes.BRACKETS,
        )) {
            assertTrue("Missing attribute descriptor for $key", descriptors.contains(key))
        }

        val demo = page.demoText
        assertTrue("Demo text should be non-empty", demo.isNotBlank())
        assertTrue("Demo should showcase contextual keywords", demo.contains("<ck>pub</ck>"))
        assertTrue("Demo should showcase attributes", demo.contains("<attr>derive</attr>"))
        assertTrue("Demo should showcase raw identifiers", demo.contains("r#type"))
        assertTrue("Demo should showcase raw strings", demo.contains("r#\"raw \"quotes\" stay verbatim\"#"))
    }

    fun testColorSettingsDemoTextParsesCleanly() {
        val plain = BloodColorSettingsPage().demoText.replace(Regex("</?[a-z]{2,4}>"), "")
        val file = configureNamed("demo.blood", plain)
        assertNoErrors(file)
        val names = namedElements(file).mapNotNull { it.name }.toSet()
        for (expected in listOf("Line", "Status", "MAX_LINES", "PREFIX", "TooBig", "Priced", "Greeter", "Plain", "Quiet", "Percent", "price", "checked", "label")) {
            assertTrue("Demo should declare $expected, got $names", names.contains(expected))
        }
        // The colour page demo and the bundled example file are the same source.
        assertEquals(plain, plainDemoText())
        assertTrue(plain.contains("\"\"\""))
    }

    fun testAnnotatorHighlightsContextualKeywordsOnlyInContext() {
        val file = configure(
            """
            pub fn f(x: u64) -> u64 {
                let is = x;
                is
            }
            """.trimIndent(),
        )
        val infos = myFixture.doHighlighting()

        val pubStart = file.text.indexOf("pub")
        assertTrue(
            "Expected an information highlight on contextual `pub`",
            infos.any { it.startOffset == pubStart && it.endOffset == pubStart + 3 && it.severity == HighlightSeverity.INFORMATION },
        )

        // `is` used as a binder and as a variable must stay a plain identifier.
        val binderStart = file.text.indexOf("let is") + 4
        assertTrue(
            "let binder `is` must not be highlighted as a contextual keyword",
            infos.none { it.startOffset == binderStart && it.endOffset == binderStart + 2 },
        )
        val useStart = file.text.lastIndexOf("is")
        assertTrue(
            "identifier use `is` must not be highlighted as a contextual keyword",
            infos.none { it.startOffset == useStart && it.endOffset == useStart + 2 },
        )
    }

    fun testAnnotatorHighlightsAttributeNames() {
        val file = configure(
            """
            @derive(Copy, Eq)
            pub struct P { x: u64 }
            """.trimIndent(),
        )
        val infos = myFixture.doHighlighting()
        val deriveStart = file.text.indexOf("derive")
        assertTrue(
            "Expected an information highlight on the attribute name `derive`",
            infos.any { it.startOffset == deriveStart && it.endOffset == deriveStart + "derive".length && it.severity == HighlightSeverity.INFORMATION },
        )
        // Attribute arguments are not highlighted as attribute names.
        val copyStart = file.text.indexOf("Copy")
        assertTrue(
            "Attribute arguments should not be highlighted as attribute names",
            infos.none { it.startOffset == copyStart && it.endOffset == copyStart + 4 },
        )
    }

    fun testAnnotatorHighlightsIsOperatorButNotMemberName() {
        val file = configure(
            """
            fn f(x: Option<u64>) -> bool {
                let ok = x is .Some(1)
                let y = Foo { is: ok }
                ok
            }
            """.trimIndent(),
        )
        val infos = myFixture.doHighlighting()
        val isOperator = file.text.indexOf("x is") + 2
        assertTrue(
            "Infix `is` should be highlighted as a contextual keyword",
            infos.any { it.startOffset == isOperator && it.endOffset == isOperator + 2 && it.severity == HighlightSeverity.INFORMATION },
        )
        val isLabel = file.text.indexOf("is: ok")
        assertTrue(
            "Field label `is` must not be highlighted as a contextual keyword",
            infos.none { it.startOffset == isLabel && it.forcedTextAttributesKey == BloodTextAttributes.CONTEXTUAL_KEYWORD },
        )
    }
}
