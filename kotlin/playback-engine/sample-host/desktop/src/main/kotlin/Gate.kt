import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import com.ks.utility.playbackengine.mac.MacVideoLayer
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.ui.VideoSurface
import com.ks.utility.playbackengine.vlc.VlcPlayerEngine
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * The macOS device gate (specs/playback-contract.md, "Device gate before a tag"): a real window with
 * the engine over the real MacVideoLayer, a local server that delays every answer, and a script of
 * steps (JAIPLAYER_SCRIPT, default gate/macos.script). The verdict is the exit code, and every step
 * prints a GATE line. Fixtures from tools/playback-fixtures.sh in KS_FIXTURES; the video layer is
 * built from native/JaiVideoLayer.m with clang into a folder under the build directory.
 * Run: ./gradlew :sample-host:desktop:runGate   (JAIPLAYER_PERF=1 adds the jaiplayer-open lines).
 */
fun main() {
    val failures = mutableListOf<String>()
    val fixtures = File(System.getenv("KS_FIXTURES") ?: error("KS_FIXTURES: the folder made by tools/playback-fixtures.sh"))
    val scriptFile = File(System.getenv("JAIPLAYER_SCRIPT") ?: "gate/macos.script")
    val resources = File(System.getProperty("gate.resources") ?: System.getenv("KS_GATE_RESOURCES") ?: File(System.getProperty("java.io.tmpdir"), "ks-gate").path)
    val nativeSource = File(System.getProperty("gate.native") ?: "native/JaiVideoLayer.m") // macOS only
    val vlcRoot = File(System.getProperty("sample.vlc") ?: System.getenv("KS_REAL_VLC") ?: ".")

    val mac = System.getProperty("os.name").startsWith("Mac")
    // macOS: the real video layer, built here from native/JaiVideoLayer.m with clang. Elsewhere the picture is drawn by the window (Canvas).
    var layer: MacVideoLayer? = null
    var helper: NativeLibrary? = null
    var handle: com.sun.jna.Pointer? = null
    if (mac && System.getenv("JAIPLAYER_VIDEO_LAYER") != "0") {
        resources.mkdirs()
        val dylib = File(resources, "libjaivideolayer.dylib")
        val cc = ProcessBuilder(
            "clang", "-dynamiclib", "-fobjc-arc", "-w", "-o", dylib.path, nativeSource.path,
            "-framework", "AppKit", "-framework", "AVFoundation", "-framework", "AVKit",
            "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "QuartzCore",
        ).redirectErrorStream(true).start()
        val ccLog = cc.inputStream.bufferedReader().readText()
        check(cc.waitFor() == 0) { "clang failed: $ccLog" }
        System.setProperty("compose.application.resources.dir", resources.path)
        layer = MacVideoLayer.load() ?: error("the video layer did not load from $resources")
        helper = NativeLibrary.getInstance(dylib.path)
        handle = MacVideoLayer::class.java.getDeclaredField("handle").apply { isAccessible = true }.get(layer) as com.sun.jna.Pointer
    }
    val locations = vlcRoot.walkTopDown().filter { it.name == "libvlc.dylib" || it.name == "libvlc.dll" }.map { lib ->
        val dir = lib.parentFile
        com.ks.utility.playbackengine.vlc.VlcLocation(dir, listOf(File(dir, "plugins"), File(dir.parentFile, "plugins")).firstOrNull { it.isDirectory })
    }.toList()
    val engine = VlcPlayerEngine.create(locations, videoOutput = layer)
    // The frames the Canvas path draws (internal to the engine: read by reflection, this is a test host).
    val frames = VlcPlayerEngine::class.java.getDeclaredField("frames").apply { isAccessible = true }.get(engine)
    val framesClass = frames.javaClass

    // ---- the server ----
    val delayMs = java.util.concurrent.atomic.AtomicLong(150)
    val server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0).apply {
        executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        createContext("/") { ex ->
            runCatching {
                Thread.sleep(delayMs.get())
                val file = File(fixtures, ex.requestURI.path.removePrefix("/"))
                val bytes = file.readBytes()
                val range = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
                if (range != null) {
                    val from = range[0].toInt()
                    val to = (range.getOrNull(1)?.toIntOrNull() ?: (bytes.size - 1)).coerceAtMost(bytes.size - 1)
                    ex.responseHeaders.add("Content-Range", "bytes $from-$to/${bytes.size}")
                    ex.sendResponseHeaders(206, (to - from + 1).toLong())
                    ex.responseBody.write(bytes, from, to - from + 1)
                } else {
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.write(bytes)
                }
            }
            runCatching { ex.responseBody.close() }
            ex.close()
        }
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"

    // The Canvas path has no tagging: a poller notes each new layout (one per item, made in libVLC's format
    // callback) and the colours it states, which is what the window draws the first picture with.
    val canvasPictures = java.util.concurrent.atomic.AtomicLong()
    val canvasFirstRef = java.util.concurrent.atomic.AtomicReference(LongArray(6))
    if (layer == null) {
        thread(name = "gate-canvas-poller", isDaemon = true) {
            var last: Any? = null
            while (true) {
                runCatching {
                    val frame = framesClass.getMethod("frameToDraw").invoke(frames)
                    val layout = frame?.let { it.javaClass.getMethod("getLayout").invoke(it) }
                    if (layout != null && layout !== last) {
                        val colour = layout.javaClass.getMethod("getColour").invoke(layout)
                        val hdr = colour.javaClass.getMethod("isHdr").invoke(colour) as Boolean
                        canvasFirstRef.set(longArrayOf(1, if (hdr) 16 else 1, 0, 0, 0, 1))
                        canvasPictures.incrementAndGet()
                    }
                    if (layout != null) last = layout
                }
                Thread.sleep(2)
            }
        }
    }
    fun firstTag(): LongArray {
        if (layer == null) return canvasFirstRef.get()
        val out = Memory(6 * 8L)
        helper!!.getFunction("jvl_first_tag").invokeVoid(arrayOf(handle, out))
        return LongArray(6) { out.getLong(it * 8L) }
    }
    fun resetTags() { if (layer != null) helper!!.getFunction("jvl_tag_reset").invokeVoid(arrayOf(handle)) else canvasFirstRef.set(LongArray(6)) }
    fun shown(): Long = layer?.frameCounts()?.get(1) ?: canvasPictures.get()
    val enough = if (layer != null) 2 else 0 // pictures that count as "the picture appeared"
    var current: String? = null

    fun pass(step: String, why: String = "") = println("GATE PASS $step $why".trim())
    fun fail(step: String, why: String) { failures += "$step: $why"; println("GATE FAIL $step $why") }

    thread(name = "gate-script", isDaemon = true) {
        var waitedFrom = 0L
        runCatching {
            Thread.sleep(3_000) // the window and the layer
            var n = 0
            for (raw in scriptFile.readLines()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                n++
                val w = line.split(Regex("\\s+"))
                val step = "step $n [$line]"
                when (w[0]) {
                    "delay" -> delayMs.set(w[1].toLong())
                    "reset" -> { resetTags(); waitedFrom = shown() }
                    "open" -> {
                        val uri = if (w[1] == "http") "$base/${w[2]}" else File(fixtures, w[2]).toURI().toString()
                        current = w[2]
                        engine.open(MediaRef(uri, w[2]))
                    }
                    "wait" -> Thread.sleep(w[1].toLong())
                    "stop" -> { engine.stop(); current = null }
                    "wait-picture" -> {
                        val end = System.currentTimeMillis() + w[1].toLong()
                        while (shown() <= waitedFrom + enough && System.currentTimeMillis() < end) Thread.sleep(20)
                        if (shown() > waitedFrom + enough) pass(step, "(${shown() - waitedFrom} pictures shown)") else fail(step, "no picture was shown")
                    }
                    "expect-first" -> {
                        val t = firstTag()
                        val wantHdr = w[1] == "hdr"
                        val isHdr = t[0] == 1L && t[1] == 16L
                        when {
                            t[0] != 1L -> fail(step, "no picture was tagged")
                            isHdr != wantHdr -> fail(step, "the first picture had transfer ${t[1]} (primaries ${t[2]}, mastering ${t[3]}, light level ${t[4]}), wanted ${w[1]}")
                            !wantHdr && (t[3] != 0L || t[4] != 0L) -> fail(step, "an SDR picture carried HDR data (mastering ${t[3]}, light level ${t[4]})")
                            else -> pass(step, "(transfer ${t[1]}, primaries ${t[2]}, mastering ${t[3]}, light level ${t[4]})")
                        }
                    }
                    "expect-playing" -> {
                        Thread.sleep(300)
                        val s = engine.state.value
                        val uri = s.media?.uri.orEmpty()
                        if (s.status == PlaybackStatus.Playing && uri.endsWith(w[1])) pass(step) else fail(step, "state ${s.status} on $uri, wanted ${w[1]} playing")
                    }
                    "expect-no-pictures" -> {
                        val before = shown()
                        Thread.sleep(w[1].toLong())
                        if (shown() == before) pass(step) else fail(step, "${shown() - before} pictures were shown after stop()")
                    }
                    "expect-idle" -> {
                        val s = engine.state.value
                        if (s.status != PlaybackStatus.Playing) pass(step, "(${s.status})") else fail(step, "still playing")
                    }
                    else -> fail(step, "unknown step")
                }
            }
        }.onFailure { failures += "script crashed: $it"; println("GATE FAIL script crashed: $it") }
        engine.release()
        server.stop(0)
        val ok = failures.isEmpty()
        println("GATE RESULT ${if (ok) "PASS" else "FAIL"} ${failures.size} failure(s)")
        failures.forEach { println("GATE FAILURE $it") }
        exitProcess(if (ok) 0 else 1)
    }

    application {
        Window(onCloseRequest = ::exitApplication, title = "KS playback gate", state = rememberWindowState(size = DpSize(960.dp, 540.dp))) {
            VideoSurface(engine, Modifier.fillMaxSize(), fill = false)
        }
    }
}
