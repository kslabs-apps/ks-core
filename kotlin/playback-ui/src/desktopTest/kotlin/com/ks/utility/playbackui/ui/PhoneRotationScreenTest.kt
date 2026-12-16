package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.rotation.DeviceOrientation
import com.ks.utility.playbackui.rotation.PlayerRotation
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The phone player that turns, drawn upright and sideways at several text sizes (specs/playback-ui.md, "Phone rotation"). */
@OptIn(InternalComposeUiApi::class)
class PhoneRotationScreenTest {
    private val playing = PlaybackState(
        PlaybackStatus.Paused, MediaRef("file:///e4.mkv", "A Rather Long Title Of An Episode That Must Not Push The Buttons Away.mkv"), 754_000, 2_080_000, hasVideo = true,
    )
    private val state = PlayerUiState(
        playing, EpisodeList(listOf(EpisodeItem("e4", "The Return", "Season 2 · Episode 4"), EpisodeItem("e5", "Old Friends", "Season 2 · Episode 5")), 0),
    )

    private class Run(
        val width: Int, val height: Int, val fontScale: Float, rotation: PlayerRotation?, state: PlayerUiState,
        val events: MutableList<PlayerEvent> = mutableListOf(),
        val bounds: MutableMap<String, Rect> = mutableMapOf(),
    ) : AutoCloseable {
        private var time = 0L
        val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
            CompositionLocalProvider(LocalBoundsProbe provides { name, rect -> bounds[name] = rect }) {
                ThemedPlayer(
                    state, { events += it }, PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true, rotation = rotation),
                    PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A)).onGloballyPositioned { bounds["video"] = it.boundsInRoot() }) }),
                    Modifier.fillMaxSize(),
                )
            }
        }
        fun frames(count: Int = 30): org.jetbrains.skia.Image {
            repeat(count) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
            return scene.render(time)
        }
        fun tap(name: String) {
            val at = bounds.getValue(name).center
            scene.sendPointerEvent(PointerEventType.Press, at, timeMillis = time / 1_000_000, type = PointerType.Touch)
            frames(2)
            scene.sendPointerEvent(PointerEventType.Release, at, timeMillis = time / 1_000_000, type = PointerType.Touch)
            frames(4)
        }
        fun save(name: String) {
            File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(checkNotNull(frames(2).encodeToData(EncodedImageFormat.PNG)).bytes)
        }
        override fun close() = scene.close()
    }

    private val upright = PlayerRotation(shown = DeviceOrientation.Portrait, device = DeviceOrientation.Portrait)
    private val sideways = PlayerRotation(shown = DeviceOrientation.Landscape, device = DeviceOrientation.Landscape, fromPortrait = true)

    private fun inside(run: Run, name: String) {
        val r = run.bounds.getValue(name)
        assertTrue(r.left >= 0f && r.top >= 0f && r.right <= run.width + 1f && r.bottom <= run.height + 1f, "$name leaves the screen ${run.width}x${run.height} at ${run.fontScale}: $r")
    }

    @Test fun uprightThePictureStandsOnTopIn16By9WithTheButtonsOnIt() {
        for (fontScale in listOf(1f, 1.3f, 2f)) Run(412, 892, fontScale, upright, state).use { run ->
            run.frames()
            val video = run.bounds.getValue("video")
            assertEquals(0f, video.left); assertEquals(412f, video.width, 1f)
            assertEquals(412f * 9 / 16, video.height, 2f, "16:9 at $fontScale")
            assertTrue(video.bottom < 892f / 2, "the details have the lower part")
            for (name in listOf("rotate", "fullScreen")) { inside(run, name); assertTrue(video.contains(run.bounds.getValue(name).center), "$name is on the picture") }
            assertFalse(run.bounds.getValue("rotate").overlaps(run.bounds.getValue("fullScreen")), "Rotate and Full screen do not cover each other at $fontScale")
            assertFalse("lock" in run.bounds, "no lock upright")
            run.save("phone-rotation-upright-$fontScale")
        }
    }

    @Test fun theUprightButtonsSendTheirEvents() {
        Run(412, 892, 1f, upright, state).use { run ->
            run.frames()
            run.tap("rotate")
            run.tap("fullScreen")
            assertEquals(listOf(PlayerEvent.Rotate, PlayerEvent.ToggleFullScreen), run.events.filter { it != PlayerEvent.UserInput })
        }
    }

    @Test fun sidewaysThePictureFillsTheScreenWithTheLockAndExitFullScreenButtons() {
        for (fontScale in listOf(1f, 1.3f, 2f)) Run(892, 412, fontScale, sideways, state).use { run ->
            run.frames()
            val video = run.bounds.getValue("video")
            assertEquals(892f, video.width, 1f); assertEquals(412f, video.height, 1f)
            for (name in listOf("lock", "exitFullScreen")) inside(run, name)
            assertFalse("rotate" in run.bounds, "no Rotate button sideways")
            assertFalse(run.bounds.getValue("lock").overlaps(run.bounds.getValue("exitFullScreen")))
            run.save("phone-rotation-sideways-$fontScale")
        }
    }

    @Test fun theSidewaysButtonsSendTheirEvents() {
        Run(892, 412, 1f, sideways, state).use { run ->
            run.frames()
            run.tap("lock")
            run.tap("exitFullScreen")
            assertEquals(listOf(PlayerEvent.ToggleRotationLock, PlayerEvent.ToggleFullScreen), run.events.filter { it != PlayerEvent.UserInput })
        }
    }

    @Test fun aLockedScreenOffersToUnlock() {
        Run(892, 412, 1f, sideways.copy(locked = true), state).use { run ->
            run.frames()
            run.save("phone-rotation-locked")
            inside(run, "lock")
        }
    }

    @Test fun withoutTheRotationTheScreenIsAsItWas() {
        Run(412, 892, 1f, null, state).use { run ->
            run.frames()
            assertEquals(892f, run.bounds.getValue("video").height, 1f, "the picture fills the screen")
            assertFalse("rotate" in run.bounds || "lock" in run.bounds || "fullScreen" in run.bounds)
        }
    }

    @Test fun theUprightButtonsAreNamedInHindiToo() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("hi"))
            Run(412, 892, 2f, upright, state).use { run ->
                run.frames()
                inside(run, "rotate"); inside(run, "fullScreen")
                run.save("phone-rotation-upright-hindi")
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
