// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.newproject

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.module.GeneralModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import org.bloodlang.intellij.toolchain.BloodToolchain
import org.bloodlang.intellij.toolchain.BloodToolchainEnvironment
import org.bloodlang.intellij.toolchain.BloodToolchainService
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Callable
import kotlin.io.path.invariantSeparatorsPathString

/**
 * A real project, because light ones cannot get modules. Home and environment are empty, as in
 * [org.bloodlang.intellij.toolchain.BloodToolchainTestCase], so no test finds the toolchain of the developer.
 */
abstract class BloodNewProjectTestCase : HeavyPlatformTestCase() {

    /** The real path: the temporary directory of macOS is behind a link. */
    protected lateinit var home: Path
    protected lateinit var root: Path
    protected val notifications: MutableList<Notification> = mutableListOf()
    private lateinit var modulesBefore: Set<Module>

    protected val service: BloodToolchainService
        get() = BloodToolchainService.getInstance()

    override fun setUp() {
        super.setUp()
        home = createTempDir("blood-home").toPath().toRealPath()
        root = Files.createDirectories(home.resolve("projects"))
        service.replaceEnvironment(BloodToolchainEnvironment(home, windows = false) { emptyMap() }, testRootDisposable)
        modulesBefore = ModuleManager.getInstance(project).modules.toSet()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                notifications += notification
            }
        })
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

    protected fun newModules(): List<Module> = ModuleManager.getInstance(project).modules.filter { it !in modulesBefore }

    protected fun createModule(directory: Path): Module = runWriteAction {
        ModuleManager.getInstance(project).newModule(directory.resolve(".idea/test.iml"), GeneralModuleType.TYPE_ID)
    }

    /** Stands in for `blood`: logs its arguments and environment, and writes the main files of `blood new` 0.0.22. */
    protected fun fakeBloodNew(file: Path = home.resolve(".blood/bin/blood")): BloodToolchain {
        blood(
            file,
            """
            echo "${'$'}BLOOD_TOOLCHAIN_AUTO ${'$'}BLOOD_TOOLCHAIN ${'$'}*" >> "${log()}"
            dir="${'$'}2"; name=app; kind=app
            for arg in "${'$'}@"; do case "${'$'}arg" in
              --name=*) name="${'$'}{arg#--name=}";; --lib) kind=lib;; --workspace) kind=workspace;;
            esac; done
            mkdir -p "${'$'}dir"
            case ${'$'}kind in
              workspace) printf 'Workspace {\n    members: []\n}\n' > "${'$'}dir/workspace.blood";;
              lib) printf 'Package {\n    name: "%s"\n}\n' "${'$'}name" > "${'$'}dir/package.blood"
                printf 'namespace %s\n\npub fn greet() -> str {\n    "hi"\n}\n' "${'$'}name" > "${'$'}dir/lib.blood";;
              app) printf 'Package {\n    name: "%s"\n    entry: "%s.main"\n}\n' "${'$'}name" "${'$'}name" > "${'$'}dir/package.blood"
                printf 'namespace %s\n\npub fn main() {\n}\n' "${'$'}name" > "${'$'}dir/main.blood";;
            esac
            printf '.blood/\n' > "${'$'}dir/.gitignore"
            printf 'template\n' > "${'$'}dir/AGENTS.md"
            printf '{"ok":true,"name":"%s","dir":"%s","files":[]}\n' "${'$'}name" "${'$'}dir"
            """.trimIndent(),
        )
        return BloodToolchain(file, "0.0.22")
    }

    protected fun failingBlood(body: String): BloodToolchain =
        BloodToolchain(blood(home.resolve(".blood/bin/blood"), body), "0.0.22")

    private fun blood(file: Path, body: String): Path =
        script(file, "if [ \"\$1\" = --version ]; then echo 'blood 0.0.22 (#6a1e4800, store vintage #84dcf744)'; exit 0; fi\n$body")

    protected fun script(file: Path, body: String): Path {
        write(file, "#!/bin/sh\n$body\n")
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
        return PlatformTestUtil.waitForFuture(future, 60_000).getOrThrow()
    }

    /** The arguments of each `blood new` so far, after `AUTO` and `BLOOD_TOOLCHAIN`. */
    protected fun calls(): List<String> = if (Files.exists(log())) Files.readAllLines(log()) else emptyList()

    protected fun dispatch(): Unit = PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

    internal fun waitForToolchain(fields: BloodNewProjectFields) {
        PlatformTestUtil.waitWithEventsDispatching("The toolchain check did not finish", {
            fields.toolchain.get() != BloodNewProjectFields.Toolchain.Checking
        }, 20)
    }

    protected fun openFiles(): List<String> =
        FileEditorManager.getInstance(project).openFiles.map { root.relativize(it.toNioPath()).invariantSeparatorsPathString }

    protected fun virtual(file: Path): VirtualFile =
        checkNotNull(LocalFileSystem.getInstance().findFileByNioFile(file)) { "$file is not in the VFS" }

    private fun log(): Path = home.resolve("calls.log")
}
