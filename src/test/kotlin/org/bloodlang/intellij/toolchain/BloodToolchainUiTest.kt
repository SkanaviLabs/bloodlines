// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.options.ConfigurableEP
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JEditorPane

class BloodToolchainUiTest : BloodToolchainTestCase() {

    private val launcher: Path
        get() = home.resolve(".blood/bin/blood")

    fun testNoToolchain() {
        val error = requireFails()
        assertEquals("The Blood toolchain was not found.", error.reason)
        assertNull(error.missingVersion)
        assertTrue(error.message!!, error.message!!.contains("<a href=\"configure\">Configure</a>"))
        assertFalse(error.message!!, error.message!!.contains("Install"))
    }

    fun testBrokenConfiguredPathIsNamed() {
        fakeBlood(launcher, "0.0.22")
        service.configuredPath = "/no/<b>blood"
        val error = requireFails()
        assertEquals("The configured Blood executable does not work: /no/<b>blood", error.reason)
        assertTrue(error.message!!, error.message!!.contains("/no/&lt;b&gt;blood"))
    }

    fun testMissingPinnedVersionOffersInstall() {
        fakeBlood(launcher, "0.0.22")
        val manifest = write(home.resolve("app/package.blood"), """Package { toolchain: "0.0.21" }""")
        val error = requireFails()
        assertEquals("Blood 0.0.21 is not installed (pinned by $manifest).", error.reason)
        assertEquals("0.0.21", error.missingVersion)
        assertTrue(error.message!!, error.message!!.contains("<a href=\"install\">Install 0.0.21</a>"))

        fakeBlood(home.resolve(".blood/toolchains/v0.0.21/blood"), "0.0.21")
        Files.createDirectory(home.resolve(".blood/toolchains/v0.0.21/std-store"))
        assertEquals("0.0.22", require().version)
    }

    fun testBloodshotBringsItsCompiler() {
        val compiler = bloodshot("f3fc22cb0beab5bef698feaf274a7d472deb61af", "f3fc22cb0")
        assertEquals("without any other", BloodToolchain(compiler, "0.0.23"), require())
        fakeBlood(launcher, "0.0.22")
        assertEquals("with an older one", BloodToolchain(compiler, "0.0.23"), require())
        fakeBlood(launcher, "0.0.23")
        assertEquals("installed", launcher, require().executable)
    }

    fun testBloodshotCompilerDoesNotHideABrokenConfiguredPath() {
        bloodshot("f3fc22cb0beab5bef698feaf274a7d472deb61af", "f3fc22cb0")
        service.configuredPath = "/no/blood"
        assertEquals("The configured Blood executable does not work: /no/blood", requireFails().reason)
    }

