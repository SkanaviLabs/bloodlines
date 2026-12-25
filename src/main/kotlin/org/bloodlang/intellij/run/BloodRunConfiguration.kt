// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import org.bloodlang.intellij.toolchain.BloodCommandLine
import org.bloodlang.intellij.toolchain.BloodToolchain
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** What every Blood configuration stores. */
abstract class BloodRunOptions : LocatableRunConfigurationOptions() {
    var workingDirectory: String? by string()
    var environment: MutableMap<String, String> by map()
    var passParentEnvironment: Boolean by property(true)
}

/** A run of the `blood` command. */
abstract class BloodRunConfiguration<O : BloodRunOptions>(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<O>(project, factory, name), DumbAware {

    @Suppress("UNCHECKED_CAST")
    internal val settings: O
        get() = options as O

    /** Stored with `/`, so that the platform can replace the project directory by a macro. */
    var workingDirectory: String
        get() = settings.workingDirectory.orEmpty()
        set(value) {
            settings.workingDirectory = FileUtil.toSystemIndependentName(value.trim())
        }

    var environment: EnvironmentVariablesData
        get() = EnvironmentVariablesData.create(settings.environment, settings.passParentEnvironment)
        set(value) {
            settings.environment = LinkedHashMap(value.envs)
            settings.passParentEnvironment = value.isPassParentEnvs
        }

    /** The arguments of `blood`. */
    internal abstract fun arguments(): List<String>

    internal fun commandLine(toolchain: BloodToolchain, arguments: List<String> = arguments()): GeneralCommandLine {
        val commandLine = BloodCommandLine.create(toolchain, Path.of(workingDirectory), arguments)
        // The launcher must not start a download, whatever the user's variables say.
        val automatic = commandLine.environment.getValue(AUTOMATIC_DOWNLOADS)
        environment.configureCommandLine(commandLine, true)
        return commandLine.withEnvironment(AUTOMATIC_DOWNLOADS, automatic)
    }

    override fun onNewConfigurationCreated() {
        if (workingDirectory.isEmpty()) workingDirectory = project.basePath.orEmpty()
    }

    override fun checkConfiguration() {
        if (workingDirectory.isEmpty()) throw RuntimeConfigurationError("Working directory is not specified")
        val directory = pathOrNull(workingDirectory)
        if (directory == null || !directory.isAbsolute || !Files.isDirectory(directory)) {
            throw RuntimeConfigurationError("Working directory does not exist: $workingDirectory")
        }
    }

    internal companion object {
        private const val AUTOMATIC_DOWNLOADS = "BLOOD_TOOLCHAIN_AUTO"

        fun pathOrNull(text: String): Path? = try {
            Path.of(text)
        } catch (_: InvalidPathException) {
            null
        }
    }
}
