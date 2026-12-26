// The shared app lock for Android (specs/applock-android.md), a standalone Gradle build: a host adds
// includeBuild("ks-utility/kotlin/utility-applock-android") and depends on
// "com.ks:utility-applock-android" from its Android code (it brings com.ks:utility-crypto with it).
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

rootProject.name = "utility-applock-android"

includeBuild("../utility-crypto")
