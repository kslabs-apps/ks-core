package com.ks.utility.archive

import com.ks.utility.archive.unrar.UnrarNative
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The UnRAR library is packaged as `<lib>.bin`, never as `*.dylib` (KU-046): Compose Desktop's macOS packaging
 * re-signs every `*.dylib` and `*.jnilib` inside app jars, which changed the bytes, failed the checksum and made
 * every RAR "native library unavailable" in the packaged KS ZipExtractor.
 */
class NativePackagingTest {
    private val platform = UnrarNative.detectPlatform()

    private fun realOpen(name: String) = javaClass.getResourceAsStream("/$name")

    // issue: KU-046
    @Test
    fun theBuiltJarHoldsNoNativeResourceThatAPackagerWouldReSign() {
        val jar = File(System.getProperty("ks.archiveEngine.jar") ?: error("ks.archiveEngine.jar is not set"))
        assertTrue(jar.isFile, "The archive-engine jar was not built: $jar")
        ZipFile(jar).use { zip ->
            val natives = zip.entries().asSequence().map { it.name }.filter { it.startsWith("natives/") && !it.endsWith("/") }.toList()
            assertTrue(natives.isNotEmpty(), "No natives/ resources in $jar")
            val bad = natives.filter { n -> listOf(".dylib", ".jnilib", ".so", ".dll", ".exe").any { n.endsWith(it) } }
            assertTrue(bad.isEmpty(), "Native resources a packager may rewrite: $bad")
            val lib = UnrarNative.bundledResourceName(platform)
            if (natives.any { it.startsWith("natives/${platform.id}/") }) {
                assertTrue(lib in natives, "$lib missing from the jar: $natives")
                assertTrue("$lib.sha256" in natives, "$lib.sha256 missing from the jar: $natives")
            }
        }
    }

    // issue: KU-046
    @Test
    fun theLibraryIsReadOnlyUnderItsBinNameAndALoadedLibraryKeepsItsRealName() {
        val asked = mutableListOf<String>()
        val bundled = UnrarNative.readBundled(platform) { name -> asked += name; realOpen(name) }
        assertIs<UnrarNative.Bundled.Verified>(bundled, "$bundled")
        assertEquals(
            listOf(UnrarNative.bundledResourceName(platform), UnrarNative.bundledResourceName(platform) + ".sha256"),
            asked,
        )
        assertTrue(asked.none { it.endsWith(".dylib") || it.endsWith(".jnilib") })

        // The real load (macOS, Windows and Linux CI all have the library): staged under the real name.
        val state = UnrarNative.state()
        assertIs<UnrarNative.LoadState.Ready>(state, "$state")
        assertTrue(state.libraryPath.fileName.toString().endsWith(platform.libraryFileName), "${state.libraryPath}")
    }

    // issue: KU-046
    @Test
    fun aRewrittenDylibNameIsNeverReadAndAChangedBinIsRefused() {
        val goodBin = UnrarNative.bundledResourceName(platform)
        val realBytes = realOpen(goodBin)!!.use { it.readBytes() }
        val sha = realOpen("$goodBin.sha256")!!.use { it.readBytes() }

        // A packager that re-signed "<lib>" (changed bytes) under the real name changes nothing for us.
        val asked = mutableListOf<String>()
        val resigned = UnrarNative.readBundled(platform) { name ->
            asked += name
            when (name) {
                goodBin -> ByteArrayInputStream(realBytes)
                "$goodBin.sha256" -> ByteArrayInputStream(sha)
                "natives/${platform.id}/${platform.libraryFileName}" -> ByteArrayInputStream(realBytes + 7)
                else -> null
            }
        }
        assertIs<UnrarNative.Bundled.Verified>(resigned)
        assertFalse(asked.any { it.endsWith(platform.libraryFileName) }, "$asked")

        // Only a library under the old name: not found.
        val onlyOld = UnrarNative.readBundled(platform) { name ->
            if (name == "natives/${platform.id}/${platform.libraryFileName}") ByteArrayInputStream(realBytes) else null
        }
        assertIs<UnrarNative.Bundled.Rejected>(onlyOld)

        // Changed bytes in the .bin, or no sidecar: refused (the check stays strict).
        val changed = UnrarNative.readBundled(platform) { name ->
            when (name) {
                goodBin -> ByteArrayInputStream(realBytes.copyOf().also { it[0] = (it[0] + 1).toByte() })
                "$goodBin.sha256" -> ByteArrayInputStream(sha)
                else -> null
            }
        }
        assertIs<UnrarNative.Bundled.Rejected>(changed)
        val noSidecar = UnrarNative.readBundled(platform) { name ->
            if (name == goodBin) ByteArrayInputStream(realBytes) else null
        }
        assertIs<UnrarNative.Bundled.Rejected>(noSidecar)
    }
}
