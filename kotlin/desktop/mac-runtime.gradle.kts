// The Java inside the suite's Mac apps: the long-term version 25 (G1, D119). Java 17 does not find the
// encryption and checksum units of Apple's chips (UseAES and UseSHA are false), so HTTPS, pairing keys and
// checksums used five to ten times the processor time.
//
// Only the runtime that is packed into the app changes. The app is still compiled, tested, shrunk and
// packaged with Java 17 (kotlin { jvmToolchain(17) } stays, class files stay at level 17), so the same
// jars run on Windows with Java 17. ProGuard also keeps reading Java 17's classes: they are what the
// code was compiled against, and Temurin 25 has no jmods folder that ProGuard could read.
//
// Apply it in the Mac module only, after the Compose plugin:
//   apply(from = rootProject.file("ks-utility/kotlin/desktop/mac-runtime.gradle.kts"))
// It needs Temurin 25 for Apple silicon (specs/own-build.md, "Java"): KS_TEMURIN_25_HOME, or
// ~/ks-build-tools/temurin-25.jdk, or a Temurin 25 in /Library/Java/JavaVirtualMachines.
import java.util.Properties

if (System.getProperty("os.name").startsWith("Mac")) {
    val homeProvider = providers.provider {
        val named = providers.environmentVariable("KS_TEMURIN_25_HOME").orNull?.takeIf { it.isNotBlank() }
        val userHome = System.getProperty("user.home")
        val candidates = if (named != null) listOf(named) else listOf(
            "$userHome/ks-build-tools/temurin-25.jdk/Contents/Home",
            "/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home",
            "$userHome/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home",
        )
        candidates.firstOrNull { File(it, "release").isFile } ?: candidates.first()
    }

    // Compose Desktop 1.12.2 overwrites `createRuntimeImage.javaHome` during task configuration
    // (after both `configureEach` and `afterEvaluate`). Setting it in `taskGraph.whenReady`
    // ensures our Temurin 25 provider wins before the task graph is finalized/cached.
    val targetProjectPath = project.path
    gradle.taskGraph.whenReady {
        allTasks
            .filter { it.project.path == targetProjectPath && it.name == "createRuntimeImage" }
            .forEach { task ->
                @Suppress("UNCHECKED_CAST")
                (task.property("javaHome") as Property<String>).set(homeProvider)
            }
    }

    tasks.matching { it.name == "createRuntimeImage" }.configureEach {
        val task = this
        val expectedJava = "25"
        @Suppress("UNCHECKED_CAST")
        val javaHomeProp = task.property("javaHome") as Property<String>
        doFirst {
            // Capture only task/local values inside actions so Gradle configuration cache succeeds.
            val home = javaHomeProp.get()
            val release = File(home, "release").takeIf { it.isFile }
            val problem = if (release == null) {
                "no Java there"
            } else {
                val facts = Properties().apply { release.inputStream().use { load(it) } }
                    .entries.associate { (k, v) -> "$k" to "$v".trim('"') }
                val version = facts["JAVA_VERSION"].orEmpty()
                when {
                    version.substringBefore('.') != expectedJava -> "it is Java $version, not $expectedJava"
                    facts["IMPLEMENTOR"] != "Eclipse Adoptium" -> "it is ${facts["IMPLEMENTOR"]}'s Java, not Temurin (Homebrew's links to Homebrew's libraries)"
                    facts["OS_ARCH"] != "aarch64" -> "it is for ${facts["OS_ARCH"]}, not Apple silicon"
                    else -> null
                }
            }
            if (problem != null) {
                throw GradleException("The Mac app needs Temurin $expectedJava for its Java, but at $home: $problem. Install it as ks-utility's specs/own-build.md says, or set KS_TEMURIN_25_HOME.")
            }
        }
        doLast {
            // The proof that the app gets this Java and no other.
            val image = task.outputs.files.asSequence().flatMap { it.walkTopDown().maxDepth(3) }
                .firstOrNull { it.isDirectory && File(it, "release").isFile }
                ?: throw GradleException("No Java runtime in the output of ${task.path}")
            val version = Properties().apply { File(image, "release").inputStream().use { load(it) } }
                .getProperty("JAVA_VERSION").trim('"')
            check(version.substringBefore('.') == expectedJava) { "The app's Java is $version, not $expectedJava" }
            task.logger.lifecycle("The Mac app's Java: $version")
        }
    }
    // Java 25 warns when code outside a named module calls native code (Skia, JNA, our own libraries),
    // and a later Java refuses it.
    tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
        @Suppress("UNCHECKED_CAST")
        (property("launcherJvmArgs") as ListProperty<String>).add("--enable-native-access=ALL-UNNAMED")
    }

    // Skiko's runtime jar holds the Skia library for both Mac chips. Compose unpacks this chip's
    // copy into Contents/app (skiko.library.path), leaving the other chip's dylib unused (~9 MB
    // packed / ~22 MB unpacked). Strip the wrong-arch dylib before plugin-cache sealing, AppCDS,
    // and packaging, and fail the build if any wrong-arch libskiko-macos-*.dylib remains.
    // Guarded so apps that already register stripOtherChipSkia* do not double-register.
    val verifyNoOtherChipSkia: (File) -> Unit = { appDirFile ->
        val contents = appDirFile.listFiles { f -> f.name.endsWith(".app") }?.singleOrNull()
            ?.let { File(it, "Contents/app") }
        if (contents != null) {
            val unpacked = contents.list()?.filter { it.startsWith("libskiko-macos-") && it.endsWith(".dylib") }.orEmpty()
            if (unpacked.isNotEmpty()) {
                val isUnusedDylib = { name: String ->
                    val base = name.substringAfterLast('/')
                    base.startsWith("libskiko-macos-") && base.endsWith(".dylib") && unpacked.none { base == it }
                }
                contents.listFiles { f -> f.name.startsWith("skiko-awt-runtime-macos-") && f.extension == "jar" }.orEmpty().forEach { jar ->
                    val remaining = java.util.zip.ZipFile(jar).use { zip ->
                        zip.entries().asSequence().map { it.name }.filter(isUnusedDylib).toList()
                    }
                    if (remaining.isNotEmpty()) {
                        throw GradleException("Wrong-architecture Skia library still present in ${jar.name} (expected only ${unpacked.joinToString()}): ${remaining.joinToString()}")
                    }
                }
            }
        }
    }

    for (type in listOf("", "Release")) {
        val appDir = layout.buildDirectory.dir(if (type == "") "compose/binaries/main/app" else "compose/binaries/main-release/app")
        val stripName = "stripOtherChipSkia$type"
        val verifyCheck = verifyNoOtherChipSkia
        val strip = if (tasks.names.contains(stripName)) {
            tasks.named(stripName).also { existing ->
                existing.configure {
                    doLast {
                        verifyCheck(appDir.get().asFile)
                    }
                }
            }
        } else {
            tasks.register(stripName) {
                val task = this
                description = "Removes the other Mac chip's Skia library from the ${type.ifEmpty { "debug" }} app."
                dependsOn("create${type}Distributable")
                doLast {
                    val appDirFile = appDir.get().asFile
                    val contents = appDirFile.listFiles { f -> f.name.endsWith(".app") }?.singleOrNull()
                        ?.let { File(it, "Contents/app") } ?: return@doLast
                    val unpacked = contents.list()?.filter { it.startsWith("libskiko-macos-") && it.endsWith(".dylib") }.orEmpty()
                    if (unpacked.isEmpty()) return@doLast
                    val isUnusedEntry = { name: String ->
                        val base = name.substringAfterLast('/')
                        base.startsWith("libskiko-macos-") && unpacked.none { base.startsWith(it) }
                    }
                    contents.listFiles { f -> f.name.startsWith("skiko-awt-runtime-macos-") && f.extension == "jar" }.orEmpty().forEach { jar ->
                        val names = java.util.zip.ZipFile(jar).use { zip -> zip.entries().toList().map { it.name } }
                        if (names.none(isUnusedEntry)) return@forEach
                        val stripped = File(jar.path + ".tmp")
                        try {
                            java.util.zip.ZipFile(jar).use { zip ->
                                java.util.zip.ZipOutputStream(stripped.outputStream()).use { out ->
                                    zip.entries().asSequence().filterNot { isUnusedEntry(it.name) }.forEach { entry ->
                                        out.putNextEntry(java.util.zip.ZipEntry(entry.name).apply { time = entry.time })
                                        zip.getInputStream(entry).use { it.copyTo(out) }
                                        out.closeEntry()
                                    }
                                }
                            }
                            val saved = jar.length() - stripped.length()
                            check(stripped.renameTo(jar) || run { jar.delete(); stripped.renameTo(jar) }) { "could not replace $jar" }
                            task.logger.lifecycle("Skia: removed the other chip's library from ${jar.name} (${saved / 1_048_576} MB)")
                        } catch (e: Throwable) {
                            stripped.delete()
                            throw e
                        }
                    }
                    verifyCheck(appDirFile)
                }
            }
        }
        tasks.matching { it.name == "vlcPluginCache$type" || it.name == "appCds$type" }.configureEach {
            dependsOn(strip)
        }
        tasks.matching {
            it.name.startsWith("package$type") &&
                it.name != "package${type}UberJarForCurrentOS" &&
                (type != "" || !it.name.startsWith("packageRelease"))
        }.configureEach {
            dependsOn(strip)
        }
    }
}
