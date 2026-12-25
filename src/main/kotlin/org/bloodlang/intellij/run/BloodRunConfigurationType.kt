// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import org.bloodlang.intellij.BloodIcons

/** The ids of the type and its factories are stored in projects, so they never change. */
class BloodRunConfigurationType : ConfigurationTypeBase(ID, "Blood", "Runs Blood programs, tests and commands", BloodIcons.FILE) {

    val program: ConfigurationFactory =
        Factory("BloodProgram", "Program", BloodProgramOptions::class.java) { project, factory -> BloodProgramConfiguration(project, factory, "Program") }

    val test: ConfigurationFactory =
        Factory("BloodTest", "Test", BloodTestOptions::class.java) { project, factory -> BloodTestConfiguration(project, factory, "Test") }

    val command: ConfigurationFactory =
        Factory("BloodCommand", "Command", BloodCommandOptions::class.java) { project, factory -> BloodCommandConfiguration(project, factory, "Command") }

    init {
        addFactory(program)
        addFactory(test)
        addFactory(command)
    }

    private inner class Factory(
        private val id: String,
        private val displayName: String,
        private val options: Class<out BaseState>,
        private val create: (Project, ConfigurationFactory) -> RunConfiguration,
    ) : ConfigurationFactory(this) {
        override fun getId(): String = id
        override fun getName(): String = displayName
        override fun getOptionsClass(): Class<out BaseState> = options
        override fun createTemplateConfiguration(project: Project): RunConfiguration = create(project, this)
        override fun isEditableInDumbMode(): Boolean = true
    }

    companion object {
        const val ID: String = "BloodRunConfiguration"

        fun getInstance(): BloodRunConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(BloodRunConfigurationType::class.java)
    }
}
