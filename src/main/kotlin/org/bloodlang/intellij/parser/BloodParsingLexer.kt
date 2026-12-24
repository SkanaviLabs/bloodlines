// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T

/**
 * The lexer behind the parser: [BloodLexer] with every operator that can begin
 * with a type's closing `>` or `|` split into single characters.
 *
 * `Vec<Vec<u8>>`, `let x: Vec<u8>= v` and `f: |u8|= g` close a type with the
 * first part of a longer operator. The type grammar consumes the parts one by
 * one; the expression grammar joins touching parts back into one operator leaf.
 */
internal class BloodParsingLexer : LexerBase() {

    private val delegate: Lexer = BloodLexer()
    private var parts: Array<IElementType>? = null
    private var part = 0

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        delegate.start(buffer, startOffset, endOffset, initialState)
        locateParts()
    }

    private fun locateParts() {
        part = 0
        parts = when (delegate.tokenType) {
            T.SHR -> SHR_PARTS
            T.GE -> GE_PARTS
            T.SHR_EQ -> SHR_EQ_PARTS
            T.PIPE_EQ -> PIPE_EQ_PARTS
            else -> null
        }
    }

    override fun getState(): Int = delegate.state

    override fun getTokenType(): IElementType? = parts?.get(part) ?: delegate.tokenType

    override fun getTokenStart(): Int = delegate.tokenStart + part

    override fun getTokenEnd(): Int = if (parts == null) delegate.tokenEnd else delegate.tokenStart + part + 1

    override fun advance() {
        val current = parts
        if (current != null && part + 1 < current.size) {
            part++
            return
        }
        delegate.advance()
        locateParts()
    }

    override fun getBufferSequence(): CharSequence = delegate.bufferSequence

    override fun getBufferEnd(): Int = delegate.bufferEnd

    private companion object {
        val SHR_PARTS: Array<IElementType> = arrayOf(T.GT, T.GT)
        val GE_PARTS: Array<IElementType> = arrayOf(T.GT, T.EQ)
        val SHR_EQ_PARTS: Array<IElementType> = arrayOf(T.GT, T.GT, T.EQ)
        val PIPE_EQ_PARTS: Array<IElementType> = arrayOf(T.PIPE, T.EQ)
    }
}
