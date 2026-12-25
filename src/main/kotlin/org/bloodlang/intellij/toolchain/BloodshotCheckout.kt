// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.vfs.VirtualFile
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.index.BloodWorkspaceFiles
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * A source checkout of [Bloodshot](https://github.com/anomalyco/bloodshot): a workspace with the script
 * `scripts/bloodshot`. `bloodshot setup` installs a compiler of its own in it, and its programs expect to
 * start in its root.
 */
object BloodshotCheckout {

    private const val SCRIPT = "scripts/bloodshot"

    /** The packages whose programs and tests name files such as `assets/sfx` relative to the checkout. */
    private val PACKAGES = setOf("src", "tools")

    private val REVISION = Regex("[0-9a-f]{9,40}")

    /** The checkout that [packageRoot] is a main package of. */
    fun rootOfPackage(packageRoot: VirtualFile): VirtualFile? {
        // A nested package with a workspace of its own, such as `tools/farm`, stands alone.
        if (packageRoot.name !in PACKAGES || packageRoot.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) != null) return null
        return packageRoot.parent?.takeIf {
            it.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) != null && it.findFileByRelativePath(SCRIPT) != null
        }
    }

    /**
     * Where `bloodshot setup` puts Blood [version] in the checkout around [directory]. The revision in the name
     * is that of `scripts/BLOOD_SHA`, so a compiler left over from an older checkout does not count.
     */
    fun compiler(directory: Path, version: String): Path? {
        val root = generateSequence(directory.toAbsolutePath().normalize()) { it.parent }
            .firstOrNull { Files.isRegularFile(it.resolve(BloodPackages.WORKSPACE_MANIFEST_NAME)) }
            ?.takeIf { Files.isRegularFile(it.resolve(SCRIPT)) } ?: return null
        val revision = try {
            Files.readString(root.resolve("scripts/BLOOD_SHA")).trim()
        } catch (_: IOException) {
            return null
        }
        if (!REVISION.matches(revision)) return null
        return root.resolve("${BloodWorkspaceFiles.TOOLCHAIN_DIRECTORY_NAME}/blood-$version-${revision.take(9)}/bin/blood")
            .takeIf(Files::isRegularFile)
    }
}
