// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import org.bloodlang.intellij.run.BloodProgramConfiguration
import org.bloodlang.intellij.run.BloodRunScope
import org.bloodlang.intellij.run.BloodRunTestCase
import org.bloodlang.intellij.toolchain.BloodToolchainEnvironment
import org.bloodlang.intellij.toolchain.BloodToolchainException
import java.nio.file.Files
import java.nio.file.Path

class BloodDebugTest : BloodRunTestCase() {

    fun testRunner() {
        val debug = DefaultDebugExecutor.EXECUTOR_ID
        assertInstanceOf(ProgramRunner.getRunner(debug, program()), BloodDebugRunner::class.java)
        assertNull(ProgramRunner.getRunner(debug, test()))
        assertNull(ProgramRunner.getRunner(debug, command()))
        assertEquals("BloodProgramRunner", ProgramRunner.getRunner(DefaultRunExecutor.EXECUTOR_ID, program())!!.runnerId)
    }

    fun testBuildArguments() {
        val out = Path.of("/out/program")
        assertEquals(listOf("build", "--dev", "--symbols", "-o", "/out/program"), program().debugBuildArguments(out))
        assertEquals(
            listOf("build", "--release", "--symbols", "-o", "/out/program", "app.main"),
            program { entry = "app.main"; release = true; programArguments = "a" }.debugBuildArguments(out),
        )
        val script = program { runScript = true; script = "$home/tools/x.blood" }
        assertEquals("tools/x.blood", script.debugBuildArguments(out).last())
    }

    fun testLaunchArguments() {
        val configuration = program {
            programArguments = "a \"b c\""
            environment = EnvironmentVariablesData.create(mapOf("EXTRA" to "x y"), false)
        }
        val arguments = BloodDebugState.launchArguments(configuration, Path.of("/out/program"), Path.of("/out/a b/blood_lldb.py"))
        assertEquals("/out/program", arguments["program"])
        assertEquals(listOf("a", "b c"), arguments["args"])
        assertEquals(home.toString(), arguments["cwd"])
        assertEquals(listOf("EXTRA=x y"), arguments["env"])
        val commands = arguments["initCommands"] as List<*>
        assertEquals("command script import \"/out/a b/blood_lldb.py\"", commands.first())
        assertEquals("settings set target.inherit-env false", commands.last())
    }

    fun testLocator() {
        fun find(vararg path: Path, tools: Path? = null): Path? =
            BloodDebuggerLocator.find(BloodToolchainEnvironment(home, windows = false) { mapOf("PATH" to path.joinToString(":") + ":relative") }) { tools }

        val empty = Files.createDirectories(home.resolve("empty"))
        val old = script(home.resolve("llvm/lldb-dap-9"), "")
        val new = script(home.resolve("llvm/lldb-dap-20"), "")
        val plain = script(home.resolve("bin/lldb-dap"), "")
        write(home.resolve("text/lldb-dap"), "not executable")
        assertNull(find(empty, home.resolve("text")))
        assertEquals(old, find(empty, tools = old))
        assertEquals(new, find(empty, home.resolve("llvm"), tools = old))
        assertEquals(plain, find(home.resolve("llvm"), home.resolve("bin")))
    }

    fun testTypeNames() {
        val names = mapOf(
            "unsigned long" to "u64", "char" to "i8", "bool" to "bool", "double" to "f64", "str" to "str", "Line" to "Line",
            "Vec_i32" to "Vec<i32>", "Vec_Str" to "Vec<str>", "Option_Vec_Line" to "Option<Vec<Line>>", "Map_a_b" to "Map_a_b", "Vec_" to "Vec_",
        )
        assertEquals(names, names.mapValues { BloodTypeNames.of(it.key) })
    }

    /** Cancelling the progress of the build ends the compiler and leaves nothing behind. */
    fun testCancelledBuild() {
        variables["PATH"] = script(home.resolve("bin/lldb-dap"), "").parent.toString()
        fakeBlood(
            home.resolve(".blood/bin/blood"), "0.0.26",
            "for a in \"\$@\"; do case \$a in */program) echo \"\$a\" > '$home/out';; esac; done; echo \$\$ > '$home/pid'; exec sleep 60",
        )
        val pid = home.resolve("pid")
        val canceller = Thread {
            while (!Files.exists(pid) || Files.size(pid) == 0L) Thread.sleep(20)
            project.service<BloodRunScope>().scope.coroutineContext.job.cancelChildren()
        }
        canceller.start()
        val error = debugFailure(program())
        canceller.join()
        assertTrue(error.toString(), error is ProcessCanceledException || error.message == "Not started")
        val compiler = ProcessHandle.of(Files.readString(pid).trim().toLong())
        wait("The compiler still runs", 10) { compiler.isEmpty || !compiler.get().isAlive }
        val output = Path.of(Files.readString(home.resolve("out")).trim())
        wait("The output directory is left behind", 10) { !Files.exists(output.parent) }
    }

    fun testBreakpointLines() {
        val path = write(home.resolve("app/main.blood"), "// comment\n\nfn main() {\n    /// doc\n    let a = 1 // one\n}\n")
        val manifest = write(home.resolve("app/package.blood"), "Package { name: \"app\" }\n")
        val type = BloodLineBreakpointType()
        fun lines(file: Path): List<Int> {
            val virtual = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
            return (0..9).filter { type.canPutAt(virtual, it, project) }
        }
        assertEquals(listOf(2, 4, 5), lines(path))
        assertEquals(emptyList<Int>(), lines(manifest))
    }

    fun testMissingToolchain() {
        assertInstanceOf(debugFailure(program()), BloodToolchainException::class.java)
    }

    fun testStandaloneScript() {
        fakeRun("", 0)
        val script = write(home.resolve("scripts/hello.blood"), "fn main() {}\n")
        val error = debugFailure(program { runScript = true; this.script = script.toString() })
        assertInstanceOf(error, ExecutionException::class.java)
        assertTrue(error.message!!, "only for packages" in error.message!!)
    }

    /** The compiler's errors appear in the console, as they do for a run. */
    fun testBuildFailure() {
        variables["PATH"] = script(home.resolve("bin/lldb-dap"), "").parent.toString()
        fakeRun("--> main.blood:3:4\n", 2, "refused\n")
        val (descriptor, failure) = debug(program())
        assertNull(failure)
        val handler = descriptor!!.processHandler!!
        wait("The build has not ended") { handler.isProcessTerminated }
        assertEquals(2, handler.exitCode)
        val console = descriptor.executionConsole as ConsoleViewImpl
        console.component
        console.flushDeferredText()
        assertTrue(console.text, "--> main.blood:3:4" in console.text && "refused" in console.text && "exit code 2" in console.text)
        val arguments = Files.readAllLines(home.resolve("log"))
        assertTrue(arguments.toString(), "[--symbols]" in arguments)
        val output = Path.of(arguments[arguments.indexOf("[-o]") + 1].removeSurrounding("[", "]"))
        wait("The output directory is left behind", 10) { !Files.exists(output.parent) }
    }

    private fun debugFailure(configuration: BloodProgramConfiguration): Throwable = debug(configuration).second ?: error("Nothing was thrown")
}
