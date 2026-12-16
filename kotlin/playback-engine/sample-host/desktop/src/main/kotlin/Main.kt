import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.vlc.VlcLocation
import com.ks.utility.playbackengine.vlc.VlcPlayerEngine
import java.io.File
import kotlin.system.exitProcess

/** The bundled libVLC under [root] (build/vlc-resources), wherever the bundling script put it. */
private fun bundled(root: File): List<VlcLocation> =
    root.walkTopDown().filter { it.name == "libvlc.dylib" || it.name == "libvlc.dll" }.map { lib ->
        val dir = lib.parentFile
        val plugins = listOf(File(dir, "plugins"), File(dir.parentFile, "plugins")).firstOrNull { it.isDirectory }
        VlcLocation(dir, plugins)
    }.toList()

/** Opens the file given, waits until it plays, and says so. Without a file it only loads libVLC. */
fun main(args: Array<String>) {
    val engine = VlcPlayerEngine.create(bundled(File(System.getProperty("sample.vlc", "."))))
    if (engine.state.value.error == PlayerError.EngineMissing) {
        println("sample-host: no libVLC here")
        exitProcess(if (System.getProperty("os.name").startsWith("Linux")) 0 else 1)
    }
    println("sample-host: ${engine.capabilities()}")
    val media = args.firstOrNull()?.let(::File)
    if (media == null) {
        engine.release()
        exitProcess(0)
    }
    engine.open(MediaRef(media.absoluteFile.toURI().toString(), media.name))
    val until = System.currentTimeMillis() + 30_000
    var state = engine.state.value
    while (System.currentTimeMillis() < until) {
        state = engine.state.value
        if (state.status == PlaybackStatus.Error || (state.status == PlaybackStatus.Playing && state.positionMs > 500)) break
        Thread.sleep(100)
    }
    println("sample-host: ${state.status} at ${state.positionMs} ms of ${state.durationMs} ms ${state.error ?: ""}")
    engine.release()
    exitProcess(if (state.status == PlaybackStatus.Playing) 0 else 1)
}
