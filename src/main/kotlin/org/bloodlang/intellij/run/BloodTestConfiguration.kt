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
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.PathUtil
import com.intellij.util.execution.ParametersListUtil

enum class BloodTestScope(private val text: String) {
    PROJECT("Whole project"),
    TARGET("File or target"),
    TEST("Single test"),
    ;

    override fun toString(): String = text
}

class BloodTestOptions : BloodRunOptions() {
    var scope: BloodTestScope by enum(BloodTestScope.PROJECT)
    var target: String? by string()
    var testName: String? by string()
    var extraOptions: String? by string()
    var release: Boolean by property(false)
}

/** `blood test` with its results in the test tree. */
class BloodTestConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    BloodRunConfiguration<BloodTestOptions>(project, factory, name) {

    var scope: BloodTestScope
        get() = settings.scope
        set(value) {
            settings.scope = value
        }

    /** A file or directory, relative to the working directory, or a qualified name. */
    var target: String
        get() = settings.target.orEmpty()
        set(value) {
            settings.target = FileUtil.toSystemIndependentName(value.trim())
        }

    /** The namespace and title, such as `app.greets`. Spaces belong to it. */
    var testName: String
        get() = settings.testName.orEmpty()
        set(value) {
            settings.testName = value
        }

    var extraOptions: String
        get() = settings.extraOptions.orEmpty()
        set(value) {
            settings.extraOptions = value.trim()
        }

    var release: Boolean
        get() = settings.release
        set(value) {
            settings.release = value
        }

    override fun arguments(): List<String> = when (scope) {
        BloodTestScope.PROJECT -> commonArguments()
        BloodTestScope.TARGET -> commonArguments() + target
        BloodTestScope.TEST -> argumentsForTests(listOf(testName))
    }

    /** Runs exactly the tests called [names]. */
    internal fun argumentsForTests(names: Collection<String>): List<String> =
        commonArguments() + names.flatMap { listOf("-k", it) } + "--exact"

    private fun commonArguments(): List<String> = buildList {
        val extra = ParametersListUtil.parse(extraOptions)
        add("test")
        add("--json")
        // Without it, the output of passed tests is missing from the report.
        if (extra.none { it.substringBefore('=') in WITHOUT_CAPTURED_OUTPUT }) add("--show-output")
        if (release) add("--release")
        addAll(extra)
    }

    override fun checkConfiguration() {
        super.checkConfiguration()
        when (scope) {
            BloodTestScope.PROJECT -> {}
            BloodTestScope.TARGET -> if (target.isEmpty()) throw RuntimeConfigurationError("File or target is not specified")
            BloodTestScope.TEST -> if (testName.isBlank()) throw RuntimeConfigurationError("Test name is not specified")
        }
    }

    override fun suggestedName(): String = when (scope) {
        BloodTestScope.PROJECT -> projectTestsName()
        BloodTestScope.TARGET -> if (target == ".") projectTestsName() else "Tests in ${target.removePrefix("./")}"
        BloodTestScope.TEST -> testName.replace(LINE_BREAKS, " ")
    }

    private fun projectTestsName(): String =
        PathUtil.getFileName(workingDirectory).let { if (it.isEmpty()) "All tests" else "All tests in $it" }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = BloodTestEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        BloodTestState(environment, this, arguments())

    private companion object {
        /**
         * The command refuses `--show-output` together with these, or already has it. Blood 0.0.26 accepts it with
         * `--seed` and `--seeds`; 0.0.25 does not.
         */
        val WITHOUT_CAPTURED_OUTPUT: Set<String> = setOf(
            "--show-output", "--seed", "--seeds", "--fuzz", "--replay", "--trace", "--engine", "--list", "--last", "--failed",
        )

        val LINE_BREAKS = Regex("[\\r\\n]+")
    }
}
