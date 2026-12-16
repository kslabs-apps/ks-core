import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-lang: languages and translation (specs/languages.md).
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

dependencies {
    implementation(project(":utility-json"))
    // Part of Kotlin itself; test-only.
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
