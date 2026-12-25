// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.execution.ExecutionException
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.io.NioFiles
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.toolchain.BloodCommandLine
import org.bloodlang.intellij.toolchain.BloodToolchain
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString

/**
 * Fills a directory with the files of `blood new`.
 *
 * The CLI refuses a directory that already has any of its files, and a `.gitignore` made by the IDE or by the
 * user is enough for that. So it writes to a temporary directory, and only files that are missing are copied.
 */
internal object BloodProjectGenerator {

    private val LOG = logger<BloodProjectGenerator>()

    /** @property kept files of the template that already existed and were left alone, relative to the project */
    class Result(val mainFile: Path, val kept: List<String>)

    /** @throws ExecutionException with a message for the user; existing files are untouched in every case */
    @RequiresBackgroundThread
    @Throws(ExecutionException::class)
    fun generate(
        toolchain: BloodToolchain,
        template: BloodProjectTemplate,
        packageName: String,
        directory: Path,
        indicator: ProgressIndicator,
    ): Result {
        try {
            val staging = Files.createTempDirectory("blood-new")
            try {
                val project = staging.resolve("project")
                run(toolchain, staging, template.arguments("project", packageName), indicator)
                if (template == BloodProjectTemplate.WORKSPACE) {
                    run(toolchain, project, BloodProjectTemplate.APPLICATION.arguments(FIRST_MEMBER, FIRST_MEMBER), indicator)
                    addFirstMember(project.resolve(BloodPackages.WORKSPACE_MANIFEST_NAME))
                }
                indicator.checkCanceled()
                return Result(directory.resolve(template.mainFile), copyMissing(project, directory))
            } finally {
                try {
                    NioFiles.deleteRecursively(staging)
                } catch (e: IOException) {
                    LOG.warn("Cannot delete $staging", e)
                }
            }
        } catch (e: IOException) {
            throw ExecutionException("Cannot create the project files: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun run(toolchain: BloodToolchain, workDirectory: Path, arguments: List<String>, indicator: ProgressIndicator) {
        // The version that the wizard showed creates the files, whatever BLOOD_TOOLCHAIN says.
        val commandLine = BloodCommandLine.create(toolchain, workDirectory, arguments).withEnvironment("BLOOD_TOOLCHAIN", "local")
        val output = CapturingProcessHandler(commandLine).runProcessWithProgressIndicator(indicator)
        if (output.isCancelled) throw ProcessCanceledException()
        failure(output)?.let { throw ExecutionException(it) }
    }

    /** What went wrong according to [output] of a command with `--json`, or `null` when it succeeded. */
    fun failure(output: ProcessOutput): String? {
        val answer = try {
            JsonParser.parseString(output.stdout).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: JsonParseException) {
            null
        }
        fun primitive(name: String) = answer?.get(name)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        if (output.exitCode == 0 && primitive("ok")?.asBoolean == true) return null
        return primitive("message")?.asString
            ?: "${output.stdout.trim()}\n${output.stderr.trim()}".trim().ifEmpty { "blood stopped with exit code ${output.exitCode}" }
    }

    /** Edits only the exact text that `blood new --workspace` writes. A list with members is someone else's work. */
    private fun addFirstMember(manifest: Path) {
        val text = Files.readString(manifest)
        val empty = EMPTY_MEMBERS.findAll(text).singleOrNull()
        if (empty == null) {
            LOG.warn("No empty member list in $manifest, so '$FIRST_MEMBER' was not added")
            return
        }
        Files.writeString(manifest, text.replaceRange(empty.range, "members: [\"$FIRST_MEMBER\"]"))
    }

    /** Copies the files of [source] that [target] lacks and returns the others. */
    private fun copyMissing(source: Path, target: Path): List<String> {
        val files = Files.walk(source).use { paths ->
            paths.filter(Files::isRegularFile).map(source::relativize).sorted().toList()
        }
        // Other files are optional, but a mixture of old and new Blood sources would not be the chosen template.
        files.firstOrNull { it.extension == BloodWorkspaceFiles.BLOOD_EXTENSION && exists(target.resolve(it)) }?.let {
            throw ExecutionException("${target.resolve(it)} already exists. No files were created.")
        }
        val kept = ArrayList<String>()
        for (file in files) {
            val destination = target.resolve(file)
            Files.createDirectories(destination.parent)
            try {
                Files.copy(source.resolve(file), destination)
            } catch (_: FileAlreadyExistsException) {
                kept += file.invariantSeparatorsPathString
            }
        }
        return kept
    }

    private fun exists(file: Path): Boolean = Files.exists(file, LinkOption.NOFOLLOW_LINKS)

    private val EMPTY_MEMBERS = Regex("""members:\s*\[\s*]""")
}
