// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager

class BloodRunProducerTest : BloodRunTestCase() {

    private fun add(path: String, text: String): PsiElement = myFixture.addFileToProject(path, text)

    private fun manifest(directory: String, name: String = "app") = add("$directory/package.blood", "Package {\n    name: \"$name\"\n}\n")

    /** Opens the file at the caret and returns the element there. */
    private fun at(path: String, text: String): PsiElement {
        myFixture.configureFromExistingVirtualFile(add(path, text.replace(CARET, "")).containingFile.virtualFile)
        return myFixture.file.findElementAt(text.indexOf(CARET).coerceAtLeast(0))!!
    }

    private fun directory(path: String): PsiElement =
        PsiManager.getInstance(project).findDirectory(myFixture.findFileInTempDir(path)!!)!!

    private fun produced(element: PsiElement): List<BloodRunConfiguration<*>> =
        ConfigurationContext(element).configurationsFromContext.orEmpty().map { it.configuration }.filterIsInstance<BloodRunConfiguration<*>>()

    private fun describe(element: PsiElement): List<String> = produced(element).map {
        "${it.name} | ${it.workingDirectory.removePrefix("/src")} | ${it.arguments().filterNot { argument -> argument == "--json" || argument == "--show-output" }.joinToString(" ")}"
    }

    fun testMainInPackage() {
        manifest("p")
        val element = at("p/src/a.blood", "namespace app.r#type\nfn ma<caret>in() -> u8 { 0 }\n")
        assertEquals(listOf("app.type.main | /p | run app.type.main"), describe(element))
    }

    fun testMainWithoutNamespaceRunsAsFile() {
        manifest("p")
        assertEquals(listOf("a.blood | /p | run src/a.blood"), describe(at("p/src/a.blood", "fn main() { <caret> }")))
    }

    /** `blood run` does not find entries of test files by name. */
    fun testMainInTestFileRunsAsFile() {
        manifest("p")
        assertEquals(listOf("a_tests.blood | /p | run a_tests.blood"), describe(at("p/a_tests.blood", "namespace app.t\nfn main() { <caret> }")))
        assertEmpty(describe(at("p/b_tests.blood", "namespace app.t\nnamespace app.u\nfn main() { <caret> }")))
    }

    fun testScript() {
        assertEquals(listOf("hello.blood | /s | run hello.blood"), describe(at("s/hello.blood", "fn main() { <caret> }")))
        assertEquals(listOf("ns.blood | /s | run ns.blood"), describe(at("s/ns.blood", "// x\nnamespace a.b\nfn main() { <caret> }")))
        // A script starts at `main` of the namespace it begins with.
        assertEmpty(describe(at("s/two.blood", "namespace a\nfn f() {}\nnamespace b\nfn main() { <caret> }")))
        assertEmpty(describe(at("s/root.blood", "fn f() {}\nnamespace b\nfn main() { <caret> }")))
    }

    fun testOnlyEntriesThatTheCompilerAccepts() {
        manifest("p")
        val refused = listOf(
            "fn main(x: u64) { <caret> }", "fn main<T>() { <caret> }", "fn main() -> i64 { <caret>0 }",
            "struct S { x: u64 }\nfn S.main() { <caret> }", "fn mains() { <caret> }",
        )
        for ((index, code) in refused.withIndex()) assertEmpty(code, describe(at("p/f$index.blood", "namespace app.f$index\n$code")))
        assertSize(1, describe(at("p/unit.blood", "namespace app.unit\npub fn main() -> ( ) needs { std.sys.Fs } fails { std.sys.IoError } { <caret> }")))
    }

    fun testTestAtCaret() {
        manifest("p")
        val code = """namespace app.r#type
test "says \"hi\" \u{e9}${'$'}${'$'}\x41\n" { <caret>assert true }
"""
        val configuration = produced(at("p/a.blood", code)).first() as BloodTestConfiguration
        assertEquals(BloodTestScope.TEST, configuration.scope)
        assertEquals("app.type.says \"hi\" \u00e9${'$'}A\n", configuration.testName)
        assertEquals("/src/p", configuration.workingDirectory)
        assertEquals("app.type.says \"hi\" \u00e9${'$'}A", configuration.name.trim())
    }

