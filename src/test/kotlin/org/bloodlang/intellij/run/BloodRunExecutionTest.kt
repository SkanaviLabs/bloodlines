// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.Printable
import com.intellij.execution.testframework.Printer
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.states.TestStateInfo
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PsiTestUtil
import java.nio.file.Files
import java.nio.file.Path
import org.bloodlang.intellij.toolchain.BloodToolchainException

/** Runs configurations through the runner of the platform with a `blood` that prints what a real one printed. */
class BloodRunExecutionTest : BloodRunTestCase() {

    private fun log(): List<String> = Files.readAllLines(home.resolve("log"))

    fun testProgram() {
        fakeRun("hello\n", 3, "warning\n")
        val run = run(program { programArguments = "a b"; environment = EnvironmentVariablesData.create(mapOf("EXTRA" to "x y"), true) })
        assertEquals(3, run.exitCode)
        assertTrue(run.output, "hello\n" in run.output && "warning\n" in run.output)
        assertEquals(listOf(home.toString(), "auto=0 extra=x y", "[run]", "[--]", "[a]", "[b]"), log())
        assertInstanceOf(run.descriptor.executionConsole, ConsoleView::class.java)
    }

    fun testCommand() {
        fakeRun("ok: check\n", 0)
        assertEquals(0, run(command()).exitCode)
        assertEquals("[check]", log().last())
    }

    /** The exception of the toolchain must arrive as it is: its links are the way to fix the problem. */
    fun testMissingToolchain() {
        val error = assertThrows(BloodToolchainException::class.java) { run(program()) }
        assertEquals("The Blood toolchain was not found.", error.reason)
    }

