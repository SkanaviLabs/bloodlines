// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

/**
 * What `blood new` can create.
 *
 * @property mainFile the file to open first, relative to the project
 */
internal enum class BloodProjectTemplate(val title: String, val mainFile: String) {
    APPLICATION("Application", "main.blood"),
    LIBRARY("Library", "lib.blood"),

    /** The CLI creates a workspace without packages; [FIRST_MEMBER] is added so that there is something to run. */
    WORKSPACE("Workspace", "$FIRST_MEMBER/main.blood");

    /** A workspace has no package name, and the CLI refuses one. */
    val hasPackageName: Boolean
        get() = this != WORKSPACE

    /** Arguments of `blood` that create this template in [path]. `--name=` also accepts names that look like flags. */
    fun arguments(path: String, packageName: String): List<String> = listOf("new", path) + when (this) {
        APPLICATION -> listOf("--name=$packageName")
        LIBRARY -> listOf("--name=$packageName", "--lib")
        WORKSPACE -> listOf("--workspace")
    } + "--json"
}

/** Directory and package name of the first package of a new workspace. */
internal const val FIRST_MEMBER: String = "app"
