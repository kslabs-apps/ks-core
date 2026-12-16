import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// media-core (specs/plan-media-engine.md): byte sources, EBML and ISO BMFF readers, and the probe
// for Matroska/WebM and MP4/MOV/M4A. Plain Kotlin/JVM, Kotlin standard library only (no Android
// SDK, no coroutines, no third-party code), so servers, desktop and Android all take the same jar.
// Clean room: every source file cites the free specification it implements (SOURCES.md).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.binary.compatibility)
}

// The public API is written down in api/media-core.api: `./gradlew apiCheck` fails on a change
// to it, and `./gradlew apiDump` records an intended one.
tasks.matching { it.name == "apiCheck" }.configureEach {
    mustRunAfter(tasks.matching { it.name == "apiDump" })
}

// The coordinates a host's included build resolves: com.ks:media-core.
group = "com.ks"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
