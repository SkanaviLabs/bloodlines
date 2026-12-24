package org.bloodlang.intellij.index

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile

/**
 * Package membership. A package is the nearest enclosing directory that holds a
 * `package.blood`; files below no manifest form one unnamed package.
 */
object BloodPackages {
    const val MANIFEST_NAME: String = "package.blood"

    fun rootOf(file: PsiFile): VirtualFile? {
        var directory = file.originalFile.virtualFile?.parent
        while (directory != null) {
            if (directory.findChild(MANIFEST_NAME) != null) return directory
            directory = directory.parent
        }
        return null
    }

    fun samePackage(a: PsiFile, b: PsiFile): Boolean = a === b || rootOf(a) == rootOf(b)
}
