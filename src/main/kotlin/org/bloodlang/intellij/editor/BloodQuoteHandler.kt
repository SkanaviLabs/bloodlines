// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.codeInsight.editorActions.MultiCharQuoteHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.highlighter.HighlighterIterator
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T

/**
 * Pairs `"` for ordinary, `b"`, `c"` and `r#"` strings, in code and inside
 * `${...}` holes. Quotes typed inside string text are never paired.
 */
class BloodQuoteHandler : MultiCharQuoteHandler {

    override fun isOpeningQuote(iterator: HighlighterIterator, offset: Int): Boolean = when (iterator.tokenType) {
        T.STRING_START -> iterator.end - iterator.start == 1 && iterator.start == offset
        T.BYTE_STRING, T.C_STRING -> iterator.start + 1 == offset
        T.RAW_STRING -> rawOpeningQuote(iterator) == offset
        else -> false
    }

    override fun isClosingQuote(iterator: HighlighterIterator, offset: Int): Boolean = when (iterator.tokenType) {
        T.STRING_END -> iterator.end - iterator.start == 1
        T.BYTE_STRING, T.C_STRING -> offset == iterator.end - 1 && offset > iterator.start + 1 &&
            BloodLexicalContext.isTerminated(iterator.document.charsSequence, iterator.start, iterator.end)
        T.RAW_STRING -> {
            val text = iterator.document.charsSequence
            var end = iterator.end
            while (end > offset + 1 && text[end - 1] == '#') end--
            end == offset + 1 && text[offset] == '"' && rawOpeningQuote(iterator) != offset
        }
        else -> false
    }

    override fun isInsideLiteral(iterator: HighlighterIterator): Boolean = iterator.tokenType in T.STRING_LITERAL_SET

    /**
     * Compares the rest of the line lexed with and without the typed quote: the
     * quote needs a partner only when it leaves more literals or holes open.
     */
    override fun hasNonClosedLiteral(editor: Editor, iterator: HighlighterIterator, offset: Int): Boolean {
        val document = editor.document
        val text = document.charsSequence
        val lineEnd = document.getLineEndOffset(document.getLineNumber(offset))
        val start = iterator.start
        val state = BloodLexicalContext.at(text, start).lexerState
        return openLiterals(text, start, lineEnd, state) > openLiterals(text, offset + 1, lineEnd, state)
    }

    override fun getClosingQuote(iterator: HighlighterIterator, offset: Int): CharSequence? {
        // `offset` is the caret after the typed quote.
        if (iterator.atEnd() || iterator.start >= offset) iterator.retreat()
        if (iterator.atEnd()) return null
        return when (iterator.tokenType) {
            T.STRING_START, T.BYTE_STRING, T.C_STRING -> "\"".takeIf { isOpeningQuote(iterator, offset - 1) }
            T.RAW_STRING -> {
                val quote = rawOpeningQuote(iterator)
                if (quote == offset - 1) "\"" + "#".repeat(quote - iterator.start - 1) else null
            }
            else -> null
        }
    }

    private fun rawOpeningQuote(iterator: HighlighterIterator): Int {
        val text = iterator.document.charsSequence
        if (text[iterator.start] != 'r') return -1
        var i = iterator.start + 1
        while (i < iterator.end && text[i] == '#') i++
        return if (i < iterator.end && text[i] == '"') i else -1
    }

    private fun openLiterals(text: CharSequence, start: Int, end: Int, state: Int): Int {
        val lexer = BloodLexer()
        lexer.start(text, start, end, state)
        var unterminated = 0
        while (true) {
            val type = lexer.tokenType ?: break
            if ((type === T.BYTE_STRING || type === T.C_STRING) &&
                !BloodLexicalContext.isTerminated(text, lexer.tokenStart, lexer.tokenEnd)
            ) {
                unterminated++
            }
            lexer.advance()
        }
        val endState = lexer.state
        if (BloodLexer.rawHashes(endState) >= 0) unterminated++
        return BloodLexer.frameDepth(endState) + unterminated
    }
}
