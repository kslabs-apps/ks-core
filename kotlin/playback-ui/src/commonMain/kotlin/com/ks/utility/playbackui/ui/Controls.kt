@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ks.utility.playbackui.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.focusable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.SEEK_STEP_MS
import com.ks.utility.playbackui.MarkKind
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.SongDetails
import com.ks.utility.playbackui.player.PlayerController
import com.ks.utility.playbackui.player.formatPlaybackTime
import com.ks.utility.playbackui.player.formatSpeed
import com.ks.utility.playbackui.resources.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

/** What the control layouts share. */
internal class ControlsScope(
    val state: PlayerUiState,
    val send: (PlayerEvent) -> Unit,
    val config: PlayerConfig,
    val slots: PlayerSlots,
    val logo: (@Composable () -> Unit)?,
    val playFocus: FocusRequester,
    val seekFocus: FocusRequester,
    val open: (Menu) -> Unit,
    /** The list last opened from a button, and the focus its button answers to. */
    val opened: Menu? = null,
    val openerFocus: FocusRequester = FocusRequester(),
    /** Told while a finger or button is down on the seek bar. */
    val scrubbing: (Boolean) -> Unit = {},
    /**
     * Told how much of the bottom the controls take, as laid out: [barHeight] the seek bar and
     * what stands with it (choices may wrap to more rows), [buttonsHeight] the play buttons of a
     * phone held upright, with the room below them.
     */
    val barHeight: (Dp) -> Unit = {},
    val buttonsHeight: (Dp) -> Unit = {},
    /** Whether the picture fills the screen (edges cut off) or shows whole; [setFill] changes it. */
    val fill: Boolean = false,
    val setFill: (Boolean) -> Unit = {},
    /** Upright on a phone that turns: the controls stand in a 16:9 picture on top of the screen. */
    val inline: Boolean = false,
    /** Live playback position read strictly by the seek bar and clock readouts. */
    val clock: PlaybackClock = PlaybackClock(state.playback.positionMs),
) {
    fun opener(menu: Menu): Modifier = if (opened == menu) Modifier.focusRequester(openerFocus) else Modifier

    val playback: PlaybackState get() = state.playback
    val list get() = state.episodes?.takeIf { it.items.size > 1 }
    val title: String get() = state.episodes?.current?.title ?: playback.media?.title.orEmpty()
    val song: SongDetails? get() = state.song
    val detail: String? get() = state.episodes?.current?.detail
        ?: song?.let { listOfNotNull(it.artist, it.album).joinToString(" · ").ifEmpty { null } }
    /** A song without a picture: its cover and names fill the screen, so the controls do not repeat them. */
    val cover: Boolean get() = showsCover(state)
    /** There is a picture to fit or fill: only a song without one has none. */
    val picture: Boolean get() = song == null || playback.hasVideo
}

/** Tells [height] how tall this is, the padding that follows included. */
@Composable
private fun Modifier.measured(height: (Dp) -> Unit): Modifier {
    val density = LocalDensity.current
    return onSizeChanged { height(with(density) { it.height.toDp() }) }
}

@Composable
internal fun ControlsScope.Controls() {
    recordRecomposition("controls")
    // A phone's picture darkens to the screen's edges, past a camera cutout; the controls keep clear.
    val dim = if (config.formFactor == PlayerFormFactor.Phone && !cover) Modifier.background(Overlay.dim.copy(alpha = 0.55f)) else Modifier
    Box(Modifier.fillMaxSize().then(dim).windowInsetsPadding(controlInsets(config.formFactor))) {
        when (config.formFactor) {
            PlayerFormFactor.Tv -> TvControls()
            PlayerFormFactor.Phone -> PhoneControls()
            PlayerFormFactor.Desktop -> DesktopControls()
        }
    }
}

