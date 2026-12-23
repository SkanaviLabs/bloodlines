package org.bloodlang.intellij

import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.junit.Assert.assertEquals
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
    fun testOrdinaryStringsAndInterpolation() {
        val simple = "\"hello\""
        assertEquals(listOf(simple to T.STRING), significant(simple))

        val interpolated = "\"hi \$name (\${n + 1}) \$\$\""
        assertEquals(listOf(interpolated to T.STRING), significant(interpolated))

        // A quote inside a ${...} hole does not terminate the outer string.
        val nested = "\"\${x ?? \"anon\"} and \$y\""
        assertEquals(listOf(nested to T.STRING), significant(nested))

        // Holes may contain nested braces, comments and chars.
        val complex = "\"a \${ match x { .A => '{', _ => \"}\" } } b\""
        assertEquals(listOf(complex to T.STRING), significant(complex))

        // Escaped quote does not terminate the string.
        val escaped = "\"a \\\" b\" + c"
        assertEquals(
            listOf("\"a \\\" b\"" to T.STRING, "+" to T.PLUS, "c" to T.IDENTIFIER),
            significant(escaped),
        )
    }

    @Test
    fun testMultilineOrdinaryStringsAndHoles() {
        // Ordinary strings may contain literal raw newlines.
        val text = "\"line one\nline two\"\nlet x = 1"
        val tokens = lex(text)
        val string = tokens.first { it.type === T.STRING }
        assertEquals("\"line one\nline two\"", string.text)
        assertEquals(0, string.stateAfter)
        assertTrue(tokens.any { it.type === T.KEYWORD && it.text == "let" })
        assertTrue(tokens.any { it.type === T.INTEGER && it.text == "1" })

        // An interpolation hole may span physical lines.
        val holeText = "\"start \${\n  x + 1\n} end\" + y"
        val holeTokens = lex(holeText)
        assertEquals(
            "\"start \${\n  x + 1\n} end\"",
            holeTokens.first { it.type === T.STRING }.text,
        )
        assertTrue(holeTokens.any { it.type === T.IDENTIFIER && it.text == "y" })

        // A nested ordinary string inside a hole may span lines too.
        val nestedText = "\"a \${ f(\"inner\nline\") } b\" + z"
        val nestedTokens = lex(nestedText)
        assertEquals(
            "\"a \${ f(\"inner\nline\") } b\"",
            nestedTokens.first { it.type === T.STRING }.text,
        )
        assertTrue(nestedTokens.any { it.type === T.IDENTIFIER && it.text == "z" })

        // An unterminated ordinary string reaches EOF in one token with no pending state.
        val unterminated = lex("\"oops\nno closing quote")
        assertEquals(1, unterminated.count { it.type === T.STRING })
        assertEquals("\"oops\nno closing quote", unterminated.first { it.type === T.STRING }.text)
        assertEquals(0, unterminated.last().stateAfter)
        assertTrue(unterminated.none { it.type === T.BAD_CHARACTER })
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

        // `$` inside a string is still interpolation content of one STRING token.
        assertEquals(
            listOf("\"hi \$x\"" to T.STRING, "+" to T.PLUS, "\$" to T.DOLLAR, "y" to T.IDENTIFIER),
            significant("\"hi \$x\" + \$y"),
        )
    }

    @Test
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
    fun testInterpolationHoleSkipsNestedRawStrings() {
        // A raw string inside `${...}` may contain quotes and braces; it must
        // not end the hole or the outer string early.
        val quoted = "\"hi \${f(r#\"a\"b\"#)} tail\""
        assertEquals(listOf(quoted to T.STRING), significant(quoted))

        val brace = "\"hi \${f(r#\"}\"#)} tail\""
        assertEquals(listOf(brace to T.STRING), significant(brace))

        // Raw identifiers inside a hole are not raw-string prefixes.
        val rawIdent = "\"hi \${ r#type } tail\""
        assertEquals(listOf(rawIdent to T.STRING), significant(rawIdent))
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

        val rawState = BloodLexer.RAW_STATE_BASE + 2
        assertEquals(0, chunks[0].stateBefore)
        assertEquals(rawState, chunks[0].stateAfter)
        assertEquals(rawState, chunks[1].stateBefore)
        assertEquals(rawState, chunks[1].stateAfter)
        assertEquals(rawState, chunks[2].stateBefore)
        assertEquals(0, chunks[2].stateAfter)
    }

    @Test
    fun testBlockStringChunksStatesAndIndentedCloser() {
        val text = "\"\"\"\nline one\nline two \$x\n\"\"\"\nlet b = 2"
        val tokens = lex(text)
        val chunks = tokens.filter { it.type === T.BLOCK_STRING }
        assertEquals(4, chunks.size)
        assertEquals("\"\"\"\n", chunks[0].text)
        assertEquals("line one\n", chunks[1].text)
        assertEquals("line two \$x\n", chunks[2].text)
        assertEquals("\"\"\"", chunks[3].text)
        assertEquals(0, chunks[0].stateBefore)
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[0].stateAfter)
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[1].stateBefore)
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[2].stateBefore)
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[3].stateBefore)
        assertEquals(0, chunks[3].stateAfter)
        // Following tokens are normal code again.
        assertTrue(types(text).contains(T.KEYWORD))

        val indented = lex("\"\"\"\n  a\n  \"\"\"\nlet x = 1")
        val indentedChunks = indented.filter { it.type === T.BLOCK_STRING }
        assertEquals(listOf("\"\"\"\n", "  a\n", "  \"\"\""), indentedChunks.map { it.text })
        assertEquals(0, indentedChunks.last().stateAfter)
    }

    @Test
    fun testBlockStringWithCrOnlyLineEndingsClosesAndRestarts() {
        val text = "\"\"\"\r  a\r  \"\"\"\rlet x = 1"
        val tokens = lex(text)
        val chunks = tokens.filter { it.type === T.BLOCK_STRING }
        assertEquals(listOf("\"\"\"\r", "  a\r", "  \"\"\""), chunks.map { it.text })
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[1].stateBefore)
        assertEquals(BloodLexer.STATE_BLOCK_STRING, chunks[1].stateAfter)
        assertEquals(0, chunks.last().stateAfter)
        assertTrue(tokens.any { it.type === T.KEYWORD && it.text == "let" })

        // Restarting on the content line must still find the indented closer.
        val chunk = chunks[1]
        val restarted = lex(text, chunk.start, text.length, chunk.stateBefore)
        assertEquals(chunks.subList(1, chunks.size).map { it.text }, restarted.filter { it.type === T.BLOCK_STRING }.map { it.text })
    }

    @Test
    fun testBlockStringDoesNotCloseMidLine() {
        // `"""` is only a closer at the start of a line (after optional indentation).
        val text = "\"\"\"\na \"\"\" b\n\"\"\""
        val chunks = lex(text).filter { it.type === T.BLOCK_STRING }
        assertEquals(listOf("\"\"\"\n", "a \"\"\" b\n", "\"\"\""), chunks.map { it.text })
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
        assertEquals(BloodLexer.RAW_STATE_BASE + 2, restartToken.stateBefore)
        assertTrue(restartToken.start > 0)

        val restarted = lex(text, restartToken.start, text.length, restartToken.stateBefore)
        assertEquals(all.subList(rawIndex, all.size), restarted)
    }

    @Test
    fun testRestartInsideBlockString() {
        val text = "let s = \"\"\"\nline one\nline two \$x\n\"\"\"\nlet b = 2\n"
        val all = lex(text)
        val chunkIndex = all.indexOfFirst { it.type === T.BLOCK_STRING && it.text.startsWith("line two") }
        assertTrue("expected a block-string continuation chunk", chunkIndex > 0)
        val restartToken = all[chunkIndex]
        assertEquals(BloodLexer.STATE_BLOCK_STRING, restartToken.stateBefore)

        val restarted = lex(text, restartToken.start, text.length, restartToken.stateBefore)
        assertEquals(all.subList(chunkIndex, all.size), restarted)
        // The restart must close the block string and return to normal code.
        assertTrue(
            "Expected `let b = 2` to be lexed as normal code after the block string",
            restarted.any { it.type === T.KEYWORD && it.text == "let" && it.start > text.indexOf("\"\"\"\nlet") },
        )
        assertEquals(T.INTEGER, restarted.last { it.type !== T.WHITE_SPACE }.type)
        assertEquals(0, restarted.last().stateAfter)
    }

    @Test
    fun testRestartInMiddleOfLineInsideRawString() {
        // A restart that lands in the middle of a string line still consumes to the
        // end of that line and stays inside the string.
        val text = "r#\"first\nsecond \"quoted\" line\nend\"#\nlet b = 2"
        val mid = text.indexOf("quoted")
        val tokens = lex(text, mid, text.length, BloodLexer.RAW_STATE_BASE + 1)
        assertEquals(T.RAW_STRING, tokens[0].type)
        assertEquals("quoted\" line\n", tokens[0].text)
        assertEquals(BloodLexer.RAW_STATE_BASE + 1, tokens[0].stateAfter)
        val lastRaw = tokens.first { it.text == "end\"#" }
        assertEquals(0, lastRaw.stateAfter)
        assertTrue(tokens.any { it.type === T.KEYWORD && it.text == "let" })
    }

    @Test
    fun testUnterminatedMultilineStringsReachEofWithoutHanging() {
        val raw = lex("r#\"oops\nno close")
        val rawChunks = raw.filter { it.type === T.RAW_STRING }
        assertEquals(listOf("r#\"oops\n", "no close"), rawChunks.map { it.text })
        assertEquals(BloodLexer.RAW_STATE_BASE + 1, rawChunks.last().stateAfter)

        val block = lex("\"\"\"\nno close")
        val blockChunks = block.filter { it.type === T.BLOCK_STRING }
        assertEquals(listOf("\"\"\"\n", "no close"), blockChunks.map { it.text })
        assertEquals(BloodLexer.STATE_BLOCK_STRING, blockChunks.last().stateAfter)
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
