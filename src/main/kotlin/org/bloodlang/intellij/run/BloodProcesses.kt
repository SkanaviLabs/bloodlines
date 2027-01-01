// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessUtil
import com.intellij.execution.process.ProcessHandler

internal object BloodProcesses {

    /**
     * Starts [commandLine] and passes the process to [createHandler]. The constructors of process handlers can throw
     * when the job they run in is cancelled, and by then the process runs. Nobody else could stop it, so it is killed here.
     */
    fun <H : ProcessHandler> start(commandLine: GeneralCommandLine, createHandler: (Process) -> H): H {
        val process = commandLine.createProcess()
        try {
            return createHandler(process)
        } catch (e: Throwable) {
            OSProcessUtil.killProcessTree(process)
            throw e
        }
    }
}
