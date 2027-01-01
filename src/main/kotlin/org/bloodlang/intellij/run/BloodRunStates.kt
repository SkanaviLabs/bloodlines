// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import org.bloodlang.intellij.toolchain.BloodToolchainUi
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** Remembers that the user stopped the process: its exit code does not tell. */
class BloodProcessHandler(process: Process, commandLine: GeneralCommandLine) :
    KillableColoredProcessHandler(process, commandLine.commandLineString, commandLine.charset) {

    @Volatile
    var isStopped: Boolean = false
        private set

    override fun destroyProcessImpl() {
        isStopped = true
        super.destroyProcessImpl()
    }

    override fun killProcess() {
        isStopped = true
        super.killProcess()
    }
}

/**
 * A run in two steps: [prepare] finds the toolchain and starts `blood`, neither of which may hold the EDT, and
 * [execute] shows the process from the EDT, where the platform calls it. No output is lost in between: the
 * handler reads it only after the console is attached.
 */
abstract class BloodRunState(
    environment: ExecutionEnvironment,
    protected val configuration: BloodRunConfiguration<*>,
    private val arguments: List<String>,
) : CommandLineState(environment) {

    private val prepared = AtomicReference<BloodProcessHandler?>()

    protected val workingDirectory: Path = Path.of(configuration.workingDirectory)

    /** The exception of a missing toolchain carries the links that fix it, so nothing may wrap it. */
    @RequiresBackgroundThread
    fun prepare() {
        if (!Files.isDirectory(workingDirectory)) throw ExecutionException("Working directory does not exist: $workingDirectory")
        val toolchain = BloodToolchainUi.requireToolchain(environment.project, workingDirectory)
        val commandLine = configuration.commandLine(toolchain, arguments)
        prepared.set(BloodProcesses.start(commandLine) { BloodProcessHandler(it, commandLine) })
    }

    /** Stops a process that was prepared but never shown: nothing else would. */
    fun discard() {
        prepared.getAndSet(null)?.process?.destroyForcibly()
    }

    override fun startProcess(): BloodProcessHandler {
        // Only a runner other than BloodProgramRunner comes here unprepared.
        if (prepared.get() == null) prepareWithProgress()
        val handler = prepared.getAndSet(null) ?: throw ExecutionException("Blood was not started.")
        ProcessTerminatedListener.attach(handler)
        return handler
    }

    private fun prepareWithProgress() {
        if (!ApplicationManager.getApplication().isDispatchThread) return prepare()
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<Unit, ExecutionException> { prepare() }, "Starting Blood", true, environment.project,
        )
    }
}

/** Programs and commands: their output in a console. */
class BloodConsoleState(
    environment: ExecutionEnvironment,
    configuration: BloodRunConfiguration<*>,
    script: Path? = null,
) : BloodRunState(environment, configuration, configuration.arguments()) {
    init {
        addConsoleFilters(BloodConsoleFilter(environment.project, workingDirectory, script))
    }
}

/** Tests: their results in the test tree. */
class BloodTestState(
    environment: ExecutionEnvironment,
    private val tests: BloodTestConfiguration,
    arguments: List<String>,
) : BloodRunState(environment, tests, arguments) {

    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val handler = startProcess()
        val properties = BloodTestConsoleProperties(tests, workingDirectory, executor, handler::isStopped)
        val console = SMTestRunnerConnectionUtil.createAndAttachConsole(BloodTestConsoleProperties.FRAMEWORK, handler, properties)
        console.addMessageFilter(BloodConsoleFilter(environment.project, workingDirectory))
        val result = DefaultExecutionResult(console, handler, *createActions(console, handler, executor))
        val rerun = properties.createRerunFailedTestsAction(console)
        rerun.setModelProvider { (console as? SMTRunnerConsoleView)?.resultsViewer }
        result.setRestartActions(rerun)
        return result
    }
}
