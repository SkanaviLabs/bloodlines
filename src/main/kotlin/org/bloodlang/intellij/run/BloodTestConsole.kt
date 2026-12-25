// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.actions.AbstractRerunFailedTestsAction
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing
import com.intellij.execution.testframework.sm.runner.GeneralTestEventsProcessor
import com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.events.TestFailedEvent
import com.intellij.execution.testframework.sm.runner.events.TestFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestIgnoredEvent
import com.intellij.execution.testframework.sm.runner.events.TestOutputEvent
import com.intellij.execution.testframework.sm.runner.events.TestStartedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteFinishedEvent
import com.intellij.execution.testframework.sm.runner.events.TestSuiteStartedEvent
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComponentContainer
import com.intellij.openapi.util.Key
import java.nio.file.Path

internal class BloodTestConsoleProperties(
    private val tests: BloodTestConfiguration,
    private val workingDirectory: Path,
    executor: Executor,
    private val isStopped: () -> Boolean,
) : SMTRunnerConsoleProperties(tests, FRAMEWORK, executor), SMCustomMessagesParsing {

    init {
        // Finds the failed line, for "Jump to Source" on a failed test.
        addStackTraceFilter(BloodConsoleFilter(tests.project, workingDirectory))
    }

    override fun createTestEventsConverter(testFrameworkName: String, consoleProperties: TestConsoleProperties): OutputToGeneralTestEventsConverter =
        BloodTestEventsConverter(testFrameworkName, consoleProperties, isStopped)

    override fun getTestLocator(): SMTestLocator = BloodTestLocator(workingDirectory)

    override fun createRerunFailedTestsAction(consoleView: ConsoleView): AbstractRerunFailedTestsAction =
        BloodRerunFailedTestsAction(consoleView, this, tests)

    companion object {
        const val FRAMEWORK: String = "Blood"
    }
}

/**
 * Collects the report and, when the process has ended, plays it back as events of the test tree.
 *
 * @param isStopped whether the user stopped the run: then a missing report is no failure
 */
internal class BloodTestEventsConverter(
    frameworkName: String,
    private val consoleProperties: TestConsoleProperties,
    private val isStopped: () -> Boolean,
) : OutputToGeneralTestEventsConverter(frameworkName, consoleProperties) {

    private val stdout = StringBuilder()

    override fun process(text: String, outputType: Key<*>) {
        if (ProcessOutputType.isStdout(outputType)) {
            synchronized(stdout) { stdout.append(text) }
        } else {
            super.process(text, outputType)
        }
    }

    override fun flushBufferOnProcessTermination(exitCode: Int) {
        super.flushBufferOnProcessTermination(exitCode)
        val processor = processor ?: return
        val output = synchronized(stdout) { stdout.toString() }
        BloodTestEvents(processor) { names -> namespaces(consoleProperties.project, names) }.report(output, exitCode, isStopped())
    }

    /** The declared namespaces of the tests called [names]: a name alone does not say where a dotted title starts. */
    private fun namespaces(project: Project, names: Collection<String>): Map<String, String> =
        ReadAction.nonBlocking<Map<String, String>> {
            val declared = BloodRunTargets.testsByName(project)
            names.mapNotNull { name -> declared[name]?.firstOrNull()?.let { name to BloodRunTargets.namespaceOf(it) } }.toMap()
        }.expireWith(consoleProperties).executeSynchronously().orEmpty()
}

