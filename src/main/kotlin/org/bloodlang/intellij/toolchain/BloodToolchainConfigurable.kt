// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.Alarm
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import javax.swing.JEditorPane
import javax.swing.event.DocumentEvent

/** **Settings | Languages & Frameworks | Blood**: which `blood` executable the IDE runs. */
class BloodToolchainConfigurable :
    BoundSearchableConfigurable("Blood", "org.bloodlang.intellij.toolchain", "org.bloodlang.intellij.toolchain") {

    private val service: BloodToolchainService = BloodToolchainService.getInstance()
    private lateinit var field: TextFieldWithBrowseButton
    private lateinit var status: JEditorPane
    private var lastCheck = 0

    override fun createPanel(): DialogPanel {
        val descriptor = FileChooserDescriptorFactory.singleFile()
            .withTitle("Select the Blood Executable")
            .withShowHiddenFiles(true)
        val panel = panel {
            row("Blood executable:") {
                field = textFieldWithBrowseButton(descriptor)
                    .align(AlignX.FILL)
                    .bindText({ service.configuredPath.orEmpty() }, { service.configuredPath = it })
                    .component
            }
            row("") {
                status = comment("").component
            }
        }
        (field.textField as? JBTextField)?.emptyText?.text = "Detect automatically"
        // Typing changes the path with every key; the executable is started only once it settles.
        val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, disposable!!)
        field.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                alarm.cancelAllRequests()
                alarm.addRequest(::check, CHECK_DELAY_MS, ModalityState.any())
            }
        })
        check()
        return panel
    }

    override fun disposeUIResources() {
        lastCheck++
        super.disposeUIResources()
    }

    private fun check() {
        val request = ++lastCheck
        val text = field.text
        status.text = "Checking…"
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = describe(service, text)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (request == lastCheck) {
                        status.text = StringUtil.escapeXmlEntities(result.message)
                        status.foreground = if (result.isError) NamedColorUtil.getErrorForeground() else JBUI.CurrentTheme.ContextHelp.FOREGROUND
                        result.hint?.let { (field.textField as? JBTextField)?.emptyText?.text = it }
                    }
                },
                ModalityState.any(),
            )
        }
    }

    internal class Status(val message: String, val hint: String? = null, val isError: Boolean = false)

    companion object {
        private const val CHECK_DELAY_MS = 500

        /** What the page says about [text], the content of the path field. */
        @RequiresBackgroundThread
        internal fun describe(service: BloodToolchainService, text: String): Status {
            if (text.isBlank()) {
                val detected = service.detect()
                    ?: return Status("Blood was not found. It is only needed to run code and create projects.", "Not detected")
                return Status("Blood ${detected.version}", "Detected: ${detected.executable}")
            }
            val toolchain = service.typedPath(text)?.let(service::validate)
            return if (toolchain != null) Status("Blood ${toolchain.version}") else Status("This file is not a working Blood executable.", isError = true)
        }
    }
}
