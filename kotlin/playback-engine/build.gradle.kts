import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The playback module (specs/playback-module.md): the player interface and its engines (libVLC on
// desktop, Media3 on Android), the audio fallback, effects and presets, colour and HDR handling,
// the macOS video layer and the video surface. The JaiPlayer app depends on it, and another app can
// too. No screens, navigation, settings storage or plugins here.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.android.library) apply false // ffmpeg/
    alias(libs.plugins.android.application) apply false // sample-host/
    alias(libs.plugins.kotlin.jvm) apply false // sample-host/
    alias(libs.plugins.binary.compatibility)
}

// The public API is written down in api/: `./gradlew apiCheck` fails on a change to it, and
// `./gradlew apiDump` records an intended one (specs/playback-contract.md).
apiValidation {
    ignoredProjects += "ffmpeg"
    // The sample hosts exist only when this build runs by itself (settings.gradle.kts).
    if (gradle.parent == null) ignoredProjects += listOf("desktop", "android")
}

// The coordinates a host app's included build resolves: com.ks:playback-engine.
group = "com.ks"

kotlin {
    jvmToolchain(17)

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    android {
        namespace = "com.ks.utility.playbackengine"
        compileSdk = libs.versions.androidCompileSdk.get().toInt()
        minSdk = libs.versions.androidMinSdk.get().toInt()
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            // In the API: the state is a StateFlow and the video surface is a composable.
            api(libs.kotlinx.coroutines.core)
            api(libs.compose.runtime)
            api(libs.compose.ui)
            implementation(libs.compose.foundation)
        }
        // JVM code shared by desktop and Android: pinned TLS and stream checks.
        val jvmSharedMain by creating { dependsOn(commonMain.get()) }
        androidMain.get().dependsOn(jvmSharedMain)
        val desktopMain by getting {
            dependsOn(jvmSharedMain)
            dependencies {
                api(libs.jna) // NativeVideoOutput takes a libVLC player pointer.
                implementation(libs.kotlinx.coroutines.swing)
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                // Skia's native library for this machine, so tests can draw video frames (VideoColourTest).
                implementation(compose.desktop.currentOs)
                // Real KSENC1 files and device keys (EncryptedRangeReaderTest); tests only, and only
                // when this build runs by itself (settings.gradle.kts includes the file engine then).
                if (gradle.parent == null) implementation("com.ks:file-engine")
            }
        }
        androidMain.dependencies {
            // In the API: ExoPlayerEngine.player, for a host's media session.
            api(libs.media3.exoplayer)
            implementation(libs.compose.material3)
            // HLS streams: ExoPlayer picks it up for .m3u8 links.
            implementation(libs.media3.exoplayer.hls)
            // Matroska SeekHeads and Cues (ChainedCues), from the clean-room media core.
            implementation("com.ks:media-core")
            implementation(libs.media3.ui.compose)
            implementation(libs.kotlinx.coroutines.android)
            // AC-3 and E-AC-3 when the device has no working decoder (specs/plan-audio-codecs.md).
            implementation(project(":ffmpeg"))
        }
    }
}

// The libVLC integration tests play the file named by JAIPLAYER_TEST_MEDIA, when set.
tasks.withType<Test>().configureEach {
    listOf("JAIPLAYER_TEST_MEDIA", "JAIPLAYER_TEST_HLS", "JAIPLAYER_TEST_CHAPTERS", "JAIPLAYER_VLC_LOG").forEach { name ->
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
}
