// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import org.bloodlang.intellij.BloodTypes

/** The rules of `blood new` for package names, so that the wizard can show a mistake while the user types. */
internal object BloodPackageName {

    private const val MAX_LENGTH = 128

    /** Words that start an expression, such as `try`. `blood new` refuses them although they are identifiers elsewhere. */
    private val EXPRESSION_HEADS = setOf(
        "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok", "with_timeout",
    )

    private val RESERVED_ROOTS = setOf("blood", "std")

    /** The name that `blood new` gives a package without `--name`. The result may still be invalid. */
    fun fromDirectory(directoryName: String): String = directoryName.trim().replace('-', '_')

    /** Why `blood new` would refuse [name], or `null` when it is valid. */
    fun problem(name: String): String? {
        if (name.isEmpty()) return "Enter a package name"
        if (name.length > MAX_LENGTH) return "A package name has at most $MAX_LENGTH characters"
        if (!name.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' || it == '.' }) {
            return "Use only ASCII letters, digits, '_' and '.'"
        }
        val parts = name.split('.')
        if (parts.any(String::isEmpty)) return "A part between dots cannot be empty"
        parts.firstOrNull { !it.first().isAsciiLetter() && it.first() != '_' }
            ?.let { return "'$it' must start with a letter or '_'" }
        parts.firstOrNull(::isReserved)?.let { return "'$it' is reserved in Blood" }
        if (parts.first() in RESERVED_ROOTS) return "'${parts.first()}' is a reserved root namespace"
        return null
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    private fun isReserved(word: String): Boolean =
        word in BloodTypes.HARD_KEYWORDS || word in BloodTypes.CONTEXTUAL_WORDS ||
            word in BloodTypes.TYPE_HEAD_WORDS || word in EXPRESSION_HEADS
}
