import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// What an app's tests use against its own episode and mark data, and a stand-in engine
// (com.ks:playback-ui-testkit; specs/playback-ui.md).
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

group = "com.ks"

kotlin {
    jvmToolchain(17)
    explicitApi()

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    android {
        namespace = "com.ks.utility.playbackui.testkit"
        compileSdk = libs.versions.androidCompileSdk.get().toInt()
        minSdk = libs.versions.androidMinSdk.get().toInt()
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
