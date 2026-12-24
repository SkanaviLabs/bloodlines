// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/** Icons shipped with the plugin. */
object BloodIcons {
    @JvmField
    val FILE: Icon = IconLoader.getIcon("/icons/blood.svg", BloodIcons::class.java)
}
