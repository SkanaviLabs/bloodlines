// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.util.execution.ParametersListUtil

class BloodCommandOptions : BloodRunOptions() {
    var command: String? by string(BloodCommandConfiguration.COMMANDS.first())
    var commandArguments: String? by string()
}

/** Any other verb of `blood`, such as `check`, with its output in a console. */
class BloodCommandConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    BloodRunConfiguration<BloodCommandOptions>(project, factory, name) {

    var command: String
        get() = settings.command.orEmpty()
        set(value) {
            settings.command = value.trim()
        }

    var commandArguments: String
        get() = settings.commandArguments.orEmpty()
        set(value) {
            settings.commandArguments = value.trim()
        }

    override fun arguments(): List<String> = listOf(command) + ParametersListUtil.parse(commandArguments)

    override fun checkConfiguration() {
        super.checkConfiguration()
        if (command.isEmpty()) throw RuntimeConfigurationError("Command is not specified")
        if (command.any(Char::isWhitespace)) throw RuntimeConfigurationError("Command must be one word; put the rest into the arguments")
    }

    override fun suggestedName(): String = "blood $command $commandArguments".trim()

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = BloodCommandEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        BloodConsoleState(environment, this)

    companion object {
        val COMMANDS: List<String> = listOf("check", "build", "lint")
    }
}
