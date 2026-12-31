package com.ks.utility.playbackui.ui

import com.ks.utility.playbackengine.ui.LocalSubtitleBottomInset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.player.MediaRef
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.Track
import com.ks.utility.playbackui.BrightnessControl
import com.ks.utility.playbackui.EpisodeItem
import com.ks.utility.playbackui.EpisodeList
import com.ks.utility.playbackui.ExternalSubtitle
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.NextEpisodeCard
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.ui.PlayerControlButton
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerTheme
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.ResumePrompt
import com.ks.utility.playbackui.SongDetails
import com.ks.utility.playbackui.SoundMode
import com.ks.utility.playbackui.SoundState
import com.ks.utility.playbackui.player.PlayerAction
import com.ks.utility.playbackui.resources.Res
import com.ks.utility.playbackui.resources.player_picture_in_picture
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The screen drawn without a window, at the sizes of the approved mockups, and driven by keys.
 * The pictures are written to build/screens to be compared with them.
 */
@OptIn(InternalComposeUiApi::class)
class ScreenTest {
    private val playing = PlaybackState(
        PlaybackStatus.Playing, MediaRef("file:///e4.mkv", "e4.mkv"), 754_000, 2_080_000, hasVideo = true,
        audioTracks = listOf(Track(1, language = "hi"), Track(2, language = "en")), audioTrackId = 1,
        subtitleTracks = listOf(Track(3, language = "en"), Track(4, "SDH", "en"), Track(5, language = "hi"), Track(6, language = "ta")),
        subtitleTrackId = 3,
    )
    private val list = EpisodeList(
        listOf(
            EpisodeItem("e3", "The Letter", "Season 2 · Episode 3"), EpisodeItem("e4", "The Return", "Season 2 · Episode 4"),
            EpisodeItem("e5", "Episode 5 · Old Friends", "Season 2 · Episode 5", 2_520_000),
        ), 1,
    )
    private val intro = PlaybackMark(MarkKind.Intro, 58_000, 148_000)
    private val sound = SoundState(SoundMode.Auto, SoundMode.Cinema, bass = 4, dialogue = 6, output = AudioOutput.TvSpeakers)
    private val state = PlayerUiState(playing, list, marks = listOf(intro), sound = sound, outsideSubtitles = listOf(ExternalSubtitle("file:///e4.hi.srt", "hi")))

    private class Screen(
        form: PlayerFormFactor, state: PlayerUiState, menu: Menu? = null, help: Boolean = false, equalizer: Boolean = false,
        pause: Boolean = false,
        /** The levels set; the app hands over a new control at every recomposition, as some do. */
        levels: MutableList<Float>? = null,
    ) : AutoCloseable {
        /** What the screen is shown; a test changes it as the player would. */
        var shown by mutableStateOf(state)
        val events = mutableListOf<PlayerEvent>()
        private val size = when (form) {
            PlayerFormFactor.Phone -> Triple(844, 390, 1f)
            // A TV draws 960 × 540 dp on its 1280 × 720 (or finer) picture.
            PlayerFormFactor.Tv -> Triple(1280, 720, 4f / 3)
            PlayerFormFactor.Desktop -> Triple(1280, 800, 1f)
        }
        private var time = 0L
        val scene = ImageComposeScene(size.first, size.second, Density(size.third)) {
            ThemedPlayer(
                shown, { events += it }, PlayerConfig(form, reduceMotion = true, fullScreenButton = true, subtitleLanguages = listOf("hi", "en"), pauseWhilePanelOpen = pause,
                    brightness = levels?.let { set ->
                        object : BrightnessControl {
                            override fun current() = 0.5f
                            override fun set(level: Float) { set += level }
                        }
                    }),
                PlayerSlots(
                    video = { m, _ -> Box(m.background(Color(0xFF45546A))) },
                    extras = { PlayerControlButton(PlayerIcons.Settings, "App", {}) },
                    artwork = { _, m -> Box(m.background(Color(0xFF4A5A6E))) },
                ),
                Modifier.fillMaxSize(), initialMenu = menu, initialHelp = help, initialEqualizer = equalizer,
            )
        }

        fun frames(count: Int = 20): org.jetbrains.skia.Image {
            repeat(count) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
            return scene.render(time)
        }

        fun press(key: Key) {
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(key, KeyEventType.KeyUp))
            frames(8)
        }

