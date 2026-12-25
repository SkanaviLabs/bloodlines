// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import org.bloodlang.intellij.index.BloodManifest
import org.bloodlang.intellij.index.BloodPackages
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The compiler version a project asks for with `toolchain: "X.Y.Z"`.
 *
 * Manifests are read from disk, as the launcher does, so unsaved edits do not count.
 */
object BloodToolchainPin {

    /** [version] is the text as written; the launcher refuses anything but `X.Y.Z`. */
    data class Pin(val version: String, val manifest: Path)

    /**
     * The pin that the launcher obeys when started in [directory]. The nearest `workspace.blood` decides,
     * except for a package that it does not list as a member; without one the nearest `package.blood` does.
     */
    fun find(directory: Path): Pin? {
        val start = directory.toAbsolutePath().normalize()
        val packageManifest = nearest(start, BloodPackages.MANIFEST_NAME)
        val workspaceManifest = nearest(start, BloodPackages.WORKSPACE_MANIFEST_NAME)
        val workspace = workspaceManifest?.let(::read)
        if (workspace != null && !excludes(workspace, workspaceManifest.parent, packageManifest?.parent)) {
            return pin(workspace, workspaceManifest)
        }
        return packageManifest?.let { manifest -> read(manifest)?.let { pin(it, manifest) } }
    }

    private fun nearest(start: Path, name: String): Path? =
        generateSequence(start) { it.parent }.map { it.resolve(name) }.firstOrNull(Files::isRegularFile)

    private fun pin(manifest: BloodManifest, file: Path): Pin? = manifest.toolchain?.let { Pin(it, file) }

    private fun excludes(workspace: BloodManifest, root: Path, packageRoot: Path?): Boolean {
        if (packageRoot == null || packageRoot == root || !packageRoot.startsWith(root)) return false
        return !workspace.lists(root.relativize(packageRoot))
    }

    private fun read(file: Path): BloodManifest? = try {
        BloodManifest.parse(Files.readString(file))
    } catch (_: IOException) {
        null
    }
}
