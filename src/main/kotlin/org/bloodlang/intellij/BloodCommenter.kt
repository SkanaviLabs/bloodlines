// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.lang.Commenter

/**
 * Blood has only line comments (`//`); block comments are not part of the
 * language (a slash-star opener is refused by the compiler), so the block
 * prefix and suffix are deliberately `null` and Ctrl+/ only ever inserts line
 * comments.
 */
class BloodCommenter : Commenter {
    override fun getLineCommentPrefix(): String = "// "

    override fun getBlockCommentPrefix(): String? = null

    override fun getBlockCommentSuffix(): String? = null

    override fun getCommentedBlockCommentPrefix(): String? = null

    override fun getCommentedBlockCommentSuffix(): String? = null
}
