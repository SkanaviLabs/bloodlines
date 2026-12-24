// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T

/** Lexical state at an offset, computed from the text alone so it works before the PSI is committed. */
internal class BloodLexicalContext private constructor(
    /** Unclosed openers (brackets, hole starts and string starts) before the offset, outermost first. */
    val open: List<Opener>,
    /** Lexer state at the offset; lexing can be resumed from it. */
    val lexerState: Int,
    /** True when the offset is inside a raw, byte, C or character literal. */
    val insideOpaqueLiteral: Boolean,
    /** Closers before the offset, each with the offset of the opener it closed. */
    val closed: List<ClosedPair>,
) {
    class Opener(val type: IElementType, val offset: Int, val isBlockString: Boolean)

    class ClosedPair(val openOffset: Int, val closeOffset: Int)

    val innermost: Opener? get() = open.lastOrNull()

    companion object {
        private val CLOSER_TO_OPENER: Map<IElementType, IElementType> = mapOf(
            T.RPAREN to T.LPAREN,
            T.RBRACKET to T.LBRACKET,
            T.RBRACE to T.LBRACE,
            T.STRING_INTERP_END to T.STRING_INTERP_START,
            T.STRING_END to T.STRING_START,
        )
        private val OPENERS: Set<IElementType> = CLOSER_TO_OPENER.values.toSet()
        private val QUOTED_LITERALS: Set<IElementType> = setOf(T.BYTE_STRING, T.C_STRING, T.CHAR)

        fun at(text: CharSequence, offset: Int): BloodLexicalContext {
            val open = ArrayList<Opener>()
            val closed = ArrayList<ClosedPair>()
            val lexer = BloodLexer()
            lexer.start(text, 0, offset, BloodLexer.STATE_NONE)
            var lastType: IElementType? = null
            var lastStart = 0
            while (true) {
                val type = lexer.tokenType ?: break
                lastType = type
                lastStart = lexer.tokenStart
                if (type in OPENERS) {
                    open.add(Opener(type, lastStart, type === T.STRING_START && lexer.tokenEnd - lastStart == 3))
                } else {
                    val opener = CLOSER_TO_OPENER[type]
                    val index = if (opener == null) -1 else open.indexOfLast { it.type === opener }
                    if (index >= 0) {
                        closed.add(ClosedPair(open[index].offset, lastStart))
                        while (open.size > index) open.removeAt(open.size - 1)
                    }
                }
                lexer.advance()
            }
            val state = lexer.state
            val opaque = BloodLexer.rawHashes(state) >= 0 ||
                (lastType in QUOTED_LITERALS && !isTerminated(text, lastStart, offset))
            return BloodLexicalContext(open, state, opaque, closed)
        }

        /** True when the `"..."`, `b"..."`, `c"..."` or `'...'` literal in [start, end) has its closing quote. */
        fun isTerminated(text: CharSequence, start: Int, end: Int): Boolean {
            var i = start
            while (i < end && text[i] != '"' && text[i] != '\'') i++
            if (i >= end) return false
            val quote = text[i++]
            while (i < end) {
                when (text[i]) {
                    '\\' -> i++
                    quote -> return true
                }
                i++
            }
            return false
        }
    }
}
