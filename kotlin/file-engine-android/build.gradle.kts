// The file engine's Android PDF renderer (specs/file-engine.md, "PDF"): AndroidPdfRenderer, the
// com.ks.utility.file.pdf.PdfRenderer of Android, on the OS's own android.graphics.pdf.PdfRenderer
// (API 21+, our minSdk 26). No PDF library, no other dependency than com.ks:file-engine.
// An Android library with AGP's built-in Kotlin, like playback-engine's ffmpeg/ module.
plugins {
    alias(libs.plugins.android.library)
    // Not applied: it only puts Kotlin 2.4.21 on the build classpath for AGP's built-in Kotlin,
    // which can then read file-engine's classes.
    alias(libs.plugins.kotlin.android) apply false
}

group = "com.ks"

android {
    namespace = "com.ks.utility.file.pdf.android"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.androidMinSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api("com.ks:file-engine")
}
