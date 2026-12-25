// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.RunManager
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.impl.RunManagerImpl
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.util.Disposer
import java.nio.file.Files
import org.bloodlang.intellij.toolchain.BloodToolchain
import org.jdom.Element

class BloodRunConfigurationTest : BloodRunTestCase() {

    fun testIdsAreStable() {
        assertEquals("BloodRunConfiguration", type.id)
        assertEquals(listOf("BloodProgram", "BloodTest", "BloodCommand"), type.configurationFactories.map { it.id })
        assertEquals(listOf("Program", "Test", "Command"), type.configurationFactories.map { it.name })
    }

    // ------------------------------------------------------------------
    // Arguments
    // ------------------------------------------------------------------

    fun testProgramArguments() {
        assertEquals(listOf("run"), program().arguments())
        assertEquals(
            listOf("run", "--release", "app.main", "--", "a", "b c", "--release"),
            program { entry = " app.main "; release = true; programArguments = "a \"b c\" --release" }.arguments(),
        )
        // Without an entry the arguments still go to the program.
        assertEquals(listOf("run", "--", "x"), program { programArguments = "x" }.arguments())
    }

    fun testScriptArguments() {
        // The entry stays stored while a script is selected.
        val script = program("/work/tools") { runScript = true; entry = "app.main"; script = "/work/tools/sub/hi there.blood" }
        assertEquals(listOf("run", "sub/hi there.blood"), script.arguments())
        script.script = "/work/toolshed/hi.blood"
        assertEquals(listOf("run", "/work/toolshed/hi.blood"), script.arguments())
    }

    fun testTestArguments() {
        assertEquals(listOf("test", "--json", "--show-output"), test().arguments())
        assertEquals(
            listOf("test", "--json", "--show-output", "--release", "--timeout", "5", "./a dir"),
            test { scope = BloodTestScope.TARGET; target = "./a dir"; release = true; extraOptions = "--timeout 5" }.arguments(),
        )
        assertEquals(
            listOf("test", "--json", "--show-output", "-k", "app.says \"hi\" ", "--exact"),
            test { scope = BloodTestScope.TEST; testName = "app.says \"hi\" " }.arguments(),
        )
        assertEquals(listOf("-k", "a.x", "-k", "a.y", "--exact"), test().argumentsForTests(listOf("a.x", "a.y")).takeLast(5))
    }

    /** `blood test` refuses `--show-output` together with some options. */
    fun testOutputIsNotCapturedWhereTheCommandCannot() {
        for (option in listOf("--seeds 3", "--seed=4", "--fuzz 30s", "--engine vm", "--show-output")) {
            assertEquals(option, listOf("test", "--json") + option.split(' '), test { extraOptions = option }.arguments())
        }
    }

    fun testCommandArguments() {
        assertEquals(listOf("check"), command().arguments())
        assertEquals(listOf("build", "app.main", "-o", "my app"), command { command = "build"; commandArguments = "app.main -o 'my app'".replace('\'', '"') }.arguments())
    }

    fun testCommandLine() {
        val configuration = program { environment = EnvironmentVariablesData.create(mapOf("A" to "1", "BLOOD_TOOLCHAIN_AUTO" to "1"), true) }
        val commandLine = configuration.commandLine(BloodToolchain(home.resolve("blood"), "0.0.22"))
        assertEquals(listOf(home.resolve("blood").toString(), "run"), commandLine.getCommandLineList(null))
        assertEquals(home, commandLine.workingDirectory)
        assertEquals("1", commandLine.environment["A"])
        // Nothing is downloaded behind the user's back.
        assertEquals("0", commandLine.environment["BLOOD_TOOLCHAIN_AUTO"])
    }

    // ------------------------------------------------------------------
    // Storage and editors
    // ------------------------------------------------------------------

    private val sampleVariables = EnvironmentVariablesData.create(mapOf("KEY" to "a=b c"), false)

    private fun samples(): List<BloodRunConfiguration<*>> = listOf(
        program { entry = "app.main"; programArguments = "-x \"y z\""; release = true; environment = sampleVariables },
        program { runScript = true; script = "/a b/x.blood" },
        test { scope = BloodTestScope.TARGET; target = "src/x_tests.blood"; extraOptions = "--timeout 9"; release = true; environment = sampleVariables },
        test { scope = BloodTestScope.TEST; testName = " two\nlines \"é\" <&> $5 " },
        command { command = "lint"; commandArguments = "--dead"; environment = sampleVariables },
    )

