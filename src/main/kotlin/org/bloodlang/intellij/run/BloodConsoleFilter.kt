// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import org.bloodlang.intellij.index.BloodPackages

/**
 * Links `main.blood:16:12` and `main.blood:16` in the output of `blood`.
 *
 * The compiler prints paths relative to the root of the package or workspace, wherever it was started, and those of
 * a script relative to the working directory. A running script calls its source `main.blood`, whatever its real name.
 */
class BloodConsoleFilter(
    private val project: Project,
    private val workingDirectory: Path,
    private val script: Path? = null,
) : Filter, DumbAware {

    /** The working directory, then the directories above it that have a manifest. */
    private val roots: List<Path> by lazy {
        val start = workingDirectory.toAbsolutePath().normalize()
        val above = generateSequence(start.parent) { it.parent }
            .filter { directory -> BloodPackages.MANIFESTS.any { Files.isRegularFile(directory.resolve(it)) } }
        listOf(start) + above
    }

    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        if (EXTENSION !in line) return null
        val lineStart = entireLength - line.length
        // Only the arrow says where a path with spaces starts.
        val arrow = ARROW.find(line)
        val matches = if (arrow != null) sequenceOf(arrow) else LOCATION.findAll(line)
        val links = matches.mapNotNull { match ->
            val path = match.groups["path"] ?: return@mapNotNull null
            val file = find(path.value) ?: return@mapNotNull null
            val row = match.groups["line"]?.value?.toIntOrNull() ?: return@mapNotNull null
            val column = match.groups["column"]?.value?.toIntOrNull() ?: 1
            val link = OpenFileHyperlinkInfo(project, file, maxOf(row - 1, 0), maxOf(column - 1, 0))
            Filter.ResultItem(lineStart + path.range.first, lineStart + match.range.last + 1, link)
        }.toList()
        return if (links.isEmpty()) null else Filter.Result(links)
    }

    private fun find(text: String): VirtualFile? {
        if (script != null && text == SCRIPT_ALIAS) return find(script)
        val path = try {
            Path.of(text)
        } catch (_: InvalidPathException) {
            return null
        }
        return if (path.isAbsolute) find(path) else roots.firstNotNullOfOrNull { find(it.resolve(path).normalize()) }
    }

    private fun find(path: Path): VirtualFile? =
        LocalFileSystem.getInstance().findFileByNioFile(path)?.takeUnless { it.isDirectory }

    private companion object {
        const val EXTENSION = ".blood:"
        const val SCRIPT_ALIAS = "main.blood"

        /** Errors in manifests have a space before the line number. */
        const val POSITION = """: ?(?<line>\d+)(?::(?<column>\d+))?"""

        val ARROW = Regex("""^\s*--> (?<path>.+\.blood)$POSITION""")
        val LOCATION = Regex("""(?<path>(?:\b[A-Za-z]:[\\/])?[^\s:()\[\]{}'"`<>|]+\.blood)$POSITION""")
    }
}
