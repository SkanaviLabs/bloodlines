// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.platform.dap.DapProcessStarter
import com.intellij.platform.dap.DapStartRequest
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bloodlang.intellij.run.BloodConsoleFilter
import org.bloodlang.intellij.run.BloodProgramConfiguration
import org.bloodlang.intellij.run.BloodRunScope
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.nio.file.Path

/** Builds a program in the background, then debugs it. `blood test` cannot build tests with debug information. */
class BloodDebugRunner : AsyncProgramRunner<RunnerSettings>() {

    override fun getRunnerId(): String = "BloodDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is BloodProgramConfiguration

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        // The compiler reads files, not editors.
        FileDocumentManager.getInstance().saveAllDocuments()
        val promise = AsyncPromise<RunContentDescriptor?>()
        val debug = state as BloodDebugState
        var started = false
        val job = environment.project.service<BloodRunScope>().scope.launch {
            val launch = runCatching {
                withBackgroundProgress(environment.project, "Building for Debugging") {
                    withContext(Dispatchers.IO) { debug.prepare() }
                }
            }
            withContext(Dispatchers.EDT) {
                launch.mapCatching { startSession(environment, debug, it).also { started = true } }
                    .recoverCatching { if (it is BloodBuildFailure) showFailure(environment, it) else throw it }
                    .onSuccess(promise::setResult)
                    .onFailure { promise.setError(if (it is CancellationException) ProcessCanceledException(it) else it) }
            }
        }
        job.invokeOnCompletion {
            if (started) return@invokeOnCompletion
            debug.discard()
            // When the job itself is cancelled, the block above ends before it can answer.
            if (!promise.isDone) promise.setError(ProcessCanceledException())
        }
        return promise
    }

    private fun startSession(environment: ExecutionEnvironment, state: BloodDebugState, launch: BloodDebugLaunch): RunContentDescriptor? {
        environment.putUserData(BloodDebugLaunch.KEY, launch)
        val starter = DapProcessStarter(environment, environment.executor, state, BloodDebugAdapterId, DapStartRequest.Launch, launch.arguments)
        val result = XDebuggerManager.getInstance(environment.project).newSessionBuilder(starter).environment(environment).startSession()
        val scope = environment.project.service<BloodRunScope>().scope
        result.session.addSessionListener(object : XDebugSessionListener {
            override fun sessionStopped() {
                scope.launch(Dispatchers.IO) { state.discard() }
            }
        })
        return result.runContentDescriptor
    }

    /** The errors of the compiler, with links, where the program would have been. */
    private fun showFailure(environment: ExecutionEnvironment, failure: BloodBuildFailure): RunContentDescriptor? {
        val directory = Path.of((environment.runProfile as BloodProgramConfiguration).workingDirectory)
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(environment.project).console
        console.addMessageFilter(BloodConsoleFilter(environment.project, directory))
        val handler = FailedBuild(failure)
        console.attachToProcess(handler)
        return RunContentBuilder(DefaultExecutionResult(console, handler), environment).showRunContent(environment.contentToReuse)
    }

    private class FailedBuild(private val failure: BloodBuildFailure) : NopProcessHandler() {
        override fun startNotify() {
            super.startNotify()
            notifyTextAvailable(failure.commandLine + "\n", ProcessOutputType.SYSTEM)
            notifyTextAvailable(failure.output.stdout, ProcessOutputType.STDOUT)
            notifyTextAvailable(failure.output.stderr, ProcessOutputType.STDERR)
            notifyTextAvailable("\nThe build failed with exit code ${failure.output.exitCode}\n", ProcessOutputType.SYSTEM)
            notifyProcessTerminated(failure.output.exitCode)
        }
    }
}
