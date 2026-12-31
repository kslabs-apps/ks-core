// Faster start for a Compose Desktop app (the suite's size, start-up and CPU budgets;
// specs/release-workflow.md, "Desktop shrinking and start-up"): writes the Java runtime's
// class-data-sharing archive into the runtime that jlink makes for the app, so the JDK's classes
// are mapped at start instead of loaded and checked one by one. It makes the installer larger.
// Apply it in each desktop module, after the Compose plugin:
//   apply(from = rootProject.file("ks-utility/kotlin/desktop/class-sharing.gradle.kts"))

tasks.matching { it.name == "createRuntimeImage" }.configureEach {
    // The JDK the image is made from (Compose's jlink task names it).
    val task = this
    doLast {
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val jdk = (task.property("javaHome") as Provider<*>).get().toString()
        // The runtime image this task just wrote: the folder with its "release" file.
        val image = task.outputs.files.asSequence()
            .flatMap { it.walkTopDown().maxDepth(3) }
            .firstOrNull { it.isDirectory && File(it, "release").isFile && File(it, "lib").isDirectory }
            ?: error("class sharing: no runtime image in the output of ${task.path}")
        // Compose leaves the java program out of the image: borrow the JDK's for this one run.
        val java = File(image, "bin/$exe")
        val borrowed = !java.isFile
        if (borrowed) {
            java.parentFile.mkdirs()
            File(jdk, "bin/$exe").copyTo(java)
            java.setExecutable(true)
        }
        try {
            val process = ProcessBuilder(java.path, "-Xshare:dump").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "java -Xshare:dump failed:\n$output" }
            val archive = image.walkTopDown().firstOrNull { it.name == "classes.jsa" }
            check(archive != null && archive.length() > 0) { "class sharing: no archive was written:\n$output" }
            task.logger.lifecycle("Class-data-sharing archive: ${archive.length()} bytes")
        } finally {
            if (borrowed) java.delete()
        }
    }
}
