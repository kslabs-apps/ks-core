package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.audio.CONTROL_MAX
import com.ks.utility.playbackui.KS_BILINGUAL_LINE_HEIGHT_RATIO
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.SoundMode
import com.ks.utility.playbackui.SoundState
import com.ks.utility.playbackui.TONE_ONLY_MODES
import com.ks.utility.playbackui.resources.*
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.drag
import androidx.compose.ui.geometry.Offset
import com.ks.utility.playbackengine.audio.BAND_HZ
import com.ks.utility.playbackui.BAND_LIMIT
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Held this long, OK, a finger or the button compares with the original. */
private const val HOLD_MS = 400L

private val MOVIE_MODES = listOf(SoundMode.Cinema, SoundMode.ClearDialogue, SoundMode.Night, SoundMode.LoudClear)
private val MUSIC_MODES = listOf(SoundMode.Music, SoundMode.BassBoost, SoundMode.Vocals, SoundMode.Original)

internal val SoundMode.title: StringResource
    get() = when (this) {
        SoundMode.Auto -> Res.string.sound_auto
        SoundMode.Cinema -> Res.string.sound_cinema
        SoundMode.ClearDialogue -> Res.string.sound_dialogue
        SoundMode.Night -> Res.string.sound_night
        SoundMode.LoudClear -> Res.string.sound_loud
        SoundMode.Music -> Res.string.sound_music
        SoundMode.BassBoost -> Res.string.sound_bass_boost
        SoundMode.Vocals -> Res.string.sound_vocals
        SoundMode.Original -> Res.string.sound_original
        SoundMode.Custom -> Res.string.sound_custom
    }

private val SoundMode.description: StringResource
    get() = when (this) {
        SoundMode.Auto -> Res.string.sound_auto_description
        SoundMode.Cinema -> Res.string.sound_cinema_description
        SoundMode.ClearDialogue -> Res.string.sound_dialogue_description
        SoundMode.Night -> Res.string.sound_night_description
        SoundMode.LoudClear -> Res.string.sound_loud_description
        SoundMode.Music -> Res.string.sound_music_description
        SoundMode.BassBoost -> Res.string.sound_bass_boost_description
        SoundMode.Vocals -> Res.string.sound_vocals_description
        SoundMode.Original -> Res.string.sound_original_description
        SoundMode.Custom -> Res.string.sound_custom_description
    }

internal val AudioOutput.title: StringResource
    get() = when (this) {
        AudioOutput.TvSpeakers -> Res.string.sound_output_tv
        AudioOutput.PhoneSpeaker -> Res.string.sound_output_phone
        AudioOutput.Headphones -> Res.string.sound_output_headphones
        AudioOutput.Bluetooth -> Res.string.sound_output_bluetooth
        AudioOutput.Hdmi -> Res.string.sound_output_hdmi
    }

