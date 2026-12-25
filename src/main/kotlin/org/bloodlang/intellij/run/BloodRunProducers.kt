// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.BloodTypes as T

/**
 * The platform offers a producer the existing configurations of all factories of its type, so the
 * type argument is what they have in common.
 */
abstract class BloodRunProducer : LazyRunConfigurationProducer<BloodRunConfiguration<*>>(), DumbAware

/** `fn main` at the caret, or that of the selected file. */
class BloodProgramProducer : BloodRunProducer() {

    override fun getConfigurationFactory(): ConfigurationFactory = BloodRunConfigurationType.getInstance().program

    override fun setupConfigurationFromContext(
        configuration: BloodRunConfiguration<*>, context: ConfigurationContext, sourceElement: Ref<PsiElement>,
    ): Boolean {
        if (configuration !is BloodProgramConfiguration) return false
        val target = find(context.psiLocation) ?: return false
        configuration.workingDirectory = target.workingDirectory
        when (target.program) {
            is BloodRunTargets.Program.Entry -> {
                configuration.runScript = false
                configuration.entry = target.program.name
            }
            is BloodRunTargets.Program.Script -> {
                configuration.runScript = true
                configuration.script = target.program.file.path
            }
        }
        configuration.setGeneratedName()
        sourceElement.set(target.source)
        return true
    }

    override fun isConfigurationFromContext(configuration: BloodRunConfiguration<*>, context: ConfigurationContext): Boolean {
        if (configuration !is BloodProgramConfiguration) return false
        val target = find(context.psiLocation) ?: return false
        if (configuration.workingDirectory != target.workingDirectory) return false
        return when (target.program) {
            is BloodRunTargets.Program.Entry -> !configuration.runScript && configuration.entry == target.program.name
            is BloodRunTargets.Program.Script -> configuration.runScript && configuration.script == target.program.file.path
        }
    }

    private class Target(val program: BloodRunTargets.Program, val workingDirectory: String, val source: PsiElement)

    private fun find(location: PsiElement?): Target? {
        val file = location?.containingFile as? BloodFile ?: return null
        val function = PsiTreeUtil.findFirstParent(location) { it.node?.elementType === T.FN_DECL && it.parent is BloodFile }
        val runnable = function?.takeIf { BloodRunTargets.program(it) != null }
        val main = runnable ?: BloodRunTargets.mainFunction(file) ?: return null
        val program = BloodRunTargets.program(main) ?: return null
        val directory = BloodRunTargets.fileOnDisk(file)?.parent ?: return null
        return Target(program, (BloodRunTargets.projectRoot(directory) ?: directory).path, runnable ?: file)
    }
}

/** The test at the caret, else the tests of the file or directory. */
class BloodTestProducer : BloodRunProducer() {

    override fun getConfigurationFactory(): ConfigurationFactory = BloodRunConfigurationType.getInstance().test

    override fun setupConfigurationFromContext(
        configuration: BloodRunConfiguration<*>, context: ConfigurationContext, sourceElement: Ref<PsiElement>,
    ): Boolean {
        if (configuration !is BloodTestConfiguration) return false
        val target = find(context.psiLocation) ?: return false
        configuration.workingDirectory = target.workingDirectory
        configuration.scope = target.scope
        when (target.scope) {
            BloodTestScope.PROJECT -> {}
            BloodTestScope.TARGET -> configuration.target = target.value
            BloodTestScope.TEST -> configuration.testName = target.value
        }
        configuration.setGeneratedName()
        sourceElement.set(target.source)
        return true
    }

    override fun isConfigurationFromContext(configuration: BloodRunConfiguration<*>, context: ConfigurationContext): Boolean {
        if (configuration !is BloodTestConfiguration) return false
        val target = find(context.psiLocation) ?: return false
        if (configuration.workingDirectory != target.workingDirectory || configuration.scope != target.scope) return false
        return when (target.scope) {
            BloodTestScope.PROJECT -> true
            BloodTestScope.TARGET -> configuration.target == target.value
            BloodTestScope.TEST -> configuration.testName == target.value
        }
    }

    private class Target(val scope: BloodTestScope, val value: String, val workingDirectory: String, val source: PsiElement)

    private fun find(location: PsiElement?): Target? = when (location) {
        null -> null
        is PsiDirectory -> inDirectory(location)
        is PsiFile -> inFile(location)
        else -> atTest(location) ?: location.containingFile?.let(::inFile)
    }

    private fun atTest(location: PsiElement): Target? {
        val test = BloodRunTargets.testAround(location) ?: return null
        val name = BloodRunTargets.testName(test) ?: return null
        val root = BloodRunTargets.projectRoot(BloodRunTargets.fileOnDisk(test.containingFile)?.parent) ?: return null
        return Target(BloodTestScope.TEST, name, root.path, test)
    }

    private fun inFile(file: PsiFile): Target? {
        if (file !is BloodFile || !BloodRunTargets.hasRunnableTests(file)) return null
        val virtualFile = BloodRunTargets.fileOnDisk(file) ?: return null
        val root = BloodRunTargets.projectRoot(virtualFile.parent) ?: return null
        val path = VfsUtilCore.getRelativePath(virtualFile, root) ?: return null
        return Target(BloodTestScope.TARGET, path, root.path, file)
    }

    private fun inDirectory(directory: PsiDirectory): Target? {
        val selected = directory.virtualFile
        val root = BloodRunTargets.projectRoot(selected) ?: return null
        if (!hasSources(selected)) return null
        if (selected != root) {
            // Without `./` the name of a directory could be taken for a namespace.
            val path = VfsUtilCore.getRelativePath(selected, root) ?: return null
            return Target(BloodTestScope.TARGET, "./$path", root.path, directory)
        }
        // In a member of a workspace, `blood test` without a target runs the tests of all members.
        val isMember = root.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) == null && isBelowWorkspace(root)
        return Target(if (isMember) BloodTestScope.TARGET else BloodTestScope.PROJECT, ".", root.path, directory)
    }

    private fun isBelowWorkspace(directory: VirtualFile): Boolean =
        generateSequence(directory.parent) { it.parent }.any { it.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) != null }

    /** Stops at the first source file, so it is quick wherever the menu entry makes sense. */
    private fun hasSources(directory: VirtualFile): Boolean {
        var found = false
        VfsUtilCore.visitChildrenRecursively(directory, object : VirtualFileVisitor<Unit>(NO_FOLLOW_SYMLINKS) {
            override fun visitFileEx(file: VirtualFile): Result {
                if (file.isDirectory) return if (file.name.startsWith(".") && file != directory) SKIP_CHILDREN else CONTINUE
                if (!BloodWorkspaceFiles.isBloodFile(file) || file.name in BloodRunTargets.MANIFESTS) return CONTINUE
                found = true
                return skipTo(directory)
            }
        })
        return found
    }
}
