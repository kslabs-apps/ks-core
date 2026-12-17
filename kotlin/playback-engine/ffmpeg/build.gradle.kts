// FFmpeg's AC-3 and E-AC-3 decoders for the phone and Google TV apps (specs/plan-audio-codecs.md,
// specs/licences.md). Media3's FFmpeg extension, ported to Kotlin, around FFmpeg built here from
// the pinned release by build-ffmpeg.sh. LGPL 2.1.
import com.android.build.api.artifact.SingleArtifact
import java.nio.ByteBuffer
import java.nio.ByteOrder

plugins {
    alias(libs.plugins.android.library)
}

group = "com.ks.playbackengine" // internal: hosts depend on com.ks:playback-engine only

val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val minSdkLevel = libs.versions.androidMinSdk.get().toInt()

android {
    namespace = "com.ks.utility.playbackengine.ffmpeg"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    ndkVersion = libs.versions.androidNdk.get()
    defaultConfig {
        minSdk = minSdkLevel
        consumerProguardFiles("consumer-rules.pro")
        // Real devices: 64- and 32-bit ARM. x86_64 only in debug builds, for emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DFFMPEG_DIR=" + layout.buildDirectory.dir("ffmpeg").get().asFile.path, "-DANDROID_STL=none")
            }
        }
    }
    buildTypes {
        getByName("debug") { ndk { abiFilters += "x86_64" } }
        getByName("release") { externalNativeBuild { cmake { cFlags += "-Os"; cppFlags += "-Os" } } }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = libs.versions.androidCmake.get()
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.media3.exoplayer)
}

val buildFfmpeg = tasks.register<Exec>("buildFfmpeg") {
    description = "Downloads the pinned FFmpeg release and builds its AC-3 and E-AC-3 decoders for ${abis.joinToString()}."
    val script = file("build-ffmpeg.sh")
    val out = layout.buildDirectory.dir("ffmpeg")
    val downloads = rootProject.layout.buildDirectory.dir("ffmpeg-download")
    // Everything the libraries depend on, so the build cache can hand them to the next clean build.
    inputs.file(script).withPathSensitivity(PathSensitivity.NONE)
    inputs.property("abis", abis)
    inputs.property("minSdk", minSdkLevel)
    inputs.property("ndk", libs.versions.androidNdk.get())
    inputs.property("host", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
    outputs.dir(out)
    outputs.cacheIf { true }
    executable = "bash"
    // Only values and providers here (configuration cache): no references to the script.
    val ndk = androidComponents.sdkComponents.ndkDirectory
    val fixed = listOf(minSdkLevel.toString()) + abis
    val scriptPath = script.path
    argumentProviders += CommandLineArgumentProvider {
        listOf(scriptPath, ndk.get().asFile.path, downloads.get().asFile.path, out.get().asFile.path) + fixed
    }
}
tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }.configureEach { dependsOn(buildFfmpeg) }

// issue: KU-080
/** Fails when a 64-bit library could not be loaded by a phone with 16 KB memory pages: every LOAD segment needs that alignment. */
abstract class CheckPageSize : DefaultTask() {
    @get:InputDirectory abstract val libraries: DirectoryProperty

    @TaskAction
    fun checkAlignment() {
        val files = libraries.get().asFile.walk().filter { it.name == "libffmpegJNI.so" && it.parentFile.name in setOf("arm64-v8a", "x86_64") }.toList()
        check(files.isNotEmpty()) { "No built libffmpegJNI.so to check in ${libraries.get()}" }
        for (file in files) {
            val elf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val headers = elf.getLong(32).toInt()
            val size = elf.getShort(54).toInt()
            val aligned = (0 until elf.getShort(56).toInt()).map { headers + it * size }.filter { elf.getInt(it) == 1 }.map { elf.getLong(it + 48) }
            check(aligned.isNotEmpty() && aligned.all { it >= 16384 }) { "$file is not built for 16 KB memory pages: LOAD alignment $aligned" }
        }
    }
}
// Each variant's own libraries, as they go into the app: one left by an earlier build of another variant is not looked at.
androidComponents.onVariants { variant ->
    val name = variant.name.replaceFirstChar(Char::uppercase)
    val check = tasks.register<CheckPageSize>("checkPageSize$name") {
        description = "The 64-bit decoder libraries of ${variant.name} load on phones with 16 KB memory pages."
        libraries = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
    }
    tasks.matching { it.name == "merge${name}NativeLibs" }.configureEach { finalizedBy(check) }
}