    fun testCompilerOfAnotherBloodshotRevisionIsIgnored() {
        fakeBlood(launcher, "0.0.22")
        bloodshot("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "f3fc22cb0")
        assertEquals("0.0.23", requireFails().missingVersion)
    }

    fun testCompilerInOtherProjectsIsIgnored() {
        fakeBlood(launcher, "0.0.22")
        bloodshot("f3fc22cb0beab5bef698feaf274a7d472deb61af", "f3fc22cb0")
        Files.delete(home.resolve("app/scripts/bloodshot"))
        assertEquals("0.0.23", requireFails().missingVersion)
    }

    fun testUntrustedBloodshotCompilerIsNotRun() {
        fakeBlood(launcher, "0.0.22")
        bloodshot("f3fc22cb0beab5bef698feaf274a7d472deb61af", "f3fc22cb0")
        assertEquals("0.0.23", requireFails(trusted = false).missingVersion)
    }

    /** A checkout in `app` that pins 0.0.23, with a compiler as `bloodshot setup` installs it. */
    private fun bloodshot(revision: String, installed: String): Path {
        write(home.resolve("app/workspace.blood"), """Workspace { toolchain: "0.0.23", members: ["src"] }""")
        write(home.resolve("app/scripts/bloodshot"), "")
        write(home.resolve("app/scripts/BLOOD_SHA"), "$revision\n")
        return fakeBlood(home.resolve("app/.toolchain/blood-0.0.23-$installed/bin/blood"), "0.0.23")
    }

    fun testToolchainVariableOverridesPin() {
        fakeBlood(launcher, "0.0.22")
        write(home.resolve("app/package.blood"), """Package { toolchain: "0.0.21" }""")
        variables["BLOOD_TOOLCHAIN"] = "local"
        assertEquals("0.0.22", require().version)
        variables["BLOOD_TOOLCHAIN"] = "0.0.20"
        assertEquals("Blood 0.0.20 is not installed (set by BLOOD_TOOLCHAIN).", requireFails().reason)
    }

    /** The launcher says what is wrong with it; nothing could be installed. */
    fun testMalformedPinIsLeftToTheLauncher() {
        fakeBlood(launcher, "0.0.22")
        write(home.resolve("app/package.blood"), """Package { toolchain: "latest" }""")
        assertEquals("0.0.22", require().version)
    }

    fun testInstallRunsTheLauncher() {
        val log = home.resolve("log")
        fakeBlood(launcher, "0.0.22", "echo \"\$BLOOD_TOOLCHAIN \$BLOOD_TOOLCHAIN_AUTO \$PWD \$*\" > '$log'")
        val shown = install("0.0.21").single()
        assertEquals("Blood 0.0.21 is installed", shown.title)
        assertEquals(NotificationType.INFORMATION, shown.type)
        assertEquals("local 0 $home toolchain install 0.0.21", Files.readString(log).trim())
    }

    fun testInstallFailureShowsOutput() {
        fakeBlood(launcher, "0.0.22", "echo 'downloading <x>'; echo 'no such release' >&2; exit 1")
        val shown = install("0.0.21").single()
        assertEquals("Blood 0.0.21 was not installed", shown.title)
        assertEquals("downloading &lt;x&gt;<br>no such release", shown.content)
        assertEquals(NotificationType.ERROR, shown.type)
    }

    fun testCancelledInstallIsSilent() {
        fakeBlood(launcher, "0.0.22", "exec sleep 20")
        val indicator = EmptyProgressIndicator().apply { cancel() }
        assertEmpty(install("0.0.21", indicator))
    }

    fun testSettingsPage() {
        fakeBlood(launcher, "0.0.22")
        val other = fakeBlood(home.resolve("other/blood"), "0.0.20")
        val page = Configurable.APPLICATION_CONFIGURABLE.extensionList.map { it as ConfigurableEP<*> }
            .single { it.id == "org.bloodlang.intellij.toolchain" }
            .createConfigurable() as BloodToolchainConfigurable
        try {
            val component = page.createComponent()
            page.reset()
            val field = UIUtil.findComponentOfType(component, TextFieldWithBrowseButton::class.java)!!
            waitForText(component, "Blood 0.0.22")
            assertFalse(page.isModified)
            field.text = home.resolve("missing").toString()
            waitForText(component, "This file is not a working Blood executable.")
            field.text = other.toString()
            waitForText(component, "Blood 0.0.20")
            assertTrue(page.isModified)
            assertNull(service.configuredPath)
            page.apply()
            assertEquals(other.toString(), service.configuredPath)
        } finally {
            page.disposeUIResources()
        }
    }

    private fun waitForText(component: JComponent, text: String) {
        PlatformTestUtil.waitWithEventsDispatching(
            { "'$text' is not shown" },
            {
                UIUtil.findComponentsOfType(component, JEditorPane::class.java)
                    .any { it.document.getText(0, it.document.length).trim() == text }
            },
            15,
        )
    }

    private fun install(version: String, indicator: EmptyProgressIndicator = EmptyProgressIndicator()): List<Notification> {
        val shown = mutableListOf<Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.groupId == BloodToolchainUi.NOTIFICATION_GROUP) shown.add(notification)
                }
            },
        )
        background { BloodToolchainInstaller.run(project, BloodToolchain(launcher, "0.0.22"), version, indicator) }
        UIUtil.dispatchAllInvocationEvents()
        return shown
    }

    private fun require(trusted: Boolean = true): BloodToolchain {
        val directory = Files.createDirectories(home.resolve("app"))
        return background { BloodToolchainUi.requireToolchain(project, directory, trusted) }
    }

    private fun requireFails(trusted: Boolean = true): BloodToolchainException = try {
        throw AssertionError("Found ${require(trusted)}")
    } catch (e: BloodToolchainException) {
        e
    }
}
