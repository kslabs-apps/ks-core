// The shared player screen (specs/playback-ui.md), a Gradle build of its own on top of the
// playback engine: a host adds includeBuild("ks-utility/kotlin/playback-ui") beside the engine's
// and depends on "com.ks:playback-ui"; its tests also take "com.ks:playback-ui-testkit".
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
    // The engine's versions: the screen is built with exactly what the engine is.
    versionCatalogs { create("libs") { from(files("../playback-engine/gradle/libs.versions.toml")) } }
}

rootProject.name = "playback-ui"

includeBuild("../playback-engine")
include(":testkit")
// Only when this build is run by itself: a host that includes it gets the screen alone.
if (gradle.parent == null) include(":sample-host")
project(":testkit").name = "playback-ui-testkit"
