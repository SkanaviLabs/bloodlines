// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.GeneralCommandLine.ParentEnvironmentType
import java.nio.file.Path

/** Command lines of the `blood` launcher. */
object BloodCommandLine {

    /**
     * Without a terminal, launchers up to 0.0.22 download a missing pinned version without asking.
     * `BLOOD_TOOLCHAIN_AUTO=0` makes that an error: the user decides about downloads.
     */
    fun create(toolchain: BloodToolchain, workDirectory: Path, args: List<String>): GeneralCommandLine =
        create(toolchain.executable, workDirectory, args)

    internal fun create(executable: Path, workDirectory: Path, args: List<String>): GeneralCommandLine =
        GeneralCommandLine(executable.toString())
            .withParameters(args)
            .withWorkingDirectory(workDirectory)
            .withCharset(Charsets.UTF_8)
            .withParentEnvironmentType(ParentEnvironmentType.CONSOLE)
            .withEnvironment("BLOOD_TOOLCHAIN_AUTO", "0")
}
