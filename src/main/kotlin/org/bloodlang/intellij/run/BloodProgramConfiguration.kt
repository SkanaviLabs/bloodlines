// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.PathUtil
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import java.nio.file.Path
import org.bloodlang.intellij.debug.BloodDebugState
import org.bloodlang.intellij.index.BloodPackages

class BloodProgramOptions : BloodRunOptions() {
    var runScript: Boolean by property(false)
    var entry: String? by string()
    var script: String? by string()
    var programArguments: String? by string()
    var release: Boolean by property(false)
}

/** `blood run`: a function of a package or a script file. */
class BloodProgramConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    BloodRunConfiguration<BloodProgramOptions>(project, factory, name) {

    /** Whether [script] is run instead of [entry]. */
    var runScript: Boolean
        get() = settings.runScript
        set(value) {
            settings.runScript = value
        }

    /** A qualified function name; empty for the `entry` of the manifest. */
    var entry: String
        get() = settings.entry.orEmpty()
        set(value) {
            settings.entry = value.trim()
        }

    var script: String
        get() = settings.script.orEmpty()
        set(value) {
            settings.script = FileUtil.toSystemIndependentName(value.trim())
        }

    var programArguments: String
        get() = settings.programArguments.orEmpty()
        set(value) {
            settings.programArguments = value.trim()
        }

    var release: Boolean
        get() = settings.release
        set(value) {
            settings.release = value
        }

    override fun arguments(): List<String> = buildList {
        add("run")
        if (release) add("--release")
        if (runScript) add(relativeScript()) else if (entry.isNotEmpty()) add(entry)
        val arguments = ParametersListUtil.parse(programArguments)
        if (arguments.isNotEmpty()) {
            add("--")
            addAll(arguments)
        }
    }

    /** `blood run` cannot leave the program for a debugger, so it is built into [output]. */
    internal fun debugBuildArguments(output: Path): List<String> = buildList {
        add("build")
        add(if (release) "--release" else "--dev")
        add("--symbols")
        add("-o")
        add(output.toString())
        if (runScript) add(relativeScript()) else if (entry.isNotEmpty()) add(entry)
    }

    /** The compiler prints the path as it is given, and a short one reads better. */
    private fun relativeScript(): String =
        if (FileUtil.isAncestor(workingDirectory, script, true)) {
            FileUtil.getRelativePath(workingDirectory, script, '/') ?: script
        } else {
            script
        }

    /** [script] when it belongs to no package; the program then calls its source `main.blood`. */
    internal fun standaloneScript(): Path? {
        val path = script.takeIf { runScript }?.let { pathOrNull(it) } ?: return null
        val inPackage = generateSequence(path.parent) { it.parent }
            .any { directory -> BloodPackages.MANIFESTS.any { Files.isRegularFile(directory.resolve(it)) } }
        return path.takeUnless { inPackage }
    }

    override fun checkConfiguration() {
        super.checkConfiguration()
        if (runScript) {
            if (script.isEmpty()) throw RuntimeConfigurationError("Script file is not specified")
            val path = pathOrNull(script)
            if (path == null || !Files.isRegularFile(Path.of(workingDirectory).resolve(path))) {
                throw RuntimeConfigurationError("Script file does not exist: $script")
            }
        } else if (entry.startsWith("-") || entry.any(Char::isWhitespace)) {
            throw RuntimeConfigurationError("Entry must be the qualified name of a function, such as app.main")
        }
    }

    override fun suggestedName(): String = when {
        runScript && script.isNotEmpty() -> PathUtil.getFileName(script)
        !runScript && entry.isNotEmpty() -> entry
        else -> PathUtil.getFileName(workingDirectory).ifEmpty { "Program" }
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = BloodProgramEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        if (executor.id == DefaultDebugExecutor.EXECUTOR_ID) {
            BloodDebugState(environment, this)
        } else {
            BloodConsoleState(environment, this, standaloneScript())
        }
}