    fun testRawTitleAndProperty() {
        manifest("p")
        assertEquals(listOf("""app.a "\n" $$ | /p | test -k app.a "\n" $$ --exact"""), describe(at("p/a.blood", "namespace app\ntest r#\"a \"\\n\" $$\"# { <caret> }")))
        assertEquals(listOf("app.p | /p | test -k app.p --exact"), describe(at("p/b.blood", "namespace app\nprop \"p\" (n: u64) { <caret>assert n == n }")))
    }

    fun testFile() {
        manifest("p")
        val file = at("p/sub/a.blood", "namespace app\nfn he<caret>lper() {}\ntest \"x\" {}\n").containingFile
        assertEquals(listOf("Tests in sub/a.blood | /p | test sub/a.blood"), describe(file))
        assertEquals(listOf("Tests in sub/a.blood | /p | test sub/a.blood"), describe(file.findElementAt(myFixture.file.text.indexOf("helper"))!!))
        assertEmpty(describe(at("p/none.blood", "namespace app.none\nfn helper() {}")))
        assertEmpty(describe(at("p/unnamed.blood", "namespace app.unnamed\ntest \"\" {}")))
    }

    fun testFileWithMainAndTests() {
        manifest("p")
        val file = at("p/a.blood", "namespace app\nfn main() {}\ntest \"x\" {}\n").containingFile
        assertSameElements(describe(file), "app.main | /p | run app.main", "Tests in a.blood | /p | test a.blood")
    }

    /** `blood test` needs a package. */
    fun testNoTestsInScripts() {
        assertEmpty(describe(at("s/a.blood", "test \"x\" { <caret> }")))
        assertEmpty(describe(directory("s")))
    }

    fun testDirectories() {
        manifest("p")
        add("p/sub/deep/a.blood", "namespace app\ntest \"x\" {}")
        add("p/docs/readme.txt", "")
        assertEquals(listOf("All tests in p | /p | test"), describe(directory("p")))
        assertEquals(listOf("Tests in sub | /p | test ./sub"), describe(directory("p/sub")))
        assertEmpty(describe(directory("p/docs")))
    }

    fun testWorkspace() {
        add("w/workspace.blood", "Workspace { members: [\"libs/*\"] }")
        manifest("w/libs/a", "a")
        val main = at("w/libs/a/a.blood", "namespace a\nfn main() { <caret> }\ntest \"x\" {}")
        // A member runs in its own directory, where its `entry` and its files are.
        assertEquals("a.main | /w/libs/a | run a.main", describe(main).first())
        assertEquals(listOf("All tests in w | /w | test"), describe(directory("w")))
        assertEquals(listOf("Tests in libs | /w | test ./libs"), describe(directory("w/libs")))
        // Without a target the tests of all members would run.
        assertEquals(listOf("All tests in a | /w/libs/a | test ."), describe(directory("w/libs/a")))
    }

    /** Films and tests of Bloodshot name their assets relative to the checkout. */
    fun testBloodshotRunsInItsRoot() {
        add("b/workspace.blood", "Workspace { members: [\"src\", \"tools\", \"pkg/ui\"] }")
        add("b/scripts/bloodshot", "")
        for (path in listOf("src", "tools", "pkg/ui", "tools/farm")) manifest("b/$path", "x")
        add("b/tools/farm/workspace.blood", "Workspace { members: [\".\"] }")
        val film = at("b/src/examples/cup.blood", "namespace bloodshot.cup\nfn main() { <caret> }\ntest \"x\" {}").containingFile
        assertSameElements(
            describe(film),
            "bloodshot.cup.main | /b | run bloodshot.cup.main", "Tests in src/examples/cup.blood | /b | test src/examples/cup.blood",
        )
        assertEquals(listOf("Tests in src | /b | test ./src"), describe(directory("b/src")))
        assertEquals("tools.flow.main | /b | run tools.flow.main", describe(at("b/tools/flow.blood", "namespace tools.flow\nfn main() { <caret> }")).first())
        // Other packages, and those with a workspace of their own, keep their directory.
        assertEquals("ui.main | /b/pkg/ui | run ui.main", describe(at("b/pkg/ui/a.blood", "namespace ui\nfn main() { <caret> }")).first())
        assertEquals("farm.main | /b/tools/farm | run farm.main", describe(at("b/tools/farm/a.blood", "namespace farm\nfn main() { <caret> }")).first())
    }