@Composable
private fun ControlsScope.TvControls() {
    // A remote has no hover: an icon alone is named while it has the focus.
    var focusedName by remember { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize()) {
        // The picture darkens where words and buttons lie on it.
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(140.px).background(Brush.verticalGradient(listOf(Overlay.dim.copy(alpha = 0.7f), Color.Transparent))))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(300.px).background(Brush.verticalGradient(listOf(Color.Transparent, Overlay.dim.copy(alpha = 0.78f), Overlay.dim.copy(alpha = 0.85f)))))
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(start = 48.px, end = 48.px, top = 32.px)) {
            logo?.let { Box(Modifier.padding(end = 16.px)) { it() } }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.px)) {
                if (!cover) Text(title, color = Color.White, fontSize = 30.text, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                detail?.takeUnless { cover }?.let { Text(it, color = Overlay.softer, fontSize = 20.text, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            }
            slots.top(this, state)
            if (config.clock) {
                Text(clockText(rememberNow()), Modifier.padding(start = 16.px), color = Color.White, fontSize = 28.text, fontWeight = FontWeight.Medium)
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().measured(barHeight).padding(horizontal = 48.px)) {
            SeekBar(trackHeight = 8, thumb = 20)
            Row(Modifier.fillMaxWidth().padding(top = 8.px), horizontalArrangement = Arrangement.SpaceBetween) {
                ElapsedTimeText(clock, Overlay.soft, 20.text)
                RemainingTimeText(clock, playback.durationMs, playback.speed, Overlay.soft, 20.text)
            }
            Spacer(Modifier.height(36.px))
            // Apart, as drawn: the app's buttons, the transport, the choices; the transport moves
            // left when the choices need the room.
            Row(
                Modifier.fillMaxWidth().padding(bottom = 56.px), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) { slots.extras(this, state) }
                Transport(Modifier, small = 72, smallIcon = 32, large = 88, largeIcon = 38, gap = 20, largeFilled = false)
                FlowRow(
                    Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(12.px, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(12.px),
                ) { Chips { focusedName = it } }
            }
        }
        // Below every row of choices, however they wrapped.
        focusedName?.let {
            Text(it, Modifier.align(Alignment.BottomEnd).padding(end = 48.px, bottom = 18.px), color = Color.White, fontSize = 18.text, maxLines = 1)
        }
    }
}

/** The TV's buttons name what is chosen: the audio, the subtitles, the speed. */
@Composable
private fun ControlsScope.Chips(named: (String?) -> Unit) {
    state.sound?.takeIf { config.soundMenu }?.let {
        Chip(stringResource(it.playing.title), PlayerIcons.Effects, stringResource(Res.string.player_sound), opener(Menu.Sound)) { open(Menu.Sound) }
    }
    if (config.trackMenus) AudioButton(opener(Menu.Audio), height = 56.px, fontSize = 20.text, padding = 20.px, icon = PlayerIcons.Volume)
    if (hasSubtitles()) {
        Chip(subtitleName(state), PlayerIcons.Subtitles, stringResource(Res.string.player_subtitles), opener(Menu.Subtitles)) { open(Menu.Subtitles) }
    }
    if (config.speedMenu) Chip(formatSpeed(playback.speed), null, stringResource(Res.string.player_speed), opener(Menu.Speed)) { open(Menu.Speed) }
    if (picture) FillButton(size = 56.px, iconSize = 26.px, background = Overlay.button, named = named)
    if (config.episodeMenu && list != null) {
        Chip(null, PlayerIcons.Episodes, listName(), opener(Menu.Episodes)) { open(Menu.Episodes) }
    }
}

/**
 * The audio button, always there: "Audio · Hindi" and how many tracks there are. With one it is
 * "Audio · 1 track", faded, and still opens the list that shows it.
 */
@Composable
private fun ControlsScope.AudioButton(
    modifier: Modifier, height: Dp, fontSize: TextUnit, padding: Dp, icon: ImageVector? = null, corner: Dp = 100.dp,
    background: Color = Overlay.button,
) {
    val count = playback.audioTracks.size
    val audio = stringResource(Res.string.player_audio)
    val tracks = if (count > 0) pluralStringResource(Res.plurals.player_track_count, count, count.toString()) else null
    // With one track the button names the number of tracks where it would name the language.
    val named = if (count == 1) tracks else audioName(state)
    val text = named?.let { "$audio · $it" } ?: audio
    val badge = tracks.takeIf { count != 1 }
    Pill(
        text, { if (count > 0) open(Menu.Audio) }, modifier, icon = icon, label = listOfNotNull(text, badge).joinToString(", "),
        height = height, fontSize = fontSize, corner = corner, background = background, weight = FontWeight.Medium, padding = padding,
        badge = badge, dimmed = count < 2,
    )
}

/** Fits the whole picture or fills the screen with it, named by what a press does; pinching does the same. */
@Composable
private fun ControlsScope.FillButton(
    size: Dp, iconSize: Dp, background: Color = Color.Transparent,
    /** Told the button's name while it has the focus, and null after. */
    named: (String?) -> Unit = {},
) {
    val label = stringResource(if (fill) Res.string.player_fit_screen else Res.string.player_fill_screen)
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, label) { named(label.takeIf { focused }) }
    DisposableEffect(Unit) { onDispose { named(null) } }
    RoundButton(
        if (fill) PlayerIcons.FitScreen else PlayerIcons.FillScreen, label, { setFill(!fill) },
        Modifier.onFocusChanged { focused = it.isFocused || it.hasFocus }, size = size, iconSize = iconSize, background = background,
    )
}

