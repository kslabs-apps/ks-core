import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The shared player screen and its controls for Android, Google TV, macOS and Windows
// (specs/playback-ui.md): made from KS JaiPlayer's player screen. No app's screens, storage,
// servers or names here.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.android.application) apply false // sample-host/
    alias(libs.plugins.binary.compatibility)
}

// The public API is written down in api/: `apiCheck` fails on a change to it, `apiDump` records
// an intended one.
apiValidation {
    ignoredProjects += "playback-ui-testkit"
    // The sample host exists only when this build runs by itself (settings.gradle.kts).
    if (gradle.parent == null) ignoredProjects += "sample-host"
}

group = "com.ks"

kotlin {
    jvmToolchain(17)
    explicitApi()

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    android {
        namespace = "com.ks.utility.playbackui"
        compileSdk = libs.versions.androidCompileSdk.get().toInt()
        minSdk = libs.versions.androidMinSdk.get().toInt()
        androidResources { enable = true }
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            // In the API: the engine, its state, and the composables.
            api("com.ks:playback-engine")
            api(libs.compose.runtime)
            api(libs.compose.ui)
            api(libs.kotlinx.coroutines.core)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.resources)
        }
        androidMain.dependencies {
            // Android's Back. Compose already brings this library with it.
            implementation("androidx.activity:activity-compose:1.8.2")
        }
        commonTest.dependencies {
            implementation(project(":playback-ui-testkit"))
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        val desktopTest by getting {
            dependencies {
                // Skia's native library for this machine, so tests can draw the screen.
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

// ---- Interface text: ks-utility language files → Compose resources ------------------------------
// The screen's en.json / hi.json and the shared catalogue become Compose string resources, as in
// the suite's apps. Needs Node 23.6 or later.
val langTool = layout.projectDirectory.file("../../typescript/tools/lang.mjs").asFile
val langDir = layout.projectDirectory.dir("lang")
val sharedLangDir = layout.projectDirectory.dir("../../lang/common")
val langResources = layout.buildDirectory.dir("generated/lang/composeResources")

val languageResources by tasks.registering(Exec::class) {
    description = "Converts the language files into Compose string resources."
    inputs.dir(langDir)
    inputs.dir(sharedLangDir)
    outputs.dir(langResources)
    commandLine("node", langTool.path, "compose", langDir.asFile.path, "--out", langResources.get().asFile.path)
}

val checkLanguageFiles by tasks.registering(Exec::class) {
    description = "Checks the language files with the KS-Suite language-file check."
    inputs.dir(langDir)
    inputs.dir(sharedLangDir)
    commandLine("node", langTool.path, "check", langDir.asFile.path)
}

tasks.named("check") { dependsOn(checkLanguageFiles) }

compose.resources {
    publicResClass = false
    packageOfResClass = "com.ks.utility.playbackui.resources"
    generateResClass = always
    customDirectory(
        sourceSetName = "commonMain",
        directoryProvider = languageResources.map { langResources.get() },
    )
}
