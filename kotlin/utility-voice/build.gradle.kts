import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-voice: shared bilingual (EN/HI/Hinglish) voice & text primitives (Spec 94 §3 Layer 1).
// Plain Kotlin/JVM, zero runtime dependencies beyond Kotlin stdlib: Android, TV, and desktop apps can all use it.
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
    // Public API is tracked in api/utility-voice.api (`checkKotlinAbi` / `updateKotlinAbi`).
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
