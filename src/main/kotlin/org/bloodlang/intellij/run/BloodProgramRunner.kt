// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.configurations.WrappingRunConfiguration
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.executeState
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise

/**
 * Looks for the toolchain and starts the process in the background. The platform's own runner calls
 * [RunProfileState.execute] on the EDT, which the first search would freeze for seconds.
 */
class BloodProgramRunner : AsyncProgramRunner<RunnerSettings>() {

    override fun getRunnerId(): String = "BloodProgramRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultRunExecutor.EXECUTOR_ID && isBlood(profile)

    /** "Rerun Failed Tests" wraps the configuration. */
    private fun isBlood(profile: RunProfile): Boolean =
        profile is BloodRunConfiguration<*> || profile is WrappingRunConfiguration<*> && profile.peer is BloodRunConfiguration<*>

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        // The compiler reads files, not editors.
        FileDocumentManager.getInstance().saveAllDocuments()
        val promise = AsyncPromise<RunContentDescriptor?>()
        val job = environment.project.service<BloodRunScope>().scope.launch {
            val result = runCatching {
                if (state is BloodRunState) {
                    withBackgroundProgress(environment.project, "Starting Blood") {
                        withContext(Dispatchers.IO) { state.prepare() }
                    }
                }
            }
            withContext(Dispatchers.EDT) {
                result.mapCatching { executeState(state, environment, this@BloodProgramRunner) }
                    .onSuccess(promise::setResult)
                    .onFailure { promise.setError(if (it is CancellationException) ProcessCanceledException(it) else it) }
            }
        }
        // Cancelled between the two steps, or closed the project: the process has no console and no Stop button.
        job.invokeOnCompletion { (state as? BloodRunState)?.discard() }
        return promise
    }
}

@Service(Service.Level.PROJECT)
internal class BloodRunScope(val scope: CoroutineScope)