/** A phone's audio, subtitles and sound, each named, wrapping when the line is full. */
@Composable
private fun ControlsScope.PhoneChoices(modifier: Modifier, side: Alignment.Horizontal) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, side), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (config.trackMenus) AudioButton(Modifier, height = 40.dp, fontSize = 13.text, padding = 12.dp)
        if (hasSubtitles()) {
            val subtitles = stringResource(Res.string.player_subtitles)
            val count = listedSubtitles(state).size
            Pill(
                subtitles, { open(Menu.Subtitles) }, label = subtitles, height = 40.dp, fontSize = 13.text, weight = FontWeight.Medium,
                padding = 12.dp, badge = count.takeIf { it > 0 }?.toString(),
            )
        }
        if (config.soundMenu && state.sound != null) {
            val sound = stringResource(Res.string.player_sound)
            Pill(sound, { open(Menu.Sound) }, label = sound, height = 40.dp, fontSize = 13.text, weight = FontWeight.Medium, padding = 12.dp)
        }
    }
}

@Composable
private fun Chip(
    text: String?, icon: androidx.compose.ui.graphics.vector.ImageVector?, label: String, modifier: Modifier, onClick: () -> Unit,
) {
    if (text == null && icon != null) {
        RoundButton(icon, label, onClick, modifier, size = 56.px, iconSize = 26.px)
    } else {
        Pill(
            text.orEmpty(), onClick, modifier, icon = icon, label = "$label: ${text.orEmpty()}", height = 56.px, fontSize = 20.text,
            weight = FontWeight.Medium, padding = 20.px,
        )
    }
}

private fun ControlsScope.hasSubtitles() = config.trackMenus && !cover &&
    (playback.subtitleTracks.isNotEmpty() || state.outsideSubtitles.isNotEmpty() || config.addSubtitle)

@Composable
private fun ControlsScope.listName() = stringResource(if (song != null) Res.string.player_queue else Res.string.player_episodes)

/** Previous, back 10, play or pause, forward 10, next. */
@Composable
private fun ControlsScope.Transport(
    modifier: Modifier, small: Int, smallIcon: Int, large: Int, largeIcon: Int, gap: Int, largeFilled: Boolean,
    sides: Color = Overlay.button, ends: Color = Overlay.button, seconds: String? = "10",
) {
    recordRecomposition("transport")
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap.px), verticalAlignment = Alignment.CenterVertically) {
        // The first episode has no Previous button; the last has no Next.
        if (list?.previous != null) {
            RoundButton(PlayerIcons.Previous, stringResource(if (song != null) Res.string.player_previous_song else Res.string.player_previous), { send(PlayerEvent.Previous) }, size = small.px, iconSize = smallIcon.px, background = ends)
        }
        RoundButton(PlayerIcons.Back10, pluralStringResource(Res.plurals.player_seek_back, 10, "10"), { send(PlayerEvent.SeekBy(-SEEK_STEP_MS)) }, size = small.px, iconSize = smallIcon.px, background = sides, inside = seconds)
        // No Play until a frame is on the screen: the button stays (so the remote's focus does not
        // move when it arrives) but is hidden, and a spinner stands in its place.
        val waiting = playback.loadingPicture && !playback.isPlaying
        Box(contentAlignment = Alignment.Center) {
            RoundButton(
                if (playback.isPlaying) PlayerIcons.Pause else PlayerIcons.Play,
                stringResource(if (playback.isPlaying) Res.string.common_pause else if (waiting) Res.string.common_loading else Res.string.player_play),
                { if (!waiting) send(PlayerEvent.TogglePlay) }, Modifier.focusRequester(playFocus).alpha(if (waiting) 0f else 1f),
                size = large.px, iconSize = largeIcon.px, filled = largeFilled,
            )
            if (waiting) CircularProgressIndicator(Modifier.size(largeIcon.px), color = Color.White, strokeWidth = 3.dp)
        }
        RoundButton(PlayerIcons.Forward10, pluralStringResource(Res.plurals.player_seek_forward, 10, "10"), { send(PlayerEvent.SeekBy(SEEK_STEP_MS)) }, size = small.px, iconSize = smallIcon.px, background = sides, inside = seconds)
        if (list?.next != null) {
            RoundButton(PlayerIcons.Next, stringResource(if (song != null) Res.string.player_next_song else Res.string.player_next), { send(PlayerEvent.Next) }, size = small.px, iconSize = smallIcon.px, background = ends)
        }
    }
}

/** A phone narrower than this is held upright. */
internal val UPRIGHT_BELOW = 600.dp

/** Whether a phone's screen of [size] (pixels, width and height) is held upright: by its shape where the screen turns, else by its width. */
internal fun isUpright(config: PlayerConfig, size: Pair<Int, Int>, density: androidx.compose.ui.unit.Density): Boolean =
    if (config.rotation != null) size.second > size.first else with(density) { size.first.toDp() } < UPRIGHT_BELOW

/** Upright: where the play buttons stand above the seek bar, and how much of the bottom the controls then take. */
private val UPRIGHT_BUTTONS_BOTTOM = 100.dp
internal val UPRIGHT_CONTROLS_HEIGHT = 180.dp

