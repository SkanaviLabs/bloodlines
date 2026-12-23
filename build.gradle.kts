import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm") version "2.4.10"
    // The version (2.20.1) is supplied by the settings plugin in settings.gradle.kts.
    id("org.jetbrains.intellij.platform")
}

group = "org.bloodlang.intellij"
version = "0.1.0"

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
        testFramework(TestFrameworkType.Platform)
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
    test {
        useJUnit()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

intellijPlatform {
    buildSearchableOptions = false

    pluginConfiguration {
        // Plugin IDs must not contain the word "intellij" (verifyPluginStructure).
        id = "org.bloodlang.blood"
        name = "Blood Language Support"
        version = project.version.toString()

        ideaVersion {
            sinceBuild = "263"
            // No untilBuild: the plugin stays compatible with all 2026.3+ IDEs.
        }

        vendor {
            name = "Blood Language Community"
            url = "https://blood-lang.org/"
        }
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
