// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import java.nio.file.Files
import java.nio.file.Path

class BloodConsoleFilterTest : BloodRunTestCase() {

    private fun file(path: String): Path =
        write(home.resolve(path), (" ".repeat(LINE_LENGTH - 1) + "\n").repeat(50)).also { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }

    /** `linked text -> file:line:column` for each link, counted from 1 as in the output. */
    private fun links(line: String, directory: Path = home, script: Path? = null): List<String> {
        val before = 100
        val result: Filter.Result = BloodConsoleFilter(project, directory, script).applyFilter(line, before + line.length) ?: return emptyList()
        return result.resultItems.map { item ->
            val descriptor = (item.hyperlinkInfo as OpenFileHyperlinkInfo).descriptor!!
            val path = home.relativize(Path.of(descriptor.file.path))
            val text = line.substring(item.highlightStartOffset - before, item.highlightEndOffset - before)
            "$text -> $path:${descriptor.offset / LINE_LENGTH + 1}:${descriptor.offset % LINE_LENGTH + 1}"
        }
    }

    fun testCompilerOutput() {
        file("main.blood")
        file("sub/other.blood")
        assertEquals(listOf("main.blood:16:12 -> main.blood:16:12"), links(" --> main.blood:16:12\n"))
        assertEquals(
            listOf("sub/other.blood:3:24 -> sub/other.blood:3:24"),
            links("[check] rejected type_mismatch: expected `u64`, found `str` (shop.f) at sub/other.blood:3:24 (expr 2)\n"),
        )
        assertEquals(listOf("main.blood:10 -> main.blood:10:1"), links("blood failure: assert failed in shop:shop.x#d36b (main.blood:10)\n"))
        assertEquals(listOf("main.blood:7 -> main.blood:7:1"), links("blood trap: bounds_check in shop:shop.at at main.blood:7: index 9 out of bounds\n"))
        assertEquals(
            listOf("main.blood:2:1 -> main.blood:2:1", "sub/other.blood:3:1 -> sub/other.blood:3:1"),
            links("(first declared at main.blood:2:1, duplicate at sub/other.blood:3:1)"),
        )
    }

    fun testSpacesAndAbsolutePaths() {
        val spaced = file("d ir/m x.blood")
        file("package.blood")
        assertEquals(listOf("d ir/m x.blood:2:17 -> d ir/m x.blood:2:17"), links(" --> d ir/m x.blood:2:17\n"))
        assertEquals(listOf("$spaced:2:17 -> d ir/m x.blood:2:17"), links("  --> $spaced:2:17\n"))
        assertEquals(listOf("$home/package.blood: 1:25 -> package.blood:1:25"), links("error: $home/package.blood: 1:25: expected comma\n"))
    }

    fun testUnknownFilesAreNotLinked() {
        file("main.blood")
        assertEmpty(links("std/asserts.blood:98\n"))
        assertEmpty(links("main.blood is fine\n"))
        assertEmpty(links("main.blood:x\n"))
        assertEmpty(links("plain text\n"))
    }

    /** Started in a member, the compiler still prints paths from the root of the workspace. */
    fun testWorkspaceMember() {
        file("workspace.blood")
        file("a/package.blood")
        file("a/main.blood")
        assertEquals(listOf("a/main.blood:8:26 -> a/main.blood:8:26"), links(" --> a/main.blood:8:26\n", home.resolve("a")))
        assertEquals(listOf("main.blood:8 -> a/main.blood:8:1"), links("(main.blood:8)\n", home.resolve("a")))
    }

    /** A running script calls itself `main.blood`. */
    fun testScript() {
        val script = file("tools/hello.blood")
        assertEquals(listOf("main.blood:4 -> tools/hello.blood:4:1"), links("blood trap: assertion_failed in script:script.main at main.blood:4\n", home, script))
        assertEquals(listOf("tools/hello.blood:4:2 -> tools/hello.blood:4:2"), links(" --> tools/hello.blood:4:2\n", home, script))
    }

    private companion object {
        const val LINE_LENGTH = 60
    }
}