/** On its side, over a song's cover: where the play buttons stand above the seek bar. */
private val LOW_BUTTONS_BOTTOM = 76.dp

/** How tall a phone's seek bar is to the finger. */
private val TOUCH_HEIGHT = 48.dp

/** A position this near the one asked for has caught up with it; one that never does is believed after a while. */
private const val CAUGHT_UP_MS = 2_000L
private const val CATCH_UP_WAIT_MS = 3_000L

@Composable
private fun ControlsScope.PhoneControls() {
    if (inline) return InlineControls()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Held upright, the title has a line of its own under the buttons and the play buttons sit closer.
        val wide = maxWidth
        val upright = if (config.rotation != null) maxHeight > maxWidth else wide < UPRIGHT_BELOW
        val name: @Composable (Modifier) -> Unit = { m ->
            Column(m) {
                if (cover) return@Column
                Text(title, color = Color.White, fontSize = 16.text, fontWeight = FontWeight.SemiBold, maxLines = if (upright) 2 else 1, softWrap = upright, overflow = TextOverflow.Ellipsis)
                detail?.let { Text(it, color = Overlay.softer, fontSize = 12.text, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            }
        }
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            PlayerControlButton(PlayerIcons.ArrowBack, stringResource(Res.string.player_back), { send(PlayerEvent.Close) })
            logo?.let { Box(Modifier.padding(end = 8.dp)) { it() } }
            if (upright) Spacer(Modifier.weight(1f)) else name(Modifier.weight(1f).padding(start = 4.dp))
            slots.top(this, state)
            slots.extras(this, state)
            // Sideways on a phone that turns: keep it sideways until unlocked.
            if (!upright && config.rotation != null) LockButton()
            // Held upright they have a line of their own below the title.
            if (!upright) PhoneChoices(Modifier.widthIn(max = wide * 0.6f), Alignment.End)
            if (config.speedMenu) {
                Pill(formatSpeed(playback.speed), { open(Menu.Speed) }, label = stringResource(Res.string.player_speed), height = 48.dp, fontSize = 15.text, background = Color.Transparent, padding = 10.dp)
            }
            if (picture) FillButton(size = 48.dp, iconSize = 22.dp)
            if (config.episodeMenu && list != null) PlayerControlButton(PlayerIcons.Episodes, listName(), { open(Menu.Episodes) })
        }
        if (upright) {
            name(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp))
            PhoneChoices(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp), Alignment.Start)
        }
        if (config.gestures && !cover) {
            Text(stringResource(Res.string.player_double_tap), Modifier.padding(start = 24.dp, top = 12.dp), color = Overlay.softer, fontSize = 12.text)
        }
        }
        // Held upright the picture is in the middle, subtitles and all: the buttons go below it.
        // Held upright, or over a song's cover, the middle is taken: the buttons go below it.
        Transport(
            if (upright || cover) Modifier.align(Alignment.BottomCenter).measured(buttonsHeight).padding(bottom = if (upright) UPRIGHT_BUTTONS_BOTTOM else LOW_BUTTONS_BOTTOM) else Modifier.align(Alignment.Center), small = if (upright) 52 else 64, smallIcon = if (upright) 26 else 30,
            large = if (upright) 68 else 76, largeIcon = if (upright) 30 else 34, gap = if (upright) 12 else 28,
            largeFilled = true, ends = Color.Transparent, seconds = null,
        )
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().measured(barHeight).padding(start = 24.dp, end = 24.dp, bottom = 8.dp)) {
            SeekBar(trackHeight = 6, thumb = 18)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ElapsedTimeText(clock, Overlay.soft, 13.text)
                Spacer(Modifier.weight(1f))
                RemainingTimeText(
                    clock, playback.durationMs, playback.speed, Overlay.soft, 13.text,
                    modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                // Sideways on a phone that turns: back to the upright screen with the details.
                if (!upright && config.rotation != null) {
                    PlayerControlButton(PlayerIcons.ExitFullScreen, stringResource(Res.string.player_exit_full_screen), { send(PlayerEvent.ToggleFullScreen) }, Modifier.probe("exitFullScreen"))
                }
            }
        }
    }
}

/** The lock button: keeps the screen sideways (or as it is) until pressed again. */
@Composable
private fun ControlsScope.LockButton() {
    val locked = config.rotation?.locked == true
    PlayerControlButton(
        if (locked) PlayerIcons.RotationLocked else PlayerIcons.RotationUnlocked,
        stringResource(if (locked) Res.string.player_rotation_unlock else Res.string.player_rotation_lock),
        { send(PlayerEvent.ToggleRotationLock) },
        Modifier.probe("lock"),
    )
}

/**
 * The controls of the picture on top of an upright phone (16:9, [inline]): back and the title and
 * the choices at the top, play in the middle, the seek bar below with the Rotate and Full screen buttons.
 * Every part wraps or shrinks (the title) so nothing is cut off at a large text size.
 */
