// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.execution.ParametersListUtil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.bloodlang.intellij.run.BloodProcesses
import org.bloodlang.intellij.run.BloodProgramConfiguration
import org.bloodlang.intellij.toolchain.BloodToolchainService
import org.bloodlang.intellij.toolchain.BloodToolchainUi
import java.nio.file.Files
import java.nio.file.Path

/** What `lldb-dap` needs to debug a program that is built. */
internal class BloodDebugLaunch(val adapter: Path, val workingDirectory: Path, val arguments: Map<String, Any?>) {
    companion object {
        val KEY: Key<BloodDebugLaunch> = Key.create("Blood debug launch")
    }
}

/** The compiler refused the program. [output] is what it said. */
internal class BloodBuildFailure(val commandLine: String, val output: ProcessOutput) : Exception("blood build failed")

/** Builds a program with debug information. The debug adapter starts it, so [execute] has nothing to show. */
class BloodDebugState(
    private val environment: ExecutionEnvironment,
    private val configuration: BloodProgramConfiguration,
) : RunProfileState {

    private var directory: Path? = null

    override fun execute(executor: Executor?, runner: ProgramRunner<*>): ExecutionResult? = null

    /** The missing toolchain exception carries the links that fix it, so nothing may wrap it. */
    internal suspend fun prepare(): BloodDebugLaunch {
        val workingDirectory = Path.of(configuration.workingDirectory)
        if (!Files.isDirectory(workingDirectory)) throw ExecutionException("Working directory does not exist: $workingDirectory")
        if (configuration.standaloneScript() != null) {
            throw ExecutionException("Blood builds debug information only for packages. Move the script into a package to debug it.")
        }
        val toolchain = BloodToolchainUi.requireToolchain(environment.project, workingDirectory)
        val adapter = BloodDebuggerLocator.require(BloodToolchainService.getInstance().environment)
        // A new directory each time: another session may still run the program of the last build.
        val output = FileUtil.createTempDirectory("blood-debug", null, true).toPath().toRealPath().also { directory = it }
        val program = output.resolve(if (BloodToolchainService.getInstance().environment.windows) "program.exe" else "program")

        val commandLine = configuration.commandLine(toolchain, configuration.debugBuildArguments(program))
        val result = run(
            BloodProcesses.start(commandLine) { KillableColoredProcessHandler(it, commandLine.commandLineString, commandLine.charset) },
        )
        if (result.exitCode != 0 || !Files.isRegularFile(program)) throw BloodBuildFailure(commandLine.commandLineString, result)

        val formatter = output.resolve(FORMATTER)
        val resource = BloodDebugState::class.java.getResourceAsStream("/debugger/$FORMATTER") ?: throw ExecutionException("The plugin has no $FORMATTER.")
        resource.use { Files.copy(it, formatter) }
        return BloodDebugLaunch(adapter, workingDirectory, launchArguments(configuration, program, formatter))
    }

    private suspend fun run(handler: KillableColoredProcessHandler): ProcessOutput {
        val capture = CapturingProcessAdapter()
        handler.addProcessListener(capture)
        handler.startNotify()
        try {
            while (!handler.waitFor(POLL_MS)) currentCoroutineContext().ensureActive()
        } finally {
            if (!handler.isProcessTerminated) handler.killProcess()
        }
        return capture.output
    }

    /** Deletes the program. Call it when the session is over or never started. */
    internal fun discard() {
        directory?.let { FileUtil.delete(it.toFile()) }
        directory = null
    }

    internal companion object {
        private const val FORMATTER = "blood_lldb.py"
        private const val POLL_MS = 100L

        fun launchArguments(configuration: BloodProgramConfiguration, program: Path, formatter: Path): Map<String, Any?> = buildMap {
            put("name", configuration.name)
            put("program", program.toString())
            put("args", ParametersListUtil.parse(configuration.programArguments))
            put("cwd", configuration.workingDirectory)
            // Every version of lldb-dap accepts a list; objects came later.
            put("env", configuration.environment.envs.map { (name, value) -> "$name=$value" })
            put("stopOnEntry", false)
            // Shows the fields of a struct next to its name, instead of only its address.
            put("enableAutoVariableSummaries", true)
            put(
                "initCommands",
                buildList {
                    add("command script import \"${formatter.toString().replace("\\", "/")}\"")
                    // The sources of the standard library are not on the disk, so there is nothing to step through.
                    add("settings set target.process.thread.step-avoid-regexp ^std[.]")
                    // LLDB does not know Blood. Without this, each failed expression starts with a remark about that.
                    add("settings set target.language c++")
                    if (!configuration.environment.isPassParentEnvs) add("settings set target.inherit-env false")
                },
            )
        }
    }
}
