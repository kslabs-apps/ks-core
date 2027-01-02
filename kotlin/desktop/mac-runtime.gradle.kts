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
    // (after both `configureEach` and `afterEvaluate`) and overwrites
    // `AbstractJPackageTask.launcherJvmArgs` from `compose.desktop.application.jvmArgs` during
    // `afterEvaluate`. Setting them in `taskGraph.whenReady` ensures our Temurin 25 provider and
    // `--enable-native-access=ALL-UNNAMED` win before the task graph is finalized/cached.
    val targetProjectPath = project.path
    val nativeAccessFlag = "--enable-native-access=ALL-UNNAMED"
    gradle.taskGraph.whenReady {
        allTasks
            .filter { it.project.path == targetProjectPath && it.name == "createRuntimeImage" }
            .forEach { task ->
                @Suppress("UNCHECKED_CAST")
                (task.property("javaHome") as Property<String>).set(homeProvider)
            }
        allTasks
            .filter {
                it.project.path == targetProjectPath &&
                    (it.name == "createDistributable" || it.name == "createReleaseDistributable")
            }
            .forEach { task ->
                @Suppress("UNCHECKED_CAST")
                val args = task.property("launcherJvmArgs") as ListProperty<String>
                if (args.orNull?.contains(nativeAccessFlag) != true) {
                    args.add(nativeAccessFlag)
                }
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
        (property("launcherJvmArgs") as ListProperty<String>).add(nativeAccessFlag)
    }

    // Skiko's runtime jar holds the Skia library for both Mac chips. Compose unpacks this chip's
    // copy into Contents/app (skiko.library.path), leaving the other chip's dylib unused (~9 MB
    // packed / ~22 MB unpacked). Strip the wrong-arch dylib before plugin-cache sealing, AppCDS,
    // packaging, and own-build create*Distributable outputs; re-seal ad-hoc/unsigned .app bundles
    // after stripping and verify `codesign --verify --deep --strict` for both DEV and Release.
    // Guarded so apps that already register stripOtherChipSkia* do not double-register.
    val verifyAndSealAppDir: (File, Set<File>, org.gradle.api.logging.Logger) -> Unit = { appDirFile, modifiedApps, log ->
        fun runCmd(vararg cmd: String): Pair<Int, String> {
            val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            return proc.waitFor() to out
        }

        val apps = appDirFile.listFiles { f -> f.isDirectory && f.name.endsWith(".app") }
            ?.sortedBy { it.name }.orEmpty()
        for (app in apps) {
            val contents = File(app, "Contents/app")
            if (contents.isDirectory) {
                val unpacked = contents.list()
                    ?.filter { it.startsWith("libskiko-macos-") && it.endsWith(".dylib") }.orEmpty()
                if (unpacked.isNotEmpty()) {
                    val isUnusedDylib = { name: String ->
                        val base = name.substringAfterLast('/')
                        base.startsWith("libskiko-macos-") && base.endsWith(".dylib") && unpacked.none { base == it }
                    }
                    contents.listFiles { f -> f.name.startsWith("skiko-awt-runtime-macos-") && f.extension == "jar" }
                        .orEmpty().forEach { jar ->
                            val remaining = java.util.zip.ZipFile(jar).use { zip ->
                                zip.entries().asSequence().map { it.name }.filter(isUnusedDylib).toList()
                            }
                            if (remaining.isNotEmpty()) {
                                throw GradleException("Wrong-architecture Skia library still present in ${jar.name} (expected only ${unpacked.joinToString()}): ${remaining.joinToString()}")
                            }
                        }
                }
            }

            val wasModified = app in modifiedApps
            val (infoExit, infoOut) = runCmd("codesign", "-dv", app.path)
            val isAdHocOrUnsigned =
                (infoExit == 0 && infoOut.lineSequence().any { it.trim() == "Signature=adhoc" }) ||
                    (infoExit != 0 && infoOut.contains("code object is not signed at all"))

            val (initialVerifyExit, initialVerifyOut) = runCmd("codesign", "--verify", "--deep", "--strict", app.path)
            val needsResign = wasModified || initialVerifyExit != 0
            if (needsResign) {
                if (!isAdHocOrUnsigned) {
                    val reason = if (wasModified) {
                        "after stripping Skia"
                    } else {
                        "codesign --verify --deep --strict failed:\n$initialVerifyOut"
                    }
                    throw GradleException("Refusing to overwrite non-ad-hoc signature on ${app.name} ($reason; codesign -dv exit=$infoExit):\n$infoOut")
                }
                val (signExit, signOut) = runCmd("codesign", "--force", "--deep", "--sign", "-", app.path)
                if (signExit != 0) {
                    throw GradleException("Ad-hoc re-sign failed for ${app.name}:\n$signOut")
                }
                log.lifecycle("Skia: re-sealed ad-hoc bundle ${app.name}")
            }

            val (finalVerifyExit, finalVerifyOut) =
                if (needsResign) runCmd("codesign", "--verify", "--deep", "--strict", app.path)
                else initialVerifyExit to initialVerifyOut
            if (finalVerifyExit != 0) {
                throw GradleException("codesign --verify --deep --strict failed for ${app.name}:\n$finalVerifyOut")
            }
        }
    }

    for (type in listOf("", "Release")) {
        val appDir = layout.buildDirectory.dir(if (type == "") "compose/binaries/main/app" else "compose/binaries/main-release/app")
        val stripName = "stripOtherChipSkia$type"
        val verifyCheck = verifyAndSealAppDir
        val strip = if (tasks.names.contains(stripName)) {
            tasks.named(stripName).also { existing ->
                existing.configure {
                    val task = this
                    doLast {
                        verifyCheck(appDir.get().asFile, emptySet(), task.logger)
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
                    val apps = appDirFile.listFiles { f -> f.isDirectory && f.name.endsWith(".app") }
                        ?.sortedBy { it.name }.orEmpty()
                    if (apps.isEmpty()) return@doLast
                    val modifiedApps = mutableSetOf<File>()
                    for (app in apps) {
                        val contents = File(app, "Contents/app")
                        if (!contents.isDirectory) continue
                        val unpacked = contents.list()?.filter { it.startsWith("libskiko-macos-") && it.endsWith(".dylib") }.orEmpty()
                        if (unpacked.isEmpty()) continue
                        val isUnusedEntry = { name: String ->
                            val base = name.substringAfterLast('/')
                            base.startsWith("libskiko-macos-") && unpacked.none { base.startsWith(it) }
                        }
                        val jarsToStrip = contents.listFiles { f -> f.name.startsWith("skiko-awt-runtime-macos-") && f.extension == "jar" }
                            .orEmpty().filter { jar ->
                                java.util.zip.ZipFile(jar).use { zip -> zip.entries().asSequence().any { isUnusedEntry(it.name) } }
                            }
                        if (jarsToStrip.isEmpty()) continue

                        val infoProc = ProcessBuilder("codesign", "-dv", app.path).redirectErrorStream(true).start()
                        val infoOut = infoProc.inputStream.bufferedReader().readText()
                        val infoExit = infoProc.waitFor()
                        val isAdHocOrUnsigned =
                            (infoExit == 0 && infoOut.lineSequence().any { it.trim() == "Signature=adhoc" }) ||
                                (infoExit != 0 && infoOut.contains("code object is not signed at all"))
                        if (!isAdHocOrUnsigned) {
                            throw GradleException("Refusing to strip Skia inside non-ad-hoc signed bundle ${app.name} (codesign -dv exit=$infoExit):\n$infoOut")
                        }

                        jarsToStrip.forEach { jar ->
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
                                modifiedApps += app
                                task.logger.lifecycle("Skia: removed the other chip's library from ${jar.name} (${saved / 1_048_576} MB)")
                            } catch (e: Throwable) {
                                stripped.delete()
                                throw e
                            }
                        }
                    }
                    verifyCheck(appDirFile, modifiedApps, task.logger)
                }
            }
        }
        tasks.matching { it.name == "create${type}Distributable" }.configureEach {
            finalizedBy(strip)
        }
        tasks.matching {
            (it.name.startsWith("create${type}Distributable") && it.name != "create${type}Distributable") ||
                it.name.contains("PackagedNatives") ||
                it.name.contains("SelfTestCheck")
        }.configureEach {
            mustRunAfter(strip)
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
