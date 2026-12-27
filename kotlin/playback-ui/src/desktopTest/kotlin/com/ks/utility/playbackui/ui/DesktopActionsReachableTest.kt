package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.Track
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.SoundMode
import com.ks.utility.playbackui.SoundState
import com.ks.utility.playbackui.player.PlayerAction
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec 51 verification:
 * - Every action from the previous desktop bar stays reachable (bar or More menu).
 * - Distinct Fill/Fit vs Full-screen icons (Page 52 §C binding rule).
 * - No Search or Home button in the player.
 * - D6 corner HUD hints produced for volume, mute, speed, and seek without raising the full bar.
 */
@OptIn(InternalComposeUiApi::class)
class DesktopActionsReachableTest {
    private val playing = PlaybackState(
        PlaybackStatus.Paused,
        MediaRef("file:///e4.mkv", "e4.mkv"),
        754_000,
        2_080_000,
        hasVideo = true,
        audioTracks = listOf(Track(1, language = "hi"), Track(2, language = "en")),
        audioTrackId = 1,
        subtitleTracks = listOf(Track(3, language = "en")),
        subtitleTrackId = 3,
    )
    private val episodes = EpisodeList(
        listOf(
            EpisodeItem("e3", "Ep 3"),
            EpisodeItem("e4", "Ep 4"),
            EpisodeItem("e5", "Ep 5"),
        ),
        1,
    )
    private val sound = SoundState(SoundMode.Auto, SoundMode.Cinema, bass = 2, dialogue = 2, output = AudioOutput.Headphones)
    private val state = PlayerUiState(playing, episodes, sound = sound)

    private fun collectNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val all = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            all += node
            node.children.forEach(::walk)
        }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return all
    }

    private fun labels(nodes: List<SemanticsNode>): Set<String> = buildSet {
        for (n in nodes) {
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach(::add)
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
        }
    }

    private fun withScene(moreOpen: Boolean = false, volumeOpen: Boolean = false, block: (List<SemanticsNode>, MutableList<PlayerEvent>, () -> Boolean) -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        val events = mutableListOf<PlayerEvent>()
        var extraClicked = false
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            ThemedPlayer(
                state = state,
                onEvent = { events += it },
                config = PlayerConfig(PlayerFormFactor.Desktop, reduceMotion = true, fullScreenButton = true, episodeMenu = true),
                slots = PlayerSlots(
                    video = { m, _ -> Box(m.background(Color(0xFF334155))) },
                    extras = { PlayerControlButton(PlayerIcons.PictureInPicture, "Picture in picture", { extraClicked = true }) },
                ),
                modifier = Modifier.fillMaxSize(),
                initialMoreOpen = moreOpen,
                initialVolumeOpen = volumeOpen,
            )
        }
        try {
            var time = 0L
            repeat(30) { time += 16_000_000L; scene.render(time) }
            block(collectNodes(scene), events) { extraClicked }
        } finally {
            scene.close()
            Locale.setDefault(before)
        }
    }

    @Test fun everyPreviousDesktopActionIsReachableAndNoSearchOrHomeExists() {
        withScene { nodes, _, _ ->
            val seen = labels(nodes)
            for (required in listOf("Close video", "Volume", "Back 10 seconds", "Play", "Forward 10 seconds", "Subtitles", "More", "Full screen")) {
                assertTrue(required in seen, "missing bar action '$required' in $seen")
            }
            assertFalse("Search" in seen, "Search must not be in the player (Page 52 §C)")
            assertFalse("Home" in seen, "Home must not be in the player (Page 52 §C)")
        }

        withScene(volumeOpen = true) { nodes, events, _ ->
            val seen = labels(nodes)
            assertTrue("Mute" in seen, "Mute must be inside volume popover: $seen")
            val mute = nodes.first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Mute") == true &&
                    (it.config.getOrNull(SemanticsActions.OnClick) != null || it.parent?.config?.getOrNull(SemanticsActions.OnClick) != null)
            }
            val click = mute.config.getOrNull(SemanticsActions.OnClick) ?: mute.parent!!.config.getOrNull(SemanticsActions.OnClick)!!
            click.action?.invoke()
            assertTrue(PlayerEvent.SetMuted(true) in events, "clicking Mute should emit SetMuted(true): $events")
        }

        withScene(moreOpen = true) { nodes, _, extraClicked ->
            val seen = labels(nodes)
            for (required in listOf("Sound", "Audio", "Playback speed", "Episodes", "Previous episode", "Next episode", "Fill screen", "Picture in picture")) {
                assertTrue(required in seen, "missing More action '$required' in $seen")
            }
            val pip = nodes.first {
                val matches = it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Picture in picture") == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Picture in picture" } == true
                matches && (it.config.getOrNull(SemanticsActions.OnClick) != null || it.parent?.config?.getOrNull(SemanticsActions.OnClick) != null)
            }
            val click = pip.config.getOrNull(SemanticsActions.OnClick) ?: pip.parent!!.config.getOrNull(SemanticsActions.OnClick)!!
            click.action?.invoke()
            assertTrue(extraClicked(), "host extra (PiP) inside More must stay clickable")
        }
    }

    @Test fun fillAndFullScreenIconsAreDistinctAndDesktopHudCoversD6() {
        assertNotEquals(PlayerIcons.FillScreen.root, PlayerIcons.FullScreen.root, "FillScreen and FullScreen must have distinct paths")
        assertNotEquals(PlayerIcons.FitScreen.root, PlayerIcons.ExitFullScreen.root, "FitScreen and ExitFullScreen must have distinct paths")
        assertNotEquals(PlayerIcons.FrameBack.root, PlayerIcons.Previous.root, "FrameBack must have its own icon")
        assertNotEquals(PlayerIcons.FrameForward.root, PlayerIcons.Next.root, "FrameForward must have its own icon")
        assertNotEquals(PlayerIcons.AbRepeat.root, PlayerIcons.Back10.root, "AbRepeat must have its own icon")

        assertEquals(GestureHint.Volume(85), desktopHudHint(PlayerAction.VolumeUp, playing.copy(volume = 80)))
        assertEquals(GestureHint.Volume(75), desktopHudHint(PlayerAction.VolumeDown, playing.copy(volume = 80)))
        assertEquals(GestureHint.Muted(true), desktopHudHint(PlayerAction.ToggleMute, playing.copy(muted = false)))
        assertEquals(GestureHint.Speed(1.25f), desktopHudHint(PlayerAction.Faster, playing.copy(speed = 1f)))
        assertTrue(desktopHudHint(PlayerAction.SeekForward, playing) is GestureHint.Seek)
        assertNull(desktopHudHint(PlayerAction.TogglePlay, playing))
    }
}
