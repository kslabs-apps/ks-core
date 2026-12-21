import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-app-update: the updater (specs/app-update.md).
// Plain Kotlin/JVM: no Android SDK, so Android, TV and desktop apps can all use it.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "com.ks"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("com.ks.utility.json.KsUtilityInternal")
    }
    // The public API is written down in api/: `checkKotlinAbi` fails on a change to it, and
    // `updateKotlinAbi` writes an intended one.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

// The swap script is one file for Kotlin and Rust (shared/app-update/mac-swap.sh, KU-062), and so is
// the Windows update script (windows-relaunch.ps1).
tasks.processResources {
    from("../../shared/app-update") {
        include("mac-swap.sh", "windows-relaunch.ps1")
        into("com/ks/utility/appupdate")
    }
}

dependencies {
    implementation(project(":utility-json"))
    // Part of Kotlin itself; test-only.
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // The cases and numbers every language's updater is tested against (D67).
    inputs.files("../../shared/update-timing.json", "../../shared/app-update/manifest-cases.json")
}