@Composable
private fun ControlsScope.InlineControls() {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            PlayerControlButton(PlayerIcons.ArrowBack, stringResource(Res.string.player_back), { send(PlayerEvent.Close) })
            Text(
                title, Modifier.weight(1f).padding(horizontal = 4.dp), color = Color.White, fontSize = 15.text,
                fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            )
            slots.top(this, state)
            slots.extras(this, state)
            if (config.trackMenus && playback.audioTracks.size > 1) PlayerControlButton(PlayerIcons.Audio, stringResource(Res.string.player_audio), { open(Menu.Audio) })
            if (hasSubtitles()) PlayerControlButton(PlayerIcons.Subtitles, stringResource(Res.string.player_subtitles), { open(Menu.Subtitles) })
            if (config.speedMenu) PlayerControlButton(PlayerIcons.Settings, stringResource(Res.string.player_speed), { open(Menu.Speed) })
        }
        Transport(
            Modifier.align(Alignment.Center), small = 44, smallIcon = 22, large = 52, largeIcon = 26, gap = 14,
            largeFilled = true, ends = Color.Transparent, seconds = null,
        )
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().measured(barHeight).padding(start = 16.dp, end = 4.dp, bottom = 0.dp)) {
            Box(Modifier.padding(end = 12.dp)) { SeekBar(trackHeight = 5, thumb = 16) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ElapsedTimeText(clock, Overlay.soft, 12.text, maxLines = 1)
                Spacer(Modifier.weight(1f))
                InlineRemainingTimeText(clock, playback.durationMs, Overlay.soft, 12.text, Modifier.weight(1f, fill = false))
                PlayerControlButton(PlayerIcons.Rotate, stringResource(Res.string.player_rotate), { send(PlayerEvent.Rotate) }, Modifier.probe("rotate"))
                PlayerControlButton(PlayerIcons.FullScreen, stringResource(Res.string.player_full_screen), { send(PlayerEvent.ToggleFullScreen) }, Modifier.probe("fullScreen"))
            }
        }
    }
}

/**
 * Where the parts of the controls stand, told to a test (KU-039); null in an app. A test lays the
 * controls out at a small window and checks that no two of these cover each other.
 */
internal val LocalBoundsProbe = compositionLocalOf<((String, Rect) -> Unit)?> { null }

internal fun Modifier.probe(name: String): Modifier = composed {
    val report = LocalBoundsProbe.current
    if (report == null) this else onGloballyPositioned { report(name, it.boundsInRoot()) }
}

/** Under this width the desktop controls stack in two lines instead of three groups on one (KU-039). */
internal val DesktopStackBelow = 720.dp

@Composable
private fun ControlsScope.DesktopControls() {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val stacked = maxWidth < DesktopStackBelow
        val compact = maxWidth < 600.dp
        DesktopControlsAt(stacked, compact)
    }
}

@Composable
private fun ControlsScope.DesktopControlsAt(stacked: Boolean, compact: Boolean) {
    Box(Modifier.fillMaxSize()) {
        // The title lies where the window's title bar is; the traffic lights keep the left end.
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = config.titleBarInset).height(44.dp)
                .background(Overlay.dim.copy(alpha = 0.6f))
                .padding(start = 80.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.probe("back"), verticalAlignment = Alignment.CenterVertically) {
                PlayerControlButton(PlayerIcons.ArrowBack, stringResource(Res.string.player_close), { send(PlayerEvent.Close) })
                logo?.let { Box(Modifier.padding(start = 8.dp)) { it() } }
            }
            // Give the title all remaining room between the ends cleanly without wrapping or overlap.
            Text(
                if (cover) "" else listOfNotNull(title, detail).joinToString(" · "),
                Modifier.weight(1f).probe("title"),
                color = Overlay.soft,
                fontSize = 14.text,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Row(Modifier.probe("top"), verticalAlignment = Alignment.CenterVertically) { slots.top(this, state) }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().measured(barHeight).padding(if (compact) 12.dp else 24.dp).clip(RoundedCornerShape(16.dp))
                .background(Color(0xE612161C)).padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ElapsedTimeText(clock, Overlay.soft, 13.text)
                Box(Modifier.weight(1f)) { SeekBar(trackHeight = 5, thumb = 14) }
                RemainingTimeText(clock, playback.durationMs, playback.speed, Overlay.soft, 13.text)
            }
            if (stacked) {
                // Two lines: play and volume (and the app's own buttons) above, the choices below, wrapping.
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    DesktopTransport(Modifier.probe("left"))
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.probe("extras"), verticalAlignment = Alignment.CenterVertically) { slots.extras(this, state) }
                }
                FlowRow(
                    Modifier.fillMaxWidth().probe("right"), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) { DesktopChoices() }
            } else {
                Box(Modifier.fillMaxWidth()) {
                    DesktopTransport(Modifier.align(Alignment.CenterStart).probe("left"))
                    Row(Modifier.align(Alignment.Center).probe("extras"), verticalAlignment = Alignment.CenterVertically) { slots.extras(this, state) }
                    Row(Modifier.align(Alignment.CenterEnd).probe("right"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        DesktopChoices()
                    }
                }
            }
        }
    }
}

