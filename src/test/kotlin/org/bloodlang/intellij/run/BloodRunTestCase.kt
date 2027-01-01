// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import java.nio.file.Files
import java.nio.file.Path
import org.bloodlang.intellij.toolchain.BloodToolchainTestCase

/** Creates configurations and runs them with a fake or a real `blood`. */
abstract class BloodRunTestCase : BloodToolchainTestCase() {

    internal val type: BloodRunConfigurationType
        get() = BloodRunConfigurationType.getInstance()

    protected fun program(directory: String = home.toString(), setUp: BloodProgramConfiguration.() -> Unit = {}): BloodProgramConfiguration =
        create<BloodProgramConfiguration>(type.program, directory).apply(setUp)

    protected fun test(directory: String = home.toString(), setUp: BloodTestConfiguration.() -> Unit = {}): BloodTestConfiguration =
        create<BloodTestConfiguration>(type.test, directory).apply(setUp)

    protected fun command(directory: String = home.toString(), setUp: BloodCommandConfiguration.() -> Unit = {}): BloodCommandConfiguration =
        create<BloodCommandConfiguration>(type.command, directory).apply(setUp)

    @Suppress("UNCHECKED_CAST")
    private fun <C : BloodRunConfiguration<*>> create(factory: ConfigurationFactory, directory: String): C =
        (RunManager.getInstance(project).createConfiguration("test", factory).configuration as C).apply { workingDirectory = directory }

    /** What a finished run left behind. */
    protected class Run(val environment: ExecutionEnvironment, val descriptor: RunContentDescriptor, val output: String, val exitCode: Int) {
        val tests: SMTestProxy.SMRootTestProxy
            get() = (descriptor.executionConsole as SMTRunnerConsoleView).resultsViewer.testsRootNode
    }

    /** Runs [configuration] as the Run button does, and waits for the process. */
    protected fun run(configuration: BloodRunConfiguration<*>, onOutput: (ProcessHandler) -> Unit = {}): Run =
        run(ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), configuration).build(), onOutput)

    /** Calls [onOutput] when the process prints to stderr. */
    protected fun run(environment: ExecutionEnvironment, onOutput: (ProcessHandler) -> Unit = {}): Run {
        assertInstanceOf(environment.runner, BloodProgramRunner::class.java)
        val output = StringBuffer()
        var descriptor: RunContentDescriptor? = null
        var failure: Throwable? = null
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processNotStarted(executorId: String, environment: ExecutionEnvironment, cause: Throwable?) {
                failure = cause ?: AssertionError("Not started")
            }

            override fun processStarting(executorId: String, environment: ExecutionEnvironment, handler: ProcessHandler) {
                handler.addProcessListener(object : ProcessListener {
                    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                        output.append(event.text)
                        if (ProcessOutputType.isStderr(outputType)) onOutput(handler)
                    }
                })
            }
        })
        environment.callback = ProgramRunner.Callback { descriptor = it }
        environment.runner.execute(environment)
        wait("The process has not started") { descriptor != null || failure != null }
        failure?.let { throw it }
        val started = descriptor!!
        Disposer.register(testRootDisposable, started)
        val handler = started.processHandler!!
        wait("The process has not ended") { handler.isProcessTerminated }
        (started.executionConsole as? SMTRunnerConsoleView)?.let { console ->
            wait("The test tree is not finished") { !console.resultsViewer.testsRootNode.isInProgress }
        }
        connection.disconnect()
        return Run(environment, started, output.toString(), handler.exitCode!!)
    }

    /** Presses Debug and waits until there is a tab or an error. */
    protected fun debug(configuration: BloodProgramConfiguration): Pair<RunContentDescriptor?, Throwable?> {
        val environment = ExecutionEnvironmentBuilder.create(project, DefaultDebugExecutor.getDebugExecutorInstance(), configuration).build()
        var descriptor: RunContentDescriptor? = null
        var failure: Throwable? = null
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processNotStarted(executorId: String, environment: ExecutionEnvironment, cause: Throwable?) {
                failure = cause ?: AssertionError("Not started")
            }
        })
        environment.callback = ProgramRunner.Callback { descriptor = it }
        environment.runner.execute(environment)
        wait("Debugging has not started") { descriptor != null || failure != null }
        connection.disconnect()
        descriptor?.let { Disposer.register(testRootDisposable, it) }
        return descriptor to failure
    }

    protected fun wait(message: String, seconds: Int = 60, condition: () -> Boolean) {
        PlatformTestUtil.waitWithEventsDispatching({ message }, { condition() }, seconds)
    }

    /** The tree, one node per line: state, name, and the comparison of a failure. */
    protected fun dump(proxy: SMTestProxy, indent: String = ""): String = proxy.children.joinToString("") { child ->
        val state = when {
            child.isIgnored -> "ignored"
            child.isPassed -> "passed"
            child.isDefect -> if (child.isSuite) "FAILED" else child.magnitudeInfo.title
            else -> "unknown"
        }
        "$indent$state ${child.name.replace("\n", "\\n")}\n" + dump(child, "$indent  ")
    }

    protected fun leaf(run: Run, name: String): SMTestProxy = run.tests.allTests.filterIsInstance<SMTestProxy>().single { it.isLeaf && it.name == name }

    protected fun resource(name: String): String =
        BloodRunTestCase::class.java.getResourceAsStream("/run/$name")?.use { it.readBytes().toString(Charsets.UTF_8) } ?: error("No resource $name")

    /** Copies the package that the captured reports come from into [directory]. */
    protected fun sample(directory: Path): Path {
        for (name in listOf("package.blood", "main.blood", "parts/more_tests.blood")) write(directory.resolve(name), resource("sample/$name"))
        VfsUtil.markDirtyAndRefresh(false, true, true, LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!)
        return directory
    }

    /** A toolchain that prints [stdout] and [stderr] for everything but `--version`, and logs its arguments. */
    protected fun fakeRun(stdout: String, exitCode: Int, stderr: String = ""): Path {
        Files.writeString(home.resolve("stdout"), stdout)
        Files.writeString(home.resolve("stderr"), stderr)
        fakeBlood(
            home.resolve(".blood/bin/blood"), "0.0.22",
            """
            { echo "${'$'}PWD"; echo "auto=${'$'}BLOOD_TOOLCHAIN_AUTO extra=${'$'}EXTRA"; for a in "${'$'}@"; do echo "[${'$'}a]"; done; } > '$home/log'
            cat '$home/stderr' >&2
            cat '$home/stdout'
            exit $exitCode
            """.trimIndent(),
        )
        return home.resolve("log")
    }
}
