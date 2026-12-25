// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import java.util.concurrent.ConcurrentHashMap

/** Downloads a Blood version with `blood toolchain install`, only ever because the user clicked to do so. */
internal object BloodToolchainInstaller {

    private val running: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun install(project: Project, toolchain: BloodToolchain, version: String) {
        if (!running.add(version)) return
        object : Task.Backgroundable(project, "Installing Blood $version", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                run(project, toolchain, version, indicator)
            }

            override fun onFinished() {
                running.remove(version)
            }
        }.queue()
    }

    /** Runs outside the project with its pin ignored: the launcher would first look for the version that is missing. */
    internal fun commandLine(toolchain: BloodToolchain, version: String): GeneralCommandLine {
        require(BloodToolchainService.isVersion(version)) { "Not a version: $version" }
        val home = BloodToolchainService.getInstance().environment.home
        return BloodCommandLine.create(toolchain, home, listOf("toolchain", "install", version))
            .withEnvironment("BLOOD_TOOLCHAIN", "local")
    }

    internal fun run(project: Project, toolchain: BloodToolchain, version: String, indicator: ProgressIndicator) {
        val output = try {
            val handler = CapturingProcessHandler(commandLine(toolchain, version))
            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    event.text.trim().takeIf { it.isNotEmpty() }?.let { indicator.text2 = it }
                }
            })
            handler.runProcessWithProgressIndicator(indicator)
        } catch (e: ExecutionException) {
            notify(project, "Blood $version was not installed", e.message.orEmpty(), NotificationType.ERROR)
            return
        }
        if (output.isCancelled) return
        if (output.exitCode == 0) {
            notify(project, "Blood $version is installed", "", NotificationType.INFORMATION)
            return
        }
        val text = (output.stdout.trimEnd() + "\n" + output.stderr.trimEnd()).trim()
        val shown = text.lines().takeLast(MAX_LINES).joinToString("\n").ifEmpty { "Exit code ${output.exitCode}" }
        notify(project, "Blood $version was not installed", shown, NotificationType.ERROR)
    }

    private fun notify(project: Project, title: String, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(BloodToolchainUi.NOTIFICATION_GROUP)
            .createNotification(title, StringUtil.escapeXmlEntities(text).replace("\n", "<br>"), type)
            .notify(project)
    }

    private const val MAX_LINES = 15
}
