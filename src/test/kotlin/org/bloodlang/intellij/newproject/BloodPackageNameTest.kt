// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import junit.framework.TestCase
import org.bloodlang.intellij.BloodTypes

class BloodPackageNameTest : TestCase() {

    fun testDirectoryNamesAreNormalisedAsByTheCli() {
        for ((directory, name) in NORMALISED) assertEquals(name, BloodPackageName.fromDirectory(directory))
        assertEquals("_lead", BloodPackageName.fromDirectory("-lead"))
    }

    fun testValidNames() {
        for (name in VALID) assertNull(name, BloodPackageName.problem(name, program = false))
    }

    fun testInvalidNames() {
        for (name in INVALID) assertNotNull(name, BloodPackageName.problem(name, program = false))
    }

    fun testApplicationsNeedALowercaseLastPart() {
        for (name in VALID - LIBRARY_ONLY) assertNull(name, BloodPackageName.problem(name, program = true))
        for (name in LIBRARY_ONLY + INVALID) assertNotNull(name, BloodPackageName.problem(name, program = true))
        assertEquals("'App' must start with a lowercase letter in an application", BloodPackageName.problem("a.App", program = true))
    }

    fun testProblemsSayWhatIsWrong() {
        assertEquals("Use only ASCII letters, digits, '_' and '.'", BloodPackageName.problem("my app", program = false))
        assertEquals("'1b' must start with a letter or '_'", BloodPackageName.problem("a.1b", program = false))
        assertEquals("'fn' is reserved in Blood", BloodPackageName.problem("a.fn", program = false))
        assertEquals("'std' is a reserved root namespace", BloodPackageName.problem("std.x", program = false))
    }

    /** What Blood 0.0.23 does; [BloodRealToolchainNewProjectTest] compares these lists with the real CLI. */
    companion object {
        val NORMALISED: Map<String, String> = mapOf("my-app" to "my_app", "MyApp" to "myapp", "a-b.c-d" to "a_b.c_d")

        val VALID: List<String> = listOf(
            "app", "MyApp", "my_app", "a.b", "_x", "__", "_1", "main", "core", "prelude", "a.blood", "x.std", "Blood",
            "null", "int", "str", "spawn", "a".repeat(128), "Acme.app", "a.App", "a._x",
        )

        /** Those of [VALID] that a library may have and an application may not. */
        val LIBRARY_ONLY: Set<String> = setOf("MyApp", "_x", "__", "_1", "Blood", "a.App", "a._x")

        val INVALID: List<String> = listOf(
            "", "my-app", "my app", "1abc", "a..b", ".a", "a.", "a.1b", "über", "aé", "a,b", "a.fn", "blood", "std", "blood.a", "std.x",
            "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok", "with_timeout", "a".repeat(129),
        ) + BloodTypes.HARD_KEYWORDS + BloodTypes.CONTEXTUAL_WORDS + BloodTypes.TYPE_HEAD_WORDS
    }
}
