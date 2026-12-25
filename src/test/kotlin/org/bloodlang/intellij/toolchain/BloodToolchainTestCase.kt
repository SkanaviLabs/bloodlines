// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import org.bloodlang.intellij.BloodLightTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Callable

/** Runs with an empty home and environment, so no test finds the Blood toolchain of the developer. */
abstract class BloodToolchainTestCase : BloodLightTestCase() {

    /** The real path: the temporary directory of macOS is behind a link. */
    protected lateinit var home: Path

    /** What the toolchain sees as the login shell's environment. */
    protected val variables: MutableMap<String, String> = mutableMapOf()

    protected val service: BloodToolchainService
        get() = BloodToolchainService.getInstance()

    override fun setUp() {
        super.setUp()
        home = FileUtil.createTempDirectory("blood-home", null).toPath().toRealPath()
        service.replaceEnvironment(BloodToolchainEnvironment(home, windows = false) { variables }, testRootDisposable)
    }

    override fun tearDown() {
        try {
            service.configuredPath = null
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** An executable that answers `--version` like Blood [version] and passes anything else to the shell code [otherwise]. */
    protected fun fakeBlood(file: Path, version: String, otherwise: String = "exit 64"): Path {
        val versionLine = "blood $version (#6a1e4800, store vintage #84dcf744)"
        return script(file, "if [ \"\$1\" = --version ]; then echo '$versionLine'; exit 0; fi\n$otherwise")
    }

    protected fun script(file: Path, body: String): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, "#!/bin/sh\n$body\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        return file
    }

    protected fun write(file: Path, text: String): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }

    /** Runs [action] off the EDT, as the toolchain requires. */
    protected fun <T> background(action: () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread(Callable { runCatching(action) })
        return PlatformTestUtil.waitForFuture(future, 30_000).getOrThrow()
    }
}
