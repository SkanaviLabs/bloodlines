// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.lineMarker.ExecutorAction
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.BloodTypes as T

/** Run icons at `fn main` and at tests. It is asked about every token, so the token type decides first. */
class BloodRunLineMarkerContributor : RunLineMarkerContributor(), DumbAware {

    override fun getInfo(element: PsiElement): Info? {
        val type = element.node?.elementType
        if (type !== T.IDENTIFIER && type !== T.KEYWORD || element.firstChild != null) return null
        return when (element.text) {
            "main" -> program(element)
            "test", "prop" -> test(element)
            else -> null
        }
    }

    private fun program(leaf: PsiElement): Info? {
        val function = leaf.parent?.parent as? BloodNamedElementImpl ?: return null
        if (function.kind !== T.FN_DECL || function.nameIdentifier !== leaf || BloodRunTargets.program(function) == null) return null
        return Info(AllIcons.RunConfigurations.TestState.Run, ExecutorAction.getActions(0)) { "Run program" }
    }

    private fun test(leaf: PsiElement): Info? {
        // `prop` is wrapped as a contextual keyword.
        val test = generateSequence(leaf.parent) { it.parent }.take(2).firstOrNull { it.node?.elementType === T.TEST_DECL } ?: return null
        if (BloodRunTargets.testKeyword(test) !== leaf) return null
        val name = BloodRunTargets.testName(test) ?: return null
        if (BloodRunTargets.projectRoot(BloodRunTargets.fileOnDisk(test.containingFile)?.parent) == null) return null
        val icon = getTestStateIcon(BloodTestLocator.testUrl(name), leaf.project, false)
        return Info(icon, ExecutorAction.getActions(0)) { "Run test" }
    }
}
