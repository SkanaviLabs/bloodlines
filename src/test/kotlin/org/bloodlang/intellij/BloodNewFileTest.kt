// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import org.bloodlang.intellij.newfile.BloodNewFileAction

/** **New | Blood File** and the namespace it fills in. */
class BloodNewFileTest : BloodLightTestCase() {

    fun testSiblingNamespaceWins() {
        add("p/package.blood", "Package {\n    name: \"app\"\n}\n")
        add("p/a.blood", "// License\n\nnamespace app.core;\n\nfn a() {}\n")
        add("p/b.blood", "namespace app.core\n")
        add("p/c.blood", "namespace app.other\n")
        assertCreated("p", "line", "line.blood", "namespace app.core\n")
    }

    fun testPackageNameIsUsedInAnEmptyPackage() {
        add(
            "p/package.blood",
            "/// name: \"doc\"\nPackage {\n    deps: [Dep { name: \"http\" }]\n    name: \"my-app.ui\"\n}\n",
        )
        assertCreated("p", "main", "main.blood", "namespace my_app.ui\n")
    }

    fun testSubfolderKeepsTheParentNamespace() {
        add("p/package.blood", "Package { name: \"app\" }\n")
        add("p/src/main.blood", "namespace app.main\n")
        assertCreated("p/src", "deep/er/line", "line.blood", "namespace app.main\n")
        assertNotNull(myFixture.findFileInTempDir("p/src/deep/er/line.blood"))
    }

    fun testNestedPackageDoesNotInheritFromItsParent() {
        add("p/package.blood", "Package { name: \"app\" }\n")
        add("p/main.blood", "namespace app\n")
        add("p/ui/package.blood", "Package { name: \"app.ui\" }\n")
        assertCreated("p/ui", "view", "view.blood", "namespace app.ui\n")
    }

    fun testScriptsWithTheirOwnNamespacesAreNotCopied() {
        add("p/package.blood", "Package { name: \"race\" }\n")
        add("p/one.blood", "namespace one\n")
        add("p/two.blood", "namespace two\n")
        assertCreated("p", "three", "three.blood", "namespace race\n")
    }

    fun testReservedWordInThePackageNameIsEscaped() {
        add("p/package.blood", "Package { name: \"app.test\" }\n")
        assertCreated("p", "a", "a.blood", "namespace app.r#test\n")
    }

    fun testNoPackageGivesAnEmptyFile() {
        add("p/readme.txt", "")
        assertCreated("p", "a", "a.blood", "")
    }

    fun testManifestHasNoNamespace() {
        add("p/a.blood", "namespace app\n")
        assertCreated("p", "package", "package.blood", "")
    }

    fun testTypedExtensionIsNotDoubled() {
        add("p/a.blood", "namespace app\n")
        assertCreated("p", "b.blood", "b.blood", "namespace app\n")
    }

    fun testActionIsInTheNewMenu() {
        val manager = ActionManager.getInstance()
        val action = manager.getAction("Blood.NewFile")
        assertInstanceOf(action, BloodNewFileAction::class.java)
        val group = manager.getAction("NewGroup") as DefaultActionGroup
        assertTrue(group.getChildren(manager).any { it === action })
    }

    private fun add(path: String, text: String) {
        myFixture.addFileToProject(path, text)
    }

    private fun assertCreated(directory: String, name: String, expectedName: String, expectedText: String) {
        val dir = PsiManager.getInstance(project).findDirectory(myFixture.findFileInTempDir(directory)!!)!!
        val template = FileTemplateManager.getInstance(project).getInternalTemplate(BloodNewFileAction.TEMPLATE_NAME)
        val file = WriteCommandAction.runWriteCommandAction<PsiFile?>(project) {
            BloodNewFileAction().createFileFromTemplate(name, template, dir)
        }
        assertNotNull(file)
        assertEquals(expectedName, file!!.name)
        assertEquals(expectedText.trimEnd(), file.text.trimEnd())
        assertNoErrors(file)
    }
}
