// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure lexer tests (no IDE fixture needed).
 */
class BloodLexerTest {

    private data class Token(
        val type: IElementType,
        val text: String,
        val start: Int,
        val end: Int,
        val stateBefore: Int,
        val stateAfter: Int,
    )

    private fun lex(
        text: String,
        start: Int = 0,
        end: Int = text.length,
        initialState: Int = 0,
    ): List<Token> {
        val lexer = BloodLexer()
        lexer.start(text, start, end, initialState)
        val result = ArrayList<Token>()
        var stateBefore = initialState
        var guard = 0
        while (lexer.tokenType != null && guard++ < 10_000) {
            val type = lexer.tokenType!!
            val tokenStart = lexer.tokenStart
            val tokenEnd = lexer.tokenEnd
            val stateAfter = lexer.state
            result.add(Token(type, text.substring(tokenStart, tokenEnd), tokenStart, tokenEnd, stateBefore, stateAfter))
            stateBefore = stateAfter
            lexer.advance()
        }
        return result
    }

    private fun significant(text: String): List<Pair<String, IElementType>> =
        lex(text).filter { it.type !== T.WHITE_SPACE }.map { it.text to it.type }

    private fun types(text: String): List<IElementType> =
        lex(text).filter { it.type !== T.WHITE_SPACE }.map { it.type }

    private val STRING_PIECE_TYPES = setOf(
        T.STRING_START, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
        T.STRING_INTERP_START, T.STRING_NAME_START, T.STRING_INTERP_END,
    )

    /** All string-structure tokens of [text] in order (holes' inner code excluded unless it is a nested string). */
    private fun stringPieces(text: String): List<Pair<String, IElementType>> =
        lex(text).filter { it.type in STRING_PIECE_TYPES }.map { it.text to it.type }

    private fun assertStateBounded(tokens: List<Token>, label: String) {
        for (token in tokens) {
            assertTrue("$label: negative stateBefore ${token.stateBefore}", token.stateBefore >= 0)
            assertTrue("$label: negative stateAfter ${token.stateAfter}", token.stateAfter >= 0)
            assertTrue(
                "$label: frame depth ${BloodLexer.frameDepth(token.stateAfter)} exceeds MAX_FRAMES",
                BloodLexer.frameDepth(token.stateAfter) <= BloodLexer.MAX_FRAMES,
            )
        }
    }

    private fun assertCovers(text: String, tokens: List<Token>) {
        var expected = 0
        for (token in tokens) {
            assertEquals("Gap/overlap before token '${token.text}'", expected, token.start)
            assertTrue("Empty token ${token.type} at ${token.start}", token.end > token.start)
            expected = token.end
        }
        assertEquals("Tokens must cover the whole input", text.length, expected)
    }

    /**
     * The core incremental-lexer invariant: restarting with the state recorded
     * before any token must reproduce the entire remaining token stream,
     * including every state value and offset.
     */
    private fun assertRestartAtEveryToken(text: String) {
        val all = lex(text)
        assertCovers(text, all)
        assertStateBounded(all, text)
        for (i in all.indices) {
            val token = all[i]
            val restarted = lex(text, token.start, text.length, token.stateBefore)
            assertEquals(
                "Restart mismatch at token $i (${token.type} '${token.text}', stateBefore=${token.stateBefore})",
                all.subList(i, all.size),
                restarted,
            )
        }
    }

    @Test
    fun testHardKeywordsAreKeywordTokens() {
        val hard = listOf(
            "_", "namespace", "priv", "fn", "struct", "enum", "const", "test", "requires", "ensures",
            "view", "mut", "move", "let", "if", "else", "match", "loop", "for", "recur", "continue",
            "while", "return", "break", "region", "self", "Self", "true", "false",
        )
        for (word in hard) {
            val tokens = lex(word)
            assertEquals("$word should be a single token", 1, tokens.size)
            assertEquals("$word should be KEYWORD", T.KEYWORD, tokens[0].type)
        }
    }

    @Test
    fun testContextualWordsAndRawIdentifiersAreIdentifiers() {
        val contextual = listOf(
            "pub", "is", "as", "in", "where", "from", "needs", "fails", "catch", "extern", "service",
            "layer", "bundle", "default", "trait", "impl", "type", "linear", "defer", "copy", "errdefer",
            "shareable", "prop", "assert", "fail", "try", "provide", "scope", "fork", "all", "race",
            "quote", "race_ok", "with_timeout", "dyn", "buf", "simd", "String", "Substring", "bool", "str", "u64", "f64",
        )
        for (word in contextual) {
            val tokens = lex(word)
            assertEquals("$word should be a single token", 1, tokens.size)
            assertEquals("$word must stay an IDENTIFIER", T.IDENTIFIER, tokens[0].type)
        }
    }

    @Test
    fun testRawIdentifiersAreSingleIdentifierTokens() {
        val tokens = lex("r#region r#let r#type r#_x")
        val nonWs = tokens.filter { it.type !== T.WHITE_SPACE }
        assertEquals(4, nonWs.size)
        assertEquals("r#region", nonWs[0].text)
        assertEquals("r#let", nonWs[1].text)
        assertEquals("r#type", nonWs[2].text)
        assertEquals("r#_x", nonWs[3].text)
        for (token in nonWs) {
            assertEquals(T.IDENTIFIER, token.type)
        }
        // A keyword followed by '#' is never keyword + raw identifier: `r` is an
        // identifier, then `#` is a bad character.
        val broken = significant("r#1")
        assertEquals("r" to T.IDENTIFIER, broken[0])
        assertEquals("#" to T.BAD_CHARACTER, broken[1])
    }

    @Test
    fun testKeywordsAndRawIdentifiersInContext() {
        val pairs = significant("fn pub is r#type r#region region true _")
        assertEquals(
            listOf(
                "fn" to T.KEYWORD,
                "pub" to T.IDENTIFIER,
                "is" to T.IDENTIFIER,
                "r#type" to T.IDENTIFIER,
                "r#region" to T.IDENTIFIER,
                "region" to T.KEYWORD,
                "true" to T.KEYWORD,
                "_" to T.KEYWORD,
            ),
            pairs,
        )
    }

