// The smallest desktop host of the playback engine, built and run by CI: it bundles libVLC with
// the engine's script and plays the file named by -Pmedia.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    application
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":"))
    // The device gate's window (Gate.kt).
    implementation(compose.desktop.currentOs)
    implementation(compose.foundation)
}

application { mainClass.set("MainKt") }

apply(from = rootProject.file("bundled-vlc.gradle.kts"))

tasks.named<JavaExec>("run") {
    // libVLC is bundled for macOS and Windows only.
    if (tasks.findByName("bundleVlc") != null) dependsOn("bundleVlc")
    systemProperty("sample.vlc", layout.buildDirectory.dir("vlc-resources").get().asFile.path)
    providers.gradleProperty("media").orNull?.let { args(it) }
}


// The macOS device gate: the real video layer in a real window, scripted (gate/macos.script).
// KS_FIXTURES: the folder made by tools/playback-fixtures.sh. Exit code 0 only when every step passed.
tasks.register<JavaExec>("runGate") {
    group = "verification"
    description = "Runs the macOS device gate (JAIPLAYER_SCRIPT, default gate/macos.script) in a real window."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("GateKt")
    // KS_REAL_VLC: a libVLC folder already on this machine (with lib/ and plugins/); else the bundled copy.
    val realVlc = providers.environmentVariable("KS_REAL_VLC").orNull
    if (realVlc == null && tasks.findByName("bundleVlc") != null) dependsOn("bundleVlc")
    workingDir = projectDir
    systemProperty("sample.vlc", realVlc ?: layout.buildDirectory.dir("vlc-resources").get().asFile.path)
    systemProperty("gate.resources", layout.buildDirectory.dir("gate-resources").get().asFile.path)
    systemProperty("gate.native", rootProject.file("native/JaiVideoLayer.m").path)
}
