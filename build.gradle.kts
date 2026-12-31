import groovy.json.JsonSlurper
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm") version "2.4.10"
    // The version (2.20.1) is supplied by the settings plugin in settings.gradle.kts.
    id("org.jetbrains.intellij.platform")
}

group = "com.skanavi.bloodlines"
version = "1.1.5"

/**
 * Optional path to an installed IntelliJ IDEA (2026.3+). Accepts either the
 * Gradle property `localIdePath` or the environment variable `LOCAL_IDE_PATH`.
 * When absent, the build resolves the unified `intellijIdea("2026.3.2")`
 * distribution, so a clean checkout builds with no extra configuration.
 */
val localIdePath: String? = providers.gradleProperty("localIdePath")
    .orElse(providers.environmentVariable("LOCAL_IDE_PATH"))
    .orNull
    ?.let { expandUser(it) }

fun expandUser(path: String): String =
    if (path.startsWith("~/")) System.getProperty("user.home") + path.substring(1) else path

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        if (localIdePath != null) {
            local(localIdePath)
        } else {
            intellijIdea("2026.3.2")
        }
        // The test results tree. Also a <depends> in plugin.xml.
        bundledPlugin("com.intellij.platform.testRunner")
        // The client for debug adapters. Also a <dependencies> entry in plugin.xml.
        bundledModule("intellij.platform.dap")
        bundledModule("intellij.platform.dap.protocol")
        testFramework(TestFrameworkType.Platform)
        zipSigner()
    }

    // The IDE provides the Kotlin stdlib at runtime, so the IntelliJ Platform
    // Gradle Plugin excludes it from the plugin distribution (default sandbox
    // exclusions). Declaring it explicitly keeps the compile and test
    // classpaths complete with `kotlin.stdlib.default.dependency=false`.
    implementation(kotlin("stdlib"))

    testImplementation("junit:junit:4.13.2")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    jvmToolchain(25)
}

tasks {
    // The Apache License requires its text and the NOTICE to accompany binary distributions.
    jar {
        metaInf {
            from("LICENSE", "NOTICE")
        }
    }

    test {
        useJUnit()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    // Unlike runIde, which starts a sandbox IDE, this uses the installed IDE with its own settings and projects.
    register("runInstalledIde") {
        group = "intellij platform"
        description = "Installs the plugin into the IDE at localIdePath and starts it (macOS)."
        val pluginZip = buildPlugin.flatMap { it.archiveFile }
        val pluginsDirOverride = providers.gradleProperty("idePluginsDir").orNull?.let(::expandUser)
        inputs.file(pluginZip)
        doLast {
            val ide = file(localIdePath ?: throw GradleException("Set -PlocalIdePath to the installed IDE."))
            val pluginsDir = if (pluginsDirOverride != null) {
                file(pluginsDirOverride)
            } else {
                val info = JsonSlurper().parse(ide.resolve("Contents/Resources/product-info.json")) as Map<*, *>
                File(System.getProperty("user.home"), "Library/Application Support/JetBrains/${info["dataDirectoryName"]}/plugins")
            }
            // Replacing the files of a loaded plugin breaks the running IDE.
            val launcher = ide.resolve("Contents/MacOS").path
            if (pluginsDirOverride == null &&
                ProcessHandle.allProcesses().anyMatch { it.info().command().orElse("").startsWith("$launcher/") }
            ) {
                throw GradleException("${ide.name} is running. Quit it and run this task again.")
            }
            val target = pluginsDir.resolve(rootProject.name)
            target.deleteRecursively()
            ant.withGroovyBuilder { "unzip"("src" to pluginZip.get().asFile, "dest" to pluginsDir) }
            logger.lifecycle("Installed ${rootProject.name} into $target")
            if (pluginsDirOverride == null) {
                ProcessBuilder("open", "-a", ide.path).inheritIO().start().waitFor()
            }
        }
    }
}

intellijPlatform {
    buildSearchableOptions = false

    pluginConfiguration {
        // Plugin IDs must not contain the word "intellij" (verifyPluginStructure).
        id = "com.skanavi.bloodlines"
        name = "bloodlines"
        version = project.version.toString()
        // The description in plugin.xml names the supported Blood release as @BLOOD_VERSION@.
        description = providers.fileContents(layout.projectDirectory.file("src/main/resources/META-INF/plugin.xml")).asText
            .zip(providers.gradleProperty("bloodVersion")) { xml, bloodVersion ->
                xml.substringAfter("<description><![CDATA[").substringBefore("]]></description>")
                    .replace("@BLOOD_VERSION@", bloodVersion)
            }

        ideaVersion {
            sinceBuild = "263"
            // No untilBuild: the plugin stays compatible with all 2026.3+ IDEs.
        }

        vendor {
            name = "Skanavi Labs"
        }
    }

    // Secrets come from the environment only; see marketplace/PUBLISHING.md.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginVerification {
        ides {
            if (localIdePath != null) {
                // `current()` refers to the IntelliJ Platform targeted above;
                // with localIdePath set, this is the installed IDE.
                current()
            } else {
                recommended()
            }
        }
    }
}
