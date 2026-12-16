import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-json: the JSON reader the helpers share. Internal (opt-in): apps do not use it.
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
    }
    // The public API is written down in api/: `checkKotlinAbi` fails on a change to it, and
    // `updateKotlinAbi` writes an intended one.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    // Part of Kotlin itself; test-only.
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
