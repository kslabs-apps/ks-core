// The playback engine (specs/playback-module.md), a Gradle build of its own so that an app that
// does not use it builds as before: a host adds includeBuild("ks-utility/kotlin/playback-engine")
// and depends on "com.ks:playback-engine". The FFmpeg decoder (ffmpeg/) is an internal part.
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
}

rootProject.name = "playback-engine"

include(":ffmpeg")

// The clean-room media core (Matroska SeekHeads and Cues for ChainedCues on Android).
includeBuild("../media-core")

// Only when this build is run by itself: a host that includes it gets the engine alone.
if (gradle.parent == null) {
    include(":sample-host:desktop", ":sample-host:android")
    // The file engine, for desktopTest only: real KSENC1 files for EncryptedRangeReaderTest.
    includeBuild("../file-engine")
}
