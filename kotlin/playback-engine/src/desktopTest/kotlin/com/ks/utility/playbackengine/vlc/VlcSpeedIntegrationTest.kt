package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.desktop.mediaRefOf
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Fast playback keeps sound and picture going: at every offered speed above normal, time moves
 * at that speed, sound comes out for the whole time with no gap, and pictures keep arriving.
 * Runs only with a real libVLC and JAIPLAYER_TEST_MEDIA (a video of at least 40 seconds); prints
 * what it measured.
 *
 * Lost sound is measured from the sound itself (libVLC's memory output), not from libVLC's
 * "lost audio buffers": with more than two channels, an input block for which the time stretcher
 * has nothing to give yet becomes an empty block, the downmixer after it drops that, and libVLC
 * counts it as lost although no sound is missing (specs/smoothness.md).
 */
class VlcSpeedIntegrationTest {
    private val vlcDir: File = System.getenv("JAIPLAYER_TEST_VLC")?.let(::File) ?: File("/Applications/VLC.app/Contents/MacOS")
    private val media = System.getenv("JAIPLAYER_TEST_MEDIA")?.let(::File)

    @Test fun fastSpeedsKeepSoundAndPicture(): Unit = runBlocking {
        if (!vlcDir.isDirectory || media?.isFile != true) return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_MEDIA missing")
        val engine = VlcPlayerEngine.create(
            listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))),
            listOf("--codec=avcodec,all", "--avcodec-hw=none", VlcPlayerEngine.STATS_ARG),
        )
        val problems = mutableListOf<String>()
        try {
            engine.open(mediaRefOf(media!!))
            withTimeout(10_000) { engine.state.first { it.status == PlaybackStatus.Playing && it.durationMs > 0 } }
            for (speed in listOf(1f, 2f, 2.5f, 3f, 4f)) {
                engine.seekTo(0)
                engine.setSpeed(speed)
                delay(1_500) // settle after the seek and the rate change
                val s0 = engine.stats()!!
                val t0 = engine.state.value.positionMs
                val wall0 = System.nanoTime()
                delay(5_000)
                val s1 = engine.stats()!!
                val t1 = engine.state.value.positionMs
                val wallMs = (System.nanoTime() - wall0) / 1_000_000.0
                val rate = (t1 - t0) / wallMs
                val shown = (s1.displayedPictures - s0.displayedPictures) / (wallMs / 1000)
                val lostPictures = s1.lostPictures - s0.lostPictures
                val emptyOrLostAudio = s1.lostAudioBuffers - s0.lostAudioBuffers
                val playedAudio = s1.playedAudioBuffers - s0.playedAudioBuffers
                println(
                    "speed=$speed rate=${"%.2f".format(rate)} shownFps=${"%.0f".format(shown)} " +
                        "lostPictures=$lostPictures audioPlayed=$playedAudio audioBuffersCountedLost=$emptyOrLostAudio",
                )
                if (kotlin.math.abs(rate - speed) > speed * 0.2) problems += "time moves at ${"%.2f".format(rate)}× at $speed×"
                if (playedAudio <= 0) problems += "no sound at $speed×"
                if (shown < 20) problems += "only ${"%.0f".format(shown)} pictures a second at $speed×"
            }
        } finally {
            engine.release()
        }
        problems += missingSound(listOf(1f, 2f, 2.5f, 3f, 4f))
        assertTrue(problems.isEmpty(), problems.joinToString("; "))
    }

    private val callbacks = mutableListOf<Callback>()

    @Suppress("FunctionName")
    private interface Capture : Library {
        fun libvlc_audio_set_callbacks(mp: Pointer, play: Play, pause: Pointer?, resume: Pointer?, flush: Pointer?, drain: Pointer?, opaque: Pointer?)
        fun libvlc_audio_set_format(mp: Pointer, format: String, rate: Int, channels: Int)
    }

    /** `void (*play)(void *data, const void *samples, unsigned count, int64_t pts)`; pts in µs. */
    private fun interface Play : Callback { fun invoke(data: Pointer?, samples: Pointer, count: Int, pts: Long) }

    /** What came out: samples per channel, and the longest silence between one block's end and the next's start. */
    private class Output {
        private var samples = 0L
        private var end = 0L
        private var gapUs = 0L
        @Synchronized fun add(count: Int, pts: Long) {
            if (end != 0L) gapUs = maxOf(gapUs, pts - end)
            end = pts + count * 1_000_000L / RATE
            samples += count
        }
        @Synchronized fun restart() { samples = 0; end = 0; gapUs = 0 }
        @Synchronized fun seconds() = samples.toDouble() / RATE
        @Synchronized fun longestGapMs() = gapUs / 1000.0
    }

    /**
     * Plays the file's sound at each speed into memory, downmixed to stereo after the time
     * stretcher as on stereo speakers: five seconds of playing must give five seconds of sound.
     */
    private suspend fun missingSound(speeds: List<Float>): List<String> {
        val lib = File(vlcDir, "lib")
        val vlc = VlcLoader.load(listOf(VlcLocation(lib, File(vlcDir, "plugins"))))!!.lib
        val file = File(lib, if (File(lib, "libvlc.dll").isFile) "libvlc.dll" else "libvlc.dylib")
        val capture = Native.load(file.path, Capture::class.java)
        val args = arrayOf("--codec=avcodec,all", "--avcodec-hw=none", "--quiet", "--vout=dummy")
        val inst = vlc.libvlc_new(args.size, args)!!
        val problems = mutableListOf<String>()
        try {
            for (speed in speeds) {
                val mp = vlc.libvlc_media_player_new(inst)!!
                val output = Output()
                val play = Play { _, _, count, pts -> output.add(count, pts) }
                callbacks += play // JNA callbacks must stay referenced while libVLC can call them.
                try {
                    capture.libvlc_audio_set_callbacks(mp, play, null, null, null, null, null)
                    capture.libvlc_audio_set_format(mp, "S16N", RATE, 2)
                    val m = vlc.libvlc_media_new_path(inst, media!!.path)!!
                    vlc.libvlc_media_player_set_media(mp, m)
                    vlc.libvlc_media_release(m)
                    check(vlc.libvlc_media_player_play(mp) == 0)
                    // The rate takes once sound is coming: opening the file may take a while.
                    withTimeout(20_000) { while (output.seconds() == 0.0) delay(20) }
                    vlc.libvlc_media_player_set_rate(mp, speed)
                    delay(1_500)
                    output.restart()
                    val wall0 = System.nanoTime()
                    delay(5_000)
                    val wall = (System.nanoTime() - wall0) / 1e9
                    val sound = output.seconds()
                    val gap = output.longestGapMs()
                    println("speed=$speed soundSeconds=${"%.2f".format(sound)} ofSeconds=${"%.2f".format(wall)} longestGapMs=${"%.1f".format(gap)}")
                    if (sound < wall * 0.9) problems += "only ${"%.2f".format(sound)} s of sound in ${"%.2f".format(wall)} s at $speed×"
                    if (gap > MAX_GAP_MS) problems += "a gap of ${"%.0f".format(gap)} ms in the sound at $speed×"
                } finally {
                    vlc.libvlc_media_player_stop(mp)
                    vlc.libvlc_media_player_release(mp)
                }
            }
        } finally {
            vlc.libvlc_release(inst)
        }
        return problems
    }

    private companion object {
        const val RATE = 48_000
        const val MAX_GAP_MS = 50.0
    }
}