/** The Sound panel: the modes in two groups, bass and dialogue, and the comparison. */
@Composable
internal fun BoxScope.SoundPanel(sound: SoundState, equalizer: Boolean, showEqualizer: (Boolean) -> Unit, send: (PlayerEvent) -> Unit) {
    val form = LocalFormFactor.current
    val phone = form == PlayerFormFactor.Phone
    // A phone held upright: levels and bands one under another, nothing side by side that squeezes.
    val narrow = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } < 600.dp
    val scope = rememberCoroutineScope()
    val compare by rememberUpdatedState<(Boolean) -> Unit> { send(PlayerEvent.CompareSound(it)) }
    // OK held on the remote: [holding] runs until it is long enough, [held] once it is.
    var holding by remember { mutableStateOf<Job?>(null) }
    var held by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    // Pairs of buttons that Left and Right move between, whatever lies nearer on the screen.
    val back = remember { FocusRequester() }
    val reset = remember { FocusRequester() }
    val custom = remember { FocusRequester() }
    val auto = remember { FocusRequester() }
    LaunchedEffect(equalizer) {
        for (attempt in 1..5) {
            withFrameNanos { }
            if (runCatching { focus.requestFocus() }.isSuccess) break
        }
    }
    Column(
        Modifier.align(Alignment.CenterEnd)
            .padding(end = if (phone) 8.dp else 40.px, top = if (phone) 8.dp else 28.px, bottom = if (phone) 8.dp else 28.px)
            .width(800.px).fillMaxHeight()
            .clip(RoundedCornerShape(16.px)).background(Overlay.panel)
            .pointerInput(Unit) { detectTapGestures { } }
            .onPreviewKeyEvent {
                if (form != PlayerFormFactor.Tv || it.key !in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) return@onPreviewKeyEvent false
                if (it.type == KeyEventType.KeyDown) {
                    if (holding == null) holding = scope.launch { delay(HOLD_MS); held = true; compare(true) }
                    false
                } else {
                    holding?.cancel()
                    holding = null
                    // A held OK compared: letting go does not also choose the line.
                    if (held) { held = false; compare(false); true } else false
                }
            }
            .verticalScroll(rememberScrollState())
            .padding(18.px),
        verticalArrangement = Arrangement.spacedBy(lineGap),
    ) {
        val output: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.px)) {
                sound.output?.let {
                    Text(stringResource(Res.string.sound_playing_on, stringResource(it.title)), color = Overlay.faint, fontSize = 14.text)
                    if (!sound.passthrough) {
                        val badgeFont = 12.text
                        Text(
                            stringResource(Res.string.sound_dsp_active),
                            Modifier.clip(RoundedCornerShape(6.px)).background(Overlay.chosen).padding(horizontal = 10.px, vertical = 4.px),
                            color = Overlay.soft,
                            fontSize = badgeFont,
                            lineHeight = (badgeFont.value * KS_BILINGUAL_LINE_HEIGHT_RATIO).sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 18.px, end = 18.px, bottom = 6.px), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (equalizer) Res.string.sound_custom else Res.string.player_sound),
                color = Color.White, fontSize = 24.text, fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            if (!narrow) output()
        }
        if (narrow) Box(Modifier.padding(horizontal = 18.px)) { output() }
        if (equalizer) {
            Equalizer(sound, focus, narrow, send)
            Row(Modifier.padding(start = 12.px, top = 8.px), horizontalArrangement = Arrangement.spacedBy(12.px)) {
                Pill(
                    stringResource(Res.string.player_back), { showEqualizer(false) },
                    Modifier.focusRequester(back).focusProperties { left = back; right = reset }, height = 48.px, fontSize = 17.text,
                )
                Pill(
                    stringResource(Res.string.sound_reset), { send(PlayerEvent.ResetEqualizer) },
                    Modifier.focusRequester(reset).focusProperties { left = back; right = reset }, height = 48.px, fontSize = 17.text,
                )
            }
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.px)) {
            for ((heading, all) in listOf(Res.string.sound_for_movies to MOVIE_MODES, Res.string.sound_for_music to MUSIC_MODES)) {
                // A computer offers only what its equalizer does well.
                val modes = if (sound.toneOnly) all.filter { it in TONE_ONLY_MODES } else all
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(lineGap)) {
                    val headingFont = 13.text
                    Text(
                        stringResource(heading), Modifier.padding(start = 18.px, top = 10.px, bottom = 4.px),
                        color = Overlay.accentText(MaterialTheme.colorScheme.primary),
                        fontSize = headingFont,
                        lineHeight = (headingFont.value * KS_BILINGUAL_LINE_HEIGHT_RATIO).sp,
                        fontWeight = FontWeight.Bold,
                    )
                    for (mode in modes) {
                        Mode(mode, mode == sound.playing, sound.toneOnly, if (mode == sound.playing) Modifier.focusRequester(focus) else Modifier, compare) {
                            send(PlayerEvent.SelectSound(mode))
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 18.px, vertical = 4.px).height(1.dp).background(Color.White.copy(alpha = 0.12f)))
        val levels = sound.playing != SoundMode.Original
        val bass: @Composable (Modifier) -> Unit = { m -> Level(stringResource(Res.string.sound_bass), sound.bass, levels, m) { send(PlayerEvent.SetBass(it)) } }
        val dialogue: @Composable (Modifier) -> Unit = { m -> Level(stringResource(Res.string.sound_dialogue_level), sound.dialogue, levels, m) { send(PlayerEvent.SetDialogue(it)) } }
        if (narrow) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 6.px), verticalArrangement = Arrangement.spacedBy(lineGap)) { bass(Modifier.fillMaxWidth()); dialogue(Modifier.fillMaxWidth()) }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.px), horizontalArrangement = Arrangement.spacedBy(24.px)) { bass(Modifier.weight(1f)); dialogue(Modifier.weight(1f)) }
        }
        val customRow: @Composable () -> Unit = {
            Pill(
                (if (sound.playing == SoundMode.Custom) "✓ " else "") + stringResource(Res.string.sound_custom_row),
                { send(PlayerEvent.SelectSound(SoundMode.Custom)); showEqualizer(true) },
                // Where the shown mode has no line of its own, this one takes the focus.
                (if (sound.playing == SoundMode.Custom) Modifier.focusRequester(focus) else Modifier)
                    .focusRequester(custom).focusProperties { right = auto; if (narrow) down = auto },
                height = 40.px, fontSize = 16.text, padding = 18.px, background = Color.Transparent,
            )
        }
        val automatic: @Composable () -> Unit = {
            Pill(
                (if (sound.mode == SoundMode.Auto) "✓ " else "") +
                    stringResource(if (sound.toneOnly) Res.string.sound_auto_description_tone else Res.string.sound_auto_description),
                { send(PlayerEvent.SelectSound(SoundMode.Auto)) }, Modifier.focusRequester(auto).focusProperties { left = custom },
                height = 40.px, fontSize = 14.text, weight = FontWeight.Normal, padding = 14.px, background = Color.Transparent,
            )
        }
        // A narrow panel (a phone held upright) puts the two choices under each other.
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(lineGap)) { customRow(); automatic() }
        } else {
            Row(Modifier.fillMaxWidth().padding(end = 6.px), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                customRow()
                automatic()
            }
        }
        // A line of its own, so that it never meets the Auto choice.
        Text(
            stringResource(
                when (form) {
                    PlayerFormFactor.Tv -> Res.string.sound_compare_tv
                    PlayerFormFactor.Phone -> Res.string.sound_compare_phone
                    PlayerFormFactor.Desktop -> Res.string.sound_compare_desktop
                },
                stringResource(sound.playing.title),
            ),
            Modifier.padding(horizontal = 18.px), color = Overlay.faint, fontSize = 14.text,
        )
        val note = when {
            sound.passthrough -> Res.string.sound_passthrough
            sound.toneOnly -> Res.string.sound_tone_only
            else -> null
        }
        note?.let { Text(stringResource(it), Modifier.padding(horizontal = 18.px), color = Overlay.softer, fontSize = 14.text) }
    }
}

