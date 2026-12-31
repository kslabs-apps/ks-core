package com.ks.utility.playbackui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.player.Chapter
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.Track
import com.ks.utility.playbackui.PlayerConfig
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
import kotlin.test.assertTrue

/** Regression tests for the D90 Sound Panel, desktop quick chips, duration toggle, and inspector. */
@OptIn(InternalComposeUiApi::class)
class SoundAndControlsTest {
    private val playing = PlaybackState(
        status = PlaybackStatus.Paused,
        media = MediaRef("file:///film.mkv", "film.mkv"),
        positionMs = 754_000L,
        durationMs = 2_080_000L,
        hasVideo = true,
        audioTracks = listOf(Track(1, language = "en")),
        audioTrackId = 1,
        chapters = listOf(Chapter("Intro", 300_000L)),
    )

    private fun collectNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val all = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            all += node
            node.children.forEach(::walk)
        }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return all
    }

    private fun texts(nodes: List<SemanticsNode>): Set<String> = buildSet {
        for (n in nodes) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
        }
    }

    private fun descriptions(nodes: List<SemanticsNode>): Set<String> = buildSet {
        for (n in nodes) {
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach(::add)
        }
    }

    private fun withLocale(lang: String, block: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(lang))
        try {
            block()
        } finally {
            Locale.setDefault(before)
        }
    }

    private fun renderNodes(
        form: PlayerFormFactor,
        state: PlayerUiState,
        menu: Menu? = null,
        inspector: Boolean = false,
        block: (ImageComposeScene, () -> List<SemanticsNode>, (Int) -> Unit) -> Unit,
    ) {
        val scene = ImageComposeScene(1280, 720, Density(if (form == PlayerFormFactor.Tv) 4f / 3f else 1f)) {
            ThemedPlayer(
                state = state,
                onEvent = {},
                config = PlayerConfig(form, reduceMotion = true, fullScreenButton = true),
                slots = PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF334155))) }),
                modifier = Modifier.fillMaxSize(),
                initialMenu = menu,
                initialInspector = inspector,
            )
        }
        try {
            var time = 0L
            fun pump(frames: Int = 20) {
                repeat(frames) {
                    time += 16_000_000L
                    scene.render(time)
                }
            }
            pump(24)
            block(scene, { collectNodes(scene) }, ::pump)
        } finally {
            scene.close()
        }
    }

    @Test fun soundPanelAvoidsUppercaseAndShowsDspBadgeOnlyWhenActive() {
        for ((lang, movieHeading, musicHeading, badge) in listOf(
            listOf("en", "For movies and shows", "For music", "PCM DSP active"),
            listOf("hi", "फ़िल्मों और शो के लिए", "संगीत के लिए", "PCM DSP सक्रिय"),
        )) {
            withLocale(lang) {
                val activeSound = SoundState(SoundMode.Night, SoundMode.Night, output = AudioOutput.TvSpeakers, passthrough = false)
                renderNodes(PlayerFormFactor.Tv, PlayerUiState(playing, sound = activeSound), menu = Menu.Sound) { _, nodes, _ ->
                    val seen = texts(nodes())
                    assertTrue(movieHeading in seen, "$lang missing sentence-case heading '$movieHeading' in $seen")
                    assertTrue(musicHeading in seen, "$lang missing sentence-case heading '$musicHeading' in $seen")
                    assertTrue(badge in seen, "$lang missing DSP badge '$badge' in $seen")
                }

                val passthroughSound = activeSound.copy(passthrough = true)
                renderNodes(PlayerFormFactor.Tv, PlayerUiState(playing, sound = passthroughSound), menu = Menu.Sound) { _, nodes, _ ->
                    val seen = texts(nodes())
                    assertFalse(badge in seen, "$lang DSP badge must hide during passthrough: $seen")
                }

                val desktopNight = SoundState(SoundMode.Night, SoundMode.Night, output = null, toneOnly = true)
                renderNodes(PlayerFormFactor.Desktop, PlayerUiState(playing, sound = desktopNight), menu = Menu.Sound) { _, nodes, _ ->
                    val seen = texts(nodes())
                    assertFalse(badge in seen, "$lang DSP badge must hide when output is null: $seen")
                    val expectedToneDesc = if (lang == "hi") "गहरा शोर धीमा, आवाज़ें साफ़" else "Rumble softened, voices lifted"
                    assertTrue(expectedToneDesc in seen, "$lang missing desktop tone-only Night description in $seen")
                }
            }
        }
    }

    @Test fun desktopHudExposesDirectSoundAndSpeedChipsAndDurationToggle() {
        withLocale("en") {
            val sound = SoundState(SoundMode.Night, SoundMode.Night, output = null, toneOnly = true)
            renderNodes(PlayerFormFactor.Desktop, PlayerUiState(playing, sound = sound)) { _, nodes, pump ->
                val list = nodes()
                val descs = descriptions(list)
                assertTrue("Sound: Night mode" in descs, "direct Sound pill missing: $descs")
                assertTrue("Playback speed: 1×" in descs, "direct Speed chip missing: $descs")
                assertTrue("Toggle remaining time" in descs, "duration toggle missing: $descs")
                assertTrue("34:40" in texts(list), "initial desktop duration must be total length: ${texts(list)}")

                // Toggle right-hand readout to remaining + ends-at time.
                val toggle = list.first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Toggle remaining time") == true
                }
                toggle.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                pump(8)
                val afterToggle = texts(nodes())
                assertTrue(afterToggle.any { it.startsWith("−22:06") }, "expected remaining time after click, got $afterToggle")

                // Click direct Sound pill to open Sound panel in 1 click.
                val soundBtn = nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Sound: Night mode") == true
                }
                soundBtn.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                pump(12)
                assertTrue("Custom equalizer…" in texts(nodes()), "direct Sound pill should open Sound panel")
            }
        }
    }

    @Test fun inspectorKeyBindingAndOverlayRenderInEnAndHi() {
        assertEquals(PlayerAction.ToggleInspector, actionForKey(Key.I, metaOrCtrl = true))
        assertEquals(PlayerAction.ToggleInspector, actionForKey(Key.I, tvControlsShown = true, metaOrCtrl = true))

        val sound = SoundState(SoundMode.Night, SoundMode.Night, output = AudioOutput.TvSpeakers)
        for ((lang, expectedLabels) in listOf(
            "en" to listOf("Playback inspector", "Resolution", "Codec", "FPS", "Dropped frames"),
            "hi" to listOf("प्लेबैक जानकारी", "रेज़ोल्यूशन", "कोडेक", "FPS", "छूटे फ़्रेम"),
        )) {
            withLocale(lang) {
                renderNodes(PlayerFormFactor.Desktop, PlayerUiState(playing, sound = sound), inspector = true) { _, nodes, _ ->
                    val seen = texts(nodes())
                    for (expected in expectedLabels) {
                        assertTrue(expected in seen, "$lang inspector missing '$expected' in $seen")
                    }
                }
            }
        }
    }
}
