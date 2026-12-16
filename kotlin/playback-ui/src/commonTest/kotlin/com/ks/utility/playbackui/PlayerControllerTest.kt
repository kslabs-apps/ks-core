package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackui.player.PlayerController
import com.ks.utility.playbackui.player.formatPlaybackTime
import com.ks.utility.playbackui.player.formatSpeed
import com.ks.utility.playbackui.player.nextSpeed
import com.ks.utility.playbackui.player.stepSpeed
import com.ks.utility.playbackui.testkit.FakeEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerControllerTest {
    private fun controller(engine: FakeEngine) = PlayerController(engine, now = { 0 })
    private val media = MediaRef("file:///a.mkv", "a.mkv")
    private fun playing(position: Long = 30_000, duration: Long = 100_000) =
        PlaybackState(status = PlaybackStatus.Playing, media = media, positionMs = position, durationMs = duration)

    @Test fun togglePlayPausesAndResumes() {
        val e = FakeEngine(playing())
        val c = controller(e)
        c.togglePlay(); assertEquals(PlaybackStatus.Paused, e.state.value.status)
        c.togglePlay(); assertEquals(PlaybackStatus.Playing, e.state.value.status)
    }

    @Test fun togglePlayAtTheEndStartsAgain() {
        val e = FakeEngine(playing(position = 100_000).copy(status = PlaybackStatus.Ended))
        controller(e).togglePlay()
        assertEquals(listOf("seek 0", "play"), e.calls)
    }

    @Test fun togglePlayAfterAnErrorOpensTheFileAgain() {
        val e = FakeEngine(playing().copy(status = PlaybackStatus.Error))
        controller(e).togglePlay()
        assertEquals(listOf("open ${media.uri}"), e.calls)
    }

    @Test fun seekIsClampedToTheMedia() {
        val e = FakeEngine(playing(position = 5_000, duration = 60_000))
        val c = controller(e)
        c.seekStep(forward = false); assertEquals(0, e.state.value.positionMs)
        c.seekBy(PlayerController.SEEK_LONG_STEP_MS); assertEquals(60_000, e.state.value.positionMs)
        c.seekStep(forward = false); assertEquals(50_000, e.state.value.positionMs)
    }

    @Test fun noSeekWithoutALength() {
        val e = FakeEngine(playing(duration = 0))
        controller(e).seekStep(forward = true)
        assertTrue(e.calls.isEmpty())
    }

    @Test fun volumeStepsAreClampedAndUnmute() {
        val e = FakeEngine(playing().copy(volume = 97, muted = true))
        val c = controller(e)
        c.changeVolume(PlayerController.VOLUME_STEP)
        assertEquals(100, e.state.value.volume)
        assertFalse(e.state.value.muted)
        repeat(30) { c.changeVolume(-PlayerController.VOLUME_STEP) }
        assertEquals(0, e.state.value.volume)
    }

    @Test fun aHeldKeySeeksFurther() {
        var now = 0L
        val e = FakeEngine(playing(position = 0, duration = 10_000_000))
        val c = PlayerController(e, now = { now })
        repeat(20) { now += 50; c.seekStep(forward = true) }
        assertEquals(6 * 10_000L + 10 * 30_000L + 4 * 60_000L, e.state.value.positionMs)
        now += 1_000
        c.seekStep(forward = true)
        assertEquals(6 * 10_000L + 10 * 30_000L + 4 * 60_000L + 10_000, e.state.value.positionMs)
    }

    @Test fun speedHelpers() {
        assertEquals(1.25f, nextSpeed(1f, faster = true))
        assertEquals(0.5f, nextSpeed(1f, faster = false))
        assertEquals(4f, nextSpeed(4f, faster = true))
        assertEquals(1.05f, stepSpeed(1f, faster = true))
        assertEquals(1.3f, stepSpeed(1.35f, faster = false))
        assertEquals("1.25×", formatSpeed(1.25f))
        assertEquals("1×", formatSpeed(1f))
    }

    @Test fun timesAsAPlayerShowsThem() {
        assertEquals("0:05", formatPlaybackTime(5_999))
        assertEquals("1:02:03", formatPlaybackTime((3600 + 2 * 60 + 3) * 1000L))
        assertEquals("0:00", formatPlaybackTime(-10))
    }
}
