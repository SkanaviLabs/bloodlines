// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import junit.framework.TestCase
import java.nio.file.Path

class BloodToolchainLocatorTest : TestCase() {

    private val home = Path.of("/home/me")

    fun testOrder() {
        val env = mapOf("BLOOD_HOME" to "/opt/blood/", "PATH" to "/usr/bin:/usr/local/bin/")
        assertEquals(
            listOf("/opt/blood/bin/blood", "/home/me/.blood/bin/blood", "/usr/bin/blood", "/usr/local/bin/blood"),
            candidates(env),
        )
    }

    fun testDefaultRootWithoutEnvironment() {
        assertEquals(listOf("/home/me/.blood/bin/blood"), candidates(emptyMap()))
    }

    fun testRelativeEntriesAreIgnored() {
        val env = mapOf("BLOOD_HOME" to "blood", "PATH" to ".::bin:../tools:~/bin:/usr/bin")
        assertEquals(listOf("/home/me/.blood/bin/blood", "/usr/bin/blood"), candidates(env))
    }

    fun testRepeatedDirectoriesAppearOnce() {
        val env = mapOf("BLOOD_HOME" to "/home/me/.blood", "PATH" to "/usr/bin:/home/me/.blood/bin:/usr/bin")
        assertEquals(listOf("/home/me/.blood/bin/blood", "/usr/bin/blood"), candidates(env))
    }

    fun testWindows() {
        val env = mapOf(
            "LocalAppData" to "C:\\Users\\me\\AppData\\Local",
            "Path" to "C:\\Windows;\"D:\\My Tools\\\";.;bin;\\tools;C:tools;\\\\server\\share",
            "BLOOD_HOME" to "D:\\blood",
        )
        assertEquals(
            listOf(
                "D:\\blood\\bin\\blood.exe",
                "C:\\Users\\me\\AppData\\Local\\Programs\\Blood\\bin\\blood.exe",
                "C:\\Windows\\blood.exe",
                "D:\\My Tools\\blood.exe",
                "\\\\server\\share\\blood.exe",
            ),
            BloodToolchainLocator.candidates(env, Path.of("C:\\Users\\me"), windows = true).map(Path::toString),
        )
    }

    fun testWindowsWithoutLocalAppData() {
        assertEquals(
            listOf("C:\\Users\\me\\AppData\\Local\\Programs\\Blood\\bin\\blood.exe"),
            BloodToolchainLocator.candidates(emptyMap(), Path.of("C:\\Users\\me"), windows = true).map(Path::toString),
        )
    }

    private fun candidates(env: Map<String, String>): List<String> =
        BloodToolchainLocator.candidates(env, home, windows = false).map(Path::toString)
}
