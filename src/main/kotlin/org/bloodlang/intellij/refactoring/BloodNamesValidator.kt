// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring

import com.intellij.lang.refactoring.NamesValidator
import com.intellij.openapi.project.Project
import org.bloodlang.intellij.BloodTypes

/**
 * Blood identifier rules for the rename dialog and other refactorings.
 *
 * Hard reserved words are keywords and cannot be identifiers. Contextual
 * words (`pub`, `is`, `in`, `type`, ...) are ordinary identifiers in Blood and
 * are therefore accepted. Raw identifiers (`r#word`) are accepted as a way to
 * escape a reserved word.
 */
class BloodNamesValidator : NamesValidator {

    override fun isKeyword(name: String, project: Project?): Boolean = name in BloodTypes.HARD_KEYWORDS

    override fun isIdentifier(name: String, project: Project?): Boolean {
        if (RAW_IDENTIFIER.matches(name)) return true
        if (name in BloodTypes.HARD_KEYWORDS) return false
        return PLAIN_IDENTIFIER.matches(name)
    }

    companion object {
        private val PLAIN_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val RAW_IDENTIFIER = Regex("r#[A-Za-z_][A-Za-z0-9_]*")
    }
}
