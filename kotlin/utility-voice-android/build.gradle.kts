// Shared on-device Android voice engine (Spec 94 §§4–5):
// - On-demand RECORD_AUDIO permission controller (never prompts on launch; manual fallback preserved)
// - Android 13+ SpeechRecognizer.createOnDeviceSpeechRecognizer wrapper (zero cloud fallback)
// - Offline SAF TinyASR INT4 EN/HI pack SHA-256 stream validator (zero network calls)
// - VoiceCapturePipeline wiring com.ks:utility-voice (20ms RMS VAD, script-safe filter, normalizer, zeroizePcm)
plugins {
    alias(libs.plugins.android.library)
    // Not applied: puts Kotlin 2.4.21 on the build classpath for AGP's built-in Kotlin.
    alias(libs.plugins.kotlin.android) apply false
}

group = "com.ks"

android {
    namespace = "com.ks.utility.voice.android"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.androidMinSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { explicitApi() }

dependencies {
    api("com.ks:utility-voice")
    api(libs.kotlinx.coroutines.android)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
