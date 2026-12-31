// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import org.bloodlang.intellij.toolchain.BloodToolchainEnvironment
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Finds `lldb-dap`, the debug adapter of LLDB. Blood does not come with a debugger. */
internal object BloodDebuggerLocator {

    private const val NAME = "lldb-dap"
    private const val XCRUN_TIMEOUT_MS = 10_000
    private val VERSIONED = Regex("""lldb-dap-(\d+)""")

    /** The `PATH` first, so that the user can choose; then the developer tools of macOS, which are not on it. */
    @RequiresBackgroundThread
    fun find(environment: BloodToolchainEnvironment, developerTools: () -> Path? = ::xcrun): Path? =
        onPath(environment) ?: developerTools()

    fun require(environment: BloodToolchainEnvironment): Path = find(environment) ?: throw ExecutionException(missing())

    private fun missing(): String {
        val hint = when {
            SystemInfo.isMac -> "Install Xcode or its command line tools (xcode-select --install)."
            else -> "Install LLDB 18 or newer and make sure that lldb-dap is on the PATH."
        }
        return "The debugger lldb-dap was not found. $hint"
    }

    /** Relative directories are ignored: a project could supply the executable. */
    private fun onPath(environment: BloodToolchainEnvironment): Path? {
        val variables = environment.variables
        val path = variables["PATH"] ?: variables.entries.firstOrNull { environment.windows && it.key.equals("PATH", ignoreCase = true) }?.value
        val directories = path.orEmpty().split(if (environment.windows) ';' else ':').mapNotNull(::directory)
        val name = if (environment.windows) "$NAME.exe" else NAME
        return directories.map { it.resolve(name) }.firstOrNull(::isExecutable)
            // Debian and Ubuntu install only names such as lldb-dap-20.
            ?: directories.flatMap(::versioned).maxByOrNull { it.first }?.second
    }

    private fun directory(text: String): Path? = try {
        Path.of(text.trim().removeSurrounding("\"")).takeIf { it.isAbsolute && Files.isDirectory(it) }
    } catch (_: InvalidPathException) {
        null
    }

    private fun versioned(directory: Path): List<Pair<Int, Path>> =
        directory.toFile().list().orEmpty().mapNotNull { name ->
            val version = VERSIONED.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            directory.resolve(name).takeIf(::isExecutable)?.let { version to it }
        }

    private fun isExecutable(path: Path): Boolean = Files.isRegularFile(path) && Files.isExecutable(path)

    private fun xcrun(): Path? {
        if (!SystemInfo.isMac) return null
        val output = try {
            CapturingProcessHandler(GeneralCommandLine("/usr/bin/xcrun", "-f", NAME)).runProcess(XCRUN_TIMEOUT_MS)
        } catch (_: ExecutionException) {
            return null
        }
        if (output.isTimeout || output.exitCode != 0) return null
        return output.stdout.trim().ifEmpty { null }?.let { Path.of(it) }?.takeIf(::isExecutable)
    }
}
