import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The shared updater for Compose apps on Android, Google TV, macOS and Windows (specs/app-update.md,
// decision D67): the Settings section, the pop-up, the offline section, and the parts that reach the
// network and the system's installer. An app that only uses the offline section opens no connection.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.binary.compatibility)
}

group = "com.ks"

kotlin {
    jvmToolchain(17)
    explicitApi()

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    android {
        namespace = "com.ks.utility.appupdate.ui"
        compileSdk = libs.versions.androidCompileSdk.get().toInt()
        minSdk = libs.versions.androidMinSdk.get().toInt()
        androidResources { enable = true }
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.compose.runtime)
            api(libs.compose.ui)
            api(libs.kotlinx.coroutines.core)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.resources)
        }
        // Desktop and Android: both run ks-utility's plain Kotlin/JVM updater.
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
            dependencies { api("com.ks:utility-app-update") }
        }
        val desktopMain by getting { dependsOn(jvmSharedMain) }
        androidMain {
            dependsOn(jvmSharedMain)
            dependencies {
                // FileProvider. Compose already brings this library with it.
                implementation("androidx.core:core:1.16.0")
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(compose.desktop.currentOs)
                @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
                implementation(compose.uiTest)
            }
        }
        val androidDeviceTest by getting {
            dependencies {
                implementation(kotlin("test-junit"))
                implementation("androidx.test:runner:1.7.0")
                implementation("androidx.test.ext:junit:1.3.0")
            }
        }
    }
}

// ---- Interface text: ks-utility language files → Compose resources ------------------------------
// The module's en.json / hi.json and the shared catalogue become Compose string resources, as in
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
    packageOfResClass = "com.ks.utility.appupdate.ui.resources"
    generateResClass = always
    customDirectory(
        sourceSetName = "commonMain",
        directoryProvider = languageResources.map { langResources.get() },
    )
}