@Composable
private fun Mode(mode: SoundMode, selected: Boolean, toneOnly: Boolean, modifier: Modifier, compare: (Boolean) -> Unit, onClick: () -> Unit) {
    Pressable(
        onClick,
        modifier.fillMaxWidth().pointerInput(Unit) {
            // A finger or the button held on a line compares, and then does not choose it.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val released = withTimeoutOrNull(HOLD_MS) { waitForUpOrCancellation(PointerEventPass.Initial); true }
                if (released != null) return@awaitEachGesture
                compare(true)
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                } finally {
                    compare(false)
                }
            }
        },
        corner = 10.px, background = Color.Transparent, arrangement = Arrangement.Start,
    ) {
        val normal = LocalContentColor.current == Color.White
        val descRes = if (toneOnly && mode == SoundMode.Night) Res.string.sound_night_description_tone else mode.description
        Column(Modifier.padding(horizontal = 18.px, vertical = 9.px), verticalArrangement = Arrangement.spacedBy(2.px)) {
            Text(stringResource(mode.title) + if (selected) " ✓" else "", fontSize = 19.text, fontWeight = FontWeight.SemiBold)
            Text(stringResource(descRes), color = if (normal) Overlay.faint else Color(0xFF3B4552), fontSize = 14.text, maxLines = 4)
        }
    }
}

