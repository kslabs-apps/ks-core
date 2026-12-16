package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.PlayerEngine
import java.io.File

/**
 * For checks without a person (specs/plan-macos-playback.md): JAIPLAYER_TEST_STEPS runs player
 * actions at seconds after playback starts, e.g. `5:speed=0.25;10:speed=4;15:seek=2000;18:pause;20:play`.
 * Steps are speed, seek (ms), pause, play and subtitle (a file path). Off unless set.
 */
internal object TestSteps {
    fun parse(text: String): List<Pair<Double, String>> = text.split(';').mapNotNull { step ->
        val parts = step.trim().split(':', limit = 2)
        val at = parts.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
        parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { at to it }
    }

    fun start(engine: PlayerEngine) {
        val steps = System.getenv("JAIPLAYER_TEST_STEPS")?.let(::parse)?.takeIf { it.isNotEmpty() } ?: return
        Thread({
            while (engine.state.value.positionMs <= 0) Thread.sleep(20)
            val start = System.nanoTime()
            for ((at, action) in steps) {
                val wait = start + (at * 1e9).toLong() - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000)
                val (name, value) = action.split('=', limit = 2).let { it[0] to it.getOrNull(1) }
                when (name) {
                    "speed" -> value?.toFloatOrNull()?.let(engine::setSpeed)
                    "seek" -> value?.toLongOrNull()?.let(engine::seekTo)
                    "pause" -> engine.pause()
                    "play" -> engine.play()
                    "subtitle" -> value?.let { engine.addSubtitle(File(it).toURI().toString()) }
                }
                System.err.println("jaiplayer-step at=$at $action")
            }
        }, "test-steps").apply { isDaemon = true }.start()
    }
}
