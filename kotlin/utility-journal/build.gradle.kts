import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-journal: privacy-first local issue ledger (Spec 96 §2, D113/D114).
// Plain Kotlin/JVM, zero Android deps, zero INTERNET, zero external runtime deps beyond Kotlin stdlib
// and internal com.ks:utility-json.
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
    // Public API is tracked in api/utility-journal.api (`checkKotlinAbi` / `updateKotlinAbi`).
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    implementation(project(":utility-json"))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
