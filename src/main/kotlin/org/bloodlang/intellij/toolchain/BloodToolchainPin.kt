// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.index.BloodPackages
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import org.bloodlang.intellij.BloodTypes as T

/**
 * The compiler version a project asks for with `toolchain: "X.Y.Z"`.
 *
 * Manifests are read from disk, as the launcher does, so unsaved edits do not count.
 */
object BloodToolchainPin {

    /** [version] is the text as written; the launcher refuses anything but `X.Y.Z`. */
    data class Pin(val version: String, val manifest: Path)

    /**
     * The pin that the launcher obeys when started in [directory]. The nearest `workspace.blood` decides,
     * except for a package that it does not list as a member; without one the nearest `package.blood` does.
     */
    fun find(directory: Path): Pin? {
        val start = directory.toAbsolutePath().normalize()
        val packageManifest = nearest(start, BloodPackages.MANIFEST_NAME)
        val workspaceManifest = nearest(start, BloodPackages.WORKSPACE_MANIFEST_NAME)
        val workspace = workspaceManifest?.let(::read)
        if (workspace != null && !excludes(workspace, workspaceManifest.parent, packageManifest?.parent)) {
            return pin(workspace, workspaceManifest)
        }
        return packageManifest?.let { manifest -> read(manifest)?.let { pin(it, manifest) } }
    }

    private fun nearest(start: Path, name: String): Path? =
        generateSequence(start) { it.parent }.map { it.resolve(name) }.firstOrNull(Files::isRegularFile)

    private fun pin(manifest: Manifest, file: Path): Pin? = manifest.toolchain?.let { Pin(it, file) }

    private fun excludes(workspace: Manifest, root: Path, packageRoot: Path?): Boolean {
        val members = workspace.members ?: return false
        if (packageRoot == null || packageRoot == root || !packageRoot.startsWith(root)) return false
        val relative = root.relativize(packageRoot)
        return members.none { member ->
            try {
                val pattern = member.removePrefix("./").trimEnd('/')
                FileSystems.getDefault().getPathMatcher("glob:$pattern").matches(relative)
            } catch (_: IllegalArgumentException) {
                false
            }
        }
    }

    private class Manifest(val toolchain: String?, val members: List<String>?)

    private class Token(val type: IElementType, val text: String)

    private fun read(file: Path): Manifest? {
        val text = try {
            Files.readString(file)
        } catch (_: IOException) {
            return null
        }
        return parse(text)
    }

    /** Only fields of the manifest itself count, not those of a nested `Dep`. */
    private fun parse(text: String): Manifest {
        val tokens = codeTokens(text)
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
                "toolchain" -> toolchain = toolchain ?: stringAt(tokens, index + 2)
                "members" -> if (tokens.getOrNull(index + 2)?.type === T.LBRACKET) members = stringsAt(tokens, index + 3)
            }
        }
        return Manifest(toolchain, members)
    }

    private fun stringsAt(tokens: List<Token>, start: Int): List<String> =
        (start until tokens.size).asSequence()
            .takeWhile { tokens[it].type !== T.RBRACKET }
            .mapNotNull { stringAt(tokens, it) }
            .toList()

    /** The value of a string without escapes; neither versions nor member paths need any. */
    private fun stringAt(tokens: List<Token>, index: Int): String? {
        val first = tokens.getOrNull(index) ?: return null
        if (first.type === T.RAW_STRING) return first.text.removePrefix("r").trim('#').removeSurrounding("\"")
        val text = tokens.getOrNull(index + 1) ?: return null
        val end = tokens.getOrNull(index + 2) ?: return null
        return text.text.takeIf { first.type === T.STRING_START && text.type === T.STRING_TEXT && end.type === T.STRING_END }
    }

    private fun codeTokens(text: String): List<Token> = buildList {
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
