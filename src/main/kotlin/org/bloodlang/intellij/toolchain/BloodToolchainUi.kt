// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.ide.trustedProjects.TrustedProjects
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
     * The launcher to run in [workDirectory]. A Bloodshot checkout brings its own, which is used when the version
     * that it pins is not installed otherwise.
     *
     * @throws BloodToolchainException when there is none, or when it would refuse to start because the pinned
     * version is missing. The exception offers the fix, so callers only let it through.
     */
    @RequiresBackgroundThread
    fun requireToolchain(
        project: Project,
        workDirectory: Path,
        trusted: Boolean = TrustedProjects.isProjectTrusted(project),
    ): BloodToolchain {
        val service = BloodToolchainService.getInstance()
        val toolchain = service.find()
        if (toolchain == null) {
            val configured = service.configuredPath
            if (configured.isNullOrBlank()) bundledCompiler(service, workDirectory, trusted)?.let { return it }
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
        bundledCompiler(service, workDirectory, trusted)?.let { return it }
        val source = wanted.manifest?.let { "pinned by $it" } ?: "set by BLOOD_TOOLCHAIN"
        throw BloodToolchainException(project, "Blood ${wanted.version} is not installed ($source).", toolchain, wanted.version)
    }

    /** The project supplies this executable, so it runs only when the user trusts the project. */
    private fun bundledCompiler(service: BloodToolchainService, workDirectory: Path, trusted: Boolean): BloodToolchain? {
        if (!trusted || service.environment.windows) return null
        val version = wantedVersion(service, workDirectory)?.version ?: return null
        val compiler = BloodshotCheckout.compiler(workDirectory, version) ?: return null
        return service.at(compiler)?.takeIf { it.version == version }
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
