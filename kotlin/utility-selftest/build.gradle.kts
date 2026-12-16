import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-selftest: the built-in self-test helpers (specs/self-test-kotlin.md). Dev-only: never in
// com.ks:utility, never in a production build. Plain Kotlin/JVM, standard library only, java.nio at API 26.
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

// The cases of the result line, shared with the Node and Rust tests (specs/self-test.md). An input, so a
// changed case runs the tests again.
val resultLines = layout.projectDirectory.file("../../shared/selftest/result-lines.tsv")

tasks.test {
    useJUnitPlatform()
    inputs.file(resultLines).withPropertyName("resultLines").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("ks.selftest.resultLines", resultLines.asFile.absolutePath)
}
