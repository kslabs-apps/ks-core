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

val macJava = "25"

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

    /** Why the Java in this folder (a JDK or a runtime image) is not the one for our Mac apps; null when it is. */
    fun wrong(home: File): String? {
        val release = File(home, "release").takeIf { it.isFile } ?: return "no Java there"
        val facts = Properties().apply { release.inputStream().use(::load) }.map { (k, v) -> "$k" to "$v".trim('"') }.toMap()
        val version = facts["JAVA_VERSION"].orEmpty()
        return when {
            version.substringBefore('.') != macJava -> "it is Java $version, not $macJava"
            facts["IMPLEMENTOR"] != "Eclipse Adoptium" -> "it is ${facts["IMPLEMENTOR"]}'s Java, not Temurin (Homebrew's links to Homebrew's libraries)"
            facts["OS_ARCH"] != "aarch64" -> "it is for ${facts["OS_ARCH"]}, not Apple silicon"
            else -> null
        }
    }

    tasks.matching { it.name == "createRuntimeImage" }.configureEach {
        @Suppress("UNCHECKED_CAST")
        (property("javaHome") as Property<String>).set(homeProvider)
        val task = this
        doFirst {
            val home = homeProvider.get()
            wrong(File(home))?.let { throw GradleException("The Mac app needs Temurin $macJava for its Java, but at $home: $it. Install it as ks-utility's specs/own-build.md says, or set KS_TEMURIN_25_HOME.") }
        }
        doLast {
            // The proof that the app gets this Java and no other.
            val image = task.outputs.files.asSequence().flatMap { it.walkTopDown().maxDepth(3) }
                .firstOrNull { it.isDirectory && File(it, "release").isFile } ?: throw GradleException("No Java runtime in the output of ${task.path}")
            val version = Properties().apply { File(image, "release").inputStream().use(::load) }.getProperty("JAVA_VERSION").trim('"')
            check(version.substringBefore('.') == macJava) { "The app's Java is $version, not $macJava" }
            logger.lifecycle("The Mac app's Java: $version")
        }
    }
    // Java 25 warns when code outside a named module calls native code (Skia, JNA, our own libraries),
    // and a later Java refuses it.
    tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
        @Suppress("UNCHECKED_CAST")
        (property("launcherJvmArgs") as ListProperty<String>).add("--enable-native-access=ALL-UNNAMED")
    }
}
