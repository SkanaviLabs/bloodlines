// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.io.NioFiles
import org.bloodlang.intellij.toolchain.BloodCommandLine
import org.bloodlang.intellij.toolchain.BloodToolchain
import java.nio.file.Files
import java.nio.file.Path

/** Opt-in: every test does nothing unless `BLOOD_COMPILER` names the `blood` executable of a release. */
class BloodRealToolchainNewProjectTest : BloodNewProjectTestCase() {

    private val blood: BloodToolchain? = System.getenv("BLOOD_COMPILER")?.let { BloodToolchain(Path.of(it), "") }

    fun testEveryTemplatePassesTheCompiler() {
        val blood = blood ?: return
        for (template in BloodProjectTemplate.entries) {
            val directory = root.resolve(template.name.lowercase())
            val result = background {
                BloodProjectGenerator.generate(blood, template, "my_pkg", directory, EmptyProgressIndicator())
            }
            assertTrue(template.name, Files.exists(result.mainFile))
            for (command in listOf("check", "test")) {
                val output = run(blood, directory, command)
                assertEquals("$template: blood $command\n${output.stdout}\n${output.stderr}", 0, output.exitCode)
            }
            if (template == BloodProjectTemplate.WORKSPACE) {
                val manifest = Files.readString(directory.resolve("workspace.blood"))
                assertTrue(manifest, manifest.contains("members: [\"app\"]"))
            }
        }
    }

    fun testNamesAgreeWithTheCli() {
        val blood = blood ?: return
        for (name in BloodPackageNameTest.VALID) {
            assertNull(name, refusal(blood, name, "--lib"))
            assertEquals(name, name in BloodPackageNameTest.LIBRARY_ONLY, refusal(blood, name) != null)
        }
        for (name in BloodPackageNameTest.INVALID) {
            assertNotNull(name, refusal(blood, name, "--lib"))
            assertNotNull(name, refusal(blood, name))
        }
    }

    fun testNormalisationAgreesWithTheCli() {
        val blood = blood ?: return
        for ((directory, name) in BloodPackageNameTest.NORMALISED) {
            val output = run(blood, root, "new", "./$directory", "--lib", "--json")
            assertNull(BloodProjectGenerator.failure(output))
            assertTrue(output.stdout, output.stdout.contains("\"name\":\"$name\""))
        }
    }

    private fun refusal(blood: BloodToolchain, name: String, vararg options: String): String? {
        val output = run(blood, root, "new", "names", "--name=$name", *options, "--json")
        NioFiles.deleteRecursively(root.resolve("names"))
        return BloodProjectGenerator.failure(output)
    }

    private fun run(blood: BloodToolchain, directory: Path, vararg arguments: String): ProcessOutput =
        background { CapturingProcessHandler(BloodCommandLine.create(blood, directory, arguments.toList())).runProcess(60_000) }
}
