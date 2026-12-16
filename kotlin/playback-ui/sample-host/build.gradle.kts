// The smallest Android and Google TV host of the player screen, for looking at it on a device:
// it plays the file pushed to its files folder, with made-up episodes and marks. Never published.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.ks.utility.playbackui.sample"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    ndkVersion = libs.versions.androidNdk.get()
    defaultConfig {
        applicationId = "com.ks.utility.playbackui.sample"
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
}

dependencies {
    implementation(project(":"))
    // The activity the screen is shown in; Compose already brings this library with it.
    implementation("androidx.activity:activity-compose:1.8.2")
}
