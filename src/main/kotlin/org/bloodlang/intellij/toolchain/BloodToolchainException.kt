// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.execution.ExecutionException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import javax.swing.event.HyperlinkEvent
import javax.swing.event.HyperlinkListener

/**
 * Blood cannot run, and the user can fix it. The run error notification of the platform shows the message
 * as HTML and sends clicks on its links here. Other callers show [reason] and call [configure] or [install].
 *
 * @property reason plain text without the links
 * @property missingVersion the pinned version that [install] would download, if that is the problem
 */
class BloodToolchainException internal constructor(
    private val project: Project,
    val reason: String,
    private val toolchain: BloodToolchain? = null,
    val missingVersion: String? = null,
) : ExecutionException(html(reason, missingVersion)), HyperlinkListener {

    fun configure() {
        BloodToolchainUi.openSettings(project)
    }

    /** Starts the download in the background. Call it only when the user asked for it. */
    fun install() {
        BloodToolchainInstaller.install(project, toolchain ?: return, missingVersion ?: return)
    }

    override fun hyperlinkUpdate(event: HyperlinkEvent) {
        if (event.eventType != HyperlinkEvent.EventType.ACTIVATED) return
        when (event.description) {
            CONFIGURE -> configure()
            INSTALL -> install()
        }
    }

    companion object {
        internal const val CONFIGURE = "configure"
        internal const val INSTALL = "install"

        private fun html(reason: String, missingVersion: String?): String {
            val html = HtmlBuilder().append(reason).br()
            if (missingVersion != null) html.append(HtmlChunk.link(INSTALL, "Install $missingVersion")).nbsp(2)
            return html.append(HtmlChunk.link(CONFIGURE, "Configure")).toString()
        }
    }
}
