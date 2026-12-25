// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.openapi.vfs.VirtualFile
import org.bloodlang.intellij.index.BloodPackages

/**
 * A source checkout of [Bloodshot](https://github.com/anomalyco/bloodshot): a workspace with the script
 * `scripts/bloodshot`. Its programs expect to start in its root, which no manifest says.
 */
internal object BloodshotCheckout {

    private const val SCRIPT = "scripts/bloodshot"

    /** The packages whose programs and tests name files such as `assets/sfx` relative to the checkout. */
    private val PACKAGES = setOf("src", "tools")

    /** The checkout that [packageRoot] is a main package of. */
    fun rootOfPackage(packageRoot: VirtualFile): VirtualFile? {
        // A nested package with a workspace of its own, such as `tools/farm`, stands alone.
        if (packageRoot.name !in PACKAGES || packageRoot.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) != null) return null
        return packageRoot.parent?.takeIf {
            it.findChild(BloodPackages.WORKSPACE_MANIFEST_NAME) != null && it.findFileByRelativePath(SCRIPT) != null
        }
    }
}
