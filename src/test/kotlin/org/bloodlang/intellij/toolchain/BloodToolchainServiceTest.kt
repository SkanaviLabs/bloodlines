// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.execution.configurations.GeneralCommandLine.ParentEnvironmentType
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class BloodToolchainServiceTest : BloodToolchainTestCase() {

    fun testVersionParsing() {
        assertEquals("0.0.21", BloodToolchainService.parseVersion("blood 0.0.21 (#6a1e4800, store vintage #84dcf744)\n"))
        assertEquals("1.2.3-dev.4", BloodToolchainService.parseVersion("blood 1.2.3-dev.4"))
        assertNull(BloodToolchainService.parseVersion("bloodhound 0.0.21"))
        assertNull(BloodToolchainService.parseVersion("ls (GNU coreutils) 9.1"))
        assertNull(BloodToolchainService.parseVersion(""))
    }

    fun testNothingInstalled() {
        assertNull(background { service.find() })
    }

    fun testFirstWorkingCandidateIsFound() {
        script(home.resolve(".blood/bin/blood"), "exit 1")
        script(home.resolve("a/blood"), "echo 'something else 1.0.0'")
        val working = fakeBlood(home.resolve("b/blood"), "0.0.22")
        fakeBlood(home.resolve("c/blood"), "0.0.20")
        variables["PATH"] = listOf("missing", "a", "b", "c").joinToString(":") { home.resolve(it).toString() }
        assertEquals(BloodToolchain(working, "0.0.22"), background { service.find() })
    }

    fun testConfiguredPathWins() {
        fakeBlood(home.resolve(".blood/bin/blood"), "0.0.22")
        val configured = fakeBlood(home.resolve("my/blood"), "0.0.20")
        service.configuredPath = " $configured "
        assertEquals(BloodToolchain(configured, "0.0.20"), background { service.find() })
        service.configuredPath = "~/my/blood"
        assertEquals(BloodToolchain(configured, "0.0.20"), background { service.find() })
        service.configuredPath = " "
        assertNull(service.configuredPath)
        assertEquals("0.0.22", background { service.find() }?.version)
    }

    fun testBrokenConfiguredPathDoesNotFallBack() {
        fakeBlood(home.resolve(".blood/bin/blood"), "0.0.22")
        val broken = listOf(
            home.resolve("missing").toString(),
            home.toString(),
            write(home.resolve("text"), "not executable").toString(),
            script(home.resolve("fails"), "echo 'blood 0.0.21'; exit 3").toString(),
            "blood",
            "\u0000",
        )
        for (path in broken) {
            service.configuredPath = path
            assertNull(path, background { service.find() })
        }
    }

    fun testVersionIsAskedOnceUntilTheFileChanges() {
        val log = home.resolve("log")
        val file = home.resolve(".blood/bin/blood")
        fun install(version: String, modified: Long) {
            script(file, "echo run >> '$log'; echo 'blood $version (#0)'")
            Files.setLastModifiedTime(file, FileTime.fromMillis(modified))
        }
        install("0.0.21", 1_000_000)
        repeat(3) { assertEquals("0.0.21", background { service.find() }?.version) }
        assertEquals(1, Files.readAllLines(log).size)
        install("0.0.22", 2_000_000)
        repeat(2) { assertEquals("0.0.22", background { service.find() }?.version) }
        assertEquals(2, Files.readAllLines(log).size)
    }

    /** `blood update` only repoints `~/.blood/default`; the link that is run stays the same. */
    fun testDefaultVersionChangesBehindLinks() {
        val root = home.resolve(".blood")
        for (version in listOf("0.0.21", "0.0.22")) {
            val file = fakeBlood(root.resolve("toolchains/v$version/blood"), version)
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000))
        }
        val launcher = root.resolve("bin/blood")
        Files.createDirectories(launcher.parent)
        Files.createSymbolicLink(launcher, Path.of("../default/blood"))
        Files.createSymbolicLink(root.resolve("default"), Path.of("toolchains/v0.0.21"))
        assertEquals(BloodToolchain(launcher, "0.0.21"), background { service.find() })

        Files.delete(root.resolve("default"))
        Files.createSymbolicLink(root.resolve("default"), Path.of("toolchains/v0.0.22"))
        assertEquals(BloodToolchain(launcher, "0.0.22"), background { service.find() })
    }

    fun testInstalledVersions() {
        val toolchain = BloodToolchain(home.resolve("elsewhere/blood"), "0.0.22")
        assertTrue(service.isVersionInstalled(toolchain, "0.0.22"))
        assertFalse(service.isVersionInstalled(toolchain, "0.0.21"))
        fakeBlood(home.resolve(".blood/toolchains/v0.0.21/blood"), "0.0.21")
        assertFalse("std-store is missing", service.isVersionInstalled(toolchain, "0.0.21"))
        Files.createDirectory(home.resolve(".blood/toolchains/v0.0.21/std-store"))
        assertTrue(service.isVersionInstalled(toolchain, "0.0.21"))
        assertFalse(service.isVersionInstalled(toolchain, "0.0.21/../v0.0.21"))
    }

    fun testCommandLine() {
        val toolchain = BloodToolchain(home.resolve("blood"), "0.0.22")
        val commandLine = BloodCommandLine.create(toolchain, home, listOf("test", "-k", "app.greets \"twice\" again"))
        assertEquals(toolchain.executable.toString(), commandLine.exePath)
        assertEquals(listOf("test", "-k", "app.greets \"twice\" again"), commandLine.parametersList.list)
        assertEquals(home, commandLine.workingDirectory)
        assertEquals("0", commandLine.environment["BLOOD_TOOLCHAIN_AUTO"])
        assertEquals(ParentEnvironmentType.CONSOLE, commandLine.parentEnvironmentType)
        assertEquals(Charsets.UTF_8, commandLine.charset)
    }

    fun testStateSurvivesReload() {
        service.configuredPath = "/opt/blood"
        val copy = BloodToolchainService()
        copy.loadState(service.state)
        assertEquals("/opt/blood", copy.configuredPath)
    }
}
