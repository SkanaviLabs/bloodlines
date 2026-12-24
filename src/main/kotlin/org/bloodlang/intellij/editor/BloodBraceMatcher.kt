// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.lang.BracePair
import com.intellij.lang.PairedBraceMatcher
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/**
 * Matches `()`, `[]`, `{}` and the `${ }` of an interpolation hole.
 *
 * `<` and `>` are deliberately not braces: the lexer cannot tell a type
 * argument list from a comparison.
 */
class BloodBraceMatcher : PairedBraceMatcher {

    override fun getPairs(): Array<BracePair> = PAIRS

    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean {
        if (contextType == null || contextType in ALLOWED_BEFORE) return true
        // Right after `${` is typed, the rest of the string is lexed as code, so
        // the string's own closing quote looks like the start of a new string.
        return lbraceType === T.STRING_INTERP_START && contextType === T.STRING_START
    }

    override fun getCodeConstructStart(file: PsiFile, openingBraceOffset: Int): Int = openingBraceOffset

    private companion object {
        val PAIRS = arrayOf(
            BracePair(T.LPAREN, T.RPAREN, false),
            BracePair(T.LBRACKET, T.RBRACKET, false),
            BracePair(T.STRING_INTERP_START, T.STRING_INTERP_END, false),
            BracePair(T.LBRACE, T.RBRACE, true),
        )

        val ALLOWED_BEFORE: Set<IElementType> = setOf(
            TokenType.WHITE_SPACE, T.WHITE_SPACE, T.LINE_COMMENT, T.DOC_COMMENT,
            T.RPAREN, T.RBRACKET, T.RBRACE, T.STRING_INTERP_END, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
            T.COMMA, T.SEMICOLON, T.COLON, T.DOT, T.QUESTION,
        )
    }
}