    private fun state(configuration: BloodRunConfiguration<*>): List<Any> =
        listOf(configuration.arguments(), configuration.workingDirectory, configuration.environment)

    fun testStorage() {
        for (sample in samples()) {
            val element = Element("configuration")
            sample.writeExternal(element)
            val copy = sample.factory!!.createTemplateConfiguration(project) as BloodRunConfiguration<*>
            copy.readExternal(element)
            assertEquals(state(sample), state(copy))
        }
    }

    fun testStorageInRunManager() {
        val manager = RunManager.getInstance(project) as RunManagerImpl
        val settings = manager.createConfiguration(test { scope = BloodTestScope.TEST; testName = "app.x" }, type.test)
        manager.addConfiguration(settings)
        try {
            val stored = manager.state
            manager.loadState(stored)
            val loaded = manager.allConfigurationsList.filterIsInstance<BloodTestConfiguration>().single()
            assertEquals("app.x", loaded.testName)
            assertEquals(BloodTestScope.TEST, loaded.scope)
        } finally {
            manager.allSettings.forEach(manager::removeConfiguration)
        }
    }

    fun testEditorsKeepSettings() {
        for (sample in samples()) {
            @Suppress("UNCHECKED_CAST")
            val editor = sample.configurationEditor as SettingsEditor<BloodRunConfiguration<*>>
            try {
                editor.component
                editor.resetFrom(sample)
                val copy = sample.factory!!.createTemplateConfiguration(project) as BloodRunConfiguration<*>
                editor.applyTo(copy)
                assertEquals(state(sample), state(copy))
            } finally {
                Disposer.dispose(editor)
            }
        }
    }

    // ------------------------------------------------------------------
    // Validation and names
    // ------------------------------------------------------------------

    fun testValidation() {
        write(home.resolve("x.blood"), "")
        assertEquals("Working directory is not specified", problem(program("")))
        assertEquals("Working directory does not exist: $home/none", problem(command("$home/none")))
        assertNull(problem(program()))
        assertEquals("Entry must be the qualified name of a function, such as app.main", problem(program { entry = "app main" }))
        assertEquals("Script file is not specified", problem(program { runScript = true }))
        assertEquals("Script file does not exist: $home/y.blood", problem(program { runScript = true; script = "$home/y.blood" }))
        assertNull(problem(program { runScript = true; script = "$home/x.blood" }))
        assertNull(problem(test()))
        assertEquals("File or target is not specified", problem(test { scope = BloodTestScope.TARGET }))
        assertEquals("Test name is not specified", problem(test { scope = BloodTestScope.TEST; testName = "  " }))
        assertEquals("Command is not specified", problem(command { command = " " }))
        assertEquals("Command must be one word; put the rest into the arguments", problem(command { command = "check a" }))
        assertNull(problem(command()))
    }

    private fun problem(configuration: BloodRunConfiguration<*>): String? = try {
        configuration.checkConfiguration()
        null
    } catch (e: RuntimeConfigurationException) {
        e.localizedMessage
    }

    fun testSuggestedNames() {
        val name = home.fileName.toString()
        assertEquals(name, program().suggestedName())
        assertEquals("app.main", program { entry = "app.main" }.suggestedName())
        assertEquals("x.blood", program { runScript = true; script = "/a/x.blood" }.suggestedName())
        assertEquals("All tests in $name", test().suggestedName())
        assertEquals("Tests in src", test { scope = BloodTestScope.TARGET; target = "./src" }.suggestedName())
        assertEquals("app.a b", test { scope = BloodTestScope.TEST; testName = "app.a\nb" }.suggestedName())
        assertEquals("blood lint --dead", command { command = "lint"; commandArguments = "--dead" }.suggestedName())
    }

    fun testStandaloneScript() {
        val script = write(home.resolve("tools/x.blood"), "fn main() {}")
        val configuration = program { runScript = true; this.script = script.toString() }
        assertEquals(script, configuration.standaloneScript())
        Files.writeString(home.resolve("package.blood"), "Package { name: \"p\" }")
        assertNull(configuration.standaloneScript())
    }
}
