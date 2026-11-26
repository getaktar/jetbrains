import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.getaktar"
version = providers.gradleProperty("pluginVersion").get()
val pluginVersion = version.toString()

// The oldest IDE the plugin supports (2024.3) is what it compiles against. A local copy can be used instead
// with -Paktar.localPlatform=/path/to/IDE, and the Plugin Verifier can check local IDEs with
// -Paktar.verifyIdes=/path/one,/path/two (otherwise it checks the IDEs JetBrains recommends).
val localPlatform = providers.gradleProperty("aktar.localPlatform")
val verifyIdes = providers.gradleProperty("aktar.verifyIdes")

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
    intellijPlatform {
        if (localPlatform.isPresent) local(localPlatform.get()) else intellijIdeaCommunity("2024.3.6")
        pluginVerifier()
        testFramework(TestFrameworkType.Platform)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        // 2024.3 ships Kotlin 2.0's standard library.
        apiVersion.set(KotlinVersion.KOTLIN_2_0)
        languageVersion.set(KotlinVersion.KOTLIN_2_0)
        // Interface defaults stay the platform's own, so no stubs override deprecated platform methods.
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false

    pluginConfiguration {
        id = "com.getaktar.jetbrains"
        name = "Aktar: S3, R2 and B2 Uploads"
        version = pluginVersion
        val currentVersion = pluginVersion
        changeNotes = providers.fileContents(layout.projectDirectory.file("CHANGELOG.md")).asText.map { changelog ->
            val section = changelog.substringAfter("## $currentVersion", "").substringBefore("\n## ").trim()
            section.lines().filter { it.startsWith("- ") }.joinToString("", "<ul>", "</ul>") { "<li>${it.removePrefix("- ")}</li>" }
        }
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
        vendor {
            name = "Aktar"
            url = "https://getaktar.com"
        }
    }

    pluginVerification {
        ides {
            if (verifyIdes.isPresent) {
                verifyIdes.get().split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { local(file(it)) }
            } else {
                recommended()
            }
        }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}

tasks.test {
    maxHeapSize = "1g"
    // The S3 integration test starts a throwaway MinIO when the `minio` binary is installed (skipped otherwise).
    systemProperty("java.io.tmpdir", System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir"))
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
