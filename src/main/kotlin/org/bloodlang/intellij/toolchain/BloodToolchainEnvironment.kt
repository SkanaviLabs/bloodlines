// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.SystemProperties
import java.nio.file.Path

/** What toolchain detection reads from the machine, in one place so that tests can replace all of it. */
class BloodToolchainEnvironment(
    val home: Path,
    val windows: Boolean,
    private val loadVariables: () -> Map<String, String>,
) {
    /** May wait for the login shell, so it is read only when needed and off the EDT. */
    val variables: Map<String, String>
        get() = loadVariables()

    companion object {
        /** GUI applications do not inherit the shell's `PATH`; [EnvironmentUtil] asks the login shell for it. */
        fun ofMachine(): BloodToolchainEnvironment = BloodToolchainEnvironment(
            home = Path.of(SystemProperties.getUserHome()),
            windows = SystemInfo.isWindows,
            loadVariables = EnvironmentUtil::getEnvironmentMap,
        )
    }
}
