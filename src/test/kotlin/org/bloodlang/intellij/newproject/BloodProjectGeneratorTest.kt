// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.EmptyProgressIndicator
import org.bloodlang.intellij.toolchain.BloodToolchain
import java.nio.file.Files
import java.nio.file.Path

class BloodProjectGeneratorTest : BloodNewProjectTestCase() {

    fun testCommandLines() {
        assertEquals(listOf("new", "p", "--name=my_app", "--json"), BloodProjectTemplate.APPLICATION.arguments("p", "my_app"))
        assertEquals(listOf("new", "p", "--name=my_lib", "--lib", "--json"), BloodProjectTemplate.LIBRARY.arguments("p", "my_lib"))
        assertEquals(listOf("new", "p", "--workspace", "--json"), BloodProjectTemplate.WORKSPACE.arguments("p", "ignored"))
    }

    fun testApplication() {
        val directory = root.resolve("my-app")
        val result = generate(fakeBloodNew(), BloodProjectTemplate.APPLICATION, "my_app", directory)
        assertEquals(directory.resolve("main.blood"), result.mainFile)
        assertEquals(emptyList<String>(), result.kept)
        assertTrue(Files.readString(directory.resolve("package.blood")).contains("name: \"my_app\""))
        assertEquals(listOf("0 local new project --name=my_app --json"), calls())
    }

    fun testWorkspaceStartsWithOneMember() {
        val directory = root.resolve("w")
        val result = generate(fakeBloodNew(), BloodProjectTemplate.WORKSPACE, "ignored", directory)
        assertEquals(directory.resolve("app/main.blood"), result.mainFile)
        assertTrue(Files.exists(result.mainFile))
        assertEquals("Workspace {\n    members: [\"app\"]\n}\n", Files.readString(directory.resolve("workspace.blood")))
        assertEquals(listOf("0 local new project --workspace --json", "0 local new app --name=app --json"), calls())
    }

    fun testOtherExistingFilesAreKept() {
        val directory = root.resolve("p")
        write(directory.resolve(".gitignore"), "mine")
        write(directory.resolve("AGENTS.md"), "mine too")
        write(directory.resolve("notes.txt"), "notes")
        val result = generate(fakeBloodNew(), BloodProjectTemplate.LIBRARY, "p", directory)
        assertEquals(listOf(".gitignore", "AGENTS.md"), result.kept)
        assertEquals("mine", Files.readString(directory.resolve(".gitignore")))
        assertEquals("mine too", Files.readString(directory.resolve("AGENTS.md")))
        assertEquals("notes", Files.readString(directory.resolve("notes.txt")))
        assertTrue(Files.exists(directory.resolve("lib.blood")))
    }

    fun testExistingBloodFileStopsEverything() {
        val directory = root.resolve("p")
        write(directory.resolve("package.blood"), "mine")
        val message = failure(fakeBloodNew(), directory)
        assertTrue(message, message.contains("package.blood already exists"))
        assertEquals("mine", Files.readString(directory.resolve("package.blood")))
        assertEquals(listOf("package.blood"), names(directory))
    }

    fun testMessageOfTheCliIsReported() {
        val blood = failingBlood("""echo '{"ok":false,"error":"bad_package_name","message":"invalid name"}'; exit 2""")
        assertEquals("invalid name", failure(blood, root.resolve("p")))
        assertFalse(Files.exists(root.resolve("p")))
    }

    fun testOutputWithoutJsonIsReported() {
        assertEquals("boom", failure(failingBlood("echo boom >&2; exit 3"), root.resolve("p")))
        assertEquals("blood stopped with exit code 3", failure(failingBlood("exit 3"), root.resolve("p")))
    }

    fun testAnswers() {
        fun failure(stdout: String, exitCode: Int, stderr: String = "") =
            BloodProjectGenerator.failure(ProcessOutput(stdout, stderr, exitCode, false, false))
        assertNull(failure("""{"ok":true,"name":"a","dir":"a","files":[]}""", 0))
        assertEquals("no", failure("""{"ok":false,"message":"no"}""", 2))
        assertEquals("no", failure("""{"ok":false,"message":"no"}""", 0))
        assertNotNull(failure("""{"ok":true}""", 1))
        assertNotNull(failure("", 0))
        assertNotNull(failure("[]", 0))
        assertEquals("""{"ok":""", failure("""{"ok":""", 0))
    }

    private fun failure(blood: BloodToolchain, directory: Path): String = try {
        generate(blood, BloodProjectTemplate.APPLICATION, "p", directory)
        throw AssertionError("Expected a failure")
    } catch (e: ExecutionException) {
        e.message!!
    }

    private fun generate(blood: BloodToolchain, template: BloodProjectTemplate, name: String, directory: Path) =
        background { BloodProjectGenerator.generate(blood, template, name, directory, EmptyProgressIndicator()) }

    private fun names(directory: Path): List<String> = Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() }
}
