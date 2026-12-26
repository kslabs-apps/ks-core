// The shared app lock for Android (specs/applock-android.md): PIN and pattern pads, key derivation and
// the stored verifier, the wait after wrong tries, the biometric prompt with its Keystore key, and
// window protection. No app's names, texts, storage or screens here. An Android library with AGP's
// built-in Kotlin, like file-engine-android.
plugins {
    alias(libs.plugins.android.library)
    // Not applied: it only puts Kotlin 2.4.21 on the build classpath for AGP's built-in Kotlin.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose)
}

group = "com.ks"

android {
    namespace = "com.ks.utility.applock"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.androidMinSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { explicitApi() }

dependencies {
    // Kdf, SecretVerifier, Secrets and wipe(), in the same package as before.
    api("com.ks:utility-crypto")
    // In the API: the composables, the suspend functions, and the FragmentActivity the prompt needs.
    api(libs.compose.ui)
    api(libs.kotlinx.coroutines.android)
    api(libs.androidx.biometric)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.kotlin.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
