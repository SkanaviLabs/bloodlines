// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.BloodTypes as T
import java.nio.file.Path

/**
 * Finds the declarations behind the nodes of the test tree. Of equally named tests in unrelated packages, those
 * at or below [workingDirectory] come first.
 */
internal class BloodTestLocator(private val workingDirectory: Path) : SMTestLocator, DumbAware {

    override fun getLocation(protocol: String, path: String, project: Project, scope: GlobalSearchScope): List<Location<*>> {
        val elements = when (protocol) {
            TEST_PROTOCOL -> BloodRunTargets.testsByName(project)[path].orEmpty().mapNotNull(BloodRunTargets::testKeyword)
            NAMESPACE_PROTOCOL -> namespaceDeclarations(project, path)
            else -> emptyList()
        }
        return elements.sortedBy { !isInWorkingDirectory(it) }.map { PsiLocation(project, it) }
    }

    private fun namespaceDeclarations(project: Project, namespace: String): List<PsiElement> =
        BloodRunTargets.testsByName(project).values.asSequence().flatten()
            .filter { BloodRunTargets.namespaceOf(it) == namespace }
            .mapNotNull { it.containingFile as? BloodFile }
            .distinct()
            .mapNotNull { file ->
                val model = BloodFileModel.get(file)
                generateSequence(file.firstChild) { it.nextSibling }.firstOrNull {
                    it.node.elementType === T.NAMESPACE_DECL && model.namespaceAt(it.textRange.startOffset) == namespace
                }
            }
            .toList()

    private fun isInWorkingDirectory(element: PsiElement): Boolean {
        val file = element.containingFile.virtualFile ?: return false
        return VfsUtilCore.isEqualOrAncestor(
            VfsUtilCore.pathToUrl(workingDirectory.toString()), VfsUtilCore.pathToUrl(file.path),
        )
    }

    companion object {
        private const val TEST_PROTOCOL = "blood-test"
        private const val NAMESPACE_PROTOCOL = "blood-namespace"
        private const val SEPARATOR = "://"
        private val NAME = Regex("""[\p{L}_][\p{L}\p{N}_]*""")

        /** Also the key under which the platform remembers the result for the icon in the gutter. */
        fun testUrl(name: String): String = TEST_PROTOCOL + SEPARATOR + name

        fun namespaceUrl(namespace: String): String = NAMESPACE_PROTOCOL + SEPARATOR + namespace

        fun testName(url: String): String? =
            url.takeIf { it.startsWith(TEST_PROTOCOL + SEPARATOR) }?.removePrefix(TEST_PROTOCOL + SEPARATOR)

        /** The namespace of a test that the IDE does not know: all leading names, as few titles contain dots. */
        fun likelyNamespace(name: String): String {
            val segments = name.split('.')
            return segments.dropLast(1).takeWhile(NAME::matches).joinToString(".")
        }
    }
}
