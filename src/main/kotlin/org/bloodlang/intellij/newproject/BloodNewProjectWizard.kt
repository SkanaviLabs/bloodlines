// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.ide.wizard.AbstractNewProjectWizardStep
import com.intellij.ide.wizard.NewProjectWizardBaseData.Companion.baseData
import com.intellij.ide.wizard.NewProjectWizardStep
import com.intellij.ide.wizard.language.LanguageGeneratorNewProjectWizard
import com.intellij.ide.wizard.runAfterOpened
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.module.GeneralModuleType
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.Panel
import org.bloodlang.intellij.BloodIcons
import java.nio.file.Path
import javax.swing.Icon

/** **Blood** in the New Project and New Module dialogs of IntelliJ IDEA. The platform adds name, location and Git. */
class BloodNewProjectWizard : LanguageGeneratorNewProjectWizard {

    override val name: String = "Blood"

    override val icon: Icon = BloodIcons.FILE

    override fun createStep(parent: NewProjectWizardStep): NewProjectWizardStep = Step(parent)

    internal class Step(parent: NewProjectWizardStep) : AbstractNewProjectWizardStep(parent) {

        private val base = checkNotNull(parent.baseData) { "The platform's name and location step is missing" }

        val fields: BloodNewProjectFields = BloodNewProjectFields(propertyGraph, base.nameProperty)

        override fun setupUI(builder: Panel) {
            fields.addTo(builder)
        }

        override fun setupProject(project: Project) {
            val directory = Path.of(base.path, base.name)
            // The files of a new project stay clean of IDE files, as in the IDEs without a module wizard.
            val moduleDirectory = if (context.isCreatingNewProject) directory.resolve(Project.DIRECTORY_STORE_FOLDER) else directory
            val module = runWriteAction {
                ModuleManager.getInstance(project).newModule(moduleDirectory.resolve("${base.name}.iml"), GeneralModuleType.TYPE_ID)
            }
            BloodProjectCreation.create(project, module, directory, fields.settings()) { action -> runAfterOpened(project, action) }
        }
    }
}
