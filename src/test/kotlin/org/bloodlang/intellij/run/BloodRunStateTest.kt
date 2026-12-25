// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.util.Disposer
import java.nio.file.Files
import java.nio.file.Path

/** The two steps of a run: the process starts in the background, and the EDT only shows it. */
class BloodRunStateTest : BloodRunTestCase() {

    private val started: Path
        get() = home.resolve("pid")

    /** `blood` writes its process id and then waits. */
    private fun waitingState(): BloodRunState {
        fakeBlood(home.resolve(".blood/bin/blood"), "0.0.22", "echo $$ > '$home/pid.part'; mv '$home/pid.part' '$started'; exec sleep 60")
        val environment = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), program()).build()
        return environment.state as BloodRunState
    }

    private fun process(): ProcessHandle {
        wait("Blood has not started") { Files.exists(started) }
        return ProcessHandle.of(Files.readString(started).trim().toLong()).orElseThrow()
    }

    /** The IDE reports a process that is started on the EDT as an error of the plugin. */
    fun testPreparationStartsTheProcess() {
        val state = waitingState()
        background { state.prepare() }
        val process = process()
        val result = state.execute(state.environment.executor, state.environment.runner)
        Disposer.register(testRootDisposable, result.executionConsole)
        assertEquals(process.pid(), (result.processHandler as BloodProcessHandler).process.pid())
        // It belongs to the console now, whose Stop button ends it.
        state.discard()
        assertTrue(process.isAlive)
        result.processHandler.startNotify()
        result.processHandler.destroyProcess()
        wait("The process has not ended") { !process.isAlive && result.processHandler.isProcessTerminated }
    }

    fun testCancelledRunLeavesNoProcess() {
        val state = waitingState()
        background { state.prepare() }
        val process = process()
        state.discard()
        wait("The process has not ended") { !process.isAlive }
    }
}
