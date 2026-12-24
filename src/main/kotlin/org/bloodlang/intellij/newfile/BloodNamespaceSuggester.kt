// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newfile

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiManager
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.BloodTypes as T

/**
 * Chooses the namespace of a new file.
 *
 * Blood does not derive namespaces from folders: subfolders without a manifest
 * keep the namespace of their parent. The files already in the directory decide,
 * then those of its ancestors up to the package root, then the package name.
 *
 * Files are only lexed, so this is cheap in large directories and works while
 * the IDE is indexing.
 */
object BloodNamespaceSuggester {

    /** The namespace for a new file in [directory], or `null` when nothing implies one. */
    fun suggest(directory: PsiDirectory): String? {
        val project = directory.project
        val root = BloodPackages.rootOfDirectory(directory.virtualFile)
        val fileIndex = ProjectFileIndex.getInstance(project)
        var current: VirtualFile? = directory.virtualFile
        while (current != null) {
            // Without a package, folders outside the project say nothing about it.
            if (root == null && !fileIndex.isInContent(current)) return null
            sharedNamespace(project, current)?.let { return it }
            if (current == root) return packageNamespace(project, current)
            current = current.parent
        }
        return null
    }

    /**
     * The most common namespace in [directory]. A folder of scripts gives every file
     * its own namespace; copying one of those would be wrong, so it yields `null`.
     */
    private fun sharedNamespace(project: Project, directory: VirtualFile): String? {
        val counts = directory.children
            .filter {
                BloodWorkspaceFiles.isBloodFile(it) &&
                    it.name != BloodPackages.MANIFEST_NAME && it.name != BloodPackages.WORKSPACE_MANIFEST_NAME
            }
            .mapNotNull { file -> textOf(project, file)?.let(::declaredNamespace) }
            .groupingBy { it }
            .eachCount()
        val best = counts.entries.minWithOrNull(
            compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.length }.thenBy { it.key },
        ) ?: return null
        return best.key.takeIf { best.value > 1 || counts.size == 1 }
    }

    /** The leading `namespace` directive of [text], as written. */
    private fun declaredNamespace(text: CharSequence): String? {
        val tokens = codeTokens(text).iterator()
        if (!tokens.hasNext()) return null
        val first = tokens.next()
        if (first.type !== T.KEYWORD || first.text != "namespace") return null
        val path = StringBuilder()
        var expectSegment = true
        for (token in tokens) {
            val matches = if (expectSegment) token.type === T.IDENTIFIER || token.type === T.KEYWORD else token.type === T.DOT
            if (!matches) break
            path.append(token.text)
            expectSegment = !expectSegment
        }
        return path.toString().takeIf { it.isNotEmpty() && !expectSegment }
    }

    /** `Package { name: "my-app" }` implies `my_app`, as `blood new` does. */
    private fun packageNamespace(project: Project, root: VirtualFile): String? {
        val text = root.findChild(BloodPackages.MANIFEST_NAME)?.let { textOf(project, it) } ?: return null
        val name = manifestName(text) ?: return null
        val segments = name.replace('-', '_').split('.')
        if (!segments.all(SEGMENT::matches)) return null
        return segments.joinToString(".") { if (it in T.HARD_KEYWORDS) "r#$it" else it }
    }

    /** The `name` field of the package itself, not of a nested `Dep` or `Batch`. */
    private fun manifestName(text: CharSequence): String? {
        var depth = 0
        val recent = ArrayDeque<Token>()
        for (token in codeTokens(text)) {
            when (token.type) {
                T.LBRACE, T.LBRACKET, T.LPAREN -> depth++
                T.RBRACE, T.RBRACKET, T.RPAREN -> depth--
            }
            if (depth == 1 && token.type === T.STRING_TEXT &&
                recent.map { it.type } == listOf(T.IDENTIFIER, T.COLON, T.STRING_START) && recent.first().text == "name"
            ) {
                return token.text
            }
            recent.addLast(token)
            if (recent.size > 3) recent.removeFirst()
        }
        return null
    }

    private class Token(val type: IElementType, val text: String)

    private fun codeTokens(text: CharSequence): Sequence<Token> = sequence {
        val lexer = BloodLexer()
        lexer.start(text)
        while (true) {
            val type = lexer.tokenType ?: break
            if (type !in T.WHITESPACE_SET && type !in T.COMMENT_SET) {
                yield(Token(type, text.subSequence(lexer.tokenStart, lexer.tokenEnd).toString()))
            }
            lexer.advance()
        }
    }

    /** Current text, including unsaved edits. */
    private fun textOf(project: Project, file: VirtualFile): CharSequence? =
        PsiManager.getInstance(project).findFile(file)?.viewProvider?.contents

    private val SEGMENT = Regex("[A-Za-z_][A-Za-z0-9_]*")
}
