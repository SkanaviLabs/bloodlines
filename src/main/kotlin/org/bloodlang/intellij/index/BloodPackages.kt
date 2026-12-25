// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.index

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile

/**
 * Package membership. A package is the nearest enclosing directory that holds a
 * `package.blood`; files below no manifest form one unnamed package.
 */
object BloodPackages {
    const val MANIFEST_NAME: String = "package.blood"

    /** Workspace manifest; like [MANIFEST_NAME] it holds no declarations and no `namespace` line. */
    const val WORKSPACE_MANIFEST_NAME: String = "workspace.blood"

    val MANIFESTS: List<String> = listOf(MANIFEST_NAME, WORKSPACE_MANIFEST_NAME)

    fun rootOf(file: PsiFile): VirtualFile? = rootOfDirectory(file.originalFile.virtualFile?.parent)

    /** The package directory that [start] belongs to: itself or its nearest ancestor with a manifest. */
    fun rootOfDirectory(start: VirtualFile?): VirtualFile? {
        var directory = start
        while (directory != null) {
            if (directory.findChild(MANIFEST_NAME) != null) return directory
            directory = directory.parent
        }
        return null
    }

    fun samePackage(a: PsiFile, b: PsiFile): Boolean = a === b || rootOf(a) == rootOf(b)
}
