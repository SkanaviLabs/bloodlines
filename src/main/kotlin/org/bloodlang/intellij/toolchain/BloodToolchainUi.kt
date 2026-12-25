// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import java.nio.file.Path

/** What the user sees of the toolchain when something needs it. */
object BloodToolchainUi {

    /** Notification group for everything that Blood tools report. */
    const val NOTIFICATION_GROUP: String = "Blood"

    fun openSettings(project: Project?) {
        ApplicationManager.getApplication().invokeLater {
            if (project?.isDisposed != true) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, BloodToolchainConfigurable::class.java)
            }
        }
    }

    /**
     * The launcher to run in [workDirectory].
     *
     * @throws BloodToolchainException when there is none, or when it would refuse to start because the pinned
     * version is missing. The exception offers the fix, so callers only let it through.
     */
    @RequiresBackgroundThread
    fun requireToolchain(project: Project, workDirectory: Path): BloodToolchain {
        val service = BloodToolchainService.getInstance()
        val toolchain = service.find()
        if (toolchain == null) {
            val configured = service.configuredPath
            val reason = if (configured.isNullOrBlank()) {
                "The Blood toolchain was not found."
            } else {
                "The configured Blood executable does not work: $configured"
            }
            throw BloodToolchainException(project, reason)
        }
        // Where the Windows installer keeps other versions is unknown; there the launcher itself reports a missing one.
        if (service.environment.windows) return toolchain
        val wanted = wantedVersion(service, workDirectory) ?: return toolchain
        if (service.isVersionInstalled(toolchain, wanted.version)) return toolchain
        val source = wanted.manifest?.let { "pinned by $it" } ?: "set by BLOOD_TOOLCHAIN"
        throw BloodToolchainException(project, "Blood ${wanted.version} is not installed ($source).", toolchain, wanted.version)
    }

    private class Wanted(val version: String, val manifest: Path?)

    /** `BLOOD_TOOLCHAIN` overrides the pin. The launcher explains malformed versions better than we could. */
    private fun wantedVersion(service: BloodToolchainService, workDirectory: Path): Wanted? {
        val override = service.environment.variables["BLOOD_TOOLCHAIN"]?.ifEmpty { null }
        val wanted = if (override != null) {
            Wanted(override, null)
        } else {
            BloodToolchainPin.find(workDirectory)?.let { Wanted(it.version, it.manifest) }
        }
        return wanted?.takeIf { BloodToolchainService.isVersion(it.version) }
    }
}
