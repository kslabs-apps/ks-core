import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.process.CommandLineArgumentProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// The archive engine (specs/archive-engine.md): format detection, inspection, extraction, creation,
// security guards, smart extraction planning, and the official RARLAB UnRAR JNI bridge.
// Plain Kotlin/JVM (no Android SDK, no Compose).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.binary.compatibility)
}

// The public API is written down in api/archive-engine.api: `./gradlew apiCheck` fails on a
// change to it, and `./gradlew apiDump` records an intended one.
tasks.matching { it.name == "apiCheck" }.configureEach {
    mustRunAfter(tasks.matching { it.name == "apiDump" })
}

// The coordinates a host app's included build resolves: com.ks:archive-engine.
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
    api(libs.kotlinx.coroutines.core)
    implementation(libs.commons.compress)
    implementation(libs.xz)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

// ---- AST-040: a variant without the native UnRAR backend --------------------------------------
// com.ks:archive-engine itself is unchanged (every format, the UnRAR library in its jar, as
// ZipExtractor takes it). A consumer that needs only ZIP, 7z and TAR asks for the capability
// archive-engine-no-unrar of group com.ks instead (specs/archive-engine.md, "Without RAR")
// and gets the same classes in a jar with no natives/ folder, built without compileUnrarNative;
// RAR then answers ArchiveError.NativeLibraryUnavailable (capabilities() says it cannot extract
// RAR). Never take both in one app: the classes would be on the classpath twice.
val noUnrarCapability = "$group:archive-engine-no-unrar"
val noUnrarJar = tasks.register<Jar>("noUnrarJar") {
    group = "build"
    description = "The archive engine's classes without the native UnRAR library ($noUnrarCapability)."
    archiveClassifier.set("no-unrar")
    from(sourceSets.main.map { it.output.classesDirs })
}

fun AttributeContainer.jvmLibrary(usage: String) {
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(usage))
    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
}

configurations.create("noUnrarApiElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    extendsFrom(configurations.api.get())
    attributes { jvmLibrary(Usage.JAVA_API) }
    outgoing {
        capability(noUnrarCapability + ":" + project.version)
        artifact(noUnrarJar)
    }
}
configurations.create("noUnrarRuntimeElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    extendsFrom(configurations.api.get(), configurations.implementation.get(), configurations.runtimeOnly.get())
    attributes { jvmLibrary(Usage.JAVA_RUNTIME) }
    outgoing {
        capability(noUnrarCapability + ":" + project.version)
        artifact(noUnrarJar)
    }
}

// A ZIP-only consumer of that variant, resolved the way an app would: its files are what such an
// app packages (NoUnrarVariantTest checks them).
val noUnrarConsumer = configurations.create("noUnrarConsumer") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes { jvmLibrary(Usage.JAVA_RUNTIME) }
}
dependencies {
    add(noUnrarConsumer.name, project(":")) {
        capabilities { requireCapability(noUnrarCapability) }
    }
}

tasks.test {
    useJUnitPlatform()
    // The resource-name test (KU-046) looks inside the built jar, the file an app really packages.
    dependsOn(tasks.jar)
    systemProperty("ks.archiveEngine.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    // The no-UnRAR variant as a consumer resolves it (AST-040).
    val noUnrarFiles = noUnrarConsumer.incoming.files
    inputs.files(noUnrarFiles).withPropertyName("noUnrarFiles")
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Dks.archiveEngine.noUnrarClasspath=" + noUnrarFiles.files.joinToString(File.pathSeparator) { it.absolutePath })
    }
}