    /** Runners of other plugins call the state on the EDT without preparing it. */
    fun testOtherRunner() {
        fakeRun("", 5)
        val environment = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), command()).build()
        val result = environment.state!!.execute(environment.executor, environment.runner)!!
        Disposer.register(testRootDisposable, result.executionConsole)
        result.processHandler.startNotify()
        wait("The process has not ended") { result.processHandler.isProcessTerminated }
        assertEquals(5, result.processHandler.exitCode)
    }

    fun testMissingWorkingDirectory() {
        fakeRun("", 0)
        val error = assertThrows(ExecutionException::class.java) { run(command("$home/none")) }
        assertEquals("Working directory does not exist: $home/none", error.message)
    }

    private fun <T : Throwable> assertThrows(type: Class<T>, action: () -> Unit): T {
        try {
            action()
        } catch (e: Throwable) {
            return assertInstanceOf(e, type)
        }
        throw AssertionError("Nothing was thrown")
    }

    // ------------------------------------------------------------------
    // Test tree
    // ------------------------------------------------------------------

    private fun runTests(file: String, exitCode: Int, stderr: String = ""): Run {
        fakeRun(resource(file), exitCode, stderr)
        return run(test())
    }

    /** Puts the sample into the project, so that names can be looked up. */
    private fun openSample(): Path {
        val directory = sample(home.resolve("shop"))
        val root = LocalFileSystem.getInstance().findFileByNioFile(directory)!!
        PsiTestUtil.addContentRoot(module, root)
        Disposer.register(testRootDisposable) { PsiTestUtil.removeContentEntry(module, root) }
        return directory
    }

    fun testReport() {
        val directory = openSample()
        fakeRun(resource("report.json"), 1, "progress\n")
        val run = run(test(directory.toString()))
        assertEquals(
            """
            FAILED shop
              failure a.b c
              passed adds "twice" é ${'$'}5
              failure ambiguous
              Error crash
              failure doubles
              passed prints
              failure seeds
              failure text
              failure wrong
            FAILED shop.second
              Error endless
            FAILED shop.type
              passed raw ${'$'}${'$'} \n
              Error refused

            """.trimIndent(),
            dump(run.tests).replace("Assertion failed", "failure"),
        )
        assertTrue(run.tests.isDefect)
        assertTrue(run.tests.isTestsReporterAttached)
    }

    fun testFailureDetails() {
        val run = runTests("report.json", 1)
        val wrong = leaf(run, "wrong")
        val diff = wrong.diffViewerProvider!!
        assertEquals("expected", "7", diff.left)
        assertEquals("actual", "6", diff.right)
        assertEquals("Assertion failed", wrong.errorMessage)
        assertEquals("at main.blood:15", wrong.stacktrace?.trim())
        assertNull(leaf(run, "ambiguous").diffViewerProvider)
        assertTrue(leaf(run, "ambiguous").errorMessage!!.contains("\"a\" != \"b\" != \"c\""))
        val refused = leaf(run, "refused")
        assertTrue(refused.errorMessage!!, "expected `u64`, found `str`" in refused.errorMessage!!)
        assertTrue(refused.stacktrace!!, "--> parts/more_tests.blood:5:36" in refused.stacktrace!!)
        assertEquals("case timed out after 2000 ms", leaf(run, "endless").errorMessage)
    }

    fun testCapturedOutput() {
        val run = runTests("report.json", 1, "note from blood\n")
        assertEquals("captured\nmain.blood:24: 8\n", printed(leaf(run, "prints")))
        assertTrue(printed(leaf(run, "wrong")), printed(leaf(run, "wrong")).startsWith("main.blood:14: 6\n"))
        val all = printed(run.tests)
        assertTrue(all, "note from blood\n" in all)
        assertFalse("Raw JSON is shown", "query-v2" in all || "\"choices\"" in all)
    }

    private fun printed(proxy: SMTestProxy): String {
        val text = StringBuilder()
        proxy.printOn(object : Printer {
            override fun print(value: String, contentType: ConsoleViewContentType) { text.append(value) }
            override fun onNewAvailable(printable: Printable) = printable.printOn(this)
            override fun printHyperlink(value: String, info: HyperlinkInfo?) { text.append(value) }
            override fun mark() = Unit
        })
        return text.toString()
    }

    fun testLoadError() = assertRunFailed(runTests("load-error.json", 2), "Blood refused to run the tests", "main.blood:35:12")

    fun testNoMatch() = assertRunFailed(runTests("no-match.json", 2), "Blood refused to run the tests", "nothing: no matching tests")

    fun testBadOption() = assertRunFailed(runTests("bad-option.json", 2), "unknown flag '--nope'", "")

    fun testNoProject() = assertRunFailed(runTests("no-project.json", 2), "no Blood workspace or package found in /project", "")

    fun testGarbage() {
        fakeRun("Segmentation fault\n{\"half", 139)
        assertRunFailed(run(test()), "The output of blood test is not a test report (exit code 139)", "Segmentation fault")
    }

    fun testNoOutput() {
        fakeRun("", 0)
        assertRunFailed(run(test()), "The output of blood test is not a test report (exit code 0)", "")
    }

    fun testNothingRun() {
        fakeRun("""{"choices":[],"refusals":[],"ok":true}""", 0)
        assertRunFailed(run(test()), "No tests were run", "")
    }

    /** Such as a function that could not be compiled while all tests passed. */
    fun testFailureOutsideTests() {
        val passed = """{"name":"a.x","refusal":"","observation":{"stop":"Complete"}}"""
        fakeRun("""{"choices":[$passed],"refusals":[{"name":"a.f","why":"incomplete reach"}],"ok":false}""", 1)
        val run = run(test())
        assertEquals("passed a", dump(run.tests).lines().first())
        assertTrue(run.tests.isDefect)
        assertTrue(leaf(run, BloodTestEvents.RUN_NODE).stacktrace!!, "a.f: incomplete reach" in leaf(run, BloodTestEvents.RUN_NODE).stacktrace!!)
        fakeRun("""{"choices":[$passed],"ok":false}""", 1)
        assertTrue(run(test()).tests.isDefect)
        fakeRun("""{"choices":[$passed],"ok":true}""", 0)
        assertTrue(run(test()).tests.isPassed)
    }

    /** Stopping a run is no failure of the tests. */
    fun testStopped() {
        fakeBlood(home.resolve(".blood/bin/blood"), "0.0.22", "echo started >&2; exec sleep 60")
        val run = run(test()) { it.destroyProcess() }
        assertTrue((run.descriptor.processHandler as BloodProcessHandler).isStopped)
        assertTrue(run.tests.wasTerminated())
        assertTrue(leaf(run, BloodTestEvents.RUN_NODE).wasTerminated())
    }

    private fun assertRunFailed(run: Run, message: String, details: String) {
        val node = leaf(run, BloodTestEvents.RUN_NODE)
        assertTrue(run.tests.isDefect)
        assertEquals(TestStateInfo.Magnitude.ERROR_INDEX, node.magnitudeInfo)
        assertTrue(node.errorMessage!!, message in node.errorMessage!!)
        assertTrue(node.stacktrace.orEmpty(), details in node.stacktrace.orEmpty())
        assertFalse(printed(run.tests), "query-v2" in printed(run.tests))
    }

    // ------------------------------------------------------------------
    // Navigation and rerun
    // ------------------------------------------------------------------

    fun testLocations() {
        val directory = openSample()
        fakeRun(resource("report.json"), 1)
        val run = run(test(directory.toString()))
        val scope = GlobalSearchScope.allScope(project)
        val places = run.tests.allTests.filterIsInstance<SMTestProxy>().filter { it !is SMTestProxy.SMRootTestProxy }.associate { proxy ->
            val element = proxy.getLocation(project, scope)!!.psiElement
            val text = element.containingFile.text
            proxy.name to "${element.containingFile.name}:${text.substring(0, element.textOffset).count { it == '\n' } + 1} ${element.text}"
        }
        assertEquals("main.blood:9 test", places["adds \"twice\" é $5"])
        assertEquals("main.blood:11 test", places["a.b c"])
        assertEquals("main.blood:28 prop", places["doubles"])
        assertEquals("more_tests.blood:3 test", places["raw $$ \\n"])
        assertEquals("more_tests.blood:7 namespace shop.second", places["shop.second"])
    }

    /** "Jump to Source" on a failed test opens the assertion, on others the declaration. */
    fun testFailedLine() {
        val directory = openSample()
        fakeRun(resource("report.json"), 1)
        val run = run(test(directory.toString()))
        val properties = (run.descriptor.executionConsole as SMTRunnerConsoleView).properties
        fun line(name: String): Int {
            val proxy = leaf(run, name)
            val location = proxy.getLocation(project, GlobalSearchScope.allScope(project))
            proxy.getDescriptor(location, properties)!!.navigate(true)
            return FileEditorManager.getInstance(project).selectedTextEditor!!.caretModel.logicalPosition.line + 1
        }
        assertEquals(15, line("wrong"))
        assertEquals(22, line("prints"))
    }

    fun testRerunFailedTests() {
        val directory = openSample()
        fakeRun(resource("report.json"), 1)
        val first = run(test(directory.toString()) { extraOptions = "--timeout 2"; scope = BloodTestScope.TARGET; target = "main.blood" })
        val profile = rerunProfile(first)
        assertEquals("BloodProgramRunner", profile.runner.runnerId)
        fakeRun(resource("report.json"), 1)
        run(profile)
        assertEquals(
            listOf("a.b c", "ambiguous", "crash", "doubles", "seeds", "text", "wrong", "second.endless", "type.refused").map { "[shop.$it]" },
            log().zipWithNext().filter { it.first == "[-k]" }.map { it.second },
        )
        assertEquals("[--exact]", log().last())
        assertFalse(log().toString(), "[main.blood]" in log())
        assertTrue(log().toString(), "[--timeout]" in log())
    }

    /** There are no names to select, so everything runs again. */
    fun testRerunAfterLoadError() {
        val first = runTests("load-error.json", 2)
        run(rerunProfile(first))
        assertFalse("[-k]" in log())
    }

    private fun rerunProfile(run: Run): ExecutionEnvironment {
        val console = run.descriptor.executionConsole as SMTRunnerConsoleView
        val properties = console.properties as BloodTestConsoleProperties
        val action = properties.createRerunFailedTestsAction(console)
        action.setModel(console.resultsViewer)
        val profile = action.getRunProfileTestAccessor(run.environment)!!
        return ExecutionEnvironmentBuilder(run.environment).runProfile(profile)
            .runner(ProgramRunner.getRunner(run.environment.executor.id, profile)!!).build()
    }
}
