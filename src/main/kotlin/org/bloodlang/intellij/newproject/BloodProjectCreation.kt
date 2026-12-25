// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.execution.ExecutionException
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.util.concurrency.annotations.RequiresEdt
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.toolchain.BloodToolchain
import org.bloodlang.intellij.toolchain.BloodToolchainService
import org.bloodlang.intellij.toolchain.BloodToolchainUi
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/**
 * What the user chose in the wizard.
 *
 * @property chosenExecutable the path picked in the wizard; it becomes the configured one when the project is created
 */
internal class BloodNewProjectSettings(
    val template: BloodProjectTemplate,
    val packageName: String,
    val toolchain: BloodToolchain?,
    val chosenExecutable: Path? = null,
)

/** The part of project creation that all wizards share. */
internal object BloodProjectCreation {

    /**
     * Creates the files behind a modal progress. When this returns, they are on disk and in the VFS, so that the
     * platform's Git step, which runs after the project has opened, adds them to the repository.
     *
     * Failures are reported and not thrown: the project stays open without the Blood files.
     *
     * @param whenOpened runs an action once the project is open, with the project that was opened: IntelliJ IDEA may
     * open the directory as another instance than the one it created
     */
    @RequiresEdt
    fun create(
        project: Project,
        module: Module,
        directory: Path,
        settings: BloodNewProjectSettings,
        whenOpened: (action: (Project) -> Unit) -> Unit,
    ) {
        configureRoots(module, directory)
        settings.chosenExecutable?.let { BloodToolchainService.getInstance().configuredPath = it.toString() }
        val result = try {
            generate(project, directory, settings)
        } catch (_: ProcessCanceledException) {
            return
        } catch (e: ExecutionException) {
            whenOpened { opened ->
                notify(opened, "Blood project files were not created", e.message.orEmpty(), NotificationType.ERROR)
            }
            return
        }
        whenOpened { opened ->
            ApplicationManager.getApplication().invokeLater({ show(opened, result) }, ModalityState.nonModal(), opened.disposed)
        }
    }

    private fun show(project: Project, result: BloodProjectGenerator.Result) {
        LocalFileSystem.getInstance().findFileByNioFile(result.mainFile)?.let { OpenFileDescriptor(project, it).navigate(true) }
        if (result.kept.isNotEmpty()) {
            notify(project, "Existing files were kept", result.kept.joinToString(), NotificationType.INFORMATION)
        }
    }

    private fun generate(project: Project, directory: Path, settings: BloodNewProjectSettings): BloodProjectGenerator.Result {
        val toolchain = settings.toolchain ?: throw ExecutionException("The Blood toolchain was not found.")
        // A project that is still being created has no window that could own the dialog.
        val owner = project.takeIf { it.isOpen }
        return ProgressManager.getInstance().run(
            object : Task.WithResult<BloodProjectGenerator.Result, ExecutionException>(owner, "Creating Blood Project", true) {
                override fun compute(indicator: ProgressIndicator): BloodProjectGenerator.Result {
                    indicator.isIndeterminate = true
                    val result = BloodProjectGenerator.generate(
                        toolchain, settings.template, settings.packageName, directory, indicator,
                    )
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)
                        ?.let { VfsUtil.markDirtyAndRefresh(false, true, true, it) }
                    return result
                }
            },
        )
    }

    /** Makes [directory] project content, without the compiler's store: it holds copies of the sources. */
    private fun configureRoots(module: Module, directory: Path) {
        val url = VfsUtilCore.pathToUrl(directory.invariantSeparatorsPathString)
        val store = "$url/${BloodWorkspaceFiles.STORE_DIRECTORY_NAME}"
        ModuleRootModificationUtil.updateModel(module) { model ->
            val entry = model.contentEntries.firstOrNull { VfsUtilCore.isEqualOrAncestor(it.url, url) } ?: model.addContentEntry(url)
            if (store !in entry.excludeFolderUrls) entry.addExcludeFolder(store)
        }
    }

    private fun notify(project: Project, title: String, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(BloodToolchainUi.NOTIFICATION_GROUP)
            .createNotification(title, StringUtil.escapeXmlEntities(text).replace("\n", "<br>"), type)
            .notify(project)
    }
}
