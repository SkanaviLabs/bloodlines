// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path
import com.intellij.psi.PsiManager
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.toolchain.BloodToolchainEnvironment

/** Runs the sample package with a real compiler. Does nothing unless `BLOOD_COMPILER` names one. */
class BloodRunCompilerTest : BloodRunTestCase() {

    private val compiler: Path? = System.getenv("BLOOD_COMPILER")?.let { Path.of(it).toRealPath() }

    override fun setUp() {
        super.setUp()
        if (compiler == null) return
        service.replaceEnvironment(BloodToolchainEnvironment(home, windows = false) { variables }, testRootDisposable)
        service.configuredPath = compiler.toString()
    }

    fun testSample() {
        compiler ?: return
        val directory = sample(home.resolve("shop")).toString()
        val everything = run(test(directory) { extraOptions = "--timeout 3" })
        assertEquals(1, everything.exitCode)
        val expected = """
            passed adds "twice" é ${'$'}5
            passed prints
            passed raw ${'$'}${'$'} \n
        """.trimIndent()
        val leaves = dump(everything.tests).lines().map { it.trim() }
        assertEquals(expected, leaves.filter { it.startsWith("passed") }.sorted().joinToString("\n"))
        assertSameElements(listOf("6", "7"), leaf(everything, "wrong").diffViewerProvider!!.let { listOf(it.left, it.right) })

        // The names that the plugin takes from the source are those of the compiler.
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(directory))!!
        val names = listOf("main.blood", "parts/more_tests.blood")
            .flatMap { BloodRunTargets.tests(PsiManager.getInstance(project).findFile(root.findFileByRelativePath(it)!!) as BloodFile) }
            .map { BloodRunTargets.testName(it)!! }
        assertEquals(everything.tests.allTests.count { it.isLeaf }, names.size)
        for (name in names.filter { "endless" !in it }) {
            val single = run(test(directory) { scope = BloodTestScope.TEST; testName = name })
            assertEquals(name, listOf(name), single.tests.allTests.filter { it.isLeaf }.mapNotNull { BloodTestLocator.testName((it as SMTestProxy).locationUrl.orEmpty()) })
        }

        assertTrue(run(test(directory) { scope = BloodTestScope.TEST; testName = "shop.none" }).tests.isDefect)
        val file = run(test(directory) { scope = BloodTestScope.TARGET; target = "./parts"; extraOptions = "--timeout 3" })
        assertEquals(3, file.tests.allTests.count { it.isLeaf })
    }

    fun testProgramAndCommand() {
        compiler ?: return
        val directory = sample(home.resolve("shop"))
        for (configuration in listOf(program("$directory"), program("$directory") { entry = "shop.main"; programArguments = "a b" })) {
            val run = run(configuration)
            assertEquals(run.output, 0, run.exitCode)
            assertTrue(run.output, "hello\n" in run.output)
        }
        assertEquals(3, run(program("$directory") { runScript = true; script = "$directory/parts/more.blood" }.also {
            write(directory.resolve("parts/more.blood"), "namespace shop.more\nfn main() -> u8 { 3 }\n")
        }).exitCode)
        assertTrue(run(command("$directory")).output.contains("parts/more_tests.blood:5:36"))

        val script = write(home.resolve("scripts/hello.blood"), "fn main() -> u8 { 7 }\n")
        assertEquals(7, run(program(script.parent.toString()) { runScript = true; this.script = script.toString() }).exitCode)
    }
}