/** Turns the output of a finished `blood test --json` into events. */
internal class BloodTestEvents(
    private val processor: GeneralTestEventsProcessor,
    private val namespaces: (Collection<String>) -> Map<String, String>,
) {
    private var hasFailure = false

    fun report(stdout: String, exitCode: Int, stopped: Boolean) {
        val output = BloodTestReport.read(stdout)
        if (output.text.isNotEmpty()) print(output.text, ProcessOutputTypes.STDOUT)
        val report = output.report
        processor.onTestsReporterAttached()
        if (report == null && stopped) {
            // The platform shows a run as terminated when something in it has not finished.
            processor.onTestStarted(TestStartedEvent(RUN_NODE, null as String?))
            return
        }
        if (report == null) {
            failRun("The output of blood test is not a test report (exit code $exitCode)", output.text)
            return
        }
        showTests(report.tests)
        val shown = report.tests.mapTo(HashSet()) { it.name }
        val others = report.refusals.filter { it.name !in shown }.map(::describe)
        when {
            // Such as a function that some test needs: the tests themselves say what came of it.
            hasFailure -> others.forEach { print(it, ProcessOutputTypes.STDERR) }
            others.isNotEmpty() -> failRun("Blood refused to run the tests", others.joinToString("\n\n"))
            report.message != null -> failRun(report.message, "")
            report.tests.isEmpty() -> failRun("No tests were run", "")
            exitCode != 0 && !stopped -> failRun("blood test failed with exit code $exitCode", "")
        }
    }

    private fun describe(refusal: BloodTestReport.Refusal): String =
        if (refusal.name.isEmpty() || refusal.name == LOAD_ERROR) refusal.reason else "${refusal.name}: ${refusal.reason}"

    private fun showTests(tests: List<BloodTestReport.Test>) {
        val declared = namespaces(tests.map { it.name })
        val groups = tests.groupBy { declared[it.name] ?: BloodTestLocator.likelyNamespace(it.name) }
        processor.onTestsCountInSuite(tests.size)
        for ((namespace, members) in groups) {
            if (namespace.isEmpty()) {
                members.forEach { show(it.name, it) }
                continue
            }
            processor.onSuiteStarted(TestSuiteStartedEvent(namespace, BloodTestLocator.namespaceUrl(namespace)))
            members.forEach { show(it.name.removePrefix("$namespace."), it) }
            processor.onSuiteFinished(TestSuiteFinishedEvent(namespace))
        }
    }

    private fun show(title: String, test: BloodTestReport.Test) {
        processor.onTestStarted(TestStartedEvent(title, BloodTestLocator.testUrl(test.name)))
        when (val result = test.result) {
            is BloodTestReport.Result.Passed -> printOutput(title, result.stdout, result.stderr)
            is BloodTestReport.Result.Failed -> {
                val failure = result.failure
                printOutput(title, failure.stdout, failure.stderr)
                fail(title, failure.message, failure.trace, failure.isError, failure.actual, failure.expected)
            }
            is BloodTestReport.Result.Refused ->
                fail(title, result.reason.substringBefore('\n'), result.reason.substringAfter('\n', ""), isError = true)
            BloodTestReport.Result.NotRun -> processor.onTestIgnored(TestIgnoredEvent(title, "Not run", null))
        }
        processor.onTestFinished(TestFinishedEvent(title, null))
    }

    private fun printOutput(title: String, stdout: String, stderr: String) {
        if (stdout.isNotEmpty()) processor.onTestOutput(TestOutputEvent(title, stdout.withLineEnd(), true))
        if (stderr.isNotEmpty()) processor.onTestOutput(TestOutputEvent(title, stderr.withLineEnd(), false))
    }

    private fun fail(title: String, message: String, trace: String, isError: Boolean, actual: String? = null, expected: String? = null) {
        hasFailure = true
        processor.onTestFailure(TestFailedEvent(title, message, trace, isError, actual, expected))
    }

    /** A failure of the run as a whole. As a node of the tree it cannot be taken for a success. */
    private fun failRun(message: String, details: String) {
        processor.onTestStarted(TestStartedEvent(RUN_NODE, null as String?))
        fail(RUN_NODE, message, details, isError = true)
        processor.onTestFinished(TestFinishedEvent(RUN_NODE, null))
    }

    private fun print(text: String, type: Key<*>) = processor.onUncapturedOutput(text.withLineEnd(), type)

    private fun String.withLineEnd(): String = if (endsWith("\n")) this else this + "\n"

    companion object {
        const val RUN_NODE: String = "blood test"
        private const val LOAD_ERROR = "request"
    }
}

/** Runs the failed tests of the last run by name, whatever the configuration selects. */
internal class BloodRerunFailedTestsAction(
    container: ComponentContainer,
    properties: TestConsoleProperties,
    private val tests: BloodTestConfiguration,
) : AbstractRerunFailedTestsAction(container) {

    init {
        init(properties)
    }

    override fun getRunProfile(environment: ExecutionEnvironment): MyRunProfile {
        val names = getFailedTests(tests.project).filterIsInstance<SMTestProxy>()
            .filter { it.isLeaf }
            .mapNotNull { proxy -> proxy.locationUrl?.let(BloodTestLocator::testName) }
            .distinct()
        // When the run failed as a whole there are no names, and it is repeated as it was.
        val arguments = if (names.isEmpty()) tests.arguments() else tests.argumentsForTests(names)
        return object : MyRunProfile(tests) {
            override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
                BloodTestState(environment, tests, arguments)
        }
    }
}