    @Test
    fun testCommentsAndNoBlockComments() {
        val text = "// line\n/// doc\n//// doc too\n/* still not a comment */"
        val pairs = significant(text)
        assertEquals("// line" to T.LINE_COMMENT, pairs[0])
        assertEquals("/// doc" to T.DOC_COMMENT, pairs[1])
        assertEquals("//// doc too" to T.DOC_COMMENT, pairs[2])
        // `/*` is slash-star, never a block comment.
        assertEquals("/" to T.SLASH, pairs[3])
        assertEquals("*" to T.STAR, pairs[4])
        assertEquals("still" to T.IDENTIFIER, pairs[5])
        assertEquals("*" to T.STAR, pairs[pairs.size - 2])
        assertEquals("/" to T.SLASH, pairs[pairs.size - 1])
        // `///+` is doc, plain `//` is not.
        assertEquals(listOf(T.LINE_COMMENT, T.DOC_COMMENT), types("// a\n/// b"))
    }

    @Test
    fun testShebangOnlyAtByteZero() {
        val tokens = lex("#!/usr/bin/env blood\nfn f() {}")
        assertEquals(T.SHEBANG, tokens[0].type)
        assertEquals("#!/usr/bin/env blood", tokens[0].text)
        assertEquals(0, tokens[0].start)
        assertEquals(T.KEYWORD, tokens.first { it.type !== T.WHITE_SPACE && it.type !== T.SHEBANG }.type)
        // A `#!` that is not at offset 0 is not a shebang.
        val notShebang = lex("let x = 1\n#!")
        assertTrue(notShebang.none { it.type === T.SHEBANG })
    }

