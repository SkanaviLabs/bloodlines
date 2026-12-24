// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.fileTypes.LanguageFileType
import javax.swing.Icon

/**
 * File type for Blood source files (`*.blood`), including `package.blood` and
 * `workspace.blood` manifests.
 */
object BloodFileType : LanguageFileType(BloodLanguage) {

    override fun getName(): String = "Blood"

    override fun getDescription(): String = "Blood source file"

    override fun getDefaultExtension(): String = "blood"

    override fun getIcon(): Icon = BloodIcons.FILE
}
