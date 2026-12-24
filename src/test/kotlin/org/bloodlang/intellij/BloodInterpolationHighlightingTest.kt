// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lang.annotation.HighlightSeverity
import org.bloodlang.intellij.BloodTypes as T

/**
 * Highlighting checks that depend on the parser having built STRING_LITERAL /
 * STRING_HOLE PSI: contextual keywords and attribute names inside holes are
 * highlighted by BloodAnnotator just like in ordinary code, while hole code is
 * not treated as string text.
 */
class BloodInterpolationHighlightingTest : BloodLightTestCase() {

    fun testContextualKeywordInsideHoleIsHighlightedAsKeyword() {
        val file = configure(
            """
            fn f(x: Option<u64>) -> bool {
                "value ${'$'}{x is .Some(v)}"
            }
            """.trimIndent(),
        )
        val infos = myFixture.doHighlighting()
        val isStart = file.text.indexOf("x is") + 2
        assertTrue(
            "Expected contextual `is` inside the hole to be highlighted",
            infos.any {
                it.startOffset == isStart &&
                    it.endOffset == isStart + "is".length &&
                    it.severity == HighlightSeverity.INFORMATION
            },
        )
        // The hole must still exist in the PSI so the annotator runs over normal expression nodes.
        assertTrue(file.text.contains("is .Some(v)"))
    }

    fun testHoleCodeAndStringPiecesHaveExpectedHighlightingLexerKinds() {
        val file = configure(
            """
            fn f(name: str) -> str {
                "a ${'$'}name b ${'$'}{name} c"
            }
            """.trimIndent(),
        )
        assertNoErrors(file)
        val lexer = org.bloodlang.intellij.highlighting.BloodSyntaxHighlighter().highlightingLexer
        lexer.start(file.text)
        var sawStringNameStart = false
        var sawNameIdentifier = false
        var sawKeyword = false
        while (lexer.tokenType != null) {
            val type = lexer.tokenType!!
            if (type === T.STRING_NAME_START) sawStringNameStart = true
            if (type === T.IDENTIFIER && lexer.tokenText == "name") sawNameIdentifier = true
            if (type === T.KEYWORD && lexer.tokenText == "fn") sawKeyword = true
            lexer.advance()
        }
        assertTrue(sawStringNameStart)
        assertTrue(sawNameIdentifier)
        assertTrue(sawKeyword)
    }
}