/** Play, skip and the volume. */
@Composable
private fun ControlsScope.DesktopTransport(modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Transport(Modifier, small = 40, smallIcon = 22, large = 40, largeIcon = 20, gap = 4, largeFilled = true, sides = Color.Transparent, ends = Color.Transparent)
        if (config.volumeControls) {
            Spacer(Modifier.width(10.dp))
            PlayerControlButton(
                if (playback.muted || playback.volume == 0) PlayerIcons.Muted else PlayerIcons.Volume,
                stringResource(if (playback.muted) Res.string.player_unmute else Res.string.player_mute),
                { send(PlayerEvent.SetMuted(!playback.muted)) },
            )
            VolumeSlider()
        }
    }
}

/** Sound, audio, subtitles, speed, episodes, fill and full screen: each one is a flow item, so a narrow line wraps. */
@Composable
private fun ControlsScope.DesktopChoices() {
    if (config.soundMenu && state.sound != null) PlayerControlButton(PlayerIcons.Effects, stringResource(Res.string.player_sound), { open(Menu.Sound) })
    if (config.trackMenus) AudioButton(Modifier.probe("audio"), height = 40.dp, fontSize = 14.text, padding = 10.dp, corner = 8.dp, background = Color.Transparent)
    if (hasSubtitles()) PlayerControlButton(PlayerIcons.Subtitles, stringResource(Res.string.player_subtitles), { open(Menu.Subtitles) })
    if (config.speedMenu) {
        Pill(formatSpeed(playback.speed), { open(Menu.Speed) }, label = stringResource(Res.string.player_speed), height = 40.dp, fontSize = 14.text, corner = 8.dp, background = Color.Transparent, padding = 8.dp)
    }
    if (config.episodeMenu && list != null) PlayerControlButton(PlayerIcons.Episodes, listName(), { open(Menu.Episodes) })
    if (picture) FillButton(size = 40.dp, iconSize = 22.dp)
    if (config.fullScreenButton) {
        PlayerControlButton(
            if (config.fullScreen) PlayerIcons.ExitFullScreen else PlayerIcons.FullScreen,
            stringResource(if (config.fullScreen) Res.string.player_exit_full_screen else Res.string.player_full_screen),
            { send(PlayerEvent.ToggleFullScreen) },
        )
    }
}

/**
 * The wall clock for a text that shows minutes. It is read when the screen is drawn, and drawn
 * again only when the minute of [shownAt] (the moment the text tells, from this clock) turns, not
 * every second (AST-042). A text that follows the player's position gets its redraws from the
 * position instead.
 */
@Composable
internal fun rememberNow(shownAt: (now: Long) -> Long = { it }): Long {
    var turned by remember { mutableIntStateOf(0) }
    val read = turned
    val now = currentTimeMs()
    val shown = shownAt(now)
    LaunchedEffect(shown.floorDiv(MINUTE_MS), read) {
        delay(msToNextMinute(shown))
        turned++
    }
    return now
}

internal const val MINUTE_MS = 60_000L

/** How long until a minute-resolution text of the moment [shownMs] next differs: to the next whole minute. */
internal fun msToNextMinute(shownMs: Long): Long = MINUTE_MS - shownMs.mod(MINUTE_MS)

/** When playback would end if it went on from [now] at this speed; null without a length. */
internal fun endTimeMs(now: Long, state: PlaybackState): Long? =
    endTimeMs(now, state.durationMs, state.positionMs, state.speed)

internal fun endTimeMs(now: Long, durationMs: Long, positionMs: Long, speed: Float): Long? =
    if (durationMs <= 0 || speed <= 0f) null
    else now + ((durationMs - positionMs).coerceAtLeast(0) / speed).toLong()

/** Elapsed playback clock readout; recomposes at most once per second instead of every tick. */
@Composable
private fun ElapsedTimeText(clock: PlaybackClock, color: Color, fontSize: TextUnit, maxLines: Int = Int.MAX_VALUE) {
    val second by remember(clock) { derivedStateOf { clock.positionMs.coerceAtLeast(0L) / 1_000L } }
    recordRecomposition("elapsed")
    Text(formatPlaybackTime(second * 1_000L), color = color, fontSize = fontSize, maxLines = maxLines)
}

