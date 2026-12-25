// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.ide.util.projectWizard.AbstractNewProjectStep
import com.intellij.ide.util.projectWizard.WizardContext
import com.intellij.ide.wizard.NewProjectWizardBaseStep
import com.intellij.ide.wizard.RootNewProjectWizardStep
import com.intellij.ide.wizard.language.BaseLanguageGeneratorNewProjectWizard
import com.intellij.ide.wizard.language.LanguageGeneratorNewProjectWizard
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.ui.dsl.builder.panel
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.newfile.BloodNamespaceSuggester
import java.nio.file.Files

class BloodNewProjectWizardTest : BloodNewProjectTestCase() {

    fun testRegisteredOncePerDialog() {
        assertEquals(1, LanguageGeneratorNewProjectWizard.EP_NAME.extensionList.count { it is BloodNewProjectWizard })
        assertEquals(1, AbstractNewProjectStep.EP_NAME.extensionList.count { it is BloodDirectoryProjectGenerator })
        // The platform wraps the generator with its own name, location and Git steps.
        val context = WizardContext(null, testRootDisposable)
        val wizard = BaseLanguageGeneratorNewProjectWizard(context, BloodNewProjectWizard())
        assertEquals("Blood", wizard.name)
        assertTrue(wizard.isEnabled())
        val step = wizard.createStep(context)
        panel { step.setupUI(this) }
    }

    fun testPackageNameFollowsTheProjectNameUntilEdited() {
        val (base, step) = step(WizardContext(null, testRootDisposable))
        base.name = "my-app"
        assertEquals("my_app", step.fields.packageName.get())
        base.name = "other"
        assertEquals("other", step.fields.packageName.get())
        step.fields.packageName.set("mine")
        base.name = "third"
        assertEquals("mine", step.fields.packageName.get())
    }

    fun testInvalidPackageNameBlocksCreationExceptForWorkspaces() {
        fakeBloodNew()
        val (base, step) = step(WizardContext(null, testRootDisposable))
        val panel = panelOf(step)
        waitForToolchain(step.fields)
        base.name = "ok"
        assertEquals(emptyList<String>(), errors(panel))
        step.fields.packageName.set("a.fn")
        assertEquals(listOf("'fn' is reserved in Blood"), errors(panel))
        step.fields.template.set(BloodProjectTemplate.WORKSPACE)
        assertEquals(emptyList<String>(), errors(panel))
    }

    fun testMissingToolchainBlocksCreationUntilOneIsChosen() {
        val (base, step) = step(WizardContext(null, testRootDisposable))
        val panel = panelOf(step)
        base.name = "p"
        assertEquals("While checking", 1, errors(panel).size)
        waitForToolchain(step.fields)
        assertEquals(listOf("Blood was not found. Choose the blood executable to create a project."), errors(panel))

        val broken = script(home.resolve("elsewhere/broken"), "exit 1")
        step.fields.check(broken)
        waitForToolchain(step.fields)
        assertTrue(errors(panel).single().contains("is not a working Blood executable"))

        val chosen = fakeBloodNew(home.resolve("elsewhere/blood"))
        step.fields.check(chosen.executable)
        waitForToolchain(step.fields)
        assertEquals(emptyList<String>(), errors(panel))
        assertNull("Saved only when the project is created", service.configuredPath)

        base.path = root.toString()
        step.setupProject(project)
        assertEquals(chosen.executable.toString(), service.configuredPath)
        assertTrue(Files.exists(root.resolve("p/main.blood")))
    }