    @Test
    fun testOrdinaryStringTokenContract() {
        assertEquals(
            listOf("\"" to T.STRING_START, "hello" to T.STRING_TEXT, "\"" to T.STRING_END),
            significant("\"hello\""),
        )
        // Empty strings emit no zero-length STRING_TEXT.
        assertEquals(listOf("\"" to T.STRING_START, "\"" to T.STRING_END), significant("\"\""))

        // Escaped quote is one STRING_ESCAPE and does not terminate the string.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "a " to T.STRING_TEXT,
                "\\\"" to T.STRING_ESCAPE,
                " b" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "+" to T.PLUS,
                "c" to T.IDENTIFIER,
            ),
            significant("\"a \\\" b\" + c"),
        )

        // Escape forms stay opaque.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\\n" to T.STRING_ESCAPE,
                "\\x41" to T.STRING_ESCAPE,
                "\\u{1F600}" to T.STRING_ESCAPE,
                "\\\\" to T.STRING_ESCAPE,
                "\"" to T.STRING_END,
            ),
            significant("\"\\n\\x41\\u{1F600}\\\\\""),
        )
        // Malformed escapes are tolerated as opaque STRING_ESCAPE tokens.
        // `\$` is not an official escape, but it must never open a hole.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\\$" to T.STRING_ESCAPE,
                "name" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"\\\$name\""),
        )
    }

    @Test
    fun testOrdinaryInterpolationHoles() {
        // $name, ${expr} and $$ in one string.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "hi " to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "name" to T.IDENTIFIER,
                " (" to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "n" to T.IDENTIFIER,
                "+" to T.PLUS,
                "1" to T.INTEGER,
                "}" to T.STRING_INTERP_END,
                ") " to T.STRING_TEXT,
                "\$\$" to T.STRING_ESCAPE,
                "\"" to T.STRING_END,
            ),
            significant("\"hi \$name (\${n + 1}) \$\$\""),
        )

        // A bare name stops at the first non-word character: "$user.name" is user + ".name".
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\$" to T.STRING_NAME_START,
                "user" to T.IDENTIFIER,
                ".name" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"\$user.name\""),
        )

        // $$ is a literal dollar: "$$name" is not a hole, and "$$${n}" is $$ then ${n}.
        assertEquals(
            listOf("\"" to T.STRING_START, "\$\$" to T.STRING_ESCAPE, "name" to T.STRING_TEXT, "\"" to T.STRING_END),
            significant("\"\$\$name\""),
        )
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\$\$" to T.STRING_ESCAPE,
                "\${" to T.STRING_INTERP_START,
                "n" to T.IDENTIFIER,
                "}" to T.STRING_INTERP_END,
                "\"" to T.STRING_END,
            ),
            significant("\"\$\$\${n}\""),
        )

        // $ before anything else is plain text.
        assertEquals(listOf("\"" to T.STRING_START, "5\$" to T.STRING_TEXT, "\"" to T.STRING_END), significant("\"5\$\""))
        assertEquals(listOf("\"" to T.STRING_START, "\$5" to T.STRING_TEXT, "\"" to T.STRING_END), significant("\"\$5\""))
        assertEquals(listOf("\"" to T.STRING_START, "\$" to T.STRING_TEXT, "\"" to T.STRING_END), significant("\"\$\""))

        // Keyword spellings after $ are lexed as one IDENTIFIER leaf (the parser decides validity).
        assertEquals(
            listOf("\"" to T.STRING_START, "\$" to T.STRING_NAME_START, "if" to T.IDENTIFIER, "\"" to T.STRING_END),
            significant("\"\$if\""),
        )
        assertEquals(
            listOf("\"" to T.STRING_START, "\$" to T.STRING_NAME_START, "self" to T.IDENTIFIER, "\"" to T.STRING_END),
            significant("\"\$self\""),
        )
        // $r#type is $r then text "#type"; raw identifier leaves stay inside ${...}.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\$" to T.STRING_NAME_START,
                "r" to T.IDENTIFIER,
                "#type" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"\$r#type\""),
        )

        // Empty braced holes are structurally valid tokens.
        assertEquals(
            listOf("\"" to T.STRING_START, "\${" to T.STRING_INTERP_START, "}" to T.STRING_INTERP_END, "\"" to T.STRING_END),
            significant("\"\${}\""),
        )

        // Adjacent holes create separate hole delimiters and no empty text token.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\${" to T.STRING_INTERP_START, "x" to T.IDENTIFIER, "}" to T.STRING_INTERP_END,
                "\${" to T.STRING_INTERP_START, "y" to T.IDENTIFIER, "}" to T.STRING_INTERP_END,
                "\"" to T.STRING_END,
            ),
            significant("\"\${x}\${y}\""),
        )
    }

    @Test
    fun testInterpolationHolesNestStringsBracesAndChars() {
        // A quote inside a ${...} hole opens a nested string and does not terminate the outer string.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\${" to T.STRING_INTERP_START,
                "x" to T.IDENTIFIER,
                "??" to T.QQ,
                "\"" to T.STRING_START,
                "anon" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "}" to T.STRING_INTERP_END,
                " and " to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "y" to T.IDENTIFIER,
                "\"" to T.STRING_END,
            ),
            significant("\"\${x ?? \"anon\"} and \$y\""),
        )

        // Holes contain nested braces, a char literal, a nested string and match syntax.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "a " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "match" to T.KEYWORD,
                "x" to T.IDENTIFIER,
                "{" to T.LBRACE,
                "." to T.DOT,
                "A" to T.IDENTIFIER,
                "=>" to T.FAT_ARROW,
                "'{'" to T.CHAR,
                "," to T.COMMA,
                "_" to T.KEYWORD,
                "=>" to T.FAT_ARROW,
                "\"" to T.STRING_START,
                "}" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "}" to T.RBRACE,
                "}" to T.STRING_INTERP_END,
                " b" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"a \${ match x { .A => '{', _ => \"}\" } } b\""),
        )

        // A nested string inside a hole may itself contain a hole.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "\${" to T.STRING_INTERP_START,
                "\"" to T.STRING_START,
                "inner " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "x" to T.IDENTIFIER,
                "}" to T.STRING_INTERP_END,
                "\"" to T.STRING_END,
                "}" to T.STRING_INTERP_END,
                "\"" to T.STRING_END,
            ),
            significant("\"\${\"inner \${x}\"}\""),
        )

        // A block string nested inside a hole; the hole continues after its closer.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "a " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "  inner\n" to T.STRING_TEXT,
                "  " to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "\n" to T.STRING_TEXT,
                "  \"\"\"" to T.STRING_END,
                "}" to T.STRING_INTERP_END,
                " b" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            stringPieces("\"a \${\"\"\"\n  inner\n  \$x\n  \"\"\"} b\""),
        )
        assertTrue(
            "The short hole inside the nested block string must still reference x",
            lex("\"a \${\"\"\"\n  inner\n  \$x\n  \"\"\"} b\"").any { it.type === T.IDENTIFIER && it.text == "x" },
        )
    }

    @Test
    fun testMultilineOrdinaryStringsAndHoles() {
        // Ordinary strings may contain literal raw newlines in STRING_TEXT.
        val text = "\"line one\nline two\"\nlet x = 1"
        val tokens = lex(text)
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "line one\nline two" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "let" to T.KEYWORD,
                "x" to T.IDENTIFIER,
                "=" to T.EQ,
                "1" to T.INTEGER,
            ),
            significant(text),
        )
        val startToken = tokens.first { it.type === T.STRING_START }
        assertEquals(BloodLexer.FRAME_ORDINARY, BloodLexer.topFrame(startToken.stateAfter))
        assertEquals(1, BloodLexer.frameDepth(startToken.stateAfter))
        assertEquals(0, tokens.last().stateAfter)
        assertTrue(tokens.none { it.type === T.BAD_CHARACTER })

        // An interpolation hole may span physical lines.
        val holeText = "\"start \${\n  x + 1\n} end\" + y"
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "start " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "x" to T.IDENTIFIER,
                "+" to T.PLUS,
                "1" to T.INTEGER,
                "}" to T.STRING_INTERP_END,
                " end" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "+" to T.PLUS,
                "y" to T.IDENTIFIER,
            ),
            significant(holeText),
        )

        // A nested ordinary string inside a hole may span lines too.
        val nestedText = "\"a \${ f(\"inner\nline\") } b\" + z"
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "a " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "f" to T.IDENTIFIER,
                "(" to T.LPAREN,
                "\"" to T.STRING_START,
                "inner\nline" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                ")" to T.RPAREN,
                "}" to T.STRING_INTERP_END,
                " b" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "+" to T.PLUS,
                "z" to T.IDENTIFIER,
            ),
            significant(nestedText),
        )

        // An unterminated ordinary string reaches EOF and RETAINS its state so an
        // incremental restart after later typing resumes inside the string.
        val unterminated = lex("\"oops\nno closing quote")
        assertEquals(2, unterminated.size)
        assertEquals(T.STRING_START, unterminated[0].type)
        assertEquals(T.STRING_TEXT, unterminated[1].type)
        assertEquals("oops\nno closing quote", unterminated[1].text)
        assertEquals(BloodLexer.FRAME_ORDINARY, BloodLexer.topFrame(unterminated.last().stateAfter))
        assertEquals(1, BloodLexer.frameDepth(unterminated.last().stateAfter))
        assertTrue(unterminated.none { it.type === T.BAD_CHARACTER })

        // Appending a closing quote and resuming from the retained state works.
        val extended = "\"oops\nno closing quote\" + after"
        val resumed = lex(extended, unterminated.last().start + unterminated.last().text.length, extended.length, unterminated.last().stateAfter)
        assertEquals(T.STRING_END, resumed[0].type)
        assertEquals("\"", resumed[0].text)
        assertTrue(resumed.any { it.type === T.IDENTIFIER && it.text == "after" })
    }

    @Test
    fun testByteAndCStringsAllowRawNewlines() {
        val text = "b\"line1\nline2\" c\"one\ntwo\" 'a'"
        val tokens = lex(text).filter { it.type !== T.WHITE_SPACE }
        assertEquals(
            listOf(
                "b\"line1\nline2\"" to T.BYTE_STRING,
                "c\"one\ntwo\"" to T.C_STRING,
                "'a'" to T.CHAR,
            ),
            tokens.map { it.text to it.type },
        )
        // Unterminated byte/C strings reach EOF in one token with state 0.
        for (source in listOf("b\"one\ntwo", "c\"one\ntwo")) {
            val unterminated = lex(source)
            assertEquals(1, unterminated.size)
            assertEquals(source, unterminated[0].text)
            assertEquals(0, unterminated[0].stateAfter)
        }
    }

    @Test
    fun testCharLiteralsStillRejectNewlines() {
        val normal = lex("'a\n'b'")
        assertEquals(listOf("'a", "'b'"), normal.filter { it.type === T.CHAR }.map { it.text })
        assertTrue(normal.none { it.type === T.CHAR && it.text.contains('\n') })

        // A backslash right before a line break must not let a char literal cross it.
        val escapedLineEnd = lex("'\\\n'")
        val chars = escapedLineEnd.filter { it.type === T.CHAR }
        assertEquals("'\\", chars.first().text)
        assertTrue(chars.none { it.text.contains('\n') })
    }

    @Test
    fun testDollarAndPinTokens() {
        assertEquals(listOf("\$" to T.DOLLAR, "x" to T.IDENTIFIER), significant("\$x"))
        assertEquals(
            listOf("\$" to T.DOLLAR, "(" to T.LPAREN, "x" to T.IDENTIFIER, ")" to T.RPAREN),
            significant("\$(x)"),
        )

        val pinned = significant("f@#c4ed1b22(1)")
        assertEquals(
            listOf(
                "f" to T.IDENTIFIER,
                "@#c4ed1b22" to T.PIN,
                "(" to T.LPAREN,
                "1" to T.INTEGER,
                ")" to T.RPAREN,
            ),
            pinned,
        )
        assertTrue(pinned.none { it.second === T.BAD_CHARACTER })
        assertEquals(listOf("@#C4ED" to T.PIN), significant("@#C4ED"))

        // `@#` without hash digits is not a pin: `@` then bad `#`.
        assertEquals(listOf("@" to T.AT, "#" to T.BAD_CHARACTER), significant("@#"))

        // `$` inside a string is interpolation structure, while `$` in code is DOLLAR.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "hi " to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "x" to T.IDENTIFIER,
                "\"" to T.STRING_END,
                "+" to T.PLUS,
                "\$" to T.DOLLAR,
                "y" to T.IDENTIFIER,
            ),
            significant("\"hi \$x\" + \$y"),
        )
    }

    @Test
    fun testTupleIndexesAfterADotAcrossBlanksAndComments() {
        val split = listOf("t", ".", "0", ".", "1")
        for (gap in listOf(" ", "\t", "\n    ", " // outer\n", "\n// one\n\n  // two. // three\n")) {
            val code = "t.${gap}0.1"
            assertEquals(code, split, significant(code).map { it.first }.filterNot { it.startsWith("//") })
            assertRestartAtEveryToken(code)
        }
        for (code in listOf("0.. 1.5", "t. 0\n1.5", "t.\n/// doc\n1.5", "a // b.\n1.5")) {
            assertEquals(code, "1.5" to T.FLOAT, significant(code).last())
        }
    }

    fun testEllipsisAndMemberDotNumberIndexes() {
        assertEquals(listOf("..." to T.ELLIPSIS), significant("..."))
        assertEquals(listOf(".." to T.DOTDOT), significant(".."))
        assertEquals(listOf("..=" to T.DOTDOT_EQ), significant("..="))

        // Tuple indexes after a member dot never take a fractional part.
        assertEquals(
            listOf(
                "pair" to T.IDENTIFIER, "." to T.DOT, "1" to T.INTEGER,
                "." to T.DOT, "0" to T.INTEGER,
            ),
            significant("pair.1.0"),
        )
        assertEquals(
            listOf("t" to T.IDENTIFIER, "." to T.DOT, "1" to T.INTEGER, "." to T.DOT, "f" to T.IDENTIFIER),
            significant("t.1.f"),
        )
        assertEquals(
            listOf("a" to T.IDENTIFIER, "." to T.DOT, "1" to T.INTEGER),
            significant("a.1"),
        )

        // Normal floats and range endpoints still lex as floats.
        assertEquals(listOf("1.5" to T.FLOAT), significant("1.5"))
        assertEquals(
            listOf(
                "x" to T.IDENTIFIER, "." to T.DOT, "1" to T.INTEGER,
                ".." to T.DOTDOT, "2.5" to T.FLOAT,
            ),
            significant("x.1..2.5"),
        )
    }

    @Test
    fun testTypeHeadWordsIncludeStringAndSubstring() {
        assertEquals(setOf("dyn", "buf", "simd", "String", "Substring"), T.TYPE_HEAD_WORDS)
    }

    @Test
    fun testInterpolationHolesNestOpaqueStrings() {
        // Raw strings inside ${...} may contain quotes and braces; they are one
        // RAW_STRING token and never end the hole or the outer string early.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "hi " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "f" to T.IDENTIFIER,
                "(" to T.LPAREN,
                "r#\"a\"b\"#" to T.RAW_STRING,
                ")" to T.RPAREN,
                "}" to T.STRING_INTERP_END,
                " tail" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"hi \${f(r#\"a\"b\"#)} tail\""),
        )
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "hi " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "f" to T.IDENTIFIER,
                "(" to T.LPAREN,
                "r#\"}\"#" to T.RAW_STRING,
                ")" to T.RPAREN,
                "}" to T.STRING_INTERP_END,
                " tail" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"hi \${f(r#\"}\"#)} tail\""),
        )
        // Raw identifiers inside a hole are not raw-string prefixes.
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "hi " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "r#type" to T.IDENTIFIER,
                "}" to T.STRING_INTERP_END,
                " tail" to T.STRING_TEXT,
                "\"" to T.STRING_END,
            ),
            significant("\"hi \${ r#type } tail\""),
        )

        // Byte, C and raw strings inside holes are opaque: `$`, quote and `}` stay
        // inside their token, and the hole closes only at the real closing brace.
        for ((literal, type) in listOf(
            "b\"\$x}\"" to T.BYTE_STRING,
            "c\"\$x}\"" to T.C_STRING,
            "r#\"\$x}\"#" to T.RAW_STRING,
        )) {
            val source = "\"\${${literal}} tail\""
            assertEquals(
                source,
                listOf(
                    "\"" to T.STRING_START,
                    "\${" to T.STRING_INTERP_START,
                    literal to type,
                    "}" to T.STRING_INTERP_END,
                    " tail" to T.STRING_TEXT,
                    "\"" to T.STRING_END,
                ),
                significant(source),
            )
        }

        // A multi-line raw string inside a hole keeps the hole frame alive and
        // resumes code after its closing hash.
        val multilineRawInHole = "\"before \${ f(r##\"first\nsecond } quote\nend\"##) } after\" + tail"
        assertEquals(
            listOf(
                "\"" to T.STRING_START,
                "before " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "f" to T.IDENTIFIER,
                "(" to T.LPAREN,
                "r##\"first\n" to T.RAW_STRING,
                "second } quote\n" to T.RAW_STRING,
                "end\"##" to T.RAW_STRING,
                ")" to T.RPAREN,
                "}" to T.STRING_INTERP_END,
                " after" to T.STRING_TEXT,
                "\"" to T.STRING_END,
                "+" to T.PLUS,
                "tail" to T.IDENTIFIER,
            ),
            significant(multilineRawInHole),
        )
        // The raw chunks inside the hole keep the hole frame in their state.
        val rawChunks = lex(multilineRawInHole).filter { it.type === T.RAW_STRING }
        assertEquals(3, rawChunks.size)
        assertEquals(BloodLexer.FRAME_HOLE, BloodLexer.topFrame(rawChunks[0].stateAfter))
        assertEquals(2, BloodLexer.frameDepth(rawChunks[0].stateAfter))
        assertEquals(2, BloodLexer.rawHashes(rawChunks[0].stateAfter))
        assertEquals(rawChunks[0].stateAfter, rawChunks[1].stateBefore)
        assertEquals(rawChunks[1].stateAfter, rawChunks[2].stateBefore)
        assertTrue(BloodLexer.rawHashes(rawChunks[2].stateAfter) == -1)
        assertEquals(BloodLexer.FRAME_HOLE, BloodLexer.topFrame(rawChunks[2].stateAfter))
        assertRestartAtEveryToken(multilineRawInHole)
    }

    @Test
    fun testRawStringsWithHashes() {
        assertEquals(
            listOf("r\"raw \\n \$notinterp\"" to T.RAW_STRING),
            significant("r\"raw \\n \$notinterp\""),
        )
        val hashed = "r#\"raw \"quoted\" with # hash\"#"
        assertEquals(listOf(hashed to T.RAW_STRING), significant(hashed))
        val twoHashes = "r##\"a \"# b\"##"
        assertEquals(listOf(twoHashes to T.RAW_STRING), significant(twoHashes))

        // Raw strings have no escapes: a backslash does not escape the closing quote.
        assertEquals(listOf("r\"a\\\"" to T.RAW_STRING), significant("r\"a\\\""))
        // And no interpolation: `$x` stays content.
        assertEquals(listOf("r\"a \$x\"" to T.RAW_STRING), significant("r\"a \$x\""))

        // `r` not followed by a quote or `#ident` is an ordinary identifier.
        assertEquals(
            listOf("r" to T.IDENTIFIER, "+" to T.PLUS, "return" to T.KEYWORD),
            significant("r + return"),
        )
    }

    @Test
    fun testMultilineRawStringChunksAndState() {
        val text = "r##\"first\nsecond \"quoted\" # still\nend\"##"
        val tokens = lex(text)
        val chunks = tokens.filter { it.type === T.RAW_STRING }
        assertEquals(3, chunks.size)
        assertEquals("r##\"first\n", chunks[0].text)
        assertEquals("second \"quoted\" # still\n", chunks[1].text)
        assertEquals("end\"##", chunks[2].text)
        assertEquals(text, chunks.joinToString("") { it.text })

        val rawState = chunks[0].stateAfter
        assertEquals(2, BloodLexer.rawHashes(rawState))
        assertEquals(0, BloodLexer.frameDepth(rawState))
        assertEquals(0, chunks[0].stateBefore)
        assertEquals(rawState, chunks[0].stateAfter)
        assertEquals(rawState, chunks[1].stateBefore)
        assertEquals(rawState, chunks[1].stateAfter)
        assertEquals(rawState, chunks[2].stateBefore)
        assertEquals(0, chunks[2].stateAfter)

        // Zero-hash multi-line raw strings work the same way (rawHashes == 0).
        val plainText = "r\"first\nsecond\"\nlet b = 2"
        val plainChunks = lex(plainText).filter { it.type === T.RAW_STRING }
        assertEquals(listOf("r\"first\n", "second\""), plainChunks.map { it.text })
        assertEquals(0, BloodLexer.rawHashes(plainChunks[0].stateAfter))
        assertEquals(0, plainChunks[1].stateAfter)
        assertRestartAtEveryToken(plainText)
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testBlockStringTokenContractAndIndentedCloser() {
        val text = "\"\"\"\nline one\nline two \$x\n\"\"\"\nlet b = 2"
        val tokens = lex(text)
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "line one\n" to T.STRING_TEXT,
                "line two " to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
            ),
            stringPieces(text),
        )
        assertTrue(
            "The \$name hole identifier must be an IDENTIFIER token",
            tokens.any { it.type === T.IDENTIFIER && it.text == "x" },
        )
        val structural = tokens.filter { it.type !== T.WHITE_SPACE }
        // `let b = 2` is code again after the block string closes.
        assertEquals("let", structural[structural.size - 4].text)
        assertEquals(T.KEYWORD, structural[structural.size - 4].type)
        assertEquals(T.INTEGER, structural.last().type)

        var sawBlock = false
        var sawHole = false
        for (token in tokens) {
            when (token.type) {
                T.STRING_START -> {
                    assertEquals(BloodLexer.FRAME_BLOCK, BloodLexer.topFrame(token.stateAfter))
                    assertEquals(1, BloodLexer.frameDepth(token.stateAfter))
                    sawBlock = true
                }
                T.STRING_INTERP_START, T.STRING_NAME_START -> sawHole = true
                T.STRING_END -> assertEquals(0, token.stateAfter)
                else -> {}
            }
            if (token.start < text.indexOf("\"\"\"\nlet")) {
                // Every token while still inside the block literal stays in the block frame.
                if (token.type == T.STRING_TEXT || token.type == T.IDENTIFIER) {
                    assertEquals(
                        "Token '${token.text}' should still have the block frame on top",
                        BloodLexer.FRAME_BLOCK,
                        BloodLexer.topFrame(token.stateAfter),
                    )
                }
            }
        }
        assertTrue(sawBlock)
        assertTrue(sawHole)
        // The STRING_START frame is underneath the hole's frame while inside the hole.
        val interpStart = tokens.first { it.type === T.STRING_NAME_START }
        assertEquals(BloodLexer.FRAME_BLOCK, BloodLexer.topFrame(interpStart.stateAfter))

        val indentedText = "\"\"\"\n  a\n  \"\"\"\nlet x = 1"
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "  a\n" to T.STRING_TEXT,
                "  \"\"\"" to T.STRING_END,
            ),
            stringPieces(indentedText),
        )
        val indentedTokens = lex(indentedText)
        assertEquals(0, indentedTokens.first { it.type === T.STRING_END }.stateAfter)
        assertTrue(indentedTokens.any { it.type === T.KEYWORD && it.text == "let" })
    }

    @Test
    fun testBlockStringWithCrOnlyLineEndingsClosesAndRestarts() {
        val text = "\"\"\"\r  a\r  \"\"\"\rlet x = 1"
        val tokens = lex(text)
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\r" to T.STRING_TEXT,
                "  a\r" to T.STRING_TEXT,
                "  \"\"\"" to T.STRING_END,
            ),
            stringPieces(text),
        )
        val endToken = tokens.first { it.type === T.STRING_END }
        assertEquals(0, endToken.stateAfter)
        assertEquals(BloodLexer.FRAME_BLOCK, BloodLexer.topFrame(endToken.stateBefore))
        assertTrue(tokens.any { it.type === T.KEYWORD && it.text == "let" })
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testBlockStringDoesNotCloseMidLine() {
        // `"""` is only a closer at the start of a line (after optional indentation).
        val text = "\"\"\"\na \"\"\" b\n\"\"\""
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "a \"\"\" b\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
            ),
            stringPieces(text),
        )
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testBlockStringHolesAndNestedStrings() {
        // ${x} and $y holes inside block content.
        val simple = "\"\"\"\n\${x}\n\$y\n\"\"\""
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "}" to T.STRING_INTERP_END,
                "\n" to T.STRING_TEXT,
                "\$" to T.STRING_NAME_START,
                "\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
            ),
            stringPieces(simple),
        )
        assertTrue(lex(simple).any { it.type === T.IDENTIFIER && it.text == "x" })
        assertTrue(lex(simple).any { it.type === T.IDENTIFIER && it.text == "y" })

        // A hole in a block string may span lines and contain a nested string.
        val complex = "\"\"\"\n\${ \"inner \${x}\" }\n\"\"\""
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "\"" to T.STRING_START,
                "inner " to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "}" to T.STRING_INTERP_END,
                "\"" to T.STRING_END,
                "}" to T.STRING_INTERP_END,
                "\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
            ),
            stringPieces(complex),
        )
        assertTrue(lex(complex).any { it.type === T.IDENTIFIER && it.text == "x" })

        val multilineHole = "\"\"\"\n\${\n  x + 1\n}\n\"\"\"\nlet after = 2"
        // Whitespace and hole code inside the block are code tokens; the string
        // pieces around them remain block pieces.
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "}" to T.STRING_INTERP_END,
                "\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
            ),
            stringPieces(multilineHole),
        )
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "\${" to T.STRING_INTERP_START,
                "x" to T.IDENTIFIER,
                "+" to T.PLUS,
                "1" to T.INTEGER,
                "}" to T.STRING_INTERP_END,
                "\n" to T.STRING_TEXT,
                "\"\"\"" to T.STRING_END,
                "let" to T.KEYWORD,
                "after" to T.IDENTIFIER,
                "=" to T.EQ,
                "2" to T.INTEGER,
            ),
            significant(multilineHole),
        )
        assertTrue(lex(multilineHole).any { it.type === T.KEYWORD && it.text == "let" })
        assertRestartAtEveryToken(multilineHole)
    }

    @Test
    fun testByteCStringsAndChars() {
        val pairs = significant("b\"AB\\x00\\n\" c\"hi\" 'a' '\\n' '\\''")
        assertEquals(
            listOf(
                "b\"AB\\x00\\n\"" to T.BYTE_STRING,
                "c\"hi\"" to T.C_STRING,
                "'a'" to T.CHAR,
                "'\\n'" to T.CHAR,
                "'\\''" to T.CHAR,
            ),
            pairs,
        )
        // `$` is literal in byte/C strings, not interpolation.
        assertEquals(listOf("b\"\$x\"" to T.BYTE_STRING), significant("b\"\$x\""))
        // Bare `b` and `c` are ordinary identifiers.
        assertEquals(
            listOf("b" to T.IDENTIFIER, "+" to T.PLUS, "c" to T.IDENTIFIER),
            significant("b + c"),
        )
    }

    @Test
    fun testNumbers() {
        assertEquals(listOf("0" to T.INTEGER), significant("0"))
        assertEquals(listOf("42" to T.INTEGER), significant("42"))
        assertEquals(listOf("1_000u64" to T.INTEGER), significant("1_000u64"))
        assertEquals(listOf("0xFF" to T.INTEGER), significant("0xFF"))
        assertEquals(listOf("0x1Fu8" to T.INTEGER), significant("0x1Fu8"))
        assertEquals(listOf("0o77" to T.INTEGER), significant("0o77"))
        assertEquals(listOf("0b1010u16" to T.INTEGER), significant("0b1010u16"))
        assertEquals(listOf("-" to T.MINUS, "42i32" to T.INTEGER), significant("-42i32"))
        assertEquals(listOf("1.5" to T.FLOAT), significant("1.5"))
        assertEquals(listOf("1e5" to T.FLOAT), significant("1e5"))
        assertEquals(listOf("1.0E+5" to T.FLOAT), significant("1.0E+5"))
        assertEquals(listOf("2.5f32" to T.FLOAT), significant("2.5f32"))
        assertEquals(listOf("1.0e-5" to T.FLOAT), significant("1.0e-5"))
        assertEquals(listOf("1e5f64" to T.FLOAT), significant("1e5f64"))
        // Ranges are not floats: `1..2` is INTEGER DOTDOT INTEGER.
        assertEquals(
            listOf("1" to T.INTEGER, ".." to T.DOTDOT, "2" to T.INTEGER),
            significant("1..2"),
        )
        // A dot not followed by a digit is member access, not a fraction.
        assertEquals(
            listOf("1" to T.INTEGER, "." to T.DOT, "foo" to T.IDENTIFIER),
            significant("1.foo"),
        )
        assertEquals(listOf("1" to T.INTEGER, "." to T.DOT), significant("1."))
        // Leading-dot `.5` is dot + integer, not a float literal.
        assertEquals(listOf("." to T.DOT, "5" to T.INTEGER), significant(".5"))
    }

    @Test
    fun testOperatorsAndPunctuation() {
        val expected = listOf(
            "->" to T.ARROW,
            "=>" to T.FAT_ARROW,
            "??" to T.QQ,
            ".." to T.DOTDOT,
            "..=" to T.DOTDOT_EQ,
            "<<" to T.SHL,
            ">>" to T.SHR,
            "<<=" to T.SHL_EQ,
            ">>=" to T.SHR_EQ,
            "==" to T.EQEQ,
            "!=" to T.NEQ,
            "<=" to T.LE,
            ">=" to T.GE,
            "&&" to T.AMPAMP,
            "||" to T.PIPE_PIPE,
            "+=" to T.PLUS_EQ,
            "-=" to T.MINUS_EQ,
            "*=" to T.STAR_EQ,
            "/=" to T.SLASH_EQ,
            "%=" to T.PERCENT_EQ,
            "&=" to T.AMP_EQ,
            "|=" to T.PIPE_EQ,
            "^=" to T.CARET_EQ,
            "@" to T.AT,
            "?" to T.QUESTION,
            ":" to T.COLON,
            ";" to T.SEMICOLON,
            "," to T.COMMA,
            "." to T.DOT,
            "~" to T.TILDE,
            "!" to T.BANG,
            "&" to T.AMP,
            "|" to T.PIPE,
            "^" to T.CARET,
            "<" to T.LT,
            ">" to T.GT,
            "=" to T.EQ,
            "+" to T.PLUS,
            "-" to T.MINUS,
            "*" to T.STAR,
            "/" to T.SLASH,
            "%" to T.PERCENT,
            "(" to T.LPAREN,
            ")" to T.RPAREN,
            "{" to T.LBRACE,
            "}" to T.RBRACE,
            "[" to T.LBRACKET,
            "]" to T.RBRACKET,
        )
        for ((text, type) in expected) {
            val tokens = lex(text)
            assertEquals("$text should lex as one token", 1, tokens.size)
            assertEquals("Wrong token for $text", type, tokens[0].type)
        }
    }

    @Test
    fun testRestartInsideMultilineRawStringWithHashes() {
        val text = "let a = 1\nlet s = r##\"first\nsecond \"quoted\" # still\nend\"##\nlet b = 2\n"
        val all = lex(text)
        val rawIndex = all.indexOfFirst { it.type === T.RAW_STRING && it.text.startsWith("second") }
        assertTrue("expected a raw-string continuation chunk", rawIndex > 0)
        val restartToken = all[rawIndex]
        assertEquals(2, BloodLexer.rawHashes(restartToken.stateBefore))
        assertTrue(restartToken.start > 0)

        val restarted = lex(text, restartToken.start, text.length, restartToken.stateBefore)
        assertEquals(all.subList(rawIndex, all.size), restarted)
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testRestartInsideBlockString() {
        val text = "let s = \"\"\"\nline one\nline two \$x\n\"\"\"\nlet b = 2\n"
        val all = lex(text)
        val chunkIndex = all.indexOfFirst { it.type === T.STRING_TEXT && it.text.startsWith("line two") }
        assertTrue("expected a block-string content token", chunkIndex > 0)
        val restartToken = all[chunkIndex]
        assertEquals(BloodLexer.FRAME_BLOCK, BloodLexer.topFrame(restartToken.stateBefore))
        assertEquals(1, BloodLexer.frameDepth(restartToken.stateBefore))

        val restarted = lex(text, restartToken.start, text.length, restartToken.stateBefore)
        assertEquals(all.subList(chunkIndex, all.size), restarted)
        // The restart must close the block string and return to normal code.
        assertTrue(
            "Expected `let b = 2` to be lexed as normal code after the block string",
            restarted.any { it.type === T.KEYWORD && it.text == "let" && it.start > text.indexOf("line two") },
        )
        assertEquals(T.INTEGER, restarted.last { it.type !== T.WHITE_SPACE }.type)
        assertEquals(0, restarted.last().stateAfter)
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testRestartInMiddleOfLineInsideRawString() {
        // A restart that lands in the middle of a string line still consumes to the
        // end of that line and stays inside the string.
        val prefixState = lex("r#\"first\n").last().stateAfter
        assertEquals(1, BloodLexer.rawHashes(prefixState))
        val text = "r#\"first\nsecond \"quoted\" line\nend\"#\nlet b = 2"
        val mid = text.indexOf("quoted")
        val tokens = lex(text, mid, text.length, prefixState)
        assertEquals(T.RAW_STRING, tokens[0].type)
        assertEquals("quoted\" line\n", tokens[0].text)
        assertEquals(1, BloodLexer.rawHashes(tokens[0].stateAfter))
        val lastRaw = tokens.first { it.text == "end\"#" }
        assertEquals(0, lastRaw.stateAfter)
        assertTrue(tokens.any { it.type === T.KEYWORD && it.text == "let" })
    }

    @Test
    fun testUnterminatedMultilineStringsReachEofWithoutHanging() {
        val raw = lex("r#\"oops\nno close")
        val rawChunks = raw.filter { it.type === T.RAW_STRING }
        assertEquals(listOf("r#\"oops\n", "no close"), rawChunks.map { it.text })
        assertEquals(1, BloodLexer.rawHashes(rawChunks.last().stateAfter))

        val block = lex("\"\"\"\nno close")
        assertEquals(
            listOf(
                "\"\"\"" to T.STRING_START,
                "\n" to T.STRING_TEXT,
                "no close" to T.STRING_TEXT,
            ),
            stringPieces("\"\"\"\nno close"),
        )
        val blockLast = block.last()
        assertEquals(BloodLexer.FRAME_BLOCK, BloodLexer.topFrame(blockLast.stateAfter))
        assertEquals(1, BloodLexer.frameDepth(blockLast.stateAfter))
        assertRestartAtEveryToken("r#\"oops\nno close")
        assertRestartAtEveryToken("\"\"\"\nno close")
    }

    @Test
    fun testPendingNameStateAndRestart() {
        val text = "\"\$name and \$x\""
        val tokens = lex(text).filter { it.type !== T.WHITE_SPACE }
        val nameStart = tokens.first { it.type === T.STRING_NAME_START && it.text == "\$" }
        assertTrue(BloodLexer.hasPendingName(nameStart.stateAfter))
        val name = tokens[tokens.indexOf(nameStart) + 1]
        assertEquals(T.IDENTIFIER, name.type)
        assertEquals("name", name.text)
        assertTrue(BloodLexer.hasPendingName(name.stateBefore))
        assertFalse(BloodLexer.hasPendingName(name.stateAfter))
        // Restarting immediately after the `$` token must produce the identifier.
        val restarted = lex(text, name.start, text.length, nameStart.stateAfter)
        assertEquals(T.IDENTIFIER, restarted[0].type)
        assertEquals("name", restarted[0].text)
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testRestartAtEveryTokenAcrossStringCorpus() {
        val corpus = listOf(
            "let s = \"hi \$name (\${n + 1}) \$\$ \\n \\u{1F600} \\x41 end\" + tail",
            "\"\${x ?? \"anon\"} and \$y\"",
            "\"\${}\${x}\${y}\"",
            "\"a \${ match x { .A => '{', _ => \"}\" } } b\"",
            "\"a \${ \"inner \${x}\" } b\"",
            "\"a \${ \"\"\"\n  inner\n  \$x\n  \"\"\" } b\"",
            "\"before \${ f(r##\"first\nsecond } quote\nend\"##) } after\" + tail",
            "\"\${ f(r\"first\nsecond}\nstill in raw\") } tail\"",
            "\"hi \${f(r#\"a\"b\"#, b\"}\", c\"}\")} tail\"",
            "\"\"\"\nline one\nline two \$x\n\${ match y {\n  .A => \"}\"\n  _ => \"{\"\n} }\n  \"\"\"\nlet b = 2",
            "\"oops\nno closing quote",
            "\"a \${x",
            "\"a \${ f(\"inner\nline",
            "\"\"\"\nno close",
            "r#\"oops\nno close",
            "\"a \${\"\"\"\n  inner\n  \"\"\"} b\"",
            "let a = \"\$x\"\nlet b = \"\$\${y}\"\nlet c = r#\"\$x}\"#\nlet d = b\"\$x\"\nlet e = c\"\$x\"",
        )
        for (text in corpus) {
            assertRestartAtEveryToken(text)
        }
    }

    @Test
    fun testBoundedNestingAndBraceOverflow() {
        // Frames available to nested braces inside one `${...}`: MAX_FRAMES - 2
        // (one ordinary-string frame + one HOLE_EXPR frame).
        val maxBraces = BloodLexer.MAX_FRAMES - 2
        val fits = "\"\${" + "{".repeat(maxBraces) + "1" + "}".repeat(maxBraces) + "}\""
        val fitTokens = lex(fits)
        assertTrue("Within the frame budget there must be no bad characters", fitTokens.none { it.type === T.BAD_CHARACTER })
        assertStateBounded(fitTokens, "fits")
        assertCovers(fits, fitTokens)
        assertEquals(0, fitTokens.last().stateAfter)
        assertEquals(BloodLexer.MAX_FRAMES, fitTokens.maxOf { BloodLexer.frameDepth(it.stateAfter) })
        assertRestartAtEveryToken(fits)

        val overflowBraces = 20
        val over = "\"\${" + "{".repeat(overflowBraces) + "1" + "}".repeat(overflowBraces) + "}\""
        val overTokens = lex(over)
        assertCovers(over, overTokens)
        assertStateBounded(overTokens, "brace overflow")
        assertTrue(
            "Excess braces past MAX_FRAMES must degrade to BAD_CHARACTER (never grow state)",
            overTokens.count { it.type === T.BAD_CHARACTER } == overflowBraces - maxBraces,
        )
        assertTrue(overTokens.any { it.type === T.INTEGER && it.text == "1" })
        assertRestartAtEveryToken(over)

        // Deeply nested host strings/holes also stay bounded and make progress.
        var nested = "\"x\""
        repeat(BloodLexer.MAX_FRAMES + 2) { nested = "\"\${ $nested }\"" }
        val nestedTokens = lex(nested)
        assertCovers(nested, nestedTokens)
        assertStateBounded(nestedTokens, "string nesting overflow")
        assertTrue(nestedTokens.any { it.type === T.BAD_CHARACTER })
        assertRestartAtEveryToken(nested)
    }

    @Test
    fun testRawHashBoundaryAndOpaqueFallback() {
        // The largest hash count kept in the state (MAX_RAW_HASHES = 62) still uses line chunks.
        val maxHashes = BloodLexer.MAX_RAW_HASHES
        val hashes = "#".repeat(maxHashes)
        val atCap = "r$hashes\"first\nsecond\"$hashes"
        val atCapTokens = lex(atCap).filter { it.type === T.RAW_STRING }
        assertEquals(2, atCapTokens.size)
        assertEquals(maxHashes, BloodLexer.rawHashes(atCapTokens[0].stateAfter))
        assertEquals(0, atCapTokens[1].stateAfter)
        assertEquals(atCap, atCapTokens.joinToString("") { it.text })

        // One more hash exceeds the 6-bit raw field: emit one opaque token,
        // without persistent raw state, covering the whole literal.
        val overHashes = "#".repeat(maxHashes + 1)
        val over = "r$overHashes\"first\nsecond\"$overHashes\nlet after = 1"
        val overTokens = lex(over)
        val rawToken = overTokens.first { it.type === T.RAW_STRING }
        assertEquals("r$overHashes\"first\nsecond\"$overHashes", rawToken.text)
        assertEquals(-1, BloodLexer.rawHashes(rawToken.stateAfter))
        assertEquals(0, rawToken.stateAfter)
        assertTrue(overTokens.any { it.type === T.KEYWORD && it.text == "let" })
        assertCovers(over, overTokens)
        assertStateBounded(overTokens, "raw hash overflow")
        assertRestartAtEveryToken(over)
    }

    @Test
    fun testNonInterpolatingStringsInsideHolesAndContexts() {
        // Raw/byte/C strings never emit interpolation tokens anywhere.
        for (source in listOf(
            "r\"raw \\n \$notinterp\"",
            "r#\"raw \"quoted\" \$notinterp\"#",
            "r##\"a \"# b \$notinterp\"##",
            "b\"AB\\x00\\n\$x\"",
            "c\"hi \$x\"",
        )) {
            val tokens = lex(source)
            assertEquals(1, tokens.size)
            assertTrue(
                "Expected a single non-interpolated literal for $source, got ${tokens.map { it.type }}",
                tokens[0].type === T.RAW_STRING || tokens[0].type === T.BYTE_STRING || tokens[0].type === T.C_STRING,
            )
            assertTrue(tokens.none { it.type in STRING_PIECE_TYPES && it.type !== T.STRING_START })
            assertEquals(0, tokens[0].stateAfter)
        }

        // `$` in code stays DOLLAR; inside strings it is structured.
        assertEquals(
            listOf("\$" to T.DOLLAR, "x" to T.IDENTIFIER),
            significant("\$x"),
        )
    }

    @Test
    fun testBareCrInOrdinaryAndNestedStrings() {
        val text = "\"a\rb\""
        assertEquals(
            listOf("\"" to T.STRING_START, "a\rb" to T.STRING_TEXT, "\"" to T.STRING_END),
            significant(text),
        )
        assertRestartAtEveryToken(text)
    }

    @Test
    fun testCDataAndBadCharacters() {
        assertEquals(listOf("`" to T.BAD_CHARACTER), significant("`"))
        assertEquals(listOf("§" to T.BAD_CHARACTER), significant("§"))
        val shebangThenCode = significant("#!/usr/bin/env blood\n#")
        assertEquals("#!/usr/bin/env blood" to T.SHEBANG, shebangThenCode[0])
        assertEquals("#" to T.BAD_CHARACTER, shebangThenCode[1])
    }

    @Test
    fun testDocCommentStyleIsNotBlockComment() {
        // `/**` is `/`, `*`, `*`, not a doc block comment.
        val pairs = significant("/** doc */")
        assertNotEquals(T.DOC_COMMENT, pairs[0].second)
        assertEquals("/" to T.SLASH, pairs[0])
        assertEquals("*" to T.STAR, pairs[1])
        assertEquals("*" to T.STAR, pairs[2])
        assertNull(pairs.firstOrNull { it.second === T.LINE_COMMENT || it.second === T.DOC_COMMENT })
    }
}
