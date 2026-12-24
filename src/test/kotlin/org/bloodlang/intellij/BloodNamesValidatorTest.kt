// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import org.bloodlang.intellij.refactoring.BloodNamesValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unit tests for Blood identifier validation (rename dialog rules). */
class BloodNamesValidatorTest {

    private val validator = BloodNamesValidator()

    @Test
    fun testHardKeywordsAreKeywords() {
        for (word in listOf("fn", "let", "struct", "match", "self", "Self", "true", "false", "_", "region")) {
            assertTrue("$word should be a keyword", validator.isKeyword(word, null))
            assertFalse("$word must not be an identifier", validator.isIdentifier(word, null))
        }
    }

    @Test
    fun testContextualWordsAreValidIdentifiers() {
        for (word in listOf("pub", "is", "in", "type", "trait", "impl", "service", "layer", "catch", "assert", "try")) {
            assertFalse("$word is contextual, not a keyword", validator.isKeyword(word, null))
            assertTrue("$word must be accepted as an identifier", validator.isIdentifier(word, null))
        }
    }

    @Test
    fun testPlainAndRawIdentifierSyntax() {
        for (name in listOf("x", "line", "MAX_LINES", "_x", "value2", "r#type", "r#fn", "r#region", "r#_x")) {
            assertTrue("$name should be a valid identifier", validator.isIdentifier(name, null))
        }
        for (name in listOf("", "1abc", "a-b", "r#", "r#1abc", "hello world", "naïve", "a.b", "\$x")) {
            assertFalse("$name must be rejected", validator.isIdentifier(name, null))
        }
    }
}