    fun testNewProject() {
        fakeBloodNew()
        val (base, step) = step(WizardContext(null, testRootDisposable))
        panelOf(step)
        waitForToolchain(step.fields)
        base.path = root.toString()
        base.name = "my-app"
        val directory = root.resolve("my-app")
        // The platform creates these before the generator runs.
        write(directory.resolve(".idea/workspace.xml"), "<project/>")
        step.setupProject(project)
        assertTrue("On disk before the Git step runs", Files.exists(directory.resolve(".gitignore")))
        dispatch()

        val module = newModules().single()
        assertEquals("my-app", module.name)
        assertEquals(directory.resolve(".idea/my-app.iml"), module.moduleNioFile)
        val content = ModuleRootManager.getInstance(module).contentEntries.single()
        assertEquals(virtual(directory), content.file)
        assertEquals(listOf("${content.url}/.blood"), content.excludeFolderUrls)
        val main = virtual(directory.resolve("main.blood"))
        assertTrue(ProjectFileIndex.getInstance(project).isInContent(main))
        assertEquals(BloodFileType, main.fileType)
        val psiDirectory = PsiManager.getInstance(project).findDirectory(virtual(directory))!!
        assertEquals("my_app", BloodNamespaceSuggester.suggest(psiDirectory))
        assertEquals(listOf("my-app/main.blood"), openFiles())
        assertEquals(emptyList<String>(), notifications.map { it.title })
    }

    fun testNewModule() {
        fakeBloodNew()
        val (base, step) = step(WizardContext(project, testRootDisposable))
        panelOf(step)
        waitForToolchain(step.fields)
        base.path = root.toString()
        base.name = "tools"
        step.fields.template.set(BloodProjectTemplate.LIBRARY)
        step.setupProject(project)
        dispatch()
        assertEquals(root.resolve("tools/tools.iml"), newModules().single().moduleNioFile)
        assertEquals(listOf("tools/lib.blood"), openFiles())
    }

    fun testFailureIsReportedAndLeavesTheModule() {
        failingBlood("""echo '{"ok":false,"error":"x","message":"disk <full>"}'; exit 2""")
        val (base, step) = step(WizardContext(null, testRootDisposable))
        panelOf(step)
        waitForToolchain(step.fields)
        base.path = root.toString()
        base.name = "p"
        step.setupProject(project)
        dispatch()
        assertEquals("p", newModules().single().name)
        assertEquals(listOf("Blood project files were not created"), notifications.map { it.title })
        assertEquals("disk &lt;full&gt;", notifications.single().content)
        assertEquals(emptyList<String>(), openFiles())
    }

    fun testDirectoryGenerator() {
        val generator = BloodDirectoryProjectGenerator()
        val peer = generator.createPeer() as BloodDirectoryProjectGenerator.Peer
        val location = TextFieldWithBrowseButton()
        location.text = root.resolve("first").toString()
        var checks = 0
        fakeBloodNew()
        assertTrue(peer.getComponent(location) { checks++ } is DialogPanel)
        assertNotNull("While checking", peer.validate())
        waitForToolchain(peer.fields)
        assertNull(peer.validate())
        assertTrue("The dialog has to update its Create button", checks > 0)
        location.text = root.resolve("my-ws").toString()
        assertEquals("my_ws", peer.fields.packageName.get())
        location.text = root.resolve("1").toString()
        assertEquals("'1' must start with a letter or '_'", peer.validate()?.message)
        peer.fields.template.set(BloodProjectTemplate.WORKSPACE)
        assertNull(peer.validate())

        val directory = root.resolve("my-ws")
        write(directory.resolve(".gitignore"), "mine")
        val module = createModule(directory)
        val baseDirectory = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
        generator.generateProject(project, baseDirectory, peer.settings, module)
        dispatch()
        assertEquals("mine", Files.readString(directory.resolve(".gitignore")))
        assertEquals(listOf(".gitignore"), notifications.map { it.content })
        assertEquals(listOf("my-ws/app/main.blood"), openFiles())
        assertEquals(baseDirectory, ModuleRootManager.getInstance(module).contentRoots.single())
    }

    private fun step(context: WizardContext): Pair<NewProjectWizardBaseStep, BloodNewProjectWizard.Step> {
        val base = NewProjectWizardBaseStep(RootNewProjectWizardStep(context))
        return base to BloodNewProjectWizard().createStep(base) as BloodNewProjectWizard.Step
    }

    /** Registers the validators as the wizard does. */
    private fun panelOf(step: BloodNewProjectWizard.Step): DialogPanel =
        panel { step.setupUI(this) }.also { it.registerValidators(testRootDisposable) }

    private fun errors(panel: DialogPanel): List<String> = panel.validateAll().map { it.message }
}