@CacheableTask
abstract class CompileUnrarNativeTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val unrarSourceDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val jniSourceDir: DirectoryProperty

    @get:Input
    abstract val hostPlatform: Property<String>

    @get:Input
    abstract val jdkHomePath: Property<String>

    @get:Input
    @get:Optional
    abstract val nativeCacheDir: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    companion object {
        private val COMMON_UNRAR_SOURCES = listOf(
            "archive.cpp",
            "arcread.cpp",
            "blake2s.cpp",
            "cmddata.cpp",
            "consio.cpp",
            "crc.cpp",
            "crypt.cpp",
            "dll.cpp",
            "encname.cpp",
            "errhnd.cpp",
            "extinfo.cpp",
            "extract.cpp",
            "filcreat.cpp",
            "file.cpp",
            "filefn.cpp",
            "filestr.cpp",
            "find.cpp",
            "getbits.cpp",
            "global.cpp",
            "hash.cpp",
            "headers.cpp",
            "largepage.cpp",
            "match.cpp",
            "options.cpp",
            "pathfn.cpp",
            "qopen.cpp",
            "rarvm.cpp",
            "rawread.cpp",
            "rdwrfn.cpp",
            "resource.cpp",
            "rijndael.cpp",
            "scantree.cpp",
            "secpassword.cpp",
            "sha1.cpp",
            "sha256.cpp",
            "smallfn.cpp",
            "strfn.cpp",
            "strlist.cpp",
            "system.cpp",
            "threadpool.cpp",
            "timefn.cpp",
            "ui.cpp",
            "unicode.cpp",
            "unpack.cpp",
            "volume.cpp",
        )

        private val WINDOWS_EXTRA_SOURCES = listOf(
            "isnt.cpp",
            "motw.cpp",
        )

        fun detectHostPlatform(): String {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            val normArch = when (arch) {
                "aarch64", "arm64" -> "arm64"
                "amd64", "x86_64", "x64" -> "x64"
                else -> arch.ifBlank { "unknown" }
            }
            return when {
                os.contains("mac") || os.contains("darwin") -> "macos-$normArch"
                os.contains("win") -> "windows-$normArch"
                os.contains("linux") -> "linux-$normArch"
                else -> "unsupported-$normArch"
            }
        }
    }

    @TaskAction
    fun compile() {
        val platform = hostPlatform.get()
        val libName = when {
            platform.startsWith("macos-") -> "libks_unrar.dylib"
            platform.startsWith("windows-") -> "ks_unrar.dll"
            platform.startsWith("linux-") -> "libks_unrar.so"
            else -> {
                logger.lifecycle("Skipping UnRAR native build on unsupported host platform: $platform")
                return
            }
        }
        // Suite rule: macOS builds are Apple Silicon (arm64) only.
        if (platform.startsWith("macos-") && platform != "macos-arm64") {
            logger.lifecycle("Skipping UnRAR native build on $platform (Apple Silicon arm64 only).")
            return
        }

        val unrarDir = unrarSourceDir.get().asFile
        val jniDir = jniSourceDir.get().asFile
        val jniSrc = File(jniDir, "ks_unrar_jni.cpp")
        check(jniSrc.isFile) { "Missing JNI source: ${jniSrc.absolutePath}" }

        // The library is shipped as "<libName>.bin" (KU-046): Compose Desktop's macOS packaging re-signs every
        // *.dylib/*.jnilib inside app jars, which changes the bytes and breaks the checksum. The compilers write
        // under the real name in a scratch folder; only the ".bin" copy and its sidecar reach the jar.
        val targetDir = File(outputDir.get().asFile, "natives/$platform")
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        val shippedName = "$libName.bin"
        val targetLib = File(targetDir, shippedName)
        val targetSha = File(targetDir, "$shippedName.sha256")
        val stageDir = File(temporaryDir, "stage").apply { deleteRecursively(); mkdirs() }
        val builtLib = File(stageDir, libName)

        val sourcesFingerprint = computeSourcesFingerprint(platform, unrarDir, jniDir)
        val cacheRoot = nativeCacheDir.orNull?.takeIf { it.isNotBlank() }?.let { File(it) }
        val cacheEntryDir = cacheRoot?.let { File(it, "$platform-${sourcesFingerprint.take(16)}") }
        val cachedLib = cacheEntryDir?.let { File(it, libName) }
        val cachedSha = cacheEntryDir?.let { File(it, "$libName.sha256") }

        if (cachedLib != null && cachedSha != null && cachedLib.isFile && cachedSha.isFile) {
            val expected = cachedSha.readText().trim().lowercase()
            val actual = sha256Hex(cachedLib.readBytes())
            if (expected.isNotEmpty() && expected == actual) {
                Files.copy(cachedLib.toPath(), targetLib.toPath(), StandardCopyOption.REPLACE_EXISTING)
                targetSha.writeText("$actual\n")
                logger.lifecycle("Restored cached UnRAR native library for $platform from ${cachedLib.absolutePath}")
                return
            }
        }

        val jdkHome = File(jdkHomePath.get())
        val includeDir = File(jdkHome, "include")
        check(includeDir.isDirectory) { "JDK include directory not found at ${includeDir.absolutePath}" }

        val isWindows = platform.startsWith("windows-")
        val unrarFiles = (COMMON_UNRAR_SOURCES + if (isWindows) WINDOWS_EXTRA_SOURCES else emptyList())
            .map { File(unrarDir, it) }
        unrarFiles.forEach { check(it.isFile) { "Missing UnRAR source: ${it.absolutePath}" } }
        val allSources = unrarFiles + jniSrc

        when {
            platform == "macos-arm64" -> compileMacOsArm64(unrarDir, includeDir, allSources, builtLib)
            platform.startsWith("linux-") -> compileLinux(unrarDir, includeDir, allSources, builtLib)
            platform.startsWith("windows-") -> compileWindows(unrarDir, includeDir, allSources, builtLib)
            else -> error("Unsupported native build target: $platform")
        }

        Files.copy(builtLib.toPath(), targetLib.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val libSha = sha256Hex(targetLib.readBytes())
        targetSha.writeText("$libSha\n")
        logger.lifecycle("Built UnRAR native library for $platform: ${targetLib.length()} bytes (sha256=${libSha.take(16)})")

        if (cacheEntryDir != null && cachedLib != null && cachedSha != null) {
            cacheEntryDir.mkdirs()
            Files.copy(builtLib.toPath(), cachedLib.toPath(), StandardCopyOption.REPLACE_EXISTING)
            cachedSha.writeText("$libSha\n")
        }
    }

    private fun compileMacOsArm64(unrarDir: File, jdkInclude: File, sources: List<File>, outLib: File) {
        val darwinInclude = File(jdkInclude, "darwin")
        val args = mutableListOf(
            "clang++",
            "-std=c++17",
            "-O2",
            "-shared",
            "-fPIC",
            "-fvisibility=hidden",
            "-arch", "arm64",
            "-mmacosx-version-min=11.0",
            "-DRARDLL",
            "-DSILENT",
            "-D_FILE_OFFSET_BITS=64",
            "-D_LARGEFILE_SOURCE",
            "-DRAR_SMP",
            "-Wno-logical-op-parentheses",
            "-Wno-switch",
            "-Wno-dangling-else",
            "-Wno-deprecated-declarations",
            "-Wno-nontrivial-memcall",
            "-I${unrarDir.absolutePath}",
            "-I${jdkInclude.absolutePath}",
            "-I${darwinInclude.absolutePath}",
            "-Wl,-install_name,@rpath/${outLib.name}",
            "-pthread",
            "-o", outLib.absolutePath,
        )
        args.addAll(sources.map { it.absolutePath })
        runCommand(args, "Compile macos-arm64 libks_unrar.dylib")
        runCatching { runCommand(listOf("strip", "-x", outLib.absolutePath), "Strip macos-arm64 dylib") }
    }

    private fun compileLinux(unrarDir: File, jdkInclude: File, sources: List<File>, outLib: File) {
        val linuxInclude = File(jdkInclude, "linux")
        val compiler = listOf("g++", "clang++").firstOrNull { isToolOnPath(it) }
            ?: error("Neither g++ nor clang++ found on PATH to build libks_unrar.so")
        val args = mutableListOf(
            compiler,
            "-std=c++17",
            "-O2",
            "-shared",
            "-fPIC",
            "-fvisibility=hidden",
            "-DRARDLL",
            "-DSILENT",
            "-D_FILE_OFFSET_BITS=64",
            "-D_LARGEFILE_SOURCE",
            "-DRAR_SMP",
            "-Wno-switch",
            "-Wno-dangling-else",
            "-Wno-deprecated-declarations",
            "-I${unrarDir.absolutePath}",
            "-I${jdkInclude.absolutePath}",
            "-I${linuxInclude.absolutePath}",
            "-pthread",
            "-o", outLib.absolutePath,
        )
        args.addAll(sources.map { it.absolutePath })
        runCommand(args, "Compile Linux libks_unrar.so")
        runCatching { runCommand(listOf("strip", "--strip-unneeded", outLib.absolutePath), "Strip Linux so") }
    }

    private fun compileWindows(unrarDir: File, jdkInclude: File, sources: List<File>, outLib: File) {
        val winInclude = File(jdkInclude, "win32")
        val vcvars = findVsVcvars64()
        if (vcvars != null) {
            compileWindowsMsvc(vcvars, unrarDir, jdkInclude, winInclude, sources, outLib)
            return
        }
        val fallback = listOf("clang++", "g++").firstOrNull { isToolOnPath(it) }
            ?: error("Neither MSVC (vswhere/vcvars64.bat) nor clang++/g++ found to build ks_unrar.dll")
        logger.lifecycle("MSVC not found; falling back to $fallback for ks_unrar.dll")
        val args = mutableListOf(
            fallback,
            "-std=c++17",
            "-O2",
            "-shared",
            "-DRARDLL",
            "-DSILENT",
            "-DUNICODE",
            "-D_UNICODE",
            "-DRAR_SMP",
            "-static",
            "-static-libgcc",
            "-static-libstdc++",
            "-Wno-switch",
            "-Wno-dangling-else",
            "-Wno-deprecated-declarations",
            "-I${unrarDir.absolutePath}",
            "-I${jdkInclude.absolutePath}",
            "-I${winInclude.absolutePath}",
            "-o", outLib.absolutePath,
        )
        args.addAll(sources.map { it.absolutePath })
        args.addAll(
            listOf(
                "-lshlwapi",
                "-lpowrprof",
                "-lpsapi",
                "-lbcrypt",
                "-lole32",
                "-loleaut32",
                "-lshell32",
                "-ladvapi32",
                "-luser32",
            ),
        )
        runCommand(args, "Compile Windows ks_unrar.dll ($fallback)")
    }

    private fun compileWindowsMsvc(
        vcvars64: File,
        unrarDir: File,
        jdkInclude: File,
        winInclude: File,
        sources: List<File>,
        outLib: File,
    ) {
        val objDir = File(temporaryDir, "msvc-obj").apply {
            deleteRecursively()
            mkdirs()
        }
        val rspFile = File(temporaryDir, "msvc-compile.rsp")
        val rspLines = mutableListOf(
            "/nologo",
            "/O2",
            "/MT",
            "/LD",
            "/EHsc",
            "/std:c++17",
            "/MP",
            "/W0",
            "/DRARDLL",
            "/DSILENT",
            "/DUNICODE",
            "/D_UNICODE",
            "/DRAR_SMP",
            "/I\"${unrarDir.absolutePath}\"",
            "/I\"${jdkInclude.absolutePath}\"",
            "/I\"${winInclude.absolutePath}\"",
            "/Fo\"${objDir.absolutePath}\\\\\"",
            "/Fe\"${outLib.absolutePath}\"",
        )
        sources.forEach { rspLines.add("\"${it.absolutePath}\"") }
        rspLines.addAll(
            listOf(
                "/link",
                "/OPT:REF",
                "/OPT:ICF",
                "Shlwapi.lib",
                "PowrProf.lib",
                "Psapi.lib",
                "bcrypt.lib",
                "ole32.lib",
                "oleaut32.lib",
                "Shell32.lib",
                "Advapi32.lib",
                "User32.lib",
            ),
        )
        rspFile.writeText(rspLines.joinToString("\r\n"))

        val batchFile = File(temporaryDir, "build-unrar-msvc.cmd")
        batchFile.writeText(
            """
            @echo off
            setlocal
            call "${vcvars64.absolutePath}" >nul
            if errorlevel 1 exit /b 1
            cl.exe @"${rspFile.absolutePath}"
            exit /b %errorlevel%
            """.trimIndent().replace("\n", "\r\n"),
        )
        runCommand(listOf("cmd.exe", "/c", batchFile.absolutePath), "Compile Windows ks_unrar.dll (MSVC /MT)")
    }

    private fun findVsVcvars64(): File? {
        val programFilesX86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
        val vswhere = File(programFilesX86, "Microsoft Visual Studio\\Installer\\vswhere.exe")
        if (!vswhere.isFile) return null
        val proc = ProcessBuilder(
            vswhere.absolutePath,
            "-latest",
            "-products", "*",
            "-requires", "Microsoft.VisualStudio.Component.VC.Tools.x86.x64",
            "-property", "installationPath",
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        val code = proc.waitFor()
        if (code != 0 || output.isBlank()) return null
        val installPath = output.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val vcvars = File(installPath, "VC\\Auxiliary\\Build\\vcvars64.bat")
        return vcvars.takeIf { it.isFile }
    }

    private fun isToolOnPath(tool: String): Boolean {
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val probe = if (isWin) listOf("where", tool) else listOf("which", tool)
        return runCatching {
            val p = ProcessBuilder(probe).redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun runCommand(command: List<String>, label: String) {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            error("$label failed with exit code $exitCode:\n$out")
        }
        if (out.isNotBlank()) {
            logger.info(out.trim())
        }
    }

    private fun computeSourcesFingerprint(platform: String, unrarDir: File, jniDir: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("v1|$platform|".toByteArray(Charsets.UTF_8))
        val files = (unrarDir.walkTopDown().filter { it.isFile } + jniDir.walkTopDown().filter { it.isFile })
            .sortedBy { it.relativeTo(unrarDir.parentFile).invariantSeparatorsPath }
        for (f in files) {
            md.update(f.name.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(f.readBytes())
            md.update(0)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}

val jdk17Launcher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(17))
}

val compileUnrarNative = tasks.register<CompileUnrarNativeTask>("compileUnrarNative") {
    group = "build"
    description = "Compiles the official RARLAB UnRAR JNI shared library for the current host OS/arch."
    unrarSourceDir.set(layout.projectDirectory.dir("native/unrar"))
    jniSourceDir.set(layout.projectDirectory.dir("native/jni"))
    hostPlatform.set(CompileUnrarNativeTask.detectHostPlatform())
    jdkHomePath.set(jdk17Launcher.map { it.metadata.installationPath.asFile.absolutePath })
    nativeCacheDir.set(providers.environmentVariable("ARCHIVE_ENGINE_NATIVE_CACHE"))
    outputDir.set(layout.buildDirectory.dir("generated/unrar-natives"))
}

sourceSets.named("main") {
    resources.srcDir(compileUnrarNative.flatMap { it.outputDir })
}
