package com.ks.utility.archive

import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

// AST-040, first step: the capability com.ks:archive-engine-no-unrar gives a ZIP-only consumer the
// engine without the native UnRAR library. Checked on the files Gradle resolves for such a
// consumer (the build's noUnrarConsumer configuration), loaded alone in their own class loader.
class NoUnrarVariantTest {
    @TempDir
    lateinit var tmp: Path

    private val classpath: List<File> =
        (System.getProperty("ks.archiveEngine.noUnrarClasspath") ?: error("ks.archiveEngine.noUnrarClasspath is not set"))
            .split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)

    private val engineJar: File get() = classpath.single { it.name.startsWith("archive-engine") }

    @Test
    fun theVariantCarriesNoNativeLibraryAndOnlyTheEnginesLibraries() {
        assertTrue(engineJar.name.endsWith("-no-unrar.jar"), "resolved ${engineJar.name}")
        val entries = ZipFile(engineJar).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertTrue(entries.none { it.startsWith("natives/") || "unrar.dylib" in it || "unrar.so" in it || "unrar.dll" in it }, "native payload in ${engineJar.name}")
        assertTrue("com/ks/utility/archive/BoundedZipReader.class" in entries)
        // Nothing beyond the engine's own declared libraries (no other native or UI library).
        val names = classpath.map { it.name.substringBeforeLast('-').substringBeforeLast('-') }
        val allowed = listOf("archive-engine", "kotlinx-coroutines-core", "kotlin-stdlib", "annotations", "commons-compress", "commons-io", "commons-lang3", "commons-codec", "xz")
        assertTrue(classpath.all { f -> allowed.any { f.name.startsWith(it) } }, "unexpected: ${classpath.map { it.name }} ($names)")
        // The full engine jar still carries the library ZipExtractor ships (KU-046).
        val full = File(System.getProperty("ks.archiveEngine.jar"))
        val fullEntries = ZipFile(full).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertTrue(fullEntries.any { it.startsWith("natives/") && it.endsWith(".bin") }, "the full jar lost its UnRAR library")
    }

    @Test
    fun withTheVariantAloneRarIsAnExplicitUnsupportedResultAndZipStillReads() {
        val loader = URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
        loader.use {
            fun cls(name: String) = Class.forName(name, true, loader)
            val engine = cls("com.ks.utility.archive.ArchiveEngine").getField("INSTANCE").get(null)
            check(engine.javaClass.classLoader === loader)

            // capabilities(): RAR cannot be extracted, ZIP can.
            val caps = engine.javaClass.getMethod("capabilities").invoke(engine)
            val formats = caps.javaClass.getMethod("getFormats").invoke(caps) as Map<*, *>
            fun canExtract(format: String) = formats.entries.single { it.key.toString() == format }.value!!
                .let { it.javaClass.getMethod("getCanExtract").invoke(it) as Boolean }
            assertEquals(false, canExtract("RAR"))
            assertEquals(true, canExtract("ZIP"))

            // list() of a real RAR file: NativeLibraryUnavailable, nothing extracted.
            val rar = tmp.resolve("a.rar")
            Files.write(rar, javaClass.getResourceAsStream("/rar/rar5-basic.rar")!!.use { it.readBytes() })
            val sourceClass = cls("com.ks.utility.archive.ArchiveSource")
            val fileSource = cls("com.ks.utility.archive.ArchiveSource\$File").getConstructor(Path::class.java).newInstance(rar)
            val result = callSuspend(loader, engine, engine.javaClass.getMethod(
                "list", sourceClass, CharArray::class.java, cls("com.ks.utility.archive.CancellationToken"), cls("kotlin.coroutines.Continuation"),
            ), fileSource, null, null)
            assertTrue(result!!.javaClass.name.endsWith("ArchiveResult\$Failure"), "$result")
            val error = result.javaClass.getMethod("getError").invoke(result)
            assertTrue(error.javaClass.name.endsWith("ArchiveError\$NativeLibraryUnavailable"), "$error")
            assertEquals(listOf("a.rar"), Files.list(tmp).use { s -> s.map { it.fileName.toString() }.toList() })

            // A ZIP opens through the bounded reader of the same jar.
            val zip = java.io.ByteArrayOutputStream().also { bos ->
                java.util.zip.ZipOutputStream(bos).use { z -> z.putNextEntry(java.util.zip.ZipEntry("a.txt")); z.write(1); z.closeEntry() }
            }.toByteArray()
            val bytesSource = cls("com.ks.utility.archive.ArchiveSource\$Bytes").getConstructor(ByteArray::class.java, String::class.java).newInstance(zip, "z.zip")
            val companion = cls("com.ks.utility.archive.BoundedZipReader").getField("Companion").get(null)
            val opened = companion.javaClass.getMethod("open", sourceClass, Int::class.javaPrimitiveType, cls("com.ks.utility.archive.CancellationToken"))
                .invoke(companion, bytesSource, 10, null)
            val reader = opened.javaClass.getMethod("getValue").invoke(opened) as AutoCloseable
            reader.use { r -> assertEquals(1, (r.javaClass.getMethod("getEntries").invoke(r) as List<*>).size) }
        }
    }

    /** Calls a suspend function of another class loader's Kotlin and waits for its result. */
    private fun callSuspend(loader: ClassLoader, target: Any, method: java.lang.reflect.Method, vararg args: Any?): Any? {
        val continuationClass = Class.forName("kotlin.coroutines.Continuation", true, loader)
        val emptyContext = Class.forName("kotlin.coroutines.EmptyCoroutineContext", true, loader).getField("INSTANCE").get(null)
        val done = CountDownLatch(1)
        var outcome: Any? = null
        val continuation = Proxy.newProxyInstance(loader, arrayOf(continuationClass)) { _, m, a ->
            when (m.name) {
                "getContext" -> emptyContext
                "resumeWith" -> { outcome = a!![0]; done.countDown(); null }
                else -> null
            }
        }
        val immediate = method.invoke(target, *args, continuation)
        val suspended = Class.forName("kotlin.coroutines.intrinsics.CoroutineSingletons", true, loader).getField("COROUTINE_SUSPENDED").get(null)
        if (immediate !== suspended) return immediate
        assertTrue(done.await(30, TimeUnit.SECONDS), "no result")
        val failure = outcome?.javaClass?.declaredFields?.firstOrNull { it.name == "exception" }
        if (failure != null) throw AssertionError("the call failed", failure.apply { isAccessible = true }.get(outcome) as Throwable)
        return outcome
    }
}
