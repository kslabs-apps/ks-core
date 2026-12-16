package com.ks.utility.playbackengine.mac

import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The video layer's colours are written by the player thread and by libVLC's video thread (the
 * format callback waits for them) and read by libVLC's video thread when it tags a picture
 * (KU-071). Built here from the real source with the machine's clang; skipped where there is none.
 */
class MacVideoLayerColourLockTest {
    private fun build(): File? {
        if (!System.getProperty("os.name").lowercase().contains("mac")) return null
        val source = File(System.getenv("KS_JVL_SOURCE") ?: "native/JaiVideoLayer.m")
        if (!source.exists()) return null
        val out = File.createTempFile("jvl-test", ".dylib").also { it.deleteOnExit() }
        val process = ProcessBuilder(
            "clang", "-dynamiclib", "-fobjc-arc", "-w", "-o", out.path, source.path,
            "-framework", "AppKit", "-framework", "AVFoundation", "-framework", "AVKit",
            "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "QuartzCore",
        ).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
            println("clang is not usable here, the colour lock test is skipped: ${log.take(300)}")
            return null
        }
        return out
    }

    // issue: KU-071
    @Test fun coloursWrittenByManyThreadsAreNeverReadHalfChanged() {
        val library = build() ?: return
        val lib = NativeLibrary.getInstance(library.path)
        val prepare = lib.getFunction("jvl_prepare")
        val probe = lib.getFunction("jvl_colour_probe")
        val layer = lib.getFunction("jvl_create").invokePointer(emptyArray())

        fun write(k: Int) {
            // Every field of one write carries the same number; odd numbers state HDR data, even ones none.
            val hdr = k % 2 == 1
            val mastering = if (hdr) Memory(24).also { it.write(0, ByteArray(24) { _ -> k.toByte() }, 0, 24) } else null
            val light = if (hdr) Memory(4).also { it.write(0, ByteArray(4) { _ -> k.toByte() }, 0, 4) } else null
            prepare.invokeVoid(arrayOf(layer, k, k, k, k % 2, mastering, if (hdr) 24 else 0, light, if (hdr) 4 else 0))
        }
        write(1)

        val stop = AtomicBoolean(false)
        val torn = AtomicInteger()
        val reads = AtomicInteger()
        val writers = List(3) { w ->
            thread(name = "writer-$w") {
                var k = w
                while (!stop.get()) { write(k % 9 + 1); k++ }
            }
        }
        val readers = List(3) { r ->
            thread(name = "reader-$r") {
                val out = Memory(6 * 4L)
                while (!stop.get()) {
                    probe.invokeVoid(arrayOf(layer, out))
                    val v = IntArray(6) { out.getInt(it * 4L) }
                    val k = v[0]
                    val whole = v[1] == k && v[2] == k && v[3] == k % 2 &&
                        (if (k % 2 == 1) v[4] == k && v[5] == k else v[4] == -1 && v[5] == -1)
                    if (!whole) torn.incrementAndGet()
                    reads.incrementAndGet()
                }
            }
        }
        Thread.sleep(3_000)
        stop.set(true)
        (writers + readers).forEach { it.join(10_000) }
        assertTrue(reads.get() > 1_000, "only ${reads.get()} reads")
        assertEquals(0, torn.get(), "colours were read half changed ${torn.get()} times in ${reads.get()} reads")
    }
}
