// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import junit.framework.TestCase
import org.bloodlang.intellij.BloodTypes

class BloodPackageNameTest : TestCase() {

    fun testDirectoryNamesAreNormalisedAsByTheCli() {
        for ((directory, name) in NORMALISED) assertEquals(name, BloodPackageName.fromDirectory(directory))
    }

    fun testValidNames() {
        for (name in VALID) assertNull(name, BloodPackageName.problem(name))
    }

    fun testInvalidNames() {
        for (name in INVALID) assertNotNull(name, BloodPackageName.problem(name))
    }

    fun testProblemsSayWhatIsWrong() {
        assertEquals("Use only ASCII letters, digits, '_' and '.'", BloodPackageName.problem("my app"))
        assertEquals("'1b' must start with a letter or '_'", BloodPackageName.problem("a.1b"))
        assertEquals("'fn' is reserved in Blood", BloodPackageName.problem("a.fn"))
        assertEquals("'std' is a reserved root namespace", BloodPackageName.problem("std.x"))
    }

    /** What Blood 0.0.22 does; [BloodRealToolchainNewProjectTest] compares these lists with the real CLI. */
    companion object {
        val NORMALISED: Map<String, String> = mapOf("my-app" to "my_app", "MyApp" to "MyApp", "a-b.c-d" to "a_b.c_d", "-lead" to "_lead")

        val VALID: List<String> = listOf(
            "app", "MyApp", "my_app", "a.b", "_x", "__", "_1", "main", "core", "prelude", "a.blood", "x.std", "Blood",
            "null", "int", "str", "spawn", "a".repeat(128),
        )

        val INVALID: List<String> = listOf(
            "", "my-app", "my app", "1abc", "a..b", ".a", "a.", "a.1b", "über", "aé", "a,b", "a.fn", "blood", "std", "blood.a", "std.x",
            "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok", "with_timeout", "a".repeat(129),
        ) + BloodTypes.HARD_KEYWORDS + BloodTypes.CONTEXTUAL_WORDS + BloodTypes.TYPE_HEAD_WORDS
    }
}
