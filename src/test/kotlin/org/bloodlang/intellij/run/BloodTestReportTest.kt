// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import junit.framework.TestCase

class BloodTestReportTest : TestCase() {

    private fun failure(detail: String, stdout: String = "", stderr: String = "", stop: String = "Failed", rerun: String? = null): BloodTestFailure =
        BloodTestFailure.parse(stop, detail, stdout, stderr, rerun)

    fun testComparison() {
        assertEquals("4" to "5", BloodTestFailure.comparison("4 != 5"))
        assertEquals("-1.5" to "2e9", BloodTestFailure.comparison("-1.5 != 2e9"))
        assertEquals("true" to "false", BloodTestFailure.comparison("true != false"))
        assertEquals("\"a\nb\"" to "\"\"", BloodTestFailure.comparison("\"a\nb\" != \"\""))
        assertEquals("\"a != b\"" to "\"c\"", BloodTestFailure.comparison("\"a != b\" != \"c\""))
        assertEquals("\"say \"hi\"\"" to "\"x\"", BloodTestFailure.comparison("\"say \"hi\"\" != \"x\""))
    }

    fun testUnclearComparison() {
        // Either "a" and "b" != "c", or "a" != "b" and "c".
        assertNull(BloodTestFailure.comparison("\"a\" != \"b\" != \"c\""))
        assertNull(BloodTestFailure.comparison("4 == 4"))
        assertNull(BloodTestFailure.comparison("4 <= 7"))
        assertNull(BloodTestFailure.comparison("the sizes != the capacity"))
        assertNull(BloodTestFailure.comparison("4 != \"5\""))
        assertNull(BloodTestFailure.comparison(""))
    }

    fun testAssertion() {
        val failure = failure("blood failure: assert failed in shop:shop.a (b.blood:1) c#d36b (main.blood:10)\n4 != 5\n")
        assertEquals("Assertion failed", failure.message)
        assertEquals("at main.blood:10", failure.trace)
        assertEquals("4", failure.actual)
        assertEquals("5", failure.expected)
        assertFalse(failure.isError)
    }

    fun testAssertionWithoutComparison() {
        val failure = failure("blood failure: assert failed in shop:shop.x#d36b (main.blood:10)\n4 <= 7\n")
        assertEquals("Assertion failed: 4 <= 7", failure.message)
        assertNull(failure.actual)
        assertEquals("Assertion failed", failure("blood failure: assert failed in shop:shop.x#d36b (main.blood:10)\n").message)
    }

    fun testOutputOfTheTestIsNotPartOfTheFailure() {
        val report = "blood failure: assert failed in shop:shop.x#d36b (main.blood:10)\n4 != 5\n"
        val captured = failure("out\ndebug\n$report", "out\n", "debug\n$report")
        assertEquals("out\n", captured.stdout)
        assertEquals("debug\n", captured.stderr)
        assertEquals("Assertion failed", captured.message)
        // Without --show-output only the detail has it.
        val uncaptured = failure("out\ndebug\n$report")
        assertEquals("out\ndebug\n", uncaptured.stdout)
        assertEquals("", uncaptured.stderr)
    }

    fun testVirtualMachine() {
        val failure = failure("assertion_failed: 0 != 1", rerun = "blood test --replay x")
        assertEquals("0" to "1", failure.actual to failure.expected)
        assertEquals("Run this case again: blood test --replay x", failure.trace)
    }

    fun testCrashAndTimeout() {
        val crash = failure("blood trap: bounds_check in a:a.at at main.blood:7: index 9\nbacktrace:\n  #0 a\n")
        assertEquals("blood trap: bounds_check in a:a.at at main.blood:7: index 9", crash.message)
        assertEquals("backtrace:\n  #0 a", crash.trace)
        assertTrue(crash.isError)
        assertEquals("case timed out after 2000 ms", failure("case timed out after 2000 ms", stop = "Timeout").message)
        assertEquals("The test stopped: Killed", failure("", stop = "Killed").message)
    }

    fun testReportAmongOtherOutput() {
        val output = BloodTestReport.read("note\n{\"choices\":[{\"name\":\"a.x\",\"observation\":{\"stop\":\"Complete\"}}]}\nbye\n")
        assertEquals("note\nbye", output.text)
        assertEquals(listOf("a.x"), output.report!!.tests.map { it.name })
    }

    fun testNoReport() {
        for (text in listOf("", "oops\n", "{\"choices\":", "[1]", "{\"other\":1}", "null")) {
            val output = BloodTestReport.read(text)
            assertNull(text, output.report)
            assertEquals(text.trim(), output.text)
        }
    }

    /** Fields that are missing or of another type must not break the rest. */
    fun testUnexpectedFields() {
        val report = BloodTestReport.read(
            """{"choices":[1,{"id":"x"},{"name":"a.x","refusal":null,"observation":{"stop":7}},{"name":"a.y"},{"name":"a.z","cached":true,"observation":null}],"refusals":{}}""",
        ).report!!
        assertEquals(listOf("a.x", "a.y", "a.z"), report.tests.map { it.name })
        assertTrue(report.tests[0].result is BloodTestReport.Result.Failed)
        assertEquals(BloodTestReport.Result.NotRun, report.tests[1].result)
        assertTrue(report.tests[2].result is BloodTestReport.Result.Passed)
    }

    fun testUnescape() {
        assertEquals("a\"b\\c'\t$ \u00e9A", BloodRunTargets.unescape("a\\\"b\\\\c\\'\\t$$ \\u{+e9}\\x41"))
        assertEquals("\${x} \$y", BloodRunTargets.unescape("\${x} \$y"))
        for (wrong in listOf("\\q", "\\", "\\x4", "\\u{", "\\u{110000}", "\\uA")) assertNull(wrong, BloodRunTargets.unescape(wrong))
    }

    fun testLikelyNamespace() {
        assertEquals("shop.type", BloodTestLocator.likelyNamespace("shop.type.in raw"))
        assertEquals("shop", BloodTestLocator.likelyNamespace("shop.two words. and more"))
        assertEquals("", BloodTestLocator.likelyNamespace("alone"))
        assertEquals("", BloodTestLocator.likelyNamespace("two words.x"))
    }
}