/** "−22:06 · Ends at 10:03 PM"; recomposes at most once per second (or minute when paused). */
@Composable
private fun RemainingTimeText(
    clock: PlaybackClock,
    durationMs: Long,
    speed: Float,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val second by remember(clock) { derivedStateOf { clock.positionMs.coerceAtLeast(0L) / 1_000L } }
    recordRecomposition("remaining")
    val positionMs = second * 1_000L
    // Paused, "ends at" moves with the clock; playing, it stays where it is, and the second redraws the rest.
    val now = rememberNow { endTimeMs(it, durationMs, positionMs, speed) ?: it }
    val end = endTimeMs(now, durationMs, positionMs, speed)
    val text = if (end == null) {
        formatPlaybackTime(durationMs)
    } else {
        stringResource(Res.string.player_remaining, formatPlaybackTime((durationMs - positionMs).coerceAtLeast(0L)), clockText(end))
    }
    Text(text, modifier, color = color, fontSize = fontSize, maxLines = maxLines, overflow = overflow)
}

/** Inline phone remaining time readout; recomposes at most once per second. */
@Composable
private fun InlineRemainingTimeText(
    clock: PlaybackClock,
    durationMs: Long,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val second by remember(clock) { derivedStateOf { clock.positionMs.coerceAtLeast(0L) / 1_000L } }
    recordRecomposition("remaining")
    Text(
        "−" + formatPlaybackTime((durationMs - second * 1_000L).coerceAtLeast(0L)),
        modifier, color = color, fontSize = fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** The bar: the part played, the marks, the thumb. On a computer a hover names the time under the pointer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlsScope.SeekBar(trackHeight: Int, thumb: Int) {
    recordRecomposition("seekBar")
    val form = config.formFactor
    val state = playback
    val focusManager = LocalFocusManager.current
    // While the thumb is dragged the bar shows the drag position and the picture follows it
    // (engines coalesce the seeks); letting go seeks to the exact spot.
    var dragging by remember { mutableStateOf<Float?>(null) }
    // Where it was let go, shown until the position gets there, so the thumb never springs back.
    var released by remember(state.media) { mutableStateOf<Float?>(null) }
    var hover by remember { mutableStateOf<Float?>(null) }
    var focused by remember { mutableStateOf(false) }
    val duration = state.durationMs.coerceAtLeast(1)
    val livePositionMs = clock.positionMs
    val awaited = released?.takeIf { abs(livePositionMs - (it * duration).toLong()) > CAUGHT_UP_MS }
    LaunchedEffect(released, awaited == null) {
        if (released == null) return@LaunchedEffect
        if (awaited != null) delay(CATCH_UP_WAIT_MS)
        released = null
    }
    val asked = dragging ?: awaited
    val fraction = asked ?: (livePositionMs.toFloat() / duration).coerceIn(0f, 1f)
    val shownMs = asked?.let { (it * duration).toLong() } ?: livePositionMs
    val phone = form == PlayerFormFactor.Phone
    // Controls going while the finger is down on the bar must not leave it held.
    DisposableEffect(Unit) { onDispose { scrubbing(false) } }
    val timeOf = stringResource(Res.string.player_time_of, formatPlaybackTime(shownMs), formatPlaybackTime(state.durationMs))
    val accent = MaterialTheme.colorScheme.primary
    val marks = this.state.marks
    val bar = trackHeight.px
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth
        Slider(
            value = fraction,
            onValueChange = {
                dragging = it
                released = null
                send(PlayerEvent.SeekTo((it * duration).toLong()))
            },
            onValueChangeFinished = {
                dragging?.let { send(PlayerEvent.SeekTo((it * duration).toLong())) }
                released = dragging
                dragging = null
            },
            enabled = state.canSeek,
            thumb = {
                val size = (if (focused) thumb + 6 else thumb).px
                Box(
                    Modifier.size(size).drawBehind {
                        if (focused) drawCircle(accent, radius = this.size.minDimension / 2 + 5.dp.toPx())
                        // A phone: a dark edge, so the white thumb shows on a white picture.
                        if (phone) drawCircle(Overlay.edge, radius = this.size.minDimension / 2 + 2.dp.toPx())
                    }
                        .clip(CircleShape).background(Color.White),
                )
            },
            track = {
                Box(
                    Modifier.fillMaxWidth().height(bar).drawBehind {
                        val round = CornerRadius(size.height / 2)
                        if (phone) {
                            val edge = 1.5.dp.toPx()
                            drawRoundRect(Overlay.edge, Offset(-edge, -edge), Size(size.width + edge * 2, size.height + edge * 2), CornerRadius(size.height / 2 + edge))
                        }
                        drawRoundRect(if (phone) Overlay.markOnTrack else Overlay.track, cornerRadius = round)
                        for (mark in marks) {
                            val from = (mark.startMs.toFloat() / duration).coerceIn(0f, 1f)
                            val to = (mark.endMs.toFloat() / duration).coerceIn(0f, 1f)
                            drawRect(if (phone) Overlay.softer else Overlay.markOnTrack, Offset(size.width * from, 0f), Size(size.width * (to - from), size.height))
                        }
                        drawRoundRect(accent, size = Size(size.width * fraction, size.height), cornerRadius = round)
                    },
                )
            },
            modifier = Modifier.fillMaxWidth().height(if (phone) TOUCH_HEIGHT else maxOf(bar, (thumb + 8).px))
                // A finger is followed here, before the slider and the video's gestures see it: the
                // thumb stays under it (the slider's own drag trails by the touch slop).
                .pointerInput(phone, state.canSeek, duration) {
                    if (!phone || !state.canSeek) return@pointerInput
                    val half = thumb.dp.toPx() / 2
                    fun follow(x: Float) {
                        val at = ((x - half) / (size.width - half * 2)).coerceIn(0f, 1f)
                        if (at == dragging) return
                        dragging = at
                        released = null
                        send(PlayerEvent.SeekTo((at * duration).toLong()))
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        scrubbing(true)
                        try {
                            down.consume()
                            follow(down.position.x)
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val finger = event.changes.firstOrNull { it.id == down.id }
                                if (finger != null) follow(finger.position.x)
                                event.changes.forEach { it.consume() }
                            } while (finger?.pressed == true)
                            released = dragging
                        } finally {
                            dragging = null
                            scrubbing(false)
                        }
                    }
                }
                .focusRequester(seekFocus).desktopNoFocus()
                .onFocusChanged { focused = it.isFocused || it.hasFocus }
                // Screen readers say the time ("1:23 of 40:00"), not a percentage.
                .semantics { stateDescription = timeOf; contentDescription = timeOf }
                .onPreviewKeyEvent { e -> if (form == PlayerFormFactor.Tv) tvSeekBarKey(e, send, focusManager) else false }
                .pointerInput(form) {
                    if (form != PlayerFormFactor.Desktop) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            hover = when (e.type) {
                                PointerEventType.Exit -> null
                                PointerEventType.Move, PointerEventType.Enter -> (e.changes.first().position.x / size.width).coerceIn(0f, 1f)
                                else -> hover
                            }
                        }
                    }
                },
        )
        // The time under the finger or the pointer.
        (dragging ?: hover)?.takeIf { state.canSeek }?.let { at ->
            val time = (at * duration).toLong()
            val mark = marks.firstOrNull { it.kind != MarkKind.Credits && time >= it.startMs && time < it.endMs }
            Text(
                listOfNotNull(formatPlaybackTime(time), mark?.let { markEnds(it) }).joinToString(" · "),
                Modifier.offset(x = (width * at - 60.dp).coerceIn(0.dp, (width - 160.dp).coerceAtLeast(0.dp)), y = (if (phone) -30 else -34).dp)
                    .clip(RoundedCornerShape(6.dp)).background(Overlay.onFocus).padding(horizontal = 8.dp, vertical = 4.dp),
                color = Color.White, fontSize = if (phone) 16.text else 12.text, textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun markEnds(mark: PlaybackMark): String = stringResource(
    if (mark.kind == MarkKind.Recap) Res.string.player_recap_ends else Res.string.player_intro_ends,
    formatPlaybackTime(mark.endMs),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlsScope.VolumeSlider() {
    val label = stringResource(Res.string.player_volume)
    Slider(
        value = if (playback.muted) 0f else playback.volume.toFloat(),
        onValueChange = { send(PlayerEvent.SetVolume(it.toInt())) },
        valueRange = 0f..PlayerController.MAX_VOLUME.toFloat(),
        modifier = Modifier.width(100.dp).height(24.dp).probe("volume").desktopNoFocus().semantics { contentDescription = label },
        thumb = { Box(Modifier.size(10.dp).clip(CircleShape).background(Color.White)) },
        track = { s ->
            Box(
                Modifier.fillMaxWidth().height(4.dp).drawBehind {
                    drawRoundRect(Overlay.track, cornerRadius = CornerRadius(size.height / 2))
                    val part = s.value / PlayerController.MAX_VOLUME
                    drawRoundRect(Color.White, size = Size(size.width * part, size.height), cornerRadius = CornerRadius(size.height / 2))
                },
            )
        },
    )
}

/**
 * TV remote on the seek bar: left/right jump 10 s (the slider's own step would be a tiny fraction
 * of a long film), up/down leave the bar, so focus is never trapped in it.
 */
private fun tvSeekBarKey(e: KeyEvent, send: (PlayerEvent) -> Unit, focusManager: FocusManager): Boolean {
    if (e.type != KeyEventType.KeyDown) return e.key in setOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown)
    when (e.key) {
        // Holding left or right seeks further the longer it is held, as the keyboard's arrows do.
        Key.DirectionLeft -> send(PlayerEvent.SeekStep(forward = false))
        Key.DirectionRight -> send(PlayerEvent.SeekStep(forward = true))
        Key.DirectionUp -> focusManager.moveFocus(FocusDirection.Up)
        Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Down)
        else -> return false
    }
    return true
}
