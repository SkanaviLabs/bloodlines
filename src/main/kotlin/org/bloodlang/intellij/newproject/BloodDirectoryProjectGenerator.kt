// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.ide.util.projectWizard.SettingsStep
import com.intellij.openapi.module.Module
import com.intellij.openapi.observable.properties.PropertyGraph
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.DirectoryProjectGeneratorBase
import com.intellij.platform.ProjectGeneratorPeer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.PathUtil
import org.bloodlang.intellij.BloodIcons
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * **Blood** in the New Project dialog of IDEs that open directories, such as PyCharm.
 * IntelliJ IDEA has its own dialog, which does not show these generators; see [BloodNewProjectWizard].
 */
internal class BloodDirectoryProjectGenerator : DirectoryProjectGeneratorBase<BloodNewProjectSettings>() {

    override fun getName(): String = "Blood"

    override fun getLogo(): Icon = BloodIcons.FILE

    override fun createPeer(): ProjectGeneratorPeer<BloodNewProjectSettings> = Peer()

    override fun generateProject(project: Project, baseDir: VirtualFile, settings: BloodNewProjectSettings, module: Module) {
        BloodProjectCreation.create(project, module, baseDir.toNioPath(), settings) { action -> action(project) }
    }

    internal class Peer : ProjectGeneratorPeer<BloodNewProjectSettings> {

        private val graph = PropertyGraph()
        private val projectName = graph.property("")
        val fields: BloodNewProjectFields = BloodNewProjectFields(graph, projectName)

        override fun getComponent(locationField: TextFieldWithBrowseButton, checkValid: Runnable): JComponent {
            fun updateName() = projectName.set(PathUtil.getFileName(locationField.text.trim()))
            updateName()
            locationField.textField.document.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(event: DocumentEvent) = updateName()
            })
            graph.afterPropagation { checkValid.run() }
            return panel { fields.addTo(this) }
        }

        /** Called only for generators of web projects; the others show [getComponent]. */
        override fun buildUI(settingsStep: SettingsStep) = Unit

        override fun getSettings(): BloodNewProjectSettings = fields.settings()

        override fun validate(): ValidationInfo? =
            (fields.packageNameProblem() ?: fields.toolchainProblem())?.let { ValidationInfo(it) }

        override fun isBackgroundJobRunning(): Boolean = false
    }
}
