// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.project.Project
import com.intellij.platform.dap.DapBreakpointsDescription
import com.intellij.platform.dap.DapCustomization
import com.intellij.platform.dap.DapExecutionUiContext
import com.intellij.platform.dap.DapExecutionUiSupport
import com.intellij.platform.dap.DapExpressionSupport
import com.intellij.platform.dap.DapInlineValueLocator
import com.intellij.platform.dap.DapPresentationSupport
import com.intellij.platform.dap.DebugAdapterDescriptor
import com.intellij.platform.dap.DebugAdapterId
import com.intellij.platform.dap.DebugAdapterSupportProvider
import com.intellij.platform.dap.connection.CommandLineDebugAdapterHandle
import com.intellij.platform.dap.connection.DebugAdapterHandle
import com.intellij.platform.dap.xdebugger.DapXDebuggerPresentationFactory
import com.intellij.platform.dap.xdebugger.DefaultDapEditorsProvider
import com.intellij.terminal.TerminalExecutionConsole
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import org.bloodlang.intellij.run.BloodConsoleFilter
import org.bloodlang.intellij.run.BloodProgramConfiguration
import java.nio.file.Path

object BloodDebugAdapterId : DebugAdapterId("blood-lldb", "Blood (LLDB)")

class BloodDebugAdapterSupportProvider : DebugAdapterSupportProvider<BloodDebugAdapterId> {
    override val adapterId: BloodDebugAdapterId = BloodDebugAdapterId

    override fun createDebugAdapterDescriptor(project: Project): DebugAdapterDescriptor<BloodDebugAdapterId> =
        BloodDebugAdapterDescriptor()
}

/** Connects the debugger of the platform to `lldb-dap`. */
class BloodDebugAdapterDescriptor : DebugAdapterDescriptor<BloodDebugAdapterId>() {

    override val id: BloodDebugAdapterId = BloodDebugAdapterId

    /** Blood has no exceptions. The platform wants a type for them but does not use it. */
    override val breakpointsDescription: DapBreakpointsDescription =
        DapBreakpointsDescription(BloodLineBreakpointType::class.java, BloodLineBreakpointType::class.java)

    override val customization: DapCustomization = object : DapCustomization() {
        override val executionUiSupport: DapExecutionUiSupport = BloodExecutionUi()
        override val presentationSupport: DapPresentationSupport = object : DapPresentationSupport() {
            override fun createPresentationFactory(inlineValueLocator: DapInlineValueLocator?): DapXDebuggerPresentationFactory =
                BloodPresentationFactory(inlineValueLocator)
        }
        override val expressionSupport: DapExpressionSupport = object : DapExpressionSupport() {
            /**
             * Without the session, the platform does not ask for completions. Those of LLDB do not say what they
             * replace, so the platform would insert them after the typed text: `du` became `dudue`.
             */
            override fun createEditorsProvider(session: XDebugSession): XDebuggerEditorsProvider = DefaultDapEditorsProvider()
        }
    }

    override suspend fun launchDebugAdapter(
        environment: ExecutionEnvironment,
        executionResult: ExecutionResult?,
        sessionId: String,
    ): DebugAdapterHandle {
        val launch = environment.getUserData(BloodDebugLaunch.KEY) ?: throw ExecutionException("The program was not built for debugging.")
        // The program inherits the environment of the adapter.
        return CommandLineDebugAdapterHandle(
            GeneralCommandLine(launch.adapter.toString())
                .withWorkingDirectory(launch.workingDirectory)
                .withCharset(Charsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE),
        )
    }

    /** Links for the locations that a failing program prints. */
    private class BloodExecutionUi : DapExecutionUiSupport() {
        override fun createConsole(context: DapExecutionUiContext): ExecutionConsole {
            val console = super.createConsole(context)
            val directory = (context.session.runProfile as? BloodProgramConfiguration)?.workingDirectory
            if (console is TerminalExecutionConsole && !directory.isNullOrEmpty()) {
                console.addMessageFilter(BloodConsoleFilter(context.session.project, Path.of(directory)))
            }
            return console
        }
    }
}
