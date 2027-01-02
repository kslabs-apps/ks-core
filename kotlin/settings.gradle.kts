pluginManagement {
    repositories {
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
        // The same order for the build's own dependencies (KU-077).
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

// Apps include this build with includeBuild("ks-utility/kotlin") and depend on "com.ks:utility"
// (every standard-library helper) or on the modules they use ("com.ks:utility-app-update",
// "com.ks:utility-lang", "com.ks:utility-theme"). One module per helper (specs/plan-modules.md). The root name differs
// from the :utility module's, whose coordinates apps use. "com.ks:utility-selftest" is not in that
// wrapper: only a dev or androidTest configuration takes it (specs/self-test-kotlin.md).
// "com.ks:utility-pictures" is not in it either: it needs ImageIO, which Android does not have.
rootProject.name = "ks-utility-kotlin"

include(":utility-json", ":utility-app-update", ":utility-lang", ":utility-theme", ":utility-pictures", ":utility-selftest", ":utility-sync", ":utility-voice", ":utility-journal", ":utility")