        /** Whether the screen took the key. */
        fun key(key: Key, type: KeyEventType): Boolean =
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(key, type))

        /** A finger: down at [from], along to [to] and, unless [hold], lifted there. */
        fun drag(from: Offset, to: Offset = from, hold: Boolean = false) {
            touch(PointerEventType.Press, from)
            if (to != from) for (step in 1..10) touch(PointerEventType.Move, from + (to - from) * (step / 10f))
            if (!hold) touch(PointerEventType.Release, to)
        }

        fun touch(type: PointerEventType, at: Offset) {
            scene.sendPointerEvent(type, at, timeMillis = time / 1_000_000, type = PointerType.Touch)
            frames(2)
        }

        val actions get() = events.filter { it != PlayerEvent.UserInput && it !is PlayerEvent.SetHudVisible }
        override fun close() = scene.close()
    }

    private fun save(name: String, image: org.jetbrains.skia.Image) {
        val png = checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes
        File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(png)
    }

    private fun draw(name: String, form: PlayerFormFactor, state: PlayerUiState, menu: Menu? = null, help: Boolean = false, equalizer: Boolean = false) =
        Screen(form, state, menu, help, equalizer).use { screen ->
            val image = screen.frames(60)
            val out = File("build/screens").apply { mkdirs() }
            val png = checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes
            File(out, "${form.name.lowercase()}-$name.png").writeBytes(png)
            assertTrue(png.size > 5_000, "$name on $form drew almost nothing")
        }

    @Test fun everyStateDrawsAtTheMockupSizes() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            for (form in PlayerFormFactor.entries) {
                draw("controls", form, state)
                draw("resume", form, state.copy(resume = ResumePrompt(754_000, 2_080_000)))
                draw("skip-intro", form, state.copy(playback = playing.copy(positionMs = 114_000), skippable = intro))
                draw("next-card", form, state.copy(nextEpisode = NextEpisodeCard(list.items[2], 7, startsAfterIntro = true)))
                draw("subtitles", form, state, Menu.Subtitles)
                draw("speed", form, state, Menu.Speed)
                draw("sound", form, state, Menu.Sound)
                if (form == PlayerFormFactor.Desktop) {
                    draw("sound-tone-only", form, state.copy(sound = sound.copy(playing = SoundMode.Original, toneOnly = true, output = null)), Menu.Sound)
                }
                draw("equalizer", form, state.copy(sound = sound.copy(playing = SoundMode.Custom, equalizer = listOf(4, 5, 2, 0, -2, 0, 3, 4, 2, 0))), Menu.Sound, equalizer = true)
                draw("still-watching", form, state.copy(askStillWatching = true))
                draw("error", form, state.copy(playback = playing.copy(status = PlaybackStatus.Error, error = PlayerError.Network, timedOut = true)))
            }
            draw("keys", PlayerFormFactor.Desktop, state, help = true)
            Locale.setDefault(Locale.forLanguageTag("hi"))
            draw("subtitles-hindi", PlayerFormFactor.Tv, state, Menu.Subtitles)
            draw("sound-hindi", PlayerFormFactor.Tv, state, Menu.Sound)
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test fun desktopKeysSendEvents() {
        Screen(PlayerFormFactor.Desktop, state).use { s ->
            s.frames()
            s.press(Key.Spacebar); s.press(Key.DirectionRight); s.press(Key.S); s.press(Key.N); s.press(Key.P); s.press(Key.Escape)
            assertEquals(
                listOf(PlayerEvent.TogglePlay, PlayerEvent.SeekStep(true), PlayerEvent.Skip, PlayerEvent.Next, PlayerEvent.Previous, PlayerEvent.Close),
                s.actions,
            )
        }
    }

    @Test fun backClosesAnOpenListBeforeItLeaves() {
        for (form in listOf(PlayerFormFactor.Tv, PlayerFormFactor.Desktop)) {
            val back = if (form == PlayerFormFactor.Tv) Key.Back else Key.Escape
            Screen(form, state, Menu.Subtitles).use { s ->
                s.frames(40)
                s.press(back)
                assertEquals(emptyList<PlayerEvent>(), s.actions, "the first Back closes the list on $form")
                repeat(2) { s.press(back) }
                assertEquals<PlayerEvent?>(PlayerEvent.Close, s.actions.firstOrNull(), "$form")
            }
        }
    }

    // issue: KU-001
    @Test fun bothHalvesOfBackAreTakenSoAndroidAddsNoBackOfItsOwn() {
        for (form in listOf(PlayerFormFactor.Tv, PlayerFormFactor.Phone)) {
            Screen(form, state, Menu.Subtitles).use { s ->
                s.frames(40)
                assertTrue(s.key(Key.Back, KeyEventType.KeyDown), "$form")
                s.frames(8)
                assertTrue(s.key(Key.Back, KeyEventType.KeyUp), "$form")
                assertEquals(emptyList<PlayerEvent>(), s.actions, "$form")
            }
        }
    }

    @Test fun cOpensTheSubtitlesAndOkChoosesTheCurrentLine() {
        Screen(PlayerFormFactor.Desktop, state).use { s ->
            s.frames()
            s.press(Key.C); s.frames(20)
            s.press(Key.Enter)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.SelectSubtitleTrack(3)), s.actions)
        }
    }

    @Test fun okChoosesASoundModeAndHeldItComparesWithoutChoosing() {
        Screen(PlayerFormFactor.Tv, state, Menu.Sound).use { s ->
            s.frames(40)
            s.press(Key.DirectionCenter)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.SelectSound(SoundMode.Cinema)), s.actions)
        }
        Screen(PlayerFormFactor.Tv, state, Menu.Sound).use { s ->
            s.frames(40)
            s.key(Key.DirectionCenter, KeyEventType.KeyDown)
            // Longer than the hold: frames also pass the clock.
            s.frames(120)
            s.key(Key.DirectionCenter, KeyEventType.KeyUp)
            s.frames(10)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.CompareSound(true), PlayerEvent.CompareSound(false)), s.actions)
        }
    }

    @Test fun onTvTheEqualizerMovesWithTheArrowsAndBackReturnsToTheModes() {
        val custom = state.copy(sound = sound.copy(playing = SoundMode.Custom, equalizer = List(10) { 0 }))
        Screen(PlayerFormFactor.Tv, custom, Menu.Sound, equalizer = true).use { s ->
            s.frames(40)
            s.press(Key.DirectionRight); s.press(Key.DirectionLeft)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.SetBand(0, 1), PlayerEvent.SetBand(0, -1)), s.actions)
            s.press(Key.Back); s.press(Key.Back)
            // Closing the panel only ends any comparison: the player stays.
            assertEquals(listOf<PlayerEvent>(PlayerEvent.CompareSound(false)), s.actions.drop(2))
        }
    }

    @Test fun optionHeldComparesOnAComputer() {
        Screen(PlayerFormFactor.Desktop, state, Menu.Sound).use { s ->
            s.frames(40)
            s.key(Key.AltLeft, KeyEventType.KeyDown); s.key(Key.AltLeft, KeyEventType.KeyUp)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.CompareSound(true), PlayerEvent.CompareSound(false)), s.actions)
        }
    }

    private val many = playing.copy(
        subtitleTracks = listOf("hi", "hi", "en", "en", "ar", "zh", "zh", "zh", "da", "nl", "fi", "fr", "de", "el", "he", "hu", "id", "it", "ja", "ko", "ms", "no", "pl", "pt")
            .mapIndexed { i, code -> Track(100 + i, language = code) },
        subtitleTrackId = 100,
    )

    @Test fun theGroupedSubtitleListDrawsAndMovesByLetter() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            val long = state.copy(playback = many, outsideSubtitles = emptyList())
            for (form in PlayerFormFactor.entries) draw("subtitles-many", form, long, Menu.Subtitles)
            Screen(PlayerFormFactor.Tv, long, Menu.Subtitles).use { s ->
                s.frames(40)
                // Right: the first of all languages (Arabic). Right again: Chinese, which opens.
                s.press(Key.DirectionRight); s.press(Key.DirectionCenter)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.SelectSubtitleTrack(104)), s.actions)
            }
            Screen(PlayerFormFactor.Tv, long, Menu.Subtitles).use { s ->
                s.frames(40)
                s.press(Key.DirectionRight); s.press(Key.DirectionRight)
                s.press(Key.DirectionCenter)
                assertEquals(emptyList<PlayerEvent>(), s.actions, "a language with several tracks opens, choosing nothing")
                s.press(Key.DirectionDown); s.press(Key.DirectionCenter)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.SelectSubtitleTrack(105)), s.actions)
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    // issue: KU-005
    @Test fun aFocusedLinesRingStandsClearOfTheLinesBesideIt() {
        // The chosen line (Hindi in both lists) has a ground of its own; the focus moves to the next.
        for (menu in listOf(Menu.Audio, Menu.Subtitles)) {
            Screen(PlayerFormFactor.Tv, state.copy(playback = playing.copy(subtitleTrackId = 5), outsideSubtitles = emptyList()), menu).use { s ->
                s.frames(40)
                s.press(Key.DirectionDown)
                val picture = Bitmap.makeFromImage(s.frames(20))
                val white = 0xFFFFFFFF.toInt()
                // The focused line: the rows of the picture with a long white run.
                val rows = (0 until picture.height).filter { y -> (picture.width / 2 until picture.width).count { picture.getColor(it, y) == white } > 150 }
                assertTrue(rows.isNotEmpty(), "$menu: no focused line")
                val left = (picture.width / 2 until picture.width).first { picture.getColor(it, rows.first() + 20) == white }
                val x = left + 14
                val top = (rows.first() downTo 0).takeWhile { picture.getColor(x, it) == white }.last()
                val panel = 0xFF161B22.toInt()
                val above = (1..14).map { picture.getColor(x, top - it) }
                // 4 clear, 4 of ring, then panel again before the chosen line's ground.
                assertTrue(above[5] != panel && above[6] != panel, "$menu: no ring where it belongs: ${above.map(Integer::toHexString)}")
                assertEquals(panel, above[8], "$menu: the ring reaches the line above: ${above.map(Integer::toHexString)}")
                assertTrue(above.drop(10).any { it != panel }, "$menu: the chosen line above was not found: ${above.map(Integer::toHexString)}")
            }
        }
    }

    // issue: KU-006
    @Test fun onAPhoneTheSeekBarSeeksToWhereTheFingerLeavesIt() {
        // The bar's row, and its ends: where the played part and the whole bar are drawn.
        fun Screen.bar(): Triple<Float, Float, Float> {
            val picture = Bitmap.makeFromImage(frames(30))
            val accent = 0xFF4C8DFF.toInt()
            val y = (picture.height - 1 downTo picture.height / 2).first { row -> (0 until picture.width).count { picture.getColor(it, row) == accent } > 100 }
            return Triple(y.toFloat() - 2, 33f, picture.width - 33f)
        }
        fun Screen.seeks() = actions.filterIsInstance<PlayerEvent.SeekTo>().map { it.positionMs.toFloat() / playing.durationMs }
        fun Screen.playedAt(x: Float, y: Float) = Bitmap.makeFromImage(frames(4)).getColor(x.toInt(), y.toInt() + 2) == 0xFF4C8DFF.toInt()

        // A drag: it ends where it was released, and the thumb stays there while the position catches up.
        Screen(PlayerFormFactor.Phone, state.copy(marks = emptyList())).use { s ->
            val (y, left, right) = s.bar()
            val at = { f: Float -> Offset(left + (right - left) * f, y) }
            s.drag(at(754f / 2080), at(0.8f))
            assertEquals(0.8f, s.seeks().last(), 0.02f, "${s.seeks()}")
            assertTrue(s.seeks().all { it >= 0.33f }, "${s.seeks()}")
            s.frames(20)
            assertEquals(0.8f, s.seeks().last(), 0.02f, "a second seek followed: ${s.seeks()}")
            assertTrue(s.playedAt(at(0.7f).x, y), "the bar sprang back")
        }
        // Backwards, and from anywhere on the bar.
        Screen(PlayerFormFactor.Phone, state.copy(marks = emptyList())).use { s ->
            val (y, left, right) = s.bar()
            s.drag(Offset(left + (right - left) * 0.7f, y), Offset(left + (right - left) * 0.1f, y + 6))
            assertEquals(0.1f, s.seeks().last(), 0.02f, "${s.seeks()}")
        }
        // A tap, a finger's width above the line.
        Screen(PlayerFormFactor.Phone, state).use { s ->
            val (y, left, right) = s.bar()
            s.drag(Offset(left + (right - left) * 0.25f, y - 18))
            assertEquals(0.25f, s.seeks().last(), 0.02f, "${s.seeks()}")
        }
        // Held longer than the controls stay: they stay, and holding is not the long press for 2×.
        Screen(PlayerFormFactor.Phone, state).use { s ->
            val (y, left, right) = s.bar()
            val to = Offset(left + (right - left) * 0.6f, y)
            s.drag(Offset(left + (right - left) * 0.4f, y), to, hold = true)
            s.frames(800)
            assertTrue(s.playedAt(left + (right - left) * 0.5f, y), "the controls went")
            s.touch(PointerEventType.Release, to)
            assertEquals(0.6f, s.seeks().last(), 0.02f, "${s.seeks()}")
            assertTrue(s.actions.none { it is PlayerEvent.SetSpeed }, "${s.actions}")
        }
        // A drag on the picture still seeks from where playback is.
        Screen(PlayerFormFactor.Phone, state).use { s ->
            s.frames(30)
            s.drag(Offset(300f, 130f), Offset(500f, 130f))
            val moved = s.actions.filterIsInstance<PlayerEvent.SeekTo>().single().positionMs - playing.positionMs
            assertTrue(moved in 15_000..25_000, "$moved")
        }
    }

    @Test fun aPanelPausesPlaybackAndClosingItPlaysOn() {
        val paused = state.copy(playback = playing.copy(status = PlaybackStatus.Paused))
        for (menu in listOf(Menu.Audio, Menu.Subtitles, Menu.Speed)) {
            Screen(PlayerFormFactor.Tv, state, menu, pause = true).use { s ->
                s.frames(30)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay), s.actions, "$menu opens")
                s.shown = paused
                s.press(Key.Back); s.frames(30)
                assertEquals(2, s.actions.count { it == PlayerEvent.TogglePlay }, "$menu closes: ${s.actions}")
            }
            // Paused before: it stays paused.
            Screen(PlayerFormFactor.Tv, paused, menu, pause = true).use { s ->
                s.frames(30); s.press(Key.Back); s.frames(90)
                assertFalse(PlayerEvent.TogglePlay in s.actions, "$menu over a paused video: ${s.actions}")
            }
        }
        // Closed before the pause is reported: it still plays on once it is.
        Screen(PlayerFormFactor.Tv, state, Menu.Audio, pause = true).use { s ->
            s.frames(30); s.press(Key.Back)
            s.shown = paused
            s.frames(30)
            assertEquals(2, s.actions.size, "${s.actions}")
        }
        // A tap outside closes the panel on a phone too.
        Screen(PlayerFormFactor.Phone, state, Menu.Subtitles, pause = true).use { s ->
            s.frames(30)
            s.shown = paused
            s.drag(Offset(20f, 200f)); s.frames(30)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay, PlayerEvent.TogglePlay), s.actions)
        }
        // Another video by then, the list of episodes, the Sound panel, and an app that switched it off: left alone.
        Screen(PlayerFormFactor.Tv, state, Menu.Audio, pause = true).use { s ->
            s.frames(30)
            s.shown = paused.copy(playback = paused.playback.copy(media = MediaRef("file:///e5.mkv", "e5.mkv")))
            s.press(Key.Back); s.frames(30)
            assertEquals(1, s.actions.size, "${s.actions}")
        }
        for ((menu, on) in listOf(Menu.Episodes to true, Menu.Sound to true, Menu.Audio to false)) {
            Screen(PlayerFormFactor.Tv, state, menu, pause = on).use { s ->
                s.frames(30); s.press(Key.Back); s.frames(30)
                assertFalse(PlayerEvent.TogglePlay in s.actions, "$menu, $on: ${s.actions}")
            }
        }
    }

    // issue: KU-007
    @Test fun aPhonesLevelBarFollowsTheFingerAndGoesFiveSecondsAfterIt() {
        // The bar's white fill, beside the middle of the picture on one side.
        fun Screen.white(left: Boolean): Int {
            val picture = Bitmap.makeFromImage(frames(4))
            val columns = if (left) 0 until 130 else picture.width - 130 until picture.width
            return (100 until 290).sumOf { y -> columns.count { picture.getColor(it, y) == 0xFFFFFFFF.toInt() } }
        }
        for (left in listOf(true, false)) {
            val levels = mutableListOf<Float>()
            Screen(PlayerFormFactor.Phone, state, levels = levels).use { s ->
                s.frames(800) // the controls are gone
                val x = if (left) 250f else 600f
                fun set() = if (left) levels.size else s.actions.count { it is PlayerEvent.SetVolume }
                s.touch(PointerEventType.Press, Offset(x, 300f))
                s.touch(PointerEventType.Move, Offset(x, 250f))
                val first = set()
                assertTrue(first > 0, "$left")
                // Playback moves on during the drag, so the app recomposes.
                s.shown = state.copy(playback = playing.copy(positionMs = 900_000, volume = 60))
                s.frames(10)
                s.touch(PointerEventType.Move, Offset(x, 180f))
                s.touch(PointerEventType.Move, Offset(x, 150f))
                assertTrue(set() > first, "$left: the drag was dropped by a recomposition")
                s.frames(400) // a finger that rests keeps the bar
                assertTrue(s.white(left) > 300, "$left: no bar while dragging, ${s.white(left)}")
                s.touch(PointerEventType.Release, Offset(x, 150f))
                val lifted = System.nanoTime()
                fun until(ms: Long) { while ((System.nanoTime() - lifted) / 1_000_000 < ms) s.frames(10) }
                until(4_000)
                assertTrue(s.white(left) > 300, "$left: the bar went before it could be read")
                until(6_500)
                assertTrue(s.white(left) < 50, "$left: the bar stayed, ${s.white(left)}")
            }
        }
    }

    // issue: KU-019
    @Test fun aPhonesDragFromTheTopOrBottomEdgeIsTheSystems() {
        val levels = mutableListOf<Float>()
        Screen(PlayerFormFactor.Phone, state, levels = levels).use { s ->
            s.frames(800) // the controls are gone
            // Home, the shade and a sideways swipe along the bottom, on both halves.
            for (x in listOf(250f, 600f)) {
                s.drag(Offset(x, 389f), Offset(x, 200f))
                s.drag(Offset(x, 4f), Offset(x, 200f))
                s.drag(Offset(x, 375f), Offset(x + 150f, 375f))
            }
            assertEquals(emptyList<PlayerEvent>(), s.actions)
            assertEquals(emptyList<Float>(), levels)
            // Just inside the picture the same drags work.
            s.frames(800)
            s.drag(Offset(600f, 340f), Offset(600f, 200f))
            assertTrue(s.actions.any { it is PlayerEvent.SetVolume })
            s.frames(800)
            s.drag(Offset(250f, 50f), Offset(250f, 200f))
            assertTrue(levels.isNotEmpty())
        }
    }

    // issue: KU-021
    @Test fun theMediaPlayKeyOnlyPlaysAndThePauseKeyOnlyPauses() {
        val paused = state.copy(playback = playing.copy(status = PlaybackStatus.Paused))
        for (form in PlayerFormFactor.entries) {
            for ((shown, acting, idle) in listOf(Triple(state, Key.MediaPause, Key.MediaPlay), Triple(paused, Key.MediaPlay, Key.MediaPause))) {
                Screen(form, shown).use { screen ->
                    screen.frames()
                    screen.press(idle)
                    assertEquals(emptyList<PlayerEvent>(), screen.actions, "$idle on $form")
                    screen.press(acting)
                    screen.press(Key.MediaPlayPause)
                    assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay, PlayerEvent.TogglePlay), screen.actions, "$acting on $form")
                }
            }
        }
    }

    // issue: KU-025
    @Test fun longNamesEndInAnEllipsisAndBreakAtDots() {
        val long = "The.Good.Taste.Of.Rain.And.Thunder.2024.1080p.WEB-DL.DDP5.1.H.264-GROUP"
        val items = listOf(
            EpisodeItem("l1", "A very long song title that cannot fit on one line of the queue", song = SongDetails("Asha Rao", "First Rain")),
            EpisodeItem("l2", "River Road", song = SongDetails("Asha Rao", "First Rain")),
        )
        val queued = song.copy(episodes = EpisodeList(items, 0))
        for (form in PlayerFormFactor.entries) draw("long-queue", form, queued, menu = Menu.Episodes)
        val film = state.copy(episodes = EpisodeList(listOf(EpisodeItem("f1", long), EpisodeItem("f2", "Next")), 0), resume = ResumePrompt(754_000, 2_080_000))
        for (form in PlayerFormFactor.entries) draw("long-resume", form, film)
    }

    // issue: KU-026
    @Test fun theResumeAnswersStandSideBySideWithALargeSystemFont() {
        val before = Locale.getDefault()
        try {
            for ((width, height, density) in listOf(Triple(1280, 720, 4f / 3), Triple(1920, 1080, 2f), Triple(1280, 720, 1f))) {
                for (scale in listOf(1f, 1.3f)) {
                    val scene = ImageComposeScene(width, height, Density(density, fontScale = scale)) {
                        ThemedPlayer(
                            state.copy(resume = ResumePrompt(43_000, 3_260_000)), {}, PlayerConfig(PlayerFormFactor.Tv, reduceMotion = true),
                            PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }), Modifier.fillMaxSize(),
                        )
                    }
                    var time = 0L
                    repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                    val image = scene.render(time)
                    save("tv-resume-$width-$density-font$scale", image)
                    val pixels = Bitmap.makeFromImage(image)
                    // The white Resume button's rows: the other answer's grey is on the same rows when side by side.
                    val white = (0 until height).filter { y -> (0 until width).count { pixels.getColor(it, y) == 0xFFFFFFFF.toInt() } > width / 10 }
                    assertTrue(white.isNotEmpty(), "$width x $height, font $scale: no Resume button")
                    val middle = white[white.size / 2]
                    val greys = (0 until width).count { x -> val c = pixels.getColor(x, middle); (c and 0xFF) in 0x28..0x50 && ((c shr 8) and 0xFF) in 0x28..0x50 && ((c shr 16) and 0xFF) in 0x28..0x50 }
                    assertTrue(greys > width / 12, "$width x $height, font $scale: Start over is not beside Resume")
                    scene.close()
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    // issue: KU-027
    @Test fun theFillToastOnATvIsClearOfTheMiddleWhereSubtitlesStand() {
        val place = Offset(1204f, 636f)
        val scene = ImageComposeScene(1280, 720, Density(4f / 3)) {
            ThemedPlayer(
                state.copy(playback = playing.copy(status = PlaybackStatus.Paused)), {}, PlayerConfig(PlayerFormFactor.Tv, reduceMotion = true),
                PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }), Modifier.fillMaxSize(),
            )
        }
        var time = 0L
        fun frames() { repeat(20) { time += 16_000_000; scene.render(time); Thread.sleep(5) } }
        frames(); frames()
        val quiet = Bitmap.makeFromImage(scene.render(time))
        scene.sendPointerEvent(PointerEventType.Press, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
        frames()
        scene.sendPointerEvent(PointerEventType.Release, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
        val shown = scene.render(time)
        frames()
        val toast = Bitmap.makeFromImage(shown)
        save("tv-fill-toast", shown)
        // The middle band, where subtitles are lifted to above the controls, is as it was.
        val changed = (300 until 480).sumOf { y -> (300 until 980).count { x -> toast.getColor(x, y) != quiet.getColor(x, y) } }
        assertEquals(0, changed, "the toast covers the middle of the picture")
        scene.close()
    }

    // issue: KU-030
    @Test fun theFillToastOnAPhoneIsNotOverThePlayButton() {
        val scene = ImageComposeScene(844, 390, Density(1f)) {
            ThemedPlayer(
                state.copy(playback = playing.copy(status = PlaybackStatus.Paused)), {}, PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true),
                PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }), Modifier.fillMaxSize(),
            )
        }
        var time = 0L
        fun frames() { repeat(20) { time += 16_000_000; scene.render(time); Thread.sleep(5) } }
        frames(); frames()
        val quiet = Bitmap.makeFromImage(scene.render(time))
        // The fit and fill button, at the top right.
        val place = Offset(808f, 32f)
        scene.sendPointerEvent(PointerEventType.Press, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
        frames()
        scene.sendPointerEvent(PointerEventType.Release, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
        val shown = scene.render(time)
        val toast = Bitmap.makeFromImage(shown)
        save("phone-fill-toast", shown)
        // The middle, where the play and seek buttons are, is as it was.
        val changed = (140 until 260).sumOf { y -> (250 until 600).count { x -> toast.getColor(x, y) != quiet.getColor(x, y) } }
        assertEquals(0, changed, "the toast is over the middle buttons")
        scene.close()
    }

    @Test fun playIsOfferedOnlyOnceThePictureHasLoaded() {
        val paused = playing.copy(status = PlaybackStatus.Paused)
        for (form in PlayerFormFactor.entries) {
            val loading = state.copy(playback = paused.copy(pictureReady = false))
            draw("loading-picture", form, loading)
            Screen(form, loading).use { s ->
                s.frames()
                s.press(Key.Spacebar)
                s.press(Key.MediaPlay)
                s.press(Key.MediaPlayPause)
                assertEquals(emptyList<PlayerEvent>(), s.actions, "play was offered on $form while loading")
                // The picture arrives: the same keys play.
                s.shown = state.copy(playback = paused)
                s.frames()
                s.press(Key.MediaPlay)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay), s.actions, "play on $form after loading")
            }
            // Playing, or no picture (a song), is never held.
            Screen(form, state.copy(playback = playing.copy(pictureReady = false))).use { s ->
                s.frames()
                s.press(Key.MediaPause)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay), s.actions, "pause on $form while playing")
            }
        }
    }

    // issue: KU-031, KU-032
    @Test fun loadingShowsOnlyWhileNoFrameIsOnTheScreen() {
        val playingReady = playing.copy(pictureReady = true)
        // Frames rendered and playing: never loading, whatever buffering says, controls shown or not.
        for (controls in listOf(true, false)) {
            assertFalse(showsLoadingNotice(playingReady.copy(buffering = true), controls))
            assertFalse(showsLoadingNotice(playingReady, controls))
        }
        assertFalse(playingReady.loadingPicture)
        // No frame yet: loading, in the middle only when the controls (with their spinner) are hidden.
        val black = playing.copy(pictureReady = false, buffering = true)
        assertTrue(black.loadingPicture)
        assertTrue(showsLoadingNotice(black, controlsShown = false))
        assertFalse(showsLoadingNotice(black, controlsShown = true))
        // A song or audio file has no picture: the wait for data shows as before.
        assertTrue(showsLoadingNotice(playing.copy(hasVideo = false, buffering = true), controlsShown = true))
        assertFalse(showsLoadingNotice(playing.copy(hasVideo = false), controlsShown = false))
    }

    // issue: KU-032
    @Test fun aRebufferOfAPlayingPictureShowsNoLoadingPill() {
        for (form in PlayerFormFactor.entries) {
            val still = Screen(form, state.copy(playback = playing)).use { it.frames(30); Bitmap.makeFromImage(it.frames(30)) }
            Screen(form, state.copy(playback = playing.copy(buffering = true))).use { s ->
                s.frames(30)
                val shown = Bitmap.makeFromImage(s.frames(30))
                // The middle band, where the pill would stand, is as without the stall.
                val w = shown.width; val h = shown.height
                val changed = (h * 4 / 10 until h * 6 / 10).sumOf { y -> (w * 3 / 10 until w * 7 / 10).count { x -> shown.getColor(x, y) != still.getColor(x, y) } }
                assertEquals(0, changed, "a loading pill shows on $form at once")
            }
        }
    }

    @Test fun theFitAndFillButtonIsThereWhereverThereIsAPicture() {
        val musicVideo = song.copy(playback = song.playback.copy(hasVideo = true))
        // Where the button stands on each screen.
        val places = listOf(
            Triple(PlayerFormFactor.Phone, Triple(844, 390, 1f), Offset(808f, 32f)),
            Triple(PlayerFormFactor.Tv, Triple(1280, 720, 4f / 3), Offset(1204f, 636f)),
        )
        for ((form, size, place) in places) {
            // A TV's choices move with their number, so its songs are looked at in the pictures.
            val shownOnes = if (form == PlayerFormFactor.Tv) listOf("film" to state) else listOf("film" to state, "music-video" to musicVideo, "song" to song)
            for ((name, shown) in shownOnes) {
                var fill = false
                val scene = ImageComposeScene(size.first, size.second, Density(size.third)) {
                    ThemedPlayer(
                        // Paused, so the controls stay.
                        shown.copy(playback = shown.playback.copy(status = PlaybackStatus.Paused)), {},
                        PlayerConfig(form, reduceMotion = true, fullScreenButton = true),
                        PlayerSlots(video = { m, f -> fill = f; Box(m.background(Color(0xFF45546A))) }, extras = { PlayerControlButton(PlayerIcons.Settings, "App", {}) }),
                        Modifier.fillMaxSize(),
                    )
                }
                var time = 0L
                fun frames() { repeat(20) { time += 16_000_000; scene.render(time); Thread.sleep(5) } }
                fun tap() {
                    scene.sendPointerEvent(PointerEventType.Press, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
                    frames()
                    scene.sendPointerEvent(PointerEventType.Release, place, timeMillis = time / 1_000_000, type = PointerType.Touch)
                    frames()
                }
                frames(); frames()
                tap()
                save("fill-${form.name.lowercase()}-$name", scene.render(time))
                assertEquals(name != "song", fill, "$name on $form")
                if (name != "song") { tap(); assertFalse(fill, "$name on $form fits again") }
                scene.close()
            }
        }
    }

    @Test fun theAudioButtonIsThereWithOneTrackAndOpensTheList() {
        val one = state.copy(playback = playing.copy(audioTracks = listOf(Track(7, language = "en")), audioTrackId = 7))
        // A tap on it opens the list, which pauses.
        Screen(PlayerFormFactor.Phone, one, pause = true).use { s ->
            s.frames(40)
            s.drag(Offset(470f, 32f)); s.frames(30)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay), s.actions)
        }
        // The pictures: many buttons on an upright phone, in both languages, must stay on the screen.
        val before = Locale.getDefault()
        try {
            for (language in listOf("en", "hi")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                for ((name, shown) in listOf("one" to one, "two" to state)) {
                    draw("audio-$name-$language", PlayerFormFactor.Phone, shown)
                    draw("audio-$name-$language", PlayerFormFactor.Tv, shown)
                    draw("audio-$name-$language", PlayerFormFactor.Desktop, shown)
                    ImageComposeScene(360, 780, Density(1f)) {
                        ThemedPlayer(shown, {}, PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true, episodeMenu = true), PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }, extras = { PlayerControlButton(PlayerIcons.Settings, "App", {}) }), Modifier.fillMaxSize())
                    }.let { scene ->
                        var time = 0L
                        repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                        File("build/screens").apply { mkdirs() }.resolve("phone-upright-audio-$name-$language.png").writeBytes(checkNotNull(scene.render(time).encodeToData(EncodedImageFormat.PNG)).bytes)
                        scene.close()
                    }
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    // issue: KU-017, KU-018
    @Test fun anOnlyAudioTrackIsNamedByNumberAndSeveralByLanguage() {
        val unnamed = { number: Int -> "Track $number" }
        assertEquals(listOf("Track 1"), audioNames(listOf("eng"), unnamed))
        assertEquals(trackNames(listOf("eng", "hin"), unnamed), audioNames(listOf("eng", "hin"), unnamed))
        assertEquals(emptyList<String>(), audioNames(emptyList(), unnamed))
        val one = state.copy(playback = playing.copy(audioTracks = listOf(Track(7, language = "eng")), audioTrackId = 7))
        val sung = song.copy(playback = song.playback.copy(audioTracks = one.playback.audioTracks, audioTrackId = 7))
        val before = Locale.getDefault()
        try {
            for (language in listOf("en", "hi")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                for (form in PlayerFormFactor.entries) {
                    for ((name, shown) in listOf("film" to one, "song" to sung)) {
                        draw("only-audio-$name-$language", form, shown)
                        // One line over a flat picture is too small a file for draw's check.
                        Screen(form, shown, Menu.Audio).use { save("${form.name.lowercase()}-only-audio-list-$name-$language", it.frames(60)) }
                    }
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test fun resumeHasTheFocusSoOkResumes() {
        for (form in listOf(PlayerFormFactor.Tv, PlayerFormFactor.Desktop)) {
            Screen(form, state.copy(resume = ResumePrompt(754_000, 2_080_000))).use { s ->
                s.frames(40)
                s.press(if (form == PlayerFormFactor.Tv) Key.DirectionCenter else Key.Enter)
                assertEquals(listOf<PlayerEvent>(PlayerEvent.Resume), s.actions, "$form")
                s.press(if (form == PlayerFormFactor.Tv) Key.Back else Key.Escape)
                assertEquals<PlayerEvent?>(PlayerEvent.Close, s.actions.last())
            }
        }
    }

    // issue: KU-012
    @Test fun onTvTheResumeHintFollowsTheFocusedButton() {
        Screen(PlayerFormFactor.Tv, state.copy(resume = ResumePrompt(754_000, 2_080_000))).use { s ->
            /** The hint's row under the two buttons, saved as a picture too. */
            fun hint(name: String): List<Int> {
                val image = s.frames(40)
                save(name, image)
                val pixels = Bitmap.makeFromImage(image)
                return (490 until 525).flatMap { y -> (300 until 980).map { x -> pixels.getColor(x, y) } }
            }
            val resume = hint("tv-resume-hint")
            assertEquals(resume, hint("tv-resume-hint"))
            assertTrue(resume.toSet().size > 1, "no hint drawn")
            // A computer's Compose moves the focus with Tab; on a TV Android does it for the remote.
            s.press(Key.Tab)
            val startOver = hint("tv-resume-hint-start-over")
            assertTrue(startOver != resume, "the hint did not change with the focus")
            s.press(Key.DirectionCenter)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.StartOver), s.actions)
        }
    }

    @Test fun onTvOkPressesTheSkipButtonThatAppeared() {
        Screen(PlayerFormFactor.Tv, state.copy(skippable = intro)).use { s ->
            s.frames(40)
            s.press(Key.DirectionCenter)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.Skip), s.actions)
        }
    }

    @Test fun onTvTheNextCardTakesTheFocusAndBackKeepsTheCredits() {
        Screen(PlayerFormFactor.Tv, state.copy(nextEpisode = NextEpisodeCard(list.items[2], 9))).use { s ->
            s.frames(40)
            s.press(Key.DirectionCenter)
            s.press(Key.Back)
            assertEquals(listOf(PlayerEvent.PlayNextNow, PlayerEvent.WatchCredits), s.actions)
        }
    }

    // issue: KU-002
    @Test fun onTvThePlayKeyLeavesPlayFocused() {
        Screen(PlayerFormFactor.Tv, state).use { s ->
            s.frames(800) // longer than the controls stay
            s.press(Key.MediaPlayPause); s.frames(30)
            s.press(Key.DirectionCenter)
            assertEquals(listOf<PlayerEvent>(PlayerEvent.TogglePlay, PlayerEvent.TogglePlay), s.actions)
        }
    }

    // issue: KU-002
    @Test fun aPhoneHeldUprightAndItsPanels() {
        // Many languages, the chosen one far down: the list opens with it in sight.
        val codes = listOf("ar", "bn", "cs", "da", "de", "el", "es", "fi", "fr", "gu", "it", "ja", "kn", "ko", "ml", "mr", "pa", "sv", "ta", "te", "ur", "zu")
        val many = state.copy(playback = state.playback.copy(subtitleTrackId = codes.lastIndex), outsideSubtitles = codes.map { ExternalSubtitle("file:///$it.srt", it) })
        for ((name, menu) in listOf("upright" to null, "upright-sound" to Menu.Sound, "upright-subtitles" to Menu.Subtitles, "upright-far" to Menu.Subtitles)) {
            val shown = if (name != "upright-far") state else many.copy(
                playback = many.playback.copy(subtitleTracks = codes.mapIndexed { i, code -> Track(i, language = code) }), outsideSubtitles = emptyList(),
            )
            ImageComposeScene(412, 892, Density(1f)) {
                ThemedPlayer(shown, {}, PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true), PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }), Modifier.fillMaxSize(), initialMenu = menu)
            }.let { scene ->
                var time = 0L
                repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                File("build/screens").apply { mkdirs() }.resolve("phone-$name.png").writeBytes(checkNotNull(scene.render(time).encodeToData(EncodedImageFormat.PNG)).bytes)
                scene.close()
            }
        }
    }

    @Test fun mediaThatCannotBeSoughtSaysSoAndKeysStillReportATry() {
        draw("tv-not-seekable", PlayerFormFactor.Tv, state.copy(playback = playing.copy(seekable = false)))
        draw("phone-seek-failed", PlayerFormFactor.Phone, state.copy(playback = playing.copy(refusedSeeks = 1)))
        Screen(PlayerFormFactor.Desktop, state.copy(playback = playing.copy(seekable = false))).use { screen ->
            screen.frames()
            screen.press(Key.DirectionRight)
            // The player turns the step into the engine's seek, which refuses and counts it.
            assertEquals(listOf<PlayerEvent>(PlayerEvent.SeekStep(forward = true)), screen.actions)
        }
    }

    private val queue = EpisodeList(
        listOf(
            EpisodeItem("s1", "Monsoon Evening", song = SongDetails("Asha Rao", "First Rain")),
            EpisodeItem("s2", "River Road", song = SongDetails("Asha Rao", "First Rain")),
        ), 0,
    )
    private val song = state.copy(playback = playing.copy(hasVideo = false, subtitleTracks = emptyList(), subtitleTrackId = null), episodes = queue, marks = emptyList(), outsideSubtitles = emptyList())

    @Test fun aSongDrawsItsCoverAndAMusicVideoItsPicture() {
        for (form in PlayerFormFactor.entries) {
            draw("song", form, song)
            draw("song-queue", form, song, menu = Menu.Episodes)
            draw("song-video", form, song.copy(playback = song.playback.copy(hasVideo = true)))
        }
        ImageComposeScene(412, 892, Density(1f)) {
            ThemedPlayer(song, {}, PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true, episodeMenu = true), PlayerSlots(video = { m, _ -> Box(m.background(Color.Black)) }), Modifier.fillMaxSize())
        }.let { scene ->
            var time = 0L
            repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
            File("build/screens").apply { mkdirs() }.resolve("phone-upright-song.png").writeBytes(checkNotNull(scene.render(time).encodeToData(EncodedImageFormat.PNG)).bytes)
            scene.close()
        }
    }

    @Test fun onTvASongKeepsItsControlsAndBackLeaves() {
        Screen(PlayerFormFactor.Tv, song).use { screen ->
            screen.frames()
            // OK on the focused Play button, then Back, with the controls never hidden.
            screen.press(Key.DirectionCenter)
            screen.press(Key.Back)
            assertEquals(listOf(PlayerEvent.TogglePlay, PlayerEvent.Close), screen.actions)
        }
    }

    // issue: KU-013, KU-014
    @Test fun subtitlesStandAboveTheControlsAsLaidOutOnEveryScreen() {
        // A series with several audio and subtitle tracks and the app's own buttons: the choices wrap.
        val sizes = listOf(
            Triple("tv", PlayerFormFactor.Tv, Triple(1280, 720, 4f / 3)),
            Triple("tv-4k", PlayerFormFactor.Tv, Triple(3840, 2160, 4f)),
            Triple("desktop", PlayerFormFactor.Desktop, Triple(1280, 800, 1f)),
            Triple("desktop-narrow", PlayerFormFactor.Desktop, Triple(760, 600, 1f)),
            Triple("phone", PlayerFormFactor.Phone, Triple(844, 390, 1f)),
            Triple("phone-upright", PlayerFormFactor.Phone, Triple(412, 892, 1f)),
            Triple("phone-dense", PlayerFormFactor.Phone, Triple(2400, 1080, 2.625f)),
        )
        // Paused, so the controls stay: on a slow machine a large screen takes longer to draw than they show.
        val paused = state.copy(playback = playing.copy(status = PlaybackStatus.Paused))
        for ((name, form, size) in sizes) {
            for (buttons in listOf(1, 3)) {
                val (width, height, density) = size
                var covered = 0f
                val scene = ImageComposeScene(width, height, Density(density)) {
                    ThemedPlayer(
                        paused, {}, PlayerConfig(form, reduceMotion = true, episodeMenu = true, fullScreenButton = true),
                        PlayerSlots(
                            video = { m, _ ->
                                covered = with(LocalDensity.current) { LocalSubtitleBottomInset.current.toPx() }
                                Box(m.background(Color(0xFF45546A)))
                            },
                            extras = { repeat(buttons) { PlayerControlButton(PlayerIcons.Settings, "App", {}) } },
                        ),
                        Modifier.fillMaxSize(),
                    )
                }
                var time = 0L
                repeat(40) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                val image = scene.render(time)
                save("covered-$name-$buttons", image)
                val pixels = Bitmap.makeFromImage(image)
                // The highest row, in the lower half, of the seek bar's played part (the accent colour)
                // and, on a phone held upright, of the white play button above it.
                val accent = 0xFF4C8DFF.toInt()
                val upright = name == "phone-upright"
                val minRun = if (form == PlayerFormFactor.Desktop) (20 * density).toInt() else width / 8
                val top = (height / 2 until height).first { y ->
                    (0 until width * 3 / 4).count { pixels.getColor(it, y) == accent } > minRun ||
                        upright && (width * 3 / 8 until width * 5 / 8).count { pixels.getColor(it, y) == 0xFFFFFFFF.toInt() } > 20
                }
                scene.close()
                assertTrue(covered >= height - top, "$name with $buttons: controls reach ${height - top} up, subtitles stand $covered up")
                // And not far above them: the picture's middle stays the subtitles' way out.
                assertTrue(covered <= height - top + 90 * density, "$name with $buttons: subtitles stand $covered up for controls ${height - top} up")
            }
        }
    }

    // issue: KU-015
    @Test fun onAnUprightPhoneBothResumeAnswersCanBePressed() {
        var pressed = mutableListOf<PlayerEvent>()
        val scene = ImageComposeScene(412, 892, Density(1f)) {
            ThemedPlayer(
                state.copy(resume = ResumePrompt(754_000, 2_080_000)), { pressed += it },
                PlayerConfig(PlayerFormFactor.Phone, reduceMotion = true), PlayerSlots(video = { m, _ -> Box(m.background(Color.Black)) }), Modifier.fillMaxSize(),
            )
        }
        var time = 0L
        fun frames() { repeat(10) { time += 16_000_000; scene.render(time); Thread.sleep(5) } }
        frames(); frames()
        save("phone-upright-resume", scene.render(time))
        // Down the middle of the screen, every 20: both answers are under one of these taps.
        for (y in 440..700 step 20) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(206f, y.toFloat()), timeMillis = time / 1_000_000, type = PointerType.Touch)
            frames()
            scene.sendPointerEvent(PointerEventType.Release, Offset(206f, y.toFloat()), timeMillis = time / 1_000_000, type = PointerType.Touch)
            frames()
        }
        scene.close()
        val answers = pressed.filter { it == PlayerEvent.Resume || it == PlayerEvent.StartOver }.distinct()
        assertEquals(listOf(PlayerEvent.Resume, PlayerEvent.StartOver), answers)
    }

    // issue: KU-016
    @Test fun theSoundPanelWithLargeTextKeepsItsNamesWhole() {
        // A TV set to large text, the widest figures: the level names are looked at in the pictures.
        for ((language, name) in listOf("en" to "tv-sound-large-text", "hi" to "tv-sound-large-text-hindi")) {
            val before = Locale.getDefault()
            Locale.setDefault(Locale.forLanguageTag(language))
            val scene = ImageComposeScene(1280, 720, Density(4f / 3, fontScale = 1.3f)) {
                ThemedPlayer(
                    state.copy(sound = sound.copy(bass = 10, dialogue = 10)), {}, PlayerConfig(PlayerFormFactor.Tv, reduceMotion = true),
                    PlayerSlots(video = { m, _ -> Box(m.background(Color(0xFF45546A))) }), Modifier.fillMaxSize(), initialMenu = Menu.Sound,
                )
            }
            var time = 0L
            repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
            // To the bottom of the panel, where the levels and the Auto choice are.
            repeat(8) { scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(Key.Tab, KeyEventType.KeyDown)); time += 16_000_000; scene.render(time) }
            repeat(30) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
            save(name, scene.render(time))
            scene.close()
            Locale.setDefault(before)
        }
    }

    @Test fun rulesOfTheButtons() {
        assertTrue(skipButtonShows(intro, controlsShown = false, faded = false))
        assertTrue(skipButtonShows(intro, controlsShown = true, faded = true))
        assertFalse(skipButtonShows(intro, controlsShown = false, faded = true))
        assertFalse(skipButtonShows(null, controlsShown = true, faded = false))
        assertEquals(1_000 + 663_000, endTimeMs(1_000, playing.copy(speed = 2f)))
        assertNull(endTimeMs(1_000, playing.copy(durationMs = 0)))
        assertNull(eventFor(PlayerAction.VolumeUp, playing, PlayerFormFactor.Tv))
        assertNull(actionForKey(Key.DirectionLeft, tvControlsShown = true))
    }

    // issue: KU-039
    @Test fun theDesktopControlsAtTheSmallestWindowCoverNothingAtAnyScale() {
        val before = Locale.getDefault()
        try {
            for (language in listOf("en", "hi")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                for (scale in listOf(1f, 1.25f, 1.5f, 1.75f)) {
                    val bounds = mutableMapOf<String, androidx.compose.ui.geometry.Rect>()
                    // The smallest window, 480 × 360 dp, as pixels at this Windows scale; one audio track, a long title.
                    val one = state.copy(playback = playing.copy(status = PlaybackStatus.Paused, audioTracks = listOf(Track(1, language = "hi")), media = MediaRef("file:///a.mkv", "Alarm Clock Morning Routine Long Name.mkv")))
                    val scene = ImageComposeScene((480 * scale).toInt(), (360 * scale).toInt(), Density(scale)) {
                        androidx.compose.runtime.CompositionLocalProvider(LocalBoundsProbe provides { name, rect -> bounds[name] = rect }) {
                            ThemedPlayer(
                                one, {}, PlayerConfig(PlayerFormFactor.Desktop, reduceMotion = true, episodeMenu = true, fullScreenButton = true),
                                PlayerSlots(
                                    video = { m, _ -> Box(m.background(Color(0xFF45546A))) },
                                    extras = { PlayerControlButton(PlayerIcons.Settings, "App", {}) },
                                ),
                                Modifier.fillMaxSize(),
                            )
                        }
                    }
                    var time = 0L
                    repeat(40) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                    save("compact-controls-$language-$scale", scene.render(time))
                    scene.close()
                    val parts = listOf("back", "title", "left", "volume", "more", "fullscreen").filter { it in bounds }
                    assertTrue("volume" in bounds && "more" in bounds && "title" in bounds && "bar" in bounds, "$language $scale: parts seen ${bounds.keys}")
                    val width = 480 * scale
                    val bar = bounds.getValue("bar")
                    assertTrue(bar.width <= width * 0.88f + 2f, "$language $scale: floating bar ${bar.width} > 88% of $width")
                    assertTrue(bar.left >= 0f && bar.right <= width + 1f, "$language $scale: bar leaves window: $bar")
                    for (name in parts) assertTrue(bounds.getValue(name).left >= 0f && bounds.getValue(name).right <= width + 1, "$language $scale: $name leaves the window: ${bounds[name]}")
                    for (a in parts) for (b in parts) {
                        if (a >= b) continue
                        assertFalse(bounds.getValue(a).overlaps(bounds.getValue(b)), "$language $scale: $a ${bounds[a]} covers $b ${bounds[b]}")
                    }
                    assertTrue(bounds.getValue("volume").left >= bar.left - 1f && bounds.getValue("volume").right <= bar.right + 1f, "$language $scale: volume inside floating bar")
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    // issue: KU-040
    @Test fun theDesktopTitleStaysSingleLineWithEllipsisAtTheSmallestWindowAtAnyScale() {
        for (scale in listOf(1f, 1.25f, 1.5f, 1.75f)) {
            for (title in listOf("Alarm01.wav", "Alarm01_Very_Long_Morning_Notification_Sound_File_Name.wav", "सुबह_की_अलार्म_घंटी_की_बहुत_लंबी_आवाज़_फ़ाइल_का_नाम.wav", "सुबह की अलार्म घंटी की बहुत लंबी आवाज़ फ़ाइल का नाम जो एक पंक्ति में नहीं समाता.wav")) {
                val bounds = mutableMapOf<String, androidx.compose.ui.geometry.Rect>()
                val audioOnly = PlayerUiState(
                    playing.copy(
                        status = PlaybackStatus.Paused,
                        hasVideo = false,
                        media = MediaRef("file:///$title", title),
                    ),
                )
                val scene = ImageComposeScene((480 * scale).toInt(), (360 * scale).toInt(), Density(scale)) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalBoundsProbe provides { name, rect -> bounds[name] = rect }) {
                        ThemedPlayer(
                            audioOnly,
                            {},
                            PlayerConfig(PlayerFormFactor.Desktop, reduceMotion = true, episodeMenu = false, fullScreenButton = true),
                            PlayerSlots(
                                video = { m, _ -> Box(m.background(Color(0xFF45546A))) },
                                top = { PlayerControlButton(PlayerIcons.Settings, "Top", {}) },
                            ),
                            Modifier.fillMaxSize(),
                            theme = PlayerTheme(logo = { Box(Modifier.size(56.dp, 20.dp)) }),
                        )
                    }
                }
                var time = 0L
                repeat(40) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                scene.render(time)
                scene.close()

                val topTitle = bounds.getValue("title")
                val centerTitle = bounds.getValue("audioTitle")
                val back = bounds.getValue("back")
                val topSlot = bounds.getValue("top")
                val width = 480 * scale

                assertTrue(topTitle.height <= 26f * scale, "$scale '$title': top bar title wrapped (${topTitle.height} px)")
                assertTrue(centerTitle.height <= 36f * scale, "$scale '$title': audio title wrapped (${centerTitle.height} px)")
                assertFalse(back.overlaps(topTitle), "$scale '$title': back $back overlaps title $topTitle")
                assertFalse(topTitle.overlaps(topSlot), "$scale '$title': title $topTitle overlaps top $topSlot")
                assertTrue(topTitle.left >= 0f && topTitle.right <= width + 1f, "$scale '$title': top title leaves window: $topTitle")
                assertTrue(centerTitle.left >= 0f && centerTitle.right <= width + 1f, "$scale '$title': center title leaves window: $centerTitle")
            }
        }
    }

    // Spec 51: desktop playing, paused (no veil), More open (EN/HI), volume popover, white frame, corner HUD.
    @Test fun spec51DesktopRenders() {
        val before = Locale.getDefault()
        try {
            fun renderDesktop(name: String, shown: PlayerUiState, bg: Color = Color(0xFF45546A), moreOpen: Boolean = false, volumeOpen: Boolean = false) {
                val scene = ImageComposeScene(1280, 720, Density(1f)) {
                    ThemedPlayer(
                        shown, {}, PlayerConfig(PlayerFormFactor.Desktop, reduceMotion = true, fullScreenButton = true, episodeMenu = true),
                        PlayerSlots(
                            video = { m, _ -> Box(m.background(bg)) },
                            extras = {
                                PlayerControlButton(
                                    PlayerIcons.PictureInPicture,
                                    stringResource(Res.string.player_picture_in_picture),
                                    {},
                                )
                            },
                        ),
                        Modifier.fillMaxSize(), initialMoreOpen = moreOpen, initialVolumeOpen = volumeOpen,
                    )
                }
                var time = 0L
                repeat(40) { time += 16_000_000; scene.render(time); Thread.sleep(5) }
                save(name, scene.render(time))
                scene.close()
            }
            val paused = state.copy(playback = playing.copy(status = PlaybackStatus.Paused))
            Locale.setDefault(Locale.ENGLISH)
            renderDesktop("desktop-spec51-playing-en", state)
            renderDesktop("desktop-spec51-paused-en", paused)
            renderDesktop("desktop-spec51-more-en", paused, moreOpen = true)
            renderDesktop("desktop-spec51-volume-en", paused, volumeOpen = true)
            renderDesktop("desktop-spec51-white-bg-en", paused, bg = Color.White)
            // Corner HUD without raising the full bar.
            Screen(PlayerFormFactor.Desktop, state).use { s ->
                s.frames(800)
                s.press(Key.DirectionUp)
                save("desktop-spec51-corner-hud-en", s.frames(4))
            }
            Locale.setDefault(Locale.forLanguageTag("hi"))
            renderDesktop("desktop-spec51-playing-hi", state)
            renderDesktop("desktop-spec51-more-hi", paused, moreOpen = true)
        } finally {
            Locale.setDefault(before)
        }
    }
}
