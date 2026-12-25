// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.execution.configuration.EnvironmentVariablesTextFieldWithBrowseButton
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.RawCommandLineEditor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import org.bloodlang.intellij.BloodFileType
import javax.swing.JComponent

/** The fields that all configurations have. */
internal abstract class BloodRunEditor<C : BloodRunConfiguration<*>>(protected val project: Project) : SettingsEditor<C>() {

    private val workingDirectory = pathField(FileChooserDescriptorFactory.createSingleFolderDescriptor(), "Select Working Directory")
    private val environment = EnvironmentVariablesTextFieldWithBrowseButton(project)

    /** Adds the rows above the common ones. */
    protected abstract fun Panel.fields()

    override fun createEditor(): JComponent = panel {
        fields()
        row("Working directory:") { cell(workingDirectory).align(AlignX.FILL) }
        row("Environment variables:") { cell(environment).align(AlignX.FILL) }
    }

    override fun resetEditorFrom(configuration: C) {
        workingDirectory.text = FileUtil.toSystemDependentName(configuration.workingDirectory)
        environment.data = configuration.environment
    }

    override fun applyEditorTo(configuration: C) {
        configuration.workingDirectory = workingDirectory.text
        configuration.environment = environment.data
    }

    protected fun pathField(descriptor: FileChooserDescriptor, title: String): TextFieldWithBrowseButton =
        TextFieldWithBrowseButton().apply { addBrowseFolderListener(project, descriptor.withTitle(title)) }

    protected companion object {
        const val RELEASE_TEXT: String = "Release build"
    }
}

internal class BloodProgramEditor(project: Project) : BloodRunEditor<BloodProgramConfiguration>(project) {

    private enum class Kind(private val text: String) {
        ENTRY("Package entry"),
        SCRIPT("Script file"),
        ;

        override fun toString(): String = text
    }

    private val kind = ComboBox(Kind.entries.toTypedArray())
    private val entry = JBTextField().apply { emptyText.text = "Entry of package.blood" }
    private val script = pathField(FileChooserDescriptorFactory.createSingleFileDescriptor(BloodFileType), "Select Script")
    private val arguments = RawCommandLineEditor()
    private val release = JBCheckBox(RELEASE_TEXT)
    private lateinit var entryRow: Row
    private lateinit var scriptRow: Row

    override fun Panel.fields() {
        row("Run:") { cell(kind) }
        entryRow = row("Entry:") { cell(entry).align(AlignX.FILL) }
        scriptRow = row("Script:") { cell(script).align(AlignX.FILL) }
        row("Program arguments:") { cell(arguments).align(AlignX.FILL) }
        row("") { cell(release) }
        kind.addActionListener { showKind() }
        showKind()
    }

    private fun showKind() {
        entryRow.visible(kind.item == Kind.ENTRY)
        scriptRow.visible(kind.item == Kind.SCRIPT)
    }

    override fun resetEditorFrom(configuration: BloodProgramConfiguration) {
        super.resetEditorFrom(configuration)
        kind.item = if (configuration.runScript) Kind.SCRIPT else Kind.ENTRY
        entry.text = configuration.entry
        script.text = FileUtil.toSystemDependentName(configuration.script)
        arguments.text = configuration.programArguments
        release.isSelected = configuration.release
    }

    override fun applyEditorTo(configuration: BloodProgramConfiguration) {
        super.applyEditorTo(configuration)
        configuration.runScript = kind.item == Kind.SCRIPT
        configuration.entry = entry.text
        configuration.script = script.text
        configuration.programArguments = arguments.text
        configuration.release = release.isSelected
    }
}

internal class BloodTestEditor(project: Project) : BloodRunEditor<BloodTestConfiguration>(project) {

    private val scope = ComboBox(BloodTestScope.entries.toTypedArray())
    private val target = JBTextField().apply { emptyText.text = "src/main_tests.blood or app.parser" }
    private val testName = JBTextField().apply {
        emptyText.text = "app.greets"
        // A title may contain line breaks, which a text field would replace by spaces.
        document.putProperty("filterNewlines", false)
    }
    private val extraOptions = RawCommandLineEditor()
    private val release = JBCheckBox(RELEASE_TEXT)
    private lateinit var targetRow: Row
    private lateinit var testRow: Row

    override fun Panel.fields() {
        row("Run:") { cell(scope) }
        targetRow = row("Target:") {
            cell(target).align(AlignX.FILL)
                .comment("A file or directory, relative to the working directory, or a qualified name")
        }
        testRow = row("Test:") { cell(testName).align(AlignX.FILL).comment("Namespace and title") }
        row("Options:") {
            cell(extraOptions).align(AlignX.FILL).comment("Further options of <code>blood test</code>, such as <code>--timeout 60</code>")
        }
        row("") { cell(release) }
        scope.addActionListener { showScope() }
        showScope()
    }

    private fun showScope() {
        targetRow.visible(scope.item == BloodTestScope.TARGET)
        testRow.visible(scope.item == BloodTestScope.TEST)
    }

    override fun resetEditorFrom(configuration: BloodTestConfiguration) {
        super.resetEditorFrom(configuration)
        scope.item = configuration.scope
        target.text = configuration.target
        testName.text = configuration.testName
        extraOptions.text = configuration.extraOptions
        release.isSelected = configuration.release
    }

    override fun applyEditorTo(configuration: BloodTestConfiguration) {
        super.applyEditorTo(configuration)
        configuration.scope = scope.item
        configuration.target = target.text
        configuration.testName = testName.text
        configuration.extraOptions = extraOptions.text
        configuration.release = release.isSelected
    }
}

internal class BloodCommandEditor(project: Project) : BloodRunEditor<BloodCommandConfiguration>(project) {

    private val command = ComboBox(BloodCommandConfiguration.COMMANDS.toTypedArray()).apply { isEditable = true }
    private val arguments = RawCommandLineEditor()

    override fun Panel.fields() {
        row("Command:") { cell(command) }
        row("Arguments:") { cell(arguments).align(AlignX.FILL) }
    }

    override fun resetEditorFrom(configuration: BloodCommandConfiguration) {
        super.resetEditorFrom(configuration)
        command.selectedItem = configuration.command
        arguments.text = configuration.commandArguments
    }

    override fun applyEditorTo(configuration: BloodCommandConfiguration) {
        super.applyEditorTo(configuration)
        // The text being typed is not the selected item yet.
        configuration.command = command.editor.item?.toString().orEmpty()
        configuration.commandArguments = arguments.text
    }
}
