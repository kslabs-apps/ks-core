// The shared updater's screens (specs/app-update.md), a Gradle build of its own on top of
// com.ks:utility-app-update: a host adds includeBuild("ks-utility/kotlin/utility-app-update-ui") beside
// includeBuild("ks-utility/kotlin") and depends on "com.ks:utility-app-update-ui".
pluginManagement {
    repositories {
        google()
        // Google's copy of Maven Central, asked first: when Central answers 429 (rate limit) to a CI
        // runner, Gradle fails plugin resolution on that first repository and never tries the next
        // one (only a 404 goes on), so a mirror listed after Central never helps (KU-077). A 404
        // here (a file the mirror lacks) goes on to Central.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        // The Gradle Plugin Portal last, and never for JetBrains' plugins: its plugin marker POMs
        // differ in bytes from Maven Central's, which dependency verification refuses (KU-068).
        gradlePluginPortal {
            content { excludeGroupByRegex("org\\.jetbrains(\\..*)?") }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // The same order for the build's own dependencies (KU-077).
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
    // The suite's Compose and Android versions are kept in one place, the playback engine's catalogue.
    versionCatalogs { create("libs") { from(files("../playback-engine/gradle/libs.versions.toml")) } }
}

rootProject.name = "utility-app-update-ui"

includeBuild("..")
