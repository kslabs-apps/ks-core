import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

// com.ks:utility-crypto (specs/encryption-standard.md): the OS secure stores, the device key, key wrapping,
// key derivation, the small sealed form, the desktop lock and the sealed record database. Plain Kotlin/JVM:
// no Android SDK, no archive library. RecordDatabase uses the JDK's java.sql only; the app that uses it
// brings the SQLite driver, so no other host gets one.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

// The coordinates a host app's included build resolves.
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
    // `updateKotlinAbi` writes an intended one. Kotlin's own check and no plugin, so an app that takes
    // this module through the app lock has nothing new to verify.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

dependencies {
    // In the API: key derivation and the lock are suspend functions.
    api(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.sqlite.jdbc)
}

tasks.test {
    useJUnitPlatform()
    // Every test file goes into one folder of its own in the system's temp folder.
    val testTmp = File(System.getProperty("java.io.tmpdir"), "aiDevTest/utility-crypto")
    doFirst {
        testTmp.deleteRecursively()
        testTmp.mkdirs()
    }
    doLast { testTmp.deleteRecursively() }
    systemProperty("java.io.tmpdir", testTmp.absolutePath)
    // The real-store test is opted in by hand: a cached result must not answer for it.
    inputs.property("realStore", providers.environmentVariable("KS_REAL_SECRET_STORE").orElse(""))
}
