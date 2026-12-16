// The Android sample host's sources, built against the engine as an included build.
plugins {
    alias(libs.plugins.android.application)
    // As an app has it: the Android plugin then compiles Kotlin with this version, not its own older one.
    alias(libs.plugins.kotlin.jvm) apply false
}

android {
    namespace = "com.ks.utility.playbackengine.sample"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    ndkVersion = libs.versions.androidNdk.get()
    defaultConfig {
        applicationId = "com.ks.utility.playbackengine.included"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = libs.versions.androidCompileSdk.get().toInt()
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug") // a sample, never published
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main") {
        manifest.srcFile("../android/src/main/AndroidManifest.xml")
        kotlin.directories.add("../android/src/main/kotlin")
    }
}

dependencies {
    implementation("com.ks:playback-engine")
    implementation("com.ks:utility")
}
