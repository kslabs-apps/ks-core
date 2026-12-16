package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.desktop.fileUri
import com.ks.utility.playbackengine.desktop.mediaRefOf
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Plays a real file with the libVLC the app bundles (run `./gradlew :desktop:mac:bundleVlc` first).
 * Runs only on a Mac with that copy and with JAIPLAYER_TEST_MEDIA naming a video of at least 20 s
 * with two audio tracks; skipped otherwise. JAIPLAYER_TEST_VLC=<folder with lib/ and plugins/>
 * tests another copy.
 */
class VlcEngineIntegrationTest {
    private val vlcDir = System.getenv("JAIPLAYER_TEST_VLC")?.let(::File)
        ?: File("../../desktop/mac/build/vlc-resources/common/vlc").absoluteFile
    private val media = System.getenv("JAIPLAYER_TEST_MEDIA")?.let(::File)

    private fun engineOrNull(): VlcPlayerEngine? {
        if (!vlcDir.isDirectory || media?.isFile != true) return null
        return VlcPlayerEngine.create(
            listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))),
            // The same options as desktop/mac's entry point (MAC_VLC_ARGS).
            listOf("--codec=avcodec,all", "--avcodec-hw=none"),
        )
    }

    private suspend fun VlcPlayerEngine.await(what: String, ms: Long = 10_000, test: (PlaybackState) -> Boolean) =
        runCatching { withTimeout(ms) { state.first(test) } }.getOrElse { error("Timed out waiting for $what; state: ${state.value}") }

    /** JAIPLAYER_TEST_CHAPTERS names a video with the chapters "Intro" at 0 s and "Story" at 10 s. */
    @Test fun readsTheFilesChapters(): Unit = runBlocking {
        val file = System.getenv("JAIPLAYER_TEST_CHAPTERS")?.let(::File)
        if (!vlcDir.isDirectory || file?.isFile != true) return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_CHAPTERS missing")
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))), listOf("--codec=avcodec,all", "--avcodec-hw=none"))
        try {
            engine.open(mediaRefOf(file))
            val chapters = engine.await("chapters") { it.chapters.size == 2 }.chapters
            assertEquals(listOf("Intro", "Story"), chapters.map { it.name })
            assertEquals(listOf(0L, 10_000L), chapters.map { it.startMs })
        } finally {
            engine.release()
        }
    }

    /**
     * Subtitles move up out of the way of controls and back, while the file plays and in the next
     * one. JAIPLAYER_TEST_DARK names a black video of at least 40 s.
     */
    // issue: KU-010
    @Test fun subtitlesStandClearOfWhatCoversThePicture(): Unit = runBlocking {
        val dark = System.getenv("JAIPLAYER_TEST_DARK")?.let(::File)
        if (!vlcDir.isDirectory || dark?.isFile != true) return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_DARK missing")
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))), listOf("--codec=avcodec,all", "--avcodec-hw=none"))
        try {
            val srt = File.createTempFile("playback", ".srt").apply {
                writeText((0 until 600).joinToString("") { i ->
                    val at = "00:%02d:%02d".format(i / 60, i % 60)
                    "${i + 1}\n$at,000 --> $at,990\nA subtitle line\n\n"
                })
                deleteOnExit()
            }
            engine.open(mediaRefOf(dark))
            engine.await("playing") { it.status == PlaybackStatus.Playing && it.hasVideo }
            engine.addSubtitle(fileUri(srt))
            engine.await("subtitle track") { it.subtitleTracks.isNotEmpty() }
            val height = engine.frames.height
            val below = lowestSubtitleRow(engine) { it > 0 }
            // A window the size of the video, its bottom quarter covered.
            val quarter = SubtitleClearance(engine.frames.width.toFloat(), height.toFloat(), height / 4f, fill = false)
            engine.clearSubtitles(quarter)
            val raised = lowestSubtitleRow(engine) { it in 1 until below - height / 8 }
            assertTrue(raised < height * 3 / 4, "still under the cover: row $raised of $height (was $below)")
            // The next file's video output starts raised.
            engine.open(mediaRefOf(dark))
            engine.await("playing again") { it.status == PlaybackStatus.Playing && it.hasVideo }
            engine.addSubtitle(fileUri(srt))
            engine.await("subtitle track again") { it.subtitleTracks.isNotEmpty() }
            lowestSubtitleRow(engine) { it in 1 until height * 3 / 4 }
            engine.clearSubtitles(null)
            lowestSubtitleRow(engine) { it > height * 3 / 4 }
        } finally {
            engine.release()
        }
    }

    /** Subtitle text is drawn smaller for a zoomed (filled) picture, and full size again after. */
    // issue: KU-024
    @Test fun subtitleTextKeepsItsSizeWhenThePictureIsZoomed(): Unit = runBlocking {
        val dark = System.getenv("JAIPLAYER_TEST_DARK")?.let(::File)
        if (!vlcDir.isDirectory || dark?.isFile != true) return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_DARK missing")
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))), listOf("--codec=avcodec,all", "--avcodec-hw=none"))
        try {
            val srt = File.createTempFile("playback", ".srt").apply {
                writeText((0 until 600).joinToString("") { i ->
                    val at = "00:%02d:%02d".format(i / 60, i % 60)
                    "${i + 1}\n$at,000 --> $at,990\nA subtitle line\n\n"
                })
                deleteOnExit()
            }
            engine.open(mediaRefOf(dark))
            engine.await("playing") { it.status == PlaybackStatus.Playing && it.hasVideo }
            engine.addSubtitle(fileUri(srt))
            engine.await("subtitle track") { it.subtitleTracks.isNotEmpty() }
            val w = engine.frames.width.toFloat()
            val h = engine.frames.height.toFloat()
            val full = textHeight(engine, "full size") { it > 0 }
            // A window twice as tall as the picture, filled: zoomed by two, so the text is drawn at half.
            engine.clearSubtitles(SubtitleClearance(w, h * 2, 0f, fill = true))
            val half = textHeight(engine, "half scale") { it in 1 until full * 3 / 4 }
            assertTrue(half < full * 3 / 4, "text $half rows high at half scale, $full at full")
            engine.clearSubtitles(null)
            val back = textHeight(engine, "back to full") { it >= full * 9 / 10 }
            assertTrue(back >= full * 9 / 10, "text $back rows high again, was $full")
        } finally {
            engine.release()
        }
    }

    /** How many rows the near-white subtitle text spans in the lower half, once [wanted] holds. */
    private suspend fun textHeight(engine: VlcPlayerEngine, stage: String, wanted: (Int) -> Boolean): Int {
        var last = 0
        repeat(80) {
            delay(100)
            val frame = engine.frames.frameToDraw() ?: return@repeat
            val l = frame.layout
            val luma = frame.memory.getByteArray(0, l.lumaPitch * l.visibleHeight)
            val rows = (l.visibleHeight / 2 until l.visibleHeight).filter { y ->
                (0 until l.visibleWidth).count { x -> (luma[y * l.lumaPitch + x].toInt() and 0xFF) > 140 } > 1
            }
            last = if (rows.isEmpty()) 0 else rows.last() - rows.first() + 1
            if (wanted(last)) return last
        }
        error("$stage: text stayed $last rows high")
    }

    /** The lowest row with near-white pixels in the lower half, once [wanted] holds for it. */
    private suspend fun lowestSubtitleRow(engine: VlcPlayerEngine, wanted: (Int) -> Boolean): Int {
        var last = 0
        repeat(80) {
            delay(100)
            val frame = engine.frames.frameToDraw() ?: return@repeat
            val l = frame.layout
            val luma = frame.memory.getByteArray(0, l.lumaPitch * l.visibleHeight)
            last = (l.visibleHeight - 1 downTo l.visibleHeight / 2).firstOrNull { y ->
                (0 until l.visibleWidth).count { x -> (luma[y * l.lumaPitch + x].toInt() and 0xFF) > 220 } > 3
            } ?: 0
            if (wanted(last)) return last
        }
        error("subtitle row stayed at $last of ${engine.frames.height}")
    }

    // issue: KU-003
    @Test fun playsSeeksChangesSpeedAndTracks(): Unit = runBlocking {
        val engine = engineOrNull() ?: return@runBlocking println("Skipped: VLC or JAIPLAYER_TEST_MEDIA missing")
        try {
            assertTrue(engine.vlcVersion!!.startsWith("3."))
            engine.open(mediaRefOf(media!!))
            engine.await("playing") { it.status == PlaybackStatus.Playing && it.durationMs > 0 && it.hasVideo }
            val s = engine.await("two audio tracks") { it.audioTracks.size == 2 }
            // The languages the file states (the test media tags them English and Hindi).
            engine.await("the tracks' languages") { state -> state.audioTracks.map { it.language } == listOf("eng", "hin") }
            assertTrue(s.durationMs >= 20_000, "duration ${s.durationMs}")
            assertTrue(engine.frames.width > 0 && engine.frames.height > 0)

            engine.seekTo(15_000)
            engine.await("seek") { it.positionMs in 14_000..18_000 }

            engine.setSpeed(2f)
            assertEquals(2f, engine.state.value.speed)

            val second = s.audioTracks[1].id
            engine.selectAudioTrack(second)
            engine.await("audio track") { it.audioTrackId == second }

            val srt = File.createTempFile("jaiplayer", ".srt").apply {
                // A new cue every second: libVLC shows no cue that began before the file was added.
                writeText((0 until 600).joinToString("") { i ->
                    val at = "00:%02d:%02d".format(i / 60, i % 60)
                    "${i + 1}\n$at,000 --> $at,990\nHello from KS JaiPlayer subtitles\n\n"
                })
                deleteOnExit()
            }
            val before = brightPixelsInBottomQuarter(engine)
            engine.addSubtitle(fileUri(srt))
            engine.await("subtitle track") { it.subtitleTracks.isNotEmpty() }
            delay(1_500)
            val withSubtitle = brightPixelsInBottomQuarter(engine)
            // The subtitle is drawn into the frames libVLC hands us, so it shows in the app.
            assertTrue(withSubtitle > before + 100, "subtitle not drawn: $before → $withSubtitle bright pixels")

            engine.pause()
            engine.await("paused") { it.status == PlaybackStatus.Paused }
        } finally {
            engine.release()
        }
    }

    /** Near-white pixels in the bottom quarter of the latest frame (its luma plane). */
    private fun brightPixelsInBottomQuarter(engine: VlcPlayerEngine): Int {
        val frame = engine.frames.frameToDraw() ?: return 0
        val l = frame.layout
        val luma = frame.memory.getByteArray(0, l.lumaPitch * l.height)
        var n = 0
        for (y in l.height * 3 / 4 until l.height) for (x in 0 until l.width) {
            // The test decodes in software, so frames are 8-bit I420.
            val value = luma[y * l.lumaPitch + x].toInt() and 0xFF
            if (value > 220) n++
        }
        return n
    }

    /** macOS: a file without subtitles decodes with VideoToolbox; adding one goes on in software at the same place. */
    @Test fun hardwareFileGoesOnInSoftwareWhenASubtitleIsAdded(): Unit = runBlocking {
        if (!vlcDir.isDirectory || media?.isFile != true || !System.getProperty("os.name").startsWith("Mac")) {
            return@runBlocking println("Skipped: macOS, the bundled VLC and JAIPLAYER_TEST_MEDIA needed")
        }
        val engine = VlcPlayerEngine.create(
            listOf(VlcLocation(File(vlcDir, "lib"), File(vlcDir, "plugins"))),
            listOf("--codec=avcodec,all", "--avcodec-hw=none"),
            hardwareOption = ":codec=videotoolbox,avcodec,all",
        )
        try {
            engine.open(mediaRefOf(media!!))
            engine.await("playing") { it.status == PlaybackStatus.Playing && it.positionMs > 3_000 }
            val before = engine.state.value.positionMs
            val srt = File.createTempFile("jaiplayer", ".srt").apply {
                writeText("1\n00:00:00,000 --> 00:10:00,000\nHello\n")
                deleteOnExit()
            }
            engine.addSubtitle(fileUri(srt))
            engine.await("subtitle track after the switch", ms = 15_000) { it.subtitleTracks.isNotEmpty() && it.status == PlaybackStatus.Playing }
            val after = engine.state.value.positionMs
            assertTrue(after >= before - 1_500, "went back to the start: $before → $after")
        } finally {
            engine.release()
        }
    }

    @Test fun missingVlcIsReportedNotThrown() {
        val engine = VlcPlayerEngine.create(listOf(VlcLocation(File("/nonexistent"))))
        assertEquals(PlayerError.EngineMissing, engine.state.value.error)
        engine.open(mediaRefOf(File("/nonexistent.mp4"))) // no crash, nothing happens
        engine.release()
    }
}
