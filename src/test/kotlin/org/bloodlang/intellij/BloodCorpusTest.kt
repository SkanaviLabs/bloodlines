// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import java.io.File

/**
 * Opt-in conformance check: parses every `.blood` file below the directory named
 * by the `BLOOD_CORPUS` environment variable (for example a checkout of the
 * official Blood repository) and requires that none reports a syntax error.
 * It does nothing when the variable is unset.
 *
 * All files of the supported Blood release pass, its negative fixtures included: those
 * are refused by the checker, not by the compiler's parser. A file that parser
 * refuses must be listed in [REFUSED_BY_COMPILER], with the compiler's message.
 *
 * Further variables: `BLOOD_CORPUS_SHARD=2/4` parses the second quarter of the
 * files, `BLOOD_CORPUS_SECONDS` limits the time (600 by default; running out of
 * it fails the test), `BLOOD_CORPUS_REPORT` names a file for the full result.
 */
class BloodCorpusTest : BloodLightTestCase() {
    fun testCorpusParsesWithoutErrors() {
        val root = System.getenv("BLOOD_CORPUS")?.let(::File) ?: return
        val (shard, shards) = (System.getenv("BLOOD_CORPUS_SHARD") ?: "1/1").split('/').map(String::toInt)
        val files = root.walkTopDown().filter { it.isFile && it.extension == "blood" }
            .sortedBy { it.length() }
            .filterIndexed { index, _ -> index % shards == shard - 1 }
            .toList()
        assertFalse("No .blood files below $root", files.isEmpty())
        val seconds = System.getenv("BLOOD_CORPUS_SECONDS")?.toLong() ?: 600
        val deadline = System.nanoTime() + seconds * 1_000_000_000

        val failures = ArrayList<String>()
        val slow = ArrayList<Pair<Long, String>>()
        for ((index, file) in files.withIndex()) {
            assertTrue("Out of time after $index of ${files.size} files", System.nanoTime() < deadline)
            val path = file.relativeTo(root).invariantSeparatorsPath
            val text = file.readText().replace("\r\n", "\n")
            val start = System.nanoTime()
            val psi = PsiFileFactory.getInstance(project).createFileFromText("c.blood", BloodFileType, text)
            val error = PsiTreeUtil.findChildOfType(psi, PsiErrorElement::class.java)
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > 300) slow += ms to path
            if (path in REFUSED_BY_COMPILER) {
                if (error == null) failures += "$path: the compiler refuses this file, but no error is reported"
            } else if (error != null) {
                val line = text.substring(0, error.textRange.startOffset).count { it == '\n' } + 1
                failures += "$path:$line: ${error.errorDescription} :: ${text.lines()[line - 1].trim().take(140)}"
            }
        }
        System.getenv("BLOOD_CORPUS_REPORT")?.let { report ->
            val summary = listOf("files=${files.size} bad=${failures.size}")
            val slowest = slow.sortedByDescending { it.first }.map { "SLOW ${it.first}ms ${it.second}" }
            File(report).writeText((summary + slowest + failures).joinToString("\n", postfix = "\n"))
        }
        assertTrue("Files with syntax errors:\n${failures.take(40).joinToString("\n")}", failures.isEmpty())
    }

    private companion object {
        /** Paths below the corpus root that the compiler's own parser refuses, each with its message. */
        val REFUSED_BY_COMPILER: Map<String, String> = emptyMap()
    }
}
