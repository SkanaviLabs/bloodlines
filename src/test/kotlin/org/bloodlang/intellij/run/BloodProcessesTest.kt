// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessHandler
import com.intellij.openapi.progress.ProcessCanceledException
import java.util.concurrent.TimeUnit

class BloodProcessesTest : BloodRunTestCase() {

    /**
     * The constructor of a handler throws this in a cancelled job, but only when it is the first one of the IDE. A cancel
     * in that moment left the compiler running on a slow machine.
     */
    fun testCancelledBeforeHandler() {
        var process: Process? = null
        try {
            BloodProcesses.start<ProcessHandler>(GeneralCommandLine("/bin/sleep", "60")) {
                process = it
                throw ProcessCanceledException()
            }
            fail("The exception was lost")
        } catch (_: ProcessCanceledException) {
        }
        assertTrue("The process still runs", process!!.waitFor(10, TimeUnit.SECONDS))
    }

    fun testStart() {
        val commandLine = GeneralCommandLine("/bin/sh", "-c", "exit 3")
        val handler = BloodProcesses.start(commandLine) { BloodProcessHandler(it, commandLine) }
        handler.startNotify()
        assertTrue(handler.waitFor(10_000))
        assertEquals(3, handler.exitCode)
    }
}
