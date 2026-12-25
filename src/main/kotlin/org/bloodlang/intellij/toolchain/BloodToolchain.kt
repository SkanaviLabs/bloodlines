// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import java.nio.file.Path

/** A `blood` launcher that answered `--version`. */
data class BloodToolchain(val executable: Path, val version: String)
