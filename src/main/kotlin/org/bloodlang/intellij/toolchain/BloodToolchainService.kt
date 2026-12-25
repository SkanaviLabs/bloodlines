// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.toolchain

import com.intellij.execution.ExecutionException
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

/** Finds the `blood` launcher. Nothing runs until a feature that needs the compiler asks for it. */
@Service(Service.Level.APP)
@State(name = "BloodToolchain", storages = [Storage("blood.xml", roamingType = RoamingType.DISABLED)])
class BloodToolchainService : PersistentStateComponent<BloodToolchainService.Settings> {

    class Settings {
        var executable: String? = null
    }

    @Volatile
    private var settings = Settings()

    @Volatile
    internal var environment: BloodToolchainEnvironment = BloodToolchainEnvironment.ofMachine()
        private set

    private val cache = ConcurrentHashMap<Path, CacheEntry>()

    /** `null` or blank means that the launcher is detected automatically. */
    var configuredPath: String?
        get() = settings.executable
        set(value) {
            settings = Settings().apply { executable = value?.trim()?.ifEmpty { null } }
        }

    override fun getState(): Settings = settings

    override fun loadState(state: Settings) {
        settings = state
    }

    /**
     * The configured launcher, or else the first detected one that works. A configured path that is broken
     * yields `null`: silently running another compiler would hide the mistake.
     */
    @RequiresBackgroundThread
    fun find(): BloodToolchain? {
        val configured = configuredPath
        return if (configured.isNullOrBlank()) detect() else typedPath(configured)?.let(::cached)
    }

    /** What [find] returns when no path is configured. */
    @RequiresBackgroundThread
    internal fun detect(): BloodToolchain? {
        val environment = environment
        return BloodToolchainLocator.candidates(environment.variables, environment.home, environment.windows)
            .firstNotNullOfOrNull(::cached)
    }

    /** The launcher at [path] if it works. */
    @RequiresBackgroundThread
    internal fun at(path: Path): BloodToolchain? = cached(path)

    /** Runs `--version`, whatever is cached. */
    @RequiresBackgroundThread
    fun validate(path: Path): BloodToolchain? {
        if (!path.isAbsolute || !Files.isRegularFile(path) || !Files.isExecutable(path)) return null
        // The launcher obeys the pin of the directory it runs in; `local` asks for the version of this very file.
        val commandLine = BloodCommandLine.create(path, path.parent, listOf("--version"))
            .withEnvironment("BLOOD_TOOLCHAIN", "local")
        val output = try {
            CapturingProcessHandler(commandLine).runProcess(VERSION_TIMEOUT_MS)
        } catch (_: ExecutionException) {
            return null
        }
        if (output.isTimeout || output.exitCode != 0) return null
        return parseVersion(output.stdout)?.let { BloodToolchain(path, it) }
    }

    /** Whether the launcher can switch to [version] without a download. */
    fun isVersionInstalled(toolchain: BloodToolchain, version: String): Boolean {
        if (toolchain.version == version) return true
        if (!isVersion(version)) return false
        // The launcher looks only here: it ignores BLOOD_HOME, and a version without its `std-store`.
        val root = environment.home.resolve(".blood/toolchains/v$version")
        return Files.isRegularFile(root.resolve(BloodToolchainLocator.executableName(environment.windows))) &&
            Files.isDirectory(root.resolve("std-store"))
    }

    /** [text] as typed by the user, with a leading `~` expanded. */
    internal fun typedPath(text: String): Path? {
        val path = text.trim()
        return try {
            if (path == "~" || path.startsWith("~/")) environment.home.resolve(path.drop(2)) else Path.of(path)
        } catch (_: InvalidPathException) {
            null
        }
    }

    /** Replaces the machine's home and environment, so that tests never see the developer's own toolchain. */
    @TestOnly
    fun replaceEnvironment(replacement: BloodToolchainEnvironment, parent: Disposable) {
        val previous = environment
        environment = replacement
        cache.clear()
        Disposer.register(parent) {
            environment = previous
            cache.clear()
        }
    }

    /**
     * `~/.blood/bin/blood` is a chain of links that stays the same when `blood update` points it at
     * another version, so an entry holds for the file at the end of the chain. Failures are not kept.
     */
    private fun cached(path: Path): BloodToolchain? {
        val target: Path
        val modified: FileTime
        try {
            target = path.toRealPath()
            modified = Files.getLastModifiedTime(target)
        } catch (_: IOException) {
            return null
        }
        cache[path]?.let { if (it.target == target && it.modified == modified) return it.toolchain }
        val toolchain = validate(path)
        if (toolchain == null) cache.remove(path) else cache[path] = CacheEntry(target, modified, toolchain)
        return toolchain
    }

    private class CacheEntry(val target: Path, val modified: FileTime, val toolchain: BloodToolchain)

    companion object {
        /** Long enough for the first start of a new binary, which macOS checks for malware. */
        private const val VERSION_TIMEOUT_MS = 10_000

        private val VERSION_OUTPUT = Regex("""^blood (\d+\.\d+\.\d+[-+.\w]*)""")
        private val VERSION = Regex("""\d+\.\d+\.\d+""")

        fun getInstance(): BloodToolchainService = service()

        /** `blood 0.0.21 (#6a1e4800, store vintage #84dcf744)` gives `0.0.21`. */
        internal fun parseVersion(output: String): String? = VERSION_OUTPUT.find(output.trimStart())?.groupValues?.get(1)

        /** Whether [text] is a version as pins and `blood toolchain install` accept it. */
        internal fun isVersion(text: String): Boolean = VERSION.matches(text)
    }
}
