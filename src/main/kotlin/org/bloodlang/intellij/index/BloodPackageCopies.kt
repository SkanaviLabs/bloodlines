// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.index

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Copies of workspace packages: packages below a workspace that it does not list in `members`, although it
 * lists another one of the same name. Vendored sources and installed toolchains bring such copies.
 *
 * The compiler never builds a copy together with the package it repeats, so code outside the copies sees only
 * the listed packages, and code in a copy sees the copies instead.
 */
class BloodPackageCopies private constructor(
    private val copies: Set<VirtualFile>,
    private val originals: Set<VirtualFile>,
) {
    fun isCopy(file: PsiFile): Boolean = copies.isNotEmpty() && file.originalFile.virtualFile in copies

    /** The files that code in [file] does not see. */
    private fun hiddenFrom(file: PsiFile): Set<VirtualFile> = if (isCopy(file)) originals else copies

    /** Those of [items] that code in [file] sees; [fileOf] tells where an item is declared. */
    fun <I> visibleFrom(file: PsiFile, items: List<I>, fileOf: (I) -> PsiFile): List<I> {
        if (copies.isEmpty() || items.isEmpty()) return items
        val hidden = hiddenFrom(file)
        return items.filter { fileOf(it).originalFile.virtualFile !in hidden }
    }

    companion object {
        private class Package(val root: VirtualFile, val name: String, val workspace: VirtualFile, val listed: Boolean)

        /** Finds the copies among [files], the Blood files of a project with its manifests. */
        fun find(files: Collection<PsiFile>): BloodPackageCopies {
            val manifests = files.filter { it.name == BloodPackages.MANIFEST_NAME }
            val workspaces = files.filter { it.name == BloodPackages.WORKSPACE_MANIFEST_NAME }
                .mapNotNull { file -> file.virtualFile?.parent?.let { it to BloodManifest.parse(file.viewProvider.contents) } }
                .toMap()
            if (workspaces.isEmpty() || manifests.size < 2) return NONE

            val packages = manifests.mapNotNull { file ->
                val root = file.virtualFile?.parent ?: return@mapNotNull null
                val name = BloodManifest.parse(file.viewProvider.contents).name ?: return@mapNotNull null
                val workspace = generateSequence(root) { it.parent }.firstOrNull { it in workspaces } ?: return@mapNotNull null
                Package(root, name, workspace, root == workspace || lists(workspaces.getValue(workspace), workspace, root))
            }
            val copied = HashSet<VirtualFile>()
            val repeated = HashSet<VirtualFile>()
            for (sameName in packages.groupBy { it.workspace to it.name }.values) {
                val (listed, others) = sameName.partition { it.listed }
                if (listed.isEmpty() || others.isEmpty()) continue
                others.mapTo(copied) { it.root }
                listed.mapTo(repeated) { it.root }
            }
            if (copied.isEmpty()) return NONE

            val byRoot = files.mapNotNull { it.virtualFile }.groupBy { BloodPackages.rootOfDirectory(it.parent) }
            fun filesOf(roots: Set<VirtualFile>) = roots.flatMapTo(HashSet()) { byRoot[it].orEmpty() }
            return BloodPackageCopies(filesOf(copied), filesOf(repeated))
        }

        private fun lists(manifest: BloodManifest, workspace: VirtualFile, root: VirtualFile): Boolean = try {
            manifest.lists(Path.of(VfsUtilCore.getRelativePath(root, workspace).orEmpty()))
        } catch (_: InvalidPathException) {
            false
        }

        private val NONE = BloodPackageCopies(emptySet(), emptySet())
    }
}
