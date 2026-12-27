package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.Track
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.ExternalSubtitle
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.SoundMode
import com.ks.utility.playbackui.SoundState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies that periodic playback position ticks (4-5x/sec while playing) only recompose
 * the seek bar and clock readouts — never the player body, transport, menus, or app slots.
 */
@OptIn(InternalComposeUiApi::class)
class RecompositionCountTest {
    // Use Paused so the real-time 3 s auto-hide timer cannot fire mid-loop on slow CI runners;
    // positionMs tick isolation is identical for seek bar, clocks, skip progress, menus, and slots.
    private val basePlayback = PlaybackState(
        status = PlaybackStatus.Paused,
        media = MediaRef("file:///e4.mkv", "e4.mkv"),
        positionMs = 754_000L,
        durationMs = 2_080_000L,
        hasVideo = true,
        audioTracks = listOf(Track(1, language = "hi"), Track(2, language = "en")),
        audioTrackId = 1,
        subtitleTracks = listOf(
            Track(3, language = "en"),
            Track(4, "SDH", "en"),
            Track(5, language = "hi"),
            Track(6, language = "ta"),
        ),
        subtitleTrackId = 3,
    )
    private val episodes = EpisodeList(
        listOf(
            EpisodeItem("e3", "The Letter", "Season 2 · Episode 3"),
            EpisodeItem("e4", "The Return", "Season 2 · Episode 4"),
            EpisodeItem("e5", "Old Friends", "Season 2 · Episode 5", 2_520_000L),
        ),
        1,
    )
    private val intro = PlaybackMark(MarkKind.Intro, 750_000L, 840_000L)
    private val sound = SoundState(SoundMode.Auto, SoundMode.Cinema, bass = 4, dialogue = 6, output = AudioOutput.TvSpeakers)
    private val baseState = PlayerUiState(
        playback = basePlayback,
        episodes = episodes,
        marks = listOf(intro),
        sound = sound,
        outsideSubtitles = listOf(ExternalSubtitle("file:///e4.hi.srt", "hi")),
    )

    private fun runTicks(
        label: String,
        form: PlayerFormFactor,
        initialState: PlayerUiState,
        menu: Menu? = null,
        moreOpen: Boolean = false,
        ticks: Int = 25,
        stepMs: Long = 200L,
    ): Map<String, Int> {
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        fun hit(name: String) {
            counts.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
        }
        val probe: (String) -> Unit = { hit(it) }
        val onEvent: (com.ks.utility.playbackui.PlayerEvent) -> Unit = {}
        val rootModifier = Modifier.fillMaxSize()
        val theme = com.ks.utility.playbackui.PlayerTheme()
        var shown by mutableStateOf(initialState)
        val config = PlayerConfig(form, reduceMotion = true, fullScreenButton = true, subtitleLanguages = listOf("hi", "en"))
        val slots = PlayerSlots(
            video = { m, _ ->
                hit("videoSlot")
                Box(m.background(Color(0xFF45546A)))
            },
            extras = {
                hit("extrasSlot")
                PlayerControlButton(PlayerIcons.Settings, "App", {})
            },
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            CompositionLocalProvider(LocalRecompositionProbe provides probe) {
                ThemedPlayer(
                    state = shown,
                    onEvent = onEvent,
                    config = config,
                    slots = slots,
                    modifier = rootModifier,
                    theme = theme,
                    initialMenu = menu,
                    initialMoreOpen = moreOpen,
                )
            }
        }
        try {
            var time = 0L
            fun pump(frames: Int = 4) {
                repeat(frames) {
                    time += 16_000_000L
                    scene.render(time)
                }
            }
            // Initial layout & settle.
            pump(12)
            counts.clear()

            // Emit ticks (5x/sec: +200 ms each, 25 ticks = 5 seconds).
            for (i in 1..ticks) {
                shown = initialState.copy(playback = initialState.playback.copy(positionMs = initialState.playback.positionMs + i * stepMs))
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                pump(4)
            }
            val result = counts.mapValues { it.value.get() }.toSortedMap()
            println("RECOMP[$label] ($ticks ticks x ${stepMs}ms): $result")
            return result
        } finally {
            scene.close()
        }
    }

    @Test
    fun positionTicksDoNotRebuildScreenOrMenus() {
        val controls = runTicks("desktop-controls", PlayerFormFactor.Desktop, baseState)
        val moreOpen = runTicks("desktop-more-open", PlayerFormFactor.Desktop, baseState, moreOpen = true)
        val tvSkip = runTicks("tv-skip-button", PlayerFormFactor.Tv, baseState.copy(skippable = intro))
        val menuOpen = runTicks("desktop-subtitles-menu", PlayerFormFactor.Desktop, baseState, menu = Menu.Subtitles)
        val soundMenu = runTicks("tv-sound-menu", PlayerFormFactor.Tv, baseState, menu = Menu.Sound)

        assertEquals(0, controls["player"] ?: 0, "player body rebuilt on ticks: $controls")
        assertEquals(0, controls["controls"] ?: 0, "controls rebuilt on ticks: $controls")
        assertEquals(0, controls["transport"] ?: 0, "transport rebuilt on ticks: $controls")
        assertEquals(0, controls["videoSlot"] ?: 0, "videoSlot rebuilt on ticks: $controls")
        assertEquals(0, controls["extrasSlot"] ?: 0, "extrasSlot rebuilt on ticks: $controls")
        // Seek bar updates on every tick; elapsed clock updates 1x/sec; desktop total length never changes (0).
        assertEquals(25, controls["seekBar"] ?: 0, "seekBar should track position ticks: $controls")
        assertEquals(5, controls["elapsed"] ?: 0, "elapsed clock should update 1x/sec: $controls")
        assertEquals(0, controls["remaining"] ?: 0, "desktop total length stays static on ticks: $controls")

        assertEquals(0, moreOpen["player"] ?: 0, "player rebuilt with More open: $moreOpen")
        assertEquals(0, moreOpen["controls"] ?: 0, "controls rebuilt with More open: $moreOpen")
        assertEquals(0, moreOpen["extrasSlot"] ?: 0, "extrasSlot rebuilt with More open: $moreOpen")

        assertEquals(0, tvSkip["player"] ?: 0, "tv player body rebuilt on ticks: $tvSkip")
        assertEquals(0, tvSkip["skipButton"] ?: 0, "skipButton pill rebuilt on ticks: $tvSkip")
        assertEquals(25, tvSkip["skipProgress"] ?: 0, "skipProgress bar should track position ticks: $tvSkip")
        assertEquals(5, tvSkip["remaining"] ?: 0, "tv remaining clock should update 1x/sec: $tvSkip")

        assertEquals(0, menuOpen["player"] ?: 0, "player rebuilt while subtitles menu open: $menuOpen")
        assertEquals(0, menuOpen["menu"] ?: 0, "subtitles menu rebuilt on ticks: $menuOpen")

        assertEquals(0, soundMenu["player"] ?: 0, "player rebuilt while sound menu open: $soundMenu")
        assertEquals(0, soundMenu["menu"] ?: 0, "sound menu rebuilt on ticks: $soundMenu")
    }
}