    fun testTestsOfPackageCopiesComeLast() {
        add("workspace.blood", "Workspace { members: [\"pkg/ui\"] }")
        for (root in listOf("copy/ui", "pkg/ui")) {
            manifest(root, "ui")
            add("$root/a_tests.blood", "namespace ui\ntest \"x\" {}")
        }
        val paths = BloodRunTargets.testsByName(project).getValue("ui.x").map { it.containingFile.virtualFile.path }
        assertEquals(listOf("/src/pkg/ui/a_tests.blood", "/src/copy/ui/a_tests.blood"), paths)
    }

    fun testExistingConfigurationIsReused() {
        manifest("p")
        val manager = RunManager.getInstance(project)
        val code = "namespace app\nfn main() { }\ntest \"x\" { }\ntest \"y\" { }"
        val file = at("p/a.blood", code).containingFile
        try {
            for (place in listOf("main", "\"x\"", "\"y\"")) {
                val element = file.findElementAt(code.indexOf(place) + 1)!!
                assertNull(place, ConfigurationContext(element).findExisting())
                val settings = ConfigurationContext(element).configuration!!
                settings.isTemporary = false
                manager.addConfiguration(settings)
                assertSame(place, settings.configuration, ConfigurationContext(element).findExisting()?.configuration)
            }
            for (element in listOf(file, directory("p"))) {
                val settings = ConfigurationContext(element).configurationsFromContext!!
                    .first { it.configuration is BloodTestConfiguration }.configurationSettings
                manager.addConfiguration(settings)
                assertTrue(manager.allConfigurationsList.any { BloodTestProducer().isConfigurationFromContext(it as? BloodRunConfiguration<*> ?: return@any false, ConfigurationContext(element)) })
            }
        } finally {
            manager.allSettings.forEach(manager::removeConfiguration)
        }
    }

    // ------------------------------------------------------------------
    // Gutter
    // ------------------------------------------------------------------

    private fun gutters(path: String, code: String): List<String> {
        at(path, code)
        val document = myFixture.editor.document
        return myFixture.findAllGutters().filter { it.tooltipText.orEmpty().startsWith("Run ") }.map { mark: GutterMark ->
            val offset = (mark as LineMarkerInfo.LineMarkerGutterIconRenderer<*>).lineMarkerInfo.startOffset
            "${document.getLineNumber(offset) + 1} ${mark.tooltipText}"
        }
    }

    fun testGutter() {
        manifest("p")
        val code = """
            namespace app

            /// Says hello.
            pub fn main() { let main = 1u64; helper(main) }
            fn helper(test: u64) { }
            fn S.main() { }
            /// A test.
            test "x" { let prop = 1u64 }
            prop "y" (n: u64) { }
            test "" { }
        """.trimIndent()
        assertEquals(listOf("4 Run program", "8 Run test", "9 Run test"), gutters("p/a.blood", code))
    }

    fun testGutterOfScript() {
        assertEquals(listOf("1 Run program"), gutters("s/a.blood", "fn main() { }\ntest \"x\" { }"))
        assertEmpty(gutters("s/package.blood", "fn main() { }"))
    }

    fun testGutterIconsAreRunIcons() {
        manifest("p")
        at("p/a.blood", "namespace app\nfn main() { }")
        assertEquals(1, myFixture.findAllGutters().count { it.icon == AllIcons.RunConfigurations.TestState.Run })
    }

    private companion object {
        const val CARET = "<caret>"
    }
}
