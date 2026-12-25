// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.observable.properties.GraphProperty
import com.intellij.openapi.observable.properties.ObservableProperty
import com.intellij.openapi.observable.properties.PropertyGraph
import com.intellij.openapi.observable.util.transform
import com.intellij.openapi.ui.validation.WHEN_GRAPH_PROPAGATION_FINISHED
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.dsl.builder.COLUMNS_MEDIUM
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import org.bloodlang.intellij.toolchain.BloodToolchain
import org.bloodlang.intellij.toolchain.BloodToolchainService
import java.awt.Component
import java.nio.file.Path

/** The Blood rows of a New Project dialog. [projectName] is the name of the directory to be created. */
internal class BloodNewProjectFields(private val graph: PropertyGraph, projectName: ObservableProperty<String>) {

    sealed interface Toolchain {
        data object Checking : Toolchain

        data class Found(val toolchain: BloodToolchain, val chosen: Path?) : Toolchain

        data class Missing(val reason: String) : Toolchain
    }

    val template: GraphProperty<BloodProjectTemplate> = graph.property(BloodProjectTemplate.APPLICATION)

    /** Follows the project name until the user edits it. */
    val packageName: GraphProperty<String> = graph.lazyProperty { BloodPackageName.fromDirectory(projectName.get()) }

    val toolchain: GraphProperty<Toolchain> = graph.property(Toolchain.Checking)

    private var lastCheck = 0

    init {
        packageName.dependsOn(projectName) { BloodPackageName.fromDirectory(projectName.get()) }
    }

    fun packageNameProblem(): String? {
        val template = template.get()
        if (!template.hasPackageName) return null
        return BloodPackageName.problem(packageName.get(), program = template == BloodProjectTemplate.APPLICATION)
    }

    /** Why nothing can be created now, or `null`. */
    fun toolchainProblem(): String? = when (val state = toolchain.get()) {
        Toolchain.Checking -> "Looking for the Blood toolchain. Try again in a moment."
        is Toolchain.Found -> null
        is Toolchain.Missing -> "${state.reason} Choose the blood executable to create a project."
    }

    fun settings(): BloodNewProjectSettings {
        val found = toolchain.get() as? Toolchain.Found
        return BloodNewProjectSettings(template.get(), packageName.get(), found?.toolchain, found?.chosen)
    }

    fun addTo(panel: Panel) {
        with(panel) {
            row("Template:") {
                segmentedButton(BloodProjectTemplate.entries) { text = it.title }.bind(template)
            }
            row("") {
                comment("The workspace starts with one application package, <code>$FIRST_MEMBER</code>.")
            }.visibleIf(template.transform { it == BloodProjectTemplate.WORKSPACE })
            row("Package name:") {
                textField()
                    .bindText(packageName)
                    .columns(COLUMNS_MEDIUM)
                    // The template decides whether there is a name at all, so its changes count too.
                    .validationRequestor(WHEN_GRAPH_PROPAGATION_FINISHED(graph))
                    .validationOnInput { packageNameProblem()?.let(::error) }
                    .validationOnApply { packageNameProblem()?.let(::error) }
            }.visibleIf(template.transform { it.hasPackageName })
            row("Toolchain:") {
                label("")
                    .bindText(toolchain.transform(::describe))
                    .validationRequestor(WHEN_GRAPH_PROPAGATION_FINISHED(graph))
                    .validationOnInput { if (toolchain.get() is Toolchain.Missing) toolchainProblem()?.let(::error) else null }
                    .validationOnApply { toolchainProblem()?.let(::error) }
                link("Choose…") { event -> choose(event.source as? Component) }
            }
        }
        check(null)
    }

    private fun choose(parent: Component?) {
        val descriptor = FileChooserDescriptorFactory.singleFile()
            .withTitle("Select the Blood Executable")
            .withShowHiddenFiles(true)
        FileChooser.chooseFile(descriptor, parent, null, null)?.let { check(it.toNioPath()) }
    }

    /** Looks for the toolchain in the background: in [chosen], or where the settings say when it is `null`. */
    fun check(chosen: Path?) {
        val request = ++lastCheck
        toolchain.set(Toolchain.Checking)
        ApplicationManager.getApplication().executeOnPooledThread {
            val state = find(chosen)
            ApplicationManager.getApplication().invokeLater(
                { if (request == lastCheck) toolchain.set(state) },
                ModalityState.any(),
            )
        }
    }

    companion object {
        @RequiresBackgroundThread
        fun find(chosen: Path?): Toolchain {
            val service = BloodToolchainService.getInstance()
            val found = if (chosen != null) service.validate(chosen) else service.find()
            if (found != null) return Toolchain.Found(found, chosen)
            val path = chosen?.toString() ?: service.configuredPath
            return Toolchain.Missing(
                if (path.isNullOrBlank()) "Blood was not found." else "${shorten(path)} is not a working Blood executable.",
            )
        }

        private fun describe(state: Toolchain): String = when (state) {
            Toolchain.Checking -> "Looking for Blood…"
            is Toolchain.Found -> "Blood ${state.toolchain.version} (${shorten(state.toolchain.executable.toString())})"
            is Toolchain.Missing -> state.reason
        }

        private fun shorten(path: String): String = FileUtil.getLocationRelativeToUserHome(path)
    }
}
