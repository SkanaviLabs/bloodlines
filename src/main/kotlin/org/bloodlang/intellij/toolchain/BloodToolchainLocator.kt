// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Where a `blood` launcher may be installed, best guess first. Nothing here touches the disk. */
object BloodToolchainLocator {

    /**
     * `$BLOOD_HOME/bin`, the default root of the installer, then `PATH`. Relative directories are
     * ignored: they would be resolved against a project, which could then supply the executable.
     */
    fun candidates(env: Map<String, String>, home: Path, windows: Boolean): List<Path> {
        val separator = if (windows) "\\" else "/"
        val executable = executableName(windows)
        val bloodHome = variable(env, "BLOOD_HOME", windows)?.let { it.trimEnd('/', separator.single()) + separator + "bin" }
        val defaultRoot = if (windows) {
            val localAppData = variable(env, "LOCALAPPDATA", windows) ?: "$home\\AppData\\Local"
            "$localAppData\\Programs\\Blood\\bin"
        } else {
            "$home/.blood/bin"
        }
        val path = variable(env, "PATH", windows).orEmpty()
            .split(if (windows) ';' else ':')
            .map { if (windows) it.trim().removeSurrounding("\"") else it }
        return (listOfNotNull(bloodHome, defaultRoot) + path)
            .filter { isAbsolute(it, windows) }
            .mapNotNull { directory -> toPath(directory.trimEnd('/', separator.single()) + separator + executable) }
            .distinct()
    }

    fun executableName(windows: Boolean): String = if (windows) "blood.exe" else "blood"

    /** Windows variable names ignore case: `PATH` is usually spelled `Path`. */
    private fun variable(env: Map<String, String>, name: String, windows: Boolean): String? =
        (env[name] ?: if (windows) env.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value else null)
            ?.takeIf { it.isNotBlank() }

    /** [Path.isAbsolute] knows only the rules of the system it runs on. `C:bin` and `\bin` depend on the current drive. */
    private fun isAbsolute(directory: String, windows: Boolean): Boolean =
        if (windows) WINDOWS_ABSOLUTE.containsMatchIn(directory) else directory.startsWith("/")

    private fun toPath(text: String): Path? = try {
        Path.of(text)
    } catch (_: InvalidPathException) {
        null
    }

    private val WINDOWS_ABSOLUTE = Regex("""^([A-Za-z]:[\\/]|\\\\)""")
}
