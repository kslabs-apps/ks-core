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
}