/** The ten bands of the custom equalizer in two columns, -12 to 12 dB. */
@Composable
private fun Equalizer(sound: SoundState, focus: FocusRequester, narrow: Boolean, send: (PlayerEvent) -> Unit) {
    val columns = if (narrow) listOf(BAND_HZ.indices) else listOf(0 until 5, 5 until BAND_HZ.size)
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.px), horizontalArrangement = Arrangement.spacedBy(24.px)) {
        for (column in columns) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(lineGap)) {
                for (band in column) {
                    val hz = BAND_HZ[band]
                    val name = if (hz >= 1000) stringResource(Res.string.sound_khz, (hz / 1000).toString()) else stringResource(Res.string.sound_hz, hz.toString())
                    Level(
                        name, sound.equalizer.getOrElse(band) { 0 }, enabled = true,
                        if (band == 0) Modifier.fillMaxWidth().focusRequester(focus) else Modifier.fillMaxWidth(),
                        range = -BAND_LIMIT..BAND_LIMIT,
                    ) { send(PlayerEvent.SetBand(band, it)) }
                }
            }
        }
    }
}

/**
 * A level within [range] (0 to 10 unless said): left and right change it on a remote or a
 * keyboard, a tap steps it up, a drag or a tap on the bar sets it.
 */
@Composable
private fun Level(
    name: String, level: Int, enabled: Boolean, modifier: Modifier, range: IntRange = 0..CONTROL_MAX, set: (Int) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    Pressable(
        { if (enabled) set(if (level >= range.last) range.first else level + 1) },
        modifier.height(48.px).onPreviewKeyEvent {
            val step = when (it.key) { Key.DirectionLeft -> -1; Key.DirectionRight -> 1; else -> 0 }
            if (step == 0 || !enabled) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyDown) set((level + step).coerceIn(range.first, range.last))
            true
        },
        corner = 10.px, background = Color.Transparent, label = "$name: $level", arrangement = Arrangement.Start,
    ) {
        val colour = LocalContentColor.current.copy(alpha = if (enabled) 1f else 0.4f)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.px), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.px)) {
            // At least this wide, so bars line up; a longer name or larger text takes what it needs.
            Text(name, Modifier.widthIn(min = 96.px), color = colour, fontSize = 17.text, maxLines = 1)
            val change by rememberUpdatedState(set)
            // A taller strip than the bar, so a finger can find it.
            Box(
                Modifier.weight(1f).height(32.px)
                    .pointerInput(enabled, range) {
                        if (!enabled) return@pointerInput
                        fun to(x: Float) = change(range.first + ((x / size.width).coerceIn(0f, 1f) * (range.last - range.first)).roundToInt())
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            to(down.position.x)
                            down.consume()
                            drag(down.id) { to(it.position.x); it.consume() }
                        }
                    }
                    .drawBehind {
                        val height = size.height * 6 / 32
                        val top = Offset(0f, (size.height - height) / 2)
                        val round = CornerRadius(height / 2)
                        drawRoundRect(Color.Gray.copy(alpha = 0.5f), top, Size(size.width, height), round)
                        val part = (level - range.first).toFloat() / (range.last - range.first)
                        drawRoundRect(accent, top, Size(size.width * part, height), round)
                    },
            )
            Text(level.toString(), Modifier.widthIn(min = 24.px), color = colour, fontSize = 17.text, maxLines = 1)
        }
    }
}
