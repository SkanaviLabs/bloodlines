// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.dap.DapLineBreakpointProperties
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueContainer
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XRegularValuePresentation
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.intellij.xdebugger.impl.ui.tree.nodes.XValuePresentationUtil
import org.bloodlang.intellij.run.BloodRunTestCase
import org.bloodlang.intellij.toolchain.BloodToolchainEnvironment
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import javax.swing.Icon

/** Debugs a program with a real compiler and LLDB. Does nothing unless `BLOOD_COMPILER` names a compiler. */
class BloodDebugCompilerTest : BloodRunTestCase() {

    private val compiler: Path? = System.getenv("BLOOD_COMPILER")?.let { Path.of(it).toRealPath() }

    fun testBreakpointStepAndVariables() {
        compiler ?: return
        // Without the real PATH, LLDB is that of the developer tools; elsewhere it must be on the PATH.
        variables["PATH"] = System.getenv("PATH")
        service.replaceEnvironment(BloodToolchainEnvironment(home, windows = false) { variables }, testRootDisposable)
        service.configuredPath = compiler.toString()
        if (BloodDebuggerLocator.find(service.environment) == null) return

        write(home.resolve("app/package.blood"), "Package {\n    name: \"app\"\n    entry: \"app.main\"\n}\n")
        val source = write(home.resolve("app/src/main.blood"), SOURCE)
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)!!
        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtensionOrFail(BloodLineBreakpointType::class.java)
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val breakpoint = WriteAction.compute<_, Throwable> { manager.addLineBreakpoint(type, file.url, LINE - 1, DapLineBreakpointProperties()) }
        try {
            val (descriptor, failure) = debug(program("$home/app"))
            failure?.let { throw it }
            assertNotNull(descriptor)
            val session = XDebuggerManager.getInstance(project).debugSessions.single()
            wait("The breakpoint was not hit") { session.currentStackFrame != null }
            assertEquals(LINE, line(session))
            val values = variables(session)
            val types = variableValues(session).mapValues { type(it.value) }
            assertEquals(values.toString(), "\"tea\"", values["name"])
            assertEquals(values.toString(), "len = 2", values["prices"])
            assertEquals(values.toString(), "7", values["n"])
            assertEquals(values.toString(), "{x:1, flag:true}", values["point"])
            assertEquals("Vec<i32>", types.getValue("prices"))
            assertEquals("i32", types.getValue("n"))
            assertEquals("str", types.getValue("name"))
            assertEquals(listOf("7", "2"), elements(session, "prices"))
            assertEquals(listOf("true", "false"), elements(session, "flags"))

            session.stepOver(false)
            wait("The step has not ended") { session.currentStackFrame != null && line(session) != LINE }
            assertEquals(LINE + 1, line(session))
            session.resume()
            wait("The program has not ended") { session.isStopped }
        } finally {
            WriteAction.run<Throwable> { manager.removeBreakpoint(breakpoint) }
            XDebuggerManager.getInstance(project).debugSessions.forEach { it.stop() }
        }
    }

    private fun line(session: XDebugSession): Int = session.currentStackFrame!!.sourcePosition!!.line + 1

    private fun elements(session: XDebugSession, name: String): List<String> {
        val children = children(variableValues(session).getValue(name))
        return (0 until children.size()).map { presentation(children.getValue(it)) }
    }

    private fun variables(session: XDebugSession): Map<String, String> = variableValues(session).mapValues { presentation(it.value) }

    /** The scopes of the frame hold the variables. */
    private fun variableValues(session: XDebugSession): Map<String, XValue> {
        val groups = ConcurrentLinkedQueue<XValueContainer>(listOf(session.currentStackFrame!!))
        val values = ConcurrentHashMap<String, XValue>()
        generateSequence { groups.poll() }.forEach { container ->
            val children = children(container)
            for (i in 0 until children.topGroups.size) groups.add(children.topGroups[i])
            for (i in 0 until children.bottomGroups.size) groups.add(children.bottomGroups[i])
            for (i in 0 until children.size()) values[children.getName(i)] = children.getValue(i)
        }
        return values
    }

    private fun children(container: XValueContainer): XValueChildrenList {
        val result = CompletableFuture<XValueChildrenList>()
        container.computeChildren(object : XCompositeNode {
            private val all = XValueChildrenList()

            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                for (i in 0 until children.size()) all.add(children.getName(i), children.getValue(i))
                children.topGroups.forEach(all::addTopGroup)
                children.bottomGroups.forEach(all::addBottomGroup)
                if (last) result.complete(all)
            }

            @Deprecated("Deprecated in the platform")
            override fun tooManyChildren(remaining: Int) { result.complete(all) }
            override fun setAlreadySorted(alreadySorted: Boolean) = Unit
            override fun setErrorMessage(message: String) { result.completeExceptionally(AssertionError(message)) }
            override fun setErrorMessage(message: String, link: XDebuggerTreeNodeHyperlink?) = setErrorMessage(message)
            override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
        })
        wait("No variables") { result.isDone }
        return result.get()
    }

    private fun presentation(value: XValue): String = XValuePresentationUtil.computeValueText(compute(value))

    private fun type(value: XValue): String? = compute(value).type

    private fun compute(value: XValue): XValuePresentation {
        val result = CompletableFuture<XValuePresentation>()
        value.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                result.complete(XRegularValuePresentation(value, type))
            }
            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) { result.complete(presentation) }
            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
        wait("No value") { result.isDone }
        return result.get()
    }

    private companion object {
        /** `let sum = ..`, where all variables are still in use. */
        const val LINE = 13

        val SOURCE = """
            namespace app

            struct Point { x: i32, flag: bool }

            fn total(prices: Vec<i32>) -> i32 { prices[0] + prices[1] }

            fn main() -> u8 {
                let n: i32 = 7
                let name = "tea"
                let prices: Vec<i32> = [n, 2]
                let flags: Vec<bool> = [true, false]
                let point = Point { x: 1, flag: true }
                let sum = total(prices)
                if sum > point.x && flags[0] && point.flag && name.len() > 1 { 3 } else { 0 }
            }
        """.trimIndent() + "\n"
    }
}
