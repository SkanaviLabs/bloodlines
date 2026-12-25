// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/** The JSON object that `blood test --json` prints when it is done. */
internal class BloodTestReport(
    val tests: List<Test>,
    /** What was refused, tests included; the name of a load error is `request`. */
    val refusals: List<Refusal>,
    /** Set when the command failed before it looked for tests, or had nothing to say about any. */
    val message: String?,
) {
    class Refusal(val name: String, val reason: String)

    class Test(val name: String, val result: Result)

    sealed interface Result {
        class Passed(val stdout: String, val stderr: String) : Result
        class Failed(val failure: BloodTestFailure) : Result

        /** The compiler refused the code. */
        class Refused(val reason: String) : Result

        /** Listed only, or left out after an earlier failure (`--fail-fast`). */
        data object NotRun : Result
    }

    /** [text] is what the command printed besides [report]; without a report it is everything. */
    class Output(val report: BloodTestReport?, val text: String)

    companion object {
        /** Only stdout: progress and warnings go to stderr. */
        fun read(stdout: String): Output {
            parse(stdout)?.let { return Output(it, "") }
            // Something may have been printed around the report, which is one line.
            val lines = stdout.lines()
            for (index in lines.indices.reversed()) {
                if (!lines[index].startsWith("{")) continue
                val report = parse(lines[index]) ?: continue
                return Output(report, (lines.take(index) + lines.drop(index + 1)).joinToString("\n").trim())
            }
            return Output(null, stdout.trim())
        }

        private fun parse(text: String): BloodTestReport? {
            val json = try {
                JsonParser.parseString(text) as? JsonObject
            } catch (_: JsonParseException) {
                null
            } ?: return null
            val choices = json.array("choices")
            val message = json.string("message").ifEmpty { json.string("error") }
            if (choices == null && message.isEmpty()) return null
            return BloodTestReport(
                tests = choices.orEmpty().mapNotNull(::test),
                refusals = json.array("refusals").orEmpty().map { Refusal(it.string("name"), it.string("why")) },
                message = message.ifEmpty { null },
            )
        }

        private fun test(choice: JsonObject): Test? {
            val name = choice.string("name").ifEmpty { return null }
            val refusal = choice.string("refusal")
            val observation = choice.get("observation") as? JsonObject
            val result = when {
                refusal.isNotEmpty() -> Result.Refused(refusal)
                observation != null -> observed(observation)
                // Verdicts of an earlier run, if they ever come without what was observed then.
                choice.get("cached")?.toString() == "true" -> Result.Passed("", "")
                else -> Result.NotRun
            }
            return Test(name, result)
        }

        private fun observed(observation: JsonObject): Result {
            val stdout = programOutput(observation.string("stdout"))
            val stderr = observation.string("stderr")
            val stop = observation.string("stop")
            if (stop == "Complete") return Result.Passed(stdout, stderr)
            val rerun = observation.string("rerun").takeIf { observation.get("seed")?.isJsonPrimitive == true }
            return Result.Failed(BloodTestFailure.parse(stop, observation.string("detail"), stdout, stderr, rerun))
        }

        /** The test harness prints the `()` that a test returns, once for each seed. */
        private fun programOutput(stdout: String): String =
            if (stdout.lineSequence().all { it.isEmpty() || it == "()" }) "" else stdout.removeSuffix("()\n")

        private fun JsonObject.array(name: String): List<JsonObject>? =
            get(name)?.takeIf(JsonElement::isJsonArray)?.asJsonArray?.filterIsInstance<JsonObject>()

        private fun JsonObject.string(name: String): String {
            val value = get(name) ?: return ""
            return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else ""
        }
    }
}

/**
 * Why a test failed, taken apart for the test tree.
 *
 * @property trace what goes below the message: the place, a backtrace, how to repeat the case
 * @property actual the left side of a failed `==`, when the output says unambiguously what it was
 * @property isError a crash or a timeout rather than a failed assertion
 */
internal class BloodTestFailure(
    val message: String,
    val trace: String,
    val actual: String?,
    val expected: String?,
    val stdout: String,
    val stderr: String,
    val isError: Boolean,
) {
    companion object {
        private const val VM_ASSERT = "assertion_failed: "
        private val REPORT_START = Regex("""^blood (?:failure|trap): """, RegexOption.MULTILINE)

        /** `blood failure: assert failed in app:app.greets#13fb77d6c97f (main.blood:16)`; a title may contain anything. */
        private val NATIVE_ASSERT = Regex("""^blood failure: assert failed in .*? \(([^()\n]+:\d+)\)(?:\n|$)""", RegexOption.DOT_MATCHES_ALL)

        fun parse(stop: String, detail: String, stdout: String, stderr: String, rerun: String?): BloodTestFailure {
            // What the test printed comes before the report, both here and in stderr.
            val start = REPORT_START.findAll(detail).lastOrNull()?.range?.first ?: 0
            val report = detail.substring(start).trimEnd()
            val captured = stdout.isNotEmpty() || stderr.isNotEmpty()
            val errors = stderr.removeSuffix(detail.substring(start))
            val output = if (captured) stdout else detail.substring(0, start)

            val native = NATIVE_ASSERT.find(report)
            val operands = when {
                native != null -> report.substring(native.range.last + 1)
                report.startsWith(VM_ASSERT) -> report.removePrefix(VM_ASSERT)
                else -> null
            }
            val comparison = operands?.let(::comparison)
            val message = when {
                operands == null -> report.substringBefore('\n').ifEmpty { "The test stopped: ${stop.ifEmpty { "no result" }}" }
                operands.isEmpty() || comparison != null -> "Assertion failed"
                else -> "Assertion failed: $operands"
            }
            val trace = listOfNotNull(
                native?.let { "at ${it.groupValues[1]}" },
                if (operands == null) report.substringAfter('\n', "").ifEmpty { null } else null,
                rerun?.ifEmpty { null }?.let { "Run this case again: $it" },
            ).joinToString("\n")
            return BloodTestFailure(message, trace, comparison?.first, comparison?.second, output, errors, operands == null)
        }

        /**
         * The sides of `left != right`. Quotes inside printed strings are not escaped, so a text that can be split
         * in two ways yields `null`, as does one that is a message rather than two values.
         */
        internal fun comparison(text: String): Pair<String, String>? {
            val splits = generateSequence(text.indexOf(NOT_EQUAL)) { text.indexOf(NOT_EQUAL, it + 1) }
                .takeWhile { it >= 0 }
                .map { text.substring(0, it) to text.substring(it + NOT_EQUAL.length) }
                .filter { (left, right) -> isString(left) && isString(right) || SCALAR.matches(left) && SCALAR.matches(right) }
                .take(2).toList()
            return splits.singleOrNull()
        }

        private fun isString(text: String): Boolean = text.length >= 2 && text.startsWith('"') && text.endsWith('"')

        private const val NOT_EQUAL = " != "
        private val SCALAR = Regex("""-?\d[\w.+-]*|-?inf|nan|true|false|'(?:[^'\\]|\\.)+'""", RegexOption.IGNORE_CASE)
    }
}
