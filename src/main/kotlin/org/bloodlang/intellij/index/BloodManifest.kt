// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.index

import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import java.nio.file.FileSystems
import java.nio.file.Path
import org.bloodlang.intellij.BloodTypes as T

/** What the plugin reads from a `package.blood` or `workspace.blood`. */
class BloodManifest private constructor(val name: String?, val toolchain: String?, val members: List<String>?) {

    /** Whether the workspace lists the package at [relative], a path below the workspace. Without `members` it lists all. */
    fun lists(relative: Path): Boolean = members == null || members.any { member ->
        try {
            val pattern = member.removePrefix("./").trimEnd('/')
            FileSystems.getDefault().getPathMatcher("glob:$pattern").matches(relative)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private class Token(val type: IElementType, val text: String)

    companion object {
        /** Only fields of the manifest itself count, not those of a nested `Dep`. */
        fun parse(text: CharSequence): BloodManifest {
            val tokens = codeTokens(text)
            var name: String? = null
            var toolchain: String? = null
            var members: List<String>? = null
            var depth = 0
            for ((index, token) in tokens.withIndex()) {
                when (token.type) {
                    T.LBRACE, T.LBRACKET, T.LPAREN -> depth++
                    T.RBRACE, T.RBRACKET, T.RPAREN -> depth--
                }
                if (depth != 1 || token.type !== T.IDENTIFIER || tokens.getOrNull(index + 1)?.type !== T.COLON) continue
                when (token.text) {
                    "name" -> name = name ?: stringAt(tokens, index + 2)
                    "toolchain" -> toolchain = toolchain ?: stringAt(tokens, index + 2)
                    "members" -> if (tokens.getOrNull(index + 2)?.type === T.LBRACKET) members = stringsAt(tokens, index + 3)
                }
            }
            return BloodManifest(name, toolchain, members)
        }

        private fun stringsAt(tokens: List<Token>, start: Int): List<String> =
            (start until tokens.size).asSequence()
                .takeWhile { tokens[it].type !== T.RBRACKET }
                .mapNotNull { stringAt(tokens, it) }
                .toList()

        /** The value of a string without escapes; names, versions and member paths need none. */
        private fun stringAt(tokens: List<Token>, index: Int): String? {
            val first = tokens.getOrNull(index) ?: return null
            if (first.type === T.RAW_STRING) return first.text.removePrefix("r").trim('#').removeSurrounding("\"")
            val text = tokens.getOrNull(index + 1) ?: return null
            val end = tokens.getOrNull(index + 2) ?: return null
            return text.text.takeIf { first.type === T.STRING_START && text.type === T.STRING_TEXT && end.type === T.STRING_END }
        }

        private fun codeTokens(text: CharSequence): List<Token> = buildList {
            val lexer = BloodLexer()
            lexer.start(text)
            while (true) {
                val type = lexer.tokenType ?: break
                if (type !in T.WHITESPACE_SET && type !in T.COMMENT_SET) {
                    add(Token(type, text.substring(lexer.tokenStart, lexer.tokenEnd)))
                }
                lexer.advance()
            }
        }
    }
}
