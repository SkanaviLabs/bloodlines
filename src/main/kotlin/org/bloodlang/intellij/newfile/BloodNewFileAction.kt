// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newfile

import com.intellij.ide.actions.CreateFileAction
import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.ide.fileTemplates.FileTemplate
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.BloodIcons
import org.bloodlang.intellij.index.BloodPackages

/** **New | Blood File**: creates a `.blood` file that starts with the namespace of its package. */
class BloodNewFileAction :
    CreateFileFromTemplateAction("Blood File", "Create a Blood file in the namespace of its package", BloodIcons.FILE),
    DumbAware {

    override fun buildDialog(project: Project, directory: PsiDirectory, builder: CreateFileFromTemplateDialog.Builder) {
        builder.setTitle("New Blood File").addKind("Blood file", BloodIcons.FILE, TEMPLATE_NAME)
    }

    override fun getActionName(directory: PsiDirectory, newName: String, templateName: String): String =
        "Create Blood File $newName"

    public override fun createFileFromTemplate(name: String, template: FileTemplate, dir: PsiDirectory): PsiFile? {
        // `cart/line` creates the folder first, because the namespace depends on the final directory.
        val target = CreateFileAction.MkDirs(name, dir)
        val fileName = target.newName.removeSuffix(".blood") + ".blood"
        val isManifest = fileName == BloodPackages.MANIFEST_NAME || fileName == BloodPackages.WORKSPACE_MANIFEST_NAME
        val namespace = if (isManifest) null else BloodNamespaceSuggester.suggest(target.directory)
        return createFileFromTemplate(
            target.newName,
            template,
            target.directory,
            null,
            true,
            emptyMap(),
            mapOf(NAMESPACE_PROPERTY to namespace.orEmpty()),
        )
    }

    companion object {
        const val TEMPLATE_NAME: String = "Blood File"
        private const val NAMESPACE_PROPERTY = "NAMESPACE"
    }
}
