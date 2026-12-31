package com.ks.utility.playbackui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ks.utility.playbackengine.player.AudioNotice
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackengine.player.PlaybackStatus
import com.ks.utility.playbackengine.player.SEEK_STEP_MS
import com.ks.utility.playbackengine.ui.LocalSubtitleBottomInset
import com.ks.utility.playbackui.KS_BILINGUAL_LINE_HEIGHT_RATIO
import com.ks.utility.playbackui.PlaybackMark
import com.ks.utility.playbackui.PlayerConfig
import com.ks.utility.playbackui.PlayerEvent
import com.ks.utility.playbackui.PlayerFormFactor
import com.ks.utility.playbackui.PlayerSlots
import com.ks.utility.playbackui.PlayerTheme
import com.ks.utility.playbackui.PlayerUiState
import com.ks.utility.playbackui.player.PlayerAction
import com.ks.utility.playbackui.player.PlayerController
import com.ks.utility.playbackui.player.formatPlaybackTime
import com.ks.utility.playbackui.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private const val HIDE_AFTER_MS = 3_000L
private const val SCROLL_HINT_MS = 700L

/** A skip button nobody uses fades after this; it comes back with the controls. */
private const val SKIP_FADES_MS = 8_000L

/**
 * Turns desktop scrolling into seeking and volume. Sideways movement (a trackpad swipe) adds up
 * and seeks 2 seconds per step, vertical movement changes the volume 5 per step; the stronger
 * direction of each event wins, so a slightly diagonal swipe does one thing.
 */
internal class DesktopScroll {
    private var sideways = 0f
    private var vertical = 0f

    fun handle(dx: Float, dy: Float, state: PlaybackState, onEvent: (PlayerEvent) -> Unit): GestureHint? {
        if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
            if (!state.canSeek) return null
            sideways += dx
            val steps = sideways.toInt()
            if (steps == 0) return null
            sideways -= steps
            val target = (state.positionMs + steps * SEEK_PER_STEP_MS).coerceIn(0, state.durationMs)
            onEvent(PlayerEvent.SeekTo(target))
            return GestureHint.Seek(target, target - state.positionMs)
        }
        vertical += dy
        val steps = vertical.toInt()
        if (steps == 0) return null
        vertical -= steps
        val level = (state.volume - steps * VOLUME_PER_STEP).coerceIn(0, PlayerController.MAX_VOLUME)
        onEvent(PlayerEvent.SetVolume(level))
        return GestureHint.Volume(level)
    }

    private companion object {
        const val SEEK_PER_STEP_MS = 2_000L
        const val VOLUME_PER_STEP = 5
    }
}

/** The event a key's [action] stands for; null for what the screen does itself and volume keys on TV. */
internal fun eventFor(action: PlayerAction, playback: PlaybackState, form: PlayerFormFactor): PlayerEvent? = when (action) {
    // Play is offered once the picture has loaded, not before.
    PlayerAction.TogglePlay -> PlayerEvent.TogglePlay.takeIf { playback.status == PlaybackStatus.Playing || playback.pictureLoaded }
    PlayerAction.Play -> PlayerEvent.TogglePlay.takeIf { playback.status != PlaybackStatus.Playing && playback.pictureLoaded }
    PlayerAction.Pause -> PlayerEvent.TogglePlay.takeIf { playback.status == PlaybackStatus.Playing }
    PlayerAction.SeekBack -> PlayerEvent.SeekStep(forward = false)
    PlayerAction.SeekForward -> PlayerEvent.SeekStep(forward = true)
    PlayerAction.SeekBackLong -> PlayerEvent.SeekBy(-PlayerController.SEEK_LONG_STEP_MS)
    PlayerAction.SeekForwardLong -> PlayerEvent.SeekBy(PlayerController.SEEK_LONG_STEP_MS)
    // TV: the remote has its own volume keys for the TV.
    PlayerAction.VolumeUp -> PlayerEvent.SetVolume(playback.volume + PlayerController.VOLUME_STEP).takeIf { form != PlayerFormFactor.Tv }
    PlayerAction.VolumeDown -> PlayerEvent.SetVolume(playback.volume - PlayerController.VOLUME_STEP).takeIf { form != PlayerFormFactor.Tv }
    PlayerAction.ToggleMute -> PlayerEvent.SetMuted(!playback.muted)
    PlayerAction.ToggleFullScreen -> PlayerEvent.ToggleFullScreen
    PlayerAction.Slower -> PlayerEvent.SetSpeed(com.ks.utility.playbackui.player.nextSpeed(playback.speed, faster = false))
    PlayerAction.Faster -> PlayerEvent.SetSpeed(com.ks.utility.playbackui.player.nextSpeed(playback.speed, faster = true))
    PlayerAction.NextItem -> PlayerEvent.Next
    PlayerAction.PreviousItem -> PlayerEvent.Previous
    PlayerAction.NextChapter -> com.ks.utility.playbackui.nextChapterMs(playback.chapters, playback.positionMs)?.let { PlayerEvent.SeekTo(it) }
    PlayerAction.PreviousChapter -> com.ks.utility.playbackui.previousChapterMs(playback.chapters, playback.positionMs)?.let { PlayerEvent.SeekTo(it) }
    PlayerAction.Skip -> PlayerEvent.Skip
    PlayerAction.SubtitleEarlier -> PlayerEvent.SetSubtitleDelay(playback.subtitleDelayMs - DELAY_STEP_MS)
    PlayerAction.SubtitleLater -> PlayerEvent.SetSubtitleDelay(playback.subtitleDelayMs + DELAY_STEP_MS)
    PlayerAction.AudioEarlier -> PlayerEvent.SetAudioDelay(playback.audioDelayMs - DELAY_STEP_MS)
    PlayerAction.AudioLater -> PlayerEvent.SetAudioDelay(playback.audioDelayMs + DELAY_STEP_MS)
    PlayerAction.FrameBack -> PlayerEvent.StepFrameBack
    PlayerAction.FrameForward -> PlayerEvent.StepFrameForward
    PlayerAction.CycleAbRepeat -> PlayerEvent.CycleAbRepeat
    PlayerAction.SaveSnapshot -> PlayerEvent.SaveSnapshot
    PlayerAction.Back, PlayerAction.Subtitles, PlayerAction.ToggleInspector, PlayerAction.Help -> null
}

internal const val DELAY_STEP_MS = 100L

/** Compact corner HUD hint for desktop keyboard/wheel actions without raising the full bar (D6). */
internal fun desktopHudHint(action: PlayerAction, playback: PlaybackState): GestureHint? = when (action) {
    PlayerAction.VolumeUp -> GestureHint.Volume((playback.volume + PlayerController.VOLUME_STEP).coerceIn(0, PlayerController.MAX_VOLUME))
    PlayerAction.VolumeDown -> GestureHint.Volume((playback.volume - PlayerController.VOLUME_STEP).coerceIn(0, PlayerController.MAX_VOLUME))
    PlayerAction.ToggleMute -> GestureHint.Muted(!playback.muted)
    PlayerAction.Slower -> GestureHint.Speed(com.ks.utility.playbackui.player.nextSpeed(playback.speed, faster = false))
    PlayerAction.Faster -> GestureHint.Speed(com.ks.utility.playbackui.player.nextSpeed(playback.speed, faster = true))
    PlayerAction.SubtitleEarlier -> GestureHint.Timing(subtitle = true, delayMs = playback.subtitleDelayMs - DELAY_STEP_MS)
    PlayerAction.SubtitleLater -> GestureHint.Timing(subtitle = true, delayMs = playback.subtitleDelayMs + DELAY_STEP_MS)
    PlayerAction.AudioEarlier -> GestureHint.Timing(subtitle = false, delayMs = playback.audioDelayMs - DELAY_STEP_MS)
    PlayerAction.AudioLater -> GestureHint.Timing(subtitle = false, delayMs = playback.audioDelayMs + DELAY_STEP_MS)
    PlayerAction.SeekBack -> {
        val target = (playback.positionMs - SEEK_STEP_MS).coerceAtLeast(0L)
        GestureHint.Seek(target, target - playback.positionMs)
    }
    PlayerAction.SeekForward -> {
        val target = (playback.positionMs + SEEK_STEP_MS).let { if (playback.durationMs > 0) it.coerceAtMost(playback.durationMs) else it }
        GestureHint.Seek(target, target - playback.positionMs)
    }
    PlayerAction.SeekBackLong -> {
        val target = (playback.positionMs - PlayerController.SEEK_LONG_STEP_MS).coerceAtLeast(0L)
        GestureHint.Seek(target, target - playback.positionMs)
    }
    PlayerAction.SeekForwardLong -> {
        val target = (playback.positionMs + PlayerController.SEEK_LONG_STEP_MS).let { if (playback.durationMs > 0) it.coerceAtMost(playback.durationMs) else it }
        GestureHint.Seek(target, target - playback.positionMs)
    }
    else -> null
}

/** Whether the skip button shows: while the controls do, or for a while after it appeared unless sent away. */
internal fun skipButtonShows(mark: PlaybackMark?, controlsShown: Boolean, faded: Boolean): Boolean =
    mark != null && (controlsShown || !faded)

private val DefaultPlayerTheme: PlayerTheme = PlayerTheme()

/**
 * The player: the picture, its controls and lists, resume or start over, the skip and next
 * episode buttons, errors and waiting. It draws [state] and reports what the viewer does through
 * [onEvent] (specs/playback-ui.md).
 */
@Composable
public fun PlayerScreen(
    state: PlayerUiState,
    onEvent: (PlayerEvent) -> Unit,
    config: PlayerConfig,
    slots: PlayerSlots,
    modifier: Modifier = Modifier,
    theme: PlayerTheme = DefaultPlayerTheme,
) {
    ThemedPlayer(state, onEvent, config, slots, modifier, theme)
}

/**
 * Holds the fast-moving playback position separately from [PlayerUiState] so periodic ticks
 * (4-5x/sec while playing) only recompose the seek bar and clock readouts — never the full
 * player screen, transport controls, menus, or host slots.
 */
@Stable
internal class PlaybackClock(initialPositionMs: Long) {
    var positionMs: Long by mutableLongStateOf(initialPositionMs)
        private set
    private var lastRawMs: Long = initialPositionMs

    fun update(newPositionMs: Long) {
        if (newPositionMs != lastRawMs) {
            lastRawMs = newPositionMs
            positionMs = newPositionMs
        }
    }
}

/** Strips [PlaybackState.positionMs] so Compose equality skips subtrees that do not draw time. */
private fun PlayerUiState.withoutPosition(): PlayerUiState =
    if (playback.positionMs == 0L) this
    else copy(playback = playback.copy(positionMs = 0L))

/** [PlayerScreen], which can start with a list or the keys open (the tests' pictures). */
@Composable
internal fun ThemedPlayer(
    state: PlayerUiState,
    onEvent: (PlayerEvent) -> Unit,
    config: PlayerConfig,
    slots: PlayerSlots,
    modifier: Modifier = Modifier,
    theme: PlayerTheme = DefaultPlayerTheme,
    initialMenu: Menu? = null,
    initialHelp: Boolean = false,
    initialEqualizer: Boolean = false,
    initialMoreOpen: Boolean = false,
    initialVolumeOpen: Boolean = false,
    initialInspector: Boolean = false,
) {
    val clock = remember { PlaybackClock(state.playback.positionMs) }
    val targetPositionMs = state.playback.positionMs
    SideEffect {
        clock.update(targetPositionMs)
    }
    val stableState = state.withoutPosition()
    val latestState by rememberUpdatedState(state)
    val latestOnEvent by rememberUpdatedState(onEvent)
    val stableSend = remember { { event: PlayerEvent -> latestOnEvent(event) } }
    val stableLatest = remember { { latestState } }

    CompositionLocalProvider(LocalFormFactor provides config.formFactor) {
        MaterialTheme(colorScheme = theme.colors, typography = theme.typography) {
            if (config.rotation == null || config.formFactor != PlayerFormFactor.Phone) {
                Player(stableState, stableSend, stableLatest, clock, config, slots, theme.logo, modifier, initialMenu, initialHelp, initialEqualizer, inline = false, initialMoreOpen = initialMoreOpen, initialVolumeOpen = initialVolumeOpen, initialInspector = initialInspector)
            } else {
                // Phone that turns: upright, the picture stands on top in 16:9 with the details below;
                // sideways it fills the screen. One tree for both, so the player (its panels, its
                // video surface) is the same one when the phone turns.
                val window = LocalWindowInfo.current.containerSize
                val split = window.height > window.width && !config.inPictureInPicture && stableState.song == null
                Column(modifier.fillMaxSize().background(if (split) MaterialTheme.colorScheme.background else Color.Black)) {
                    Box(
                        if (split) Modifier.fillMaxWidth().background(Color.Black).windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
                        else Modifier.fillMaxSize(),
                    ) {
                        Box(
                            // The window's insets belong to the whole screen, not to this part of it.
                            if (split) Modifier.fillMaxWidth().aspectRatio(PORTRAIT_PICTURE_RATIO).consumeWindowInsets(WindowInsets.safeDrawing)
                            else Modifier.fillMaxSize(),
                        ) {
                            Player(stableState, stableSend, stableLatest, clock, config, slots, theme.logo, Modifier.fillMaxSize(), initialMenu, initialHelp, initialEqualizer, inline = split)
                        }
                    }
                    if (split) {
                        Column(
                            Modifier.weight(1f).fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val details = slots.details
                            if (details != null) details(stableState) else DefaultDetails(stableState)
                        }
                    }
                }
            }
        }
    }
}

/** The picture's shape when the phone is upright (the owner's mockup, 2026-12-14). */
internal const val PORTRAIT_PICTURE_RATIO = 16f / 9f

/** What stands below the upright picture when the app gives nothing: the title and its line. */
@Composable
private fun DefaultDetails(state: PlayerUiState) {
    val current = state.episodes?.current
    val title = current?.title ?: state.playback.media?.title.orEmpty()
    Text(title, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleLarge)
    current?.detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
}

/** Records composition counts in tests (null in apps). */
internal val LocalRecompositionProbe = staticCompositionLocalOf<((String) -> Unit)?> { null }

@Composable
internal inline fun recordRecomposition(name: String) {
    LocalRecompositionProbe.current?.invoke(name)
}

@Composable
private fun Player(
    state: PlayerUiState,
    onEvent: (PlayerEvent) -> Unit,
    latestState: () -> PlayerUiState,
    clock: PlaybackClock,
    config: PlayerConfig,
    slots: PlayerSlots,
    logo: (@Composable () -> Unit)?,
    modifier: Modifier,
    initialMenu: Menu?,
    initialHelp: Boolean,
    initialEqualizer: Boolean,
    /** Upright on a phone that turns: the picture is a 16:9 part of the screen, with small controls. */
    inline: Boolean = false,
    initialMoreOpen: Boolean = false,
    initialVolumeOpen: Boolean = false,
    initialInspector: Boolean = false,
) {
    recordRecomposition("player")
    val playback = state.playback
    val form = config.formFactor
    val send by rememberUpdatedState(onEvent)

    // Every interaction bumps the counter; the controls hide 3 s after the last one while playing.
    var interaction by remember { mutableIntStateOf(0) }
    var controlsShown by remember { mutableStateOf(true) }
    fun poke() { controlsShown = true; interaction++ }
    var lastReportedHud by remember { mutableStateOf(true) }
    LaunchedEffect(controlsShown) {
        if (controlsShown != lastReportedHud) {
            lastReportedHud = controlsShown
            send(PlayerEvent.SetHudVisible(controlsShown))
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (!lastReportedHud) {
                lastReportedHud = true
                send(PlayerEvent.SetHudVisible(true))
            }
        }
    }
    var menu by remember { mutableStateOf(initialMenu) }
    var appMenuOpen by remember { mutableStateOf(initialMoreOpen || initialVolumeOpen) }
    var controlsHovered by remember { mutableStateOf(false) }
    // How much of the bottom the controls take, once laid out ([ControlsScope.barHeight]).
    var barMeasured by remember(form) { mutableStateOf(0.dp) }
    var buttonsMeasured by remember(form) { mutableStateOf(0.dp) }
    // A finger or button is down on the seek bar: the controls stay, and no gesture takes the touch.
    var scrubbing by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(initialHelp) }
    var inspectorOpen by remember { mutableStateOf(initialInspector) }
    // The custom equalizer, a page of the Sound panel.
    var equalizer by remember { mutableStateOf(initialEqualizer) }
    // Phone: pinch switches between fitting and filling the screen; gestures show a hint.
    var fill by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf<GestureHint?>(null) }
    var fastSpeedBefore by remember { mutableStateOf<Float?>(null) }
    val brightness by rememberUpdatedState(config.brightness)
    // Phone: a volume or brightness bar goes a few seconds after the finger.
    var levelHeld by remember { mutableStateOf(false) }
    LaunchedEffect(levelHeld, hint) {
        if (form == PlayerFormFactor.Phone && !levelHeld && (hint is GestureHint.Volume || hint is GestureHint.Brightness)) {
            delay(LEVEL_LINGERS_MS)
            hint = null
        }
    }
    // Desktop: a hint from the trackpad or wheel fades a moment after the last scroll.
    var scrollHintAt by remember { mutableIntStateOf(0) }
    LaunchedEffect(scrollHintAt) {
        if (scrollHintAt > 0) { delay(SCROLL_HINT_MS); if (fastSpeedBefore == null) hint = null }
    }
    val scroll = remember { DesktopScroll() }
    val systemEdges = WindowInsets.systemGestures
    // A song without a picture leaves nothing to clear the screen for: the controls stay.
    val cover = showsCover(state)
    LaunchedEffect(interaction, playback.isPlaying, appMenuOpen, scrubbing, cover, controlsHovered, menu) {
        if (playback.isPlaying && !appMenuOpen && !scrubbing && !cover && !controlsHovered && menu == null) {
            delay(HIDE_AFTER_MS)
            controlsShown = false
        } else {
            controlsShown = true
        }
    }

    var skipFaded by remember(state.skippable) { mutableStateOf(false) }
    LaunchedEffect(state.skippable) {
        if (state.skippable != null) { delay(SKIP_FADES_MS); skipFaded = true }
    }
    val resume = state.resume
    // A question takes the screen: nothing else is shown over the picture, and keys move within it.
    val question = resume != null || state.askStillWatching || playback.error != null
    if (question) menu = null
    val card = state.nextEpisode.takeUnless { question || menu != null }
    val skipShown = !question && menu == null && card == null && skipButtonShows(state.skippable, controlsShown, skipFaded)
    val offers = skipShown || card != null
    val modal = question || menu != null
    val showControls = (controlsShown || cover) && !modal && !config.inPictureInPicture && card == null

    PauseWhilePanelOpen(
        // The Sound panel plays on: its modes are judged by ear.
        open = config.pauseWhilePanelOpen && menu in setOf(Menu.Audio, Menu.Subtitles, Menu.Speed), question = question,
        playback = { latestState().playback }, toggle = { send(PlayerEvent.TogglePlay) },
    )

    val rootFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val seekFocus = remember { FocusRequester() }
    val offerFocus = remember { FocusRequester() }
    // TV: a list opened from a button gives the focus back to that button.
    var returnTo by remember { mutableStateOf<Menu?>(null) }
    val openerFocus = remember { FocusRequester() }
    // Desktop: Tab moves through the buttons; Enter presses the focused one, Space stays play/pause.
    var controlFocused by remember { mutableStateOf(false) }
    var offerFocused by remember { mutableStateOf(false) }
    // TV: controls brought up by a seek key open on the seek bar, so holding the key keeps seeking.
    var focusSeekBar by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { runCatching { rootFocus.requestFocus() } }
    LaunchedEffect(controlsShown, state.skippable, card?.episode, state.askStillWatching, resume != null, playback.error, menu == null) {
        // The lists take the focus themselves.
        if (menu != null) return@LaunchedEffect
        // A computer's controls going take a focused button with them; the player takes the focus back.
        if (form == PlayerFormFactor.Desktop && !controlsShown && !question) runCatching { rootFocus.requestFocus() }
        // A button the controls are still laying out takes the focus a frame or two later.
        suspend fun FocusRequester.take() {
            for (attempt in 1..5) {
                if (runCatching { requestFocus() }.isSuccess) return
                withFrameNanos { }
            }
        }
        if (form == PlayerFormFactor.Tv && returnTo != null && !question) {
            poke()
            withFrameNanos { }
            openerFocus.take()
            returnTo = null
        } else if ((question || offers) && form != PlayerFormFactor.Phone && !focusSeekBar) {
            // What is asked or offered takes the focus, so OK or Enter presses it.
            offerFocus.take()
        } else if (form == PlayerFormFactor.Tv) {
            when {
                !controlsShown -> rootFocus.take()
                focusSeekBar -> { withFrameNanos { }; seekFocus.take() }
                else -> { withFrameNanos { }; playFocus.take() }
            }
        } else if (!question) {
            rootFocus.take()
        }
        focusSeekBar = false
    }

    // TV: a button can go while it has the focus (Next on reaching the last episode, a list the
    // new film has nothing for). Play takes the focus then.
    val buttons = listOf(
        state.episodes?.previous != null, state.episodes?.next != null,
        playback.audioTracks.size > 1, playback.subtitleTracks.isNotEmpty() || state.outsideSubtitles.isNotEmpty(),
    )
    LaunchedEffect(buttons) {
        if (form != PlayerFormFactor.Tv) return@LaunchedEffect
        // Time for the focus to leave a button that went.
        repeat(2) { withFrameNanos { } }
        if (controlsShown && !modal && !controlFocused && !offerFocused && returnTo == null) runCatching { playFocus.requestFocus() }
    }

    /** Back: what is on top goes first; a list closes before the player is left. */
    fun back() {
        when {
            menu == Menu.Sound && equalizer -> equalizer = false
            menu != null -> {
                if (menu == Menu.Sound) send(PlayerEvent.CompareSound(false))
                menu = null
            }
            help -> help = false
            inspectorOpen -> inspectorOpen = false
            question -> send(PlayerEvent.Close)
            card != null -> send(PlayerEvent.WatchCredits)
            // The skip button alone is hidden by Back.
            form == PlayerFormFactor.Tv && skipShown && !controlsShown -> skipFaded = true
            config.fullScreen && form == PlayerFormFactor.Desktop -> send(PlayerEvent.ToggleFullScreen)
            form == PlayerFormFactor.Tv && controlsShown && playback.isPlaying && !cover -> { controlsShown = false; skipFaded = true }
            else -> send(PlayerEvent.Close)
        }
    }

    // A Back key that is down and already acted on. Newer Android also runs its own Back for that
    // same press, which must then do nothing.
    var keyBack by remember { mutableStateOf(false) }
    // Android's own Back: the gesture, or the button where no key reaches the screen.
    PlatformBackHandler { if (keyBack) keyBack = false else { send(PlayerEvent.UserInput); back() } }

    fun handle(event: KeyEvent, tvControlsShown: Boolean): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val action = actionForKey(
            event.key,
            event.isShiftPressed,
            tvControlsShown,
            metaOrCtrl = event.isMetaPressed || event.isCtrlPressed,
        )
        if (action == null) {
            if (tvControlsShown || !slots.onKey(event.key)) return false
            send(PlayerEvent.UserInput)
            poke()
            return true
        }
        if (action == PlayerAction.Back) { send(PlayerEvent.UserInput); back(); return true }
        val isTiming = action in setOf(PlayerAction.SubtitleEarlier, PlayerAction.SubtitleLater, PlayerAction.AudioEarlier, PlayerAction.AudioLater)
        if (isTiming && !config.delayControls) return false
        if ((action == PlayerAction.FrameBack || action == PlayerAction.FrameForward) && !config.frameStepControls) return false
        if (action == PlayerAction.SaveSnapshot && !config.snapshotControls) return false
        if (form == PlayerFormFactor.Tv && !tvControlsShown && !controlsShown &&
            action in setOf(PlayerAction.SeekBack, PlayerAction.SeekForward, PlayerAction.SeekBackLong, PlayerAction.SeekForwardLong)
        ) focusSeekBar = true
        val hud = if (form == PlayerFormFactor.Desktop) desktopHudHint(action, latestState().playback) else null
        if (hud != null) {
            // D6: brief corner HUD without raising the full bar on desktop.
            hint = hud
            scrollHintAt++
            if (controlsShown) interaction++
        } else {
            poke()
        }
        when (action) {
            PlayerAction.Subtitles -> if (config.trackMenus) menu = Menu.Subtitles
            PlayerAction.ToggleInspector -> inspectorOpen = !inspectorOpen
            PlayerAction.Help -> help = !help
            else -> Unit
        }
        send(eventFor(action, latestState().playback, form) ?: PlayerEvent.UserInput)
        return true
    }

    /** Keys while a list or a question is up: only Back, and on a computer Space, are the player's. */
    fun handleModal(event: KeyEvent): Boolean {
        // A computer: Option held in the Sound panel compares with the original.
        if (menu == Menu.Sound && form == PlayerFormFactor.Desktop && event.key in setOf(Key.AltLeft, Key.AltRight)) {
            send(PlayerEvent.CompareSound(event.type == KeyEventType.KeyDown))
            return true
        }
        if (event.type != KeyEventType.KeyDown) return false
        val action = actionForKey(event.key, event.isShiftPressed, tvControlsShown = true)
        if (action == PlayerAction.Back) { back(); return true }
        if (resume != null && event.key == Key.Spacebar && form == PlayerFormFactor.Desktop) { send(PlayerEvent.Resume); return true }
        return false
    }

    val hideCursor = form == PlayerFormFactor.Desktop && !showControls && !modal
    val idlePointer = if (hideCursor) hiddenPointerIcon() else null
    Box(
        modifier.then(slots.modifier).fillMaxSize()
            .background(Color.Black)
            .then(if (idlePointer != null) Modifier.pointerHoverIcon(idlePointer) else Modifier)
            // Desktop: keys always drive the player, whatever has focus. TV: while the controls
            // or an offered button are shown, the remote moves focus between them first.
            .onPreviewKeyEvent {
                // Back acts when pressed; its release is taken too, or older Android runs its own Back.
                if (it.key == Key.Back) {
                    keyBack = it.type == KeyEventType.KeyDown
                    if (!keyBack) return@onPreviewKeyEvent true
                }
                val enterOnButton = form == PlayerFormFactor.Desktop && (controlFocused || offerFocused) &&
                    it.key in setOf(Key.Enter, Key.NumPadEnter)
                when {
                    modal -> handleModal(it)
                    enterOnButton -> false
                    form != PlayerFormFactor.Tv || (!controlsShown && !offerFocused) -> handle(it, false)
                    else -> false
                }
            }
            .onKeyEvent { if (form == PlayerFormFactor.Tv && !modal) handle(it, true) else false }
            .focusRequester(rootFocus)
            .focusable()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type == PointerEventType.Move || e.type == PointerEventType.Press) {
                            if (e.type == PointerEventType.Press) send(PlayerEvent.UserInput)
                            poke()
                        }
                        // Desktop: a two-finger sideways swipe seeks; the wheel or a vertical swipe changes the volume.
                        if (form == PlayerFormFactor.Desktop && config.gestures && menu == null && e.type == PointerEventType.Scroll) {
                            val delta = e.changes.first().scrollDelta
                            scroll.handle(delta.x, delta.y, latestState().playback, send)?.let { hint = it; scrollHintAt++ }
                            e.changes.forEach { it.consume() }
                        }
                    }
                }
            }
            .then(
                if (form == PlayerFormFactor.Phone && config.gestures && !modal) Modifier.phoneGestures(
                    state = { latestState().playback }, onEvent = { send }, brightnessNow = { brightness },
                    fill = { fill }, onFill = { fill = it }, onHint = { hint = it }, taken = { scrubbing },
                    onLevel = { levelHeld = it }, systemEdges = { systemEdges },
                ) else Modifier,
            )
            .pointerInput(form, config.gestures, modal) {
                if (modal) return@pointerInput
                detectTapGestures(
                    // Phone: a long press plays at 2× until the finger lifts.
                    onPress = {
                        tryAwaitRelease()
                        fastSpeedBefore?.let { send(PlayerEvent.SetSpeed(it)); fastSpeedBefore = null; hint = null }
                    },
                    onLongPress = {
                        if (form == PlayerFormFactor.Phone && config.gestures && !scrubbing && latestState().playback.isPlaying && fastSpeedBefore == null) {
                            fastSpeedBefore = latestState().playback.speed
                            send(PlayerEvent.SetSpeed(2f))
                            hint = GestureHint.Fast
                        }
                    },
                    onDoubleTap = { offset ->
                        when {
                            scrubbing -> Unit
                            form == PlayerFormFactor.Desktop -> send(PlayerEvent.ToggleFullScreen)
                            config.gestures -> send(PlayerEvent.SeekBy(if (offset.x < size.width / 2) -SEEK_STEP_MS else SEEK_STEP_MS))
                        }
                    },
                    onTap = {
                        // Desktop: single click on the video toggles play/pause (guarded by double-tap timeout).
                        if (form == PlayerFormFactor.Desktop && !scrubbing && !controlsHovered) {
                            send(eventFor(PlayerAction.TogglePlay, latestState().playback, form) ?: PlayerEvent.UserInput)
                        }
                    },
                )
            },
    ) {
        // TV: while the next episode is offered, the credits play on in a smaller picture.
        val small = form == PlayerFormFactor.Tv && card != null
        if (small) Box(Modifier.fillMaxSize().background(Color(0xFF151A21)))
        // Subtitles stand clear of the control bar while it shows.
        val upright = form == PlayerFormFactor.Phone && !inline && isUpright(config, LocalWindowInfo.current.containerSize.let { it.width to it.height }, LocalDensity.current)
        // As laid out; the figures stand in only until the controls have been measured once.
        val laidOut = if (upright) maxOf(barMeasured, buttonsMeasured) else barMeasured
        // The controls keep clear of a system bar or cutout below them; the picture does not.
        val insets = controlInsets(form)
        val below = with(LocalDensity.current) { insets.getBottom(this).toDp() }
        val bar = if (laidOut > 0.dp) laidOut + below else when {
            form == PlayerFormFactor.Tv -> 250.px
            form == PlayerFormFactor.Desktop -> 150.px
            upright -> UPRIGHT_CONTROLS_HEIGHT
            else -> 84.px
        }
        val covered = if (showControls) bar else 0.dp
        CompositionLocalProvider(LocalSubtitleBottomInset provides covered) {
            slots.video(if (small) Modifier.padding(start = 48.px, top = 48.px).size(620.px, 350.px) else Modifier.fillMaxSize(), fill)
        }
        val song = state.episodes?.current
        if (cover && song != null) {
            if (!config.inPictureInPicture) SongCover(song, form, upright, slots.artwork) else slots.artwork?.invoke(song, Modifier.fillMaxSize())
        } else if (!playback.hasVideo && (playback.status == PlaybackStatus.Playing || playback.status == PlaybackStatus.Paused)) {
            AudioOnly(playback)
        }
        // Over the picture; while the controls show, their spinner says it.
        if (showsLoadingNotice(playback, showControls) && playback.error == null && resume == null) {
            Notice(Modifier.align(Alignment.Center)) { Text(stringResource(Res.string.common_loading), color = Color.White, fontSize = 20.text) }
        }
        slots.overlay(this, state)
        // Above the controls, and shown even when they are hidden.
        Column(
            Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 72.px),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AudioNoticeBanner(playback, Modifier)
            SeekNoticeBanner(playback)
        }
        // Reduce Motion (a system setting): the controls appear and go without fading.
        val reduce = config.reduceMotion
        AnimatedVisibility(
            // In a picture-in-picture window the system draws the buttons; the screen's would be tiny.
            showControls,
            enter = if (reduce) EnterTransition.None else fadeIn(tween(150)),
            exit = if (reduce) ExitTransition.None else fadeOut(tween(180)),
            modifier = Modifier.fillMaxSize().onFocusChanged { controlFocused = it.hasFocus },
        ) {
            CompositionLocalProvider(LocalMenuOpen provides { open: Boolean -> appMenuOpen = open; poke() }) {
                ControlsScope(
                    state, send, config, slots, logo, playFocus, seekFocus, open = { returnTo = it; menu = it },
                    opened = returnTo, openerFocus = openerFocus, scrubbing = { if (scrubbing != it) { scrubbing = it; poke() } },
                    barHeight = { barMeasured = it }, buttonsHeight = { buttonsMeasured = it },
                    // The badge names the new state for a moment, as after a pinch.
                    fill = fill, setFill = { fill = it; hint = GestureHint.Fill(it); scrollHintAt++; poke() },
                    inline = inline,
                    clock = clock,
                    onBarHover = { controlsHovered = it },
                    initialMoreOpen = initialMoreOpen,
                    initialVolumeOpen = initialVolumeOpen,
                ).Controls()
            }
        }
        // A phone's volume and brightness: a bar on the side the finger works, out from under it.
        // The small picture-in-picture window shows the video only.
        val gestureHint = hint.takeUnless { config.inPictureInPicture }
        val level = gestureHint.takeIf { form == PlayerFormFactor.Phone }
        val side = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 32.dp)
        if (level is GestureHint.Brightness) {
            LevelBar(stringResource(Res.string.player_brightness), level.level, side.align(Alignment.CenterStart))
        }
        if (level is GestureHint.Volume) {
            LevelBar(stringResource(Res.string.player_volume), level.level / PlayerController.MAX_VOLUME.toFloat(), side.align(Alignment.CenterEnd))
        }
        gestureHint?.takeUnless { level is GestureHint.Brightness || level is GestureHint.Volume }?.let {
            // A long press lasts, so its badge stays above the middle buttons.
            // Held upright, below the title, which has lines of its own there.
            val place = when {
                it == GestureHint.Fast || (it is GestureHint.Fill && form == PlayerFormFactor.Phone) ->
                    Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = if (upright) 250.dp else 64.dp)
                form == PlayerFormFactor.Desktop && (it is GestureHint.Volume || it is GestureHint.Muted || it is GestureHint.Speed || it is GestureHint.Timing || it is GestureHint.Seek) ->
                    Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = config.titleBarInset + 52.dp, end = 20.dp)
                it !is GestureHint.Fill -> Modifier.align(Alignment.Center)
                else -> Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 150.px)
            }
            GestureHintBadge(it, place)
        }
        if (!config.inPictureInPicture) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).onFocusChanged { offerFocused = it.hasFocus }) {
                val corner = Modifier.align(Alignment.BottomEnd)
                    .padding(end = if (form == PlayerFormFactor.Phone) 24.dp else 48.px)
                if (card != null) {
                    NextCard(card, slots.artwork, send, offerFocus, corner.padding(bottom = if (form == PlayerFormFactor.Phone) 16.dp else 48.px))
                } else if (skipShown) {
                    state.skippable?.let {
                        // Above the control bar (and clear of bottom subtitles on desktop) while shown.
                        val skipBottom = when {
                            form == PlayerFormFactor.Desktop && showControls -> bar + 48.dp
                            showControls -> bar
                            else -> 40.px
                        }
                        SkipButton(it, clock, send, offerFocus, corner.padding(bottom = skipBottom))
                    }
                }
                if (help && form == PlayerFormFactor.Desktop && !modal) KeyboardHelp(Modifier.align(Alignment.TopEnd).padding(end = 28.dp, top = 64.dp))
                if (inspectorOpen && !modal) {
                    PlaybackInspector(
                        state = state,
                        playback = playback,
                        modifier = Modifier.align(Alignment.TopStart).padding(start = 24.dp, top = config.titleBarInset + 56.dp),
                    )
                }
            }
            val current = state.episodes?.current
            when {
                playback.error != null -> playback.error?.let { ErrorView(playback, it, send, offerFocus) }
                resume != null -> ResumeQuestion(resume, current?.title ?: playback.media?.title.orEmpty(), current?.detail, send, offerFocus)
                state.askStillWatching -> StillWatching(current, send, offerFocus)
            }
            menu?.let {
                MenuPanel(it, state, config, send, equalizer, { show -> equalizer = show }) {
                    equalizer = false
                    if (menu == Menu.Sound) send(PlayerEvent.CompareSound(false))
                    menu = null
                }
            }
        }
    }
}

/**
 * Pauses when a panel opens over a playing video, and plays on when it closes: never a video that
 * was paused before, another one than was paused, or one a question has taken the screen from.
 */
@Composable
private fun PauseWhilePanelOpen(open: Boolean, question: Boolean, playback: () -> PlaybackState, toggle: () -> Unit) {
    // The media this paused, until it is playing again.
    var paused by remember { mutableStateOf<String?>(null) }
    val asked by rememberUpdatedState(question)
    LaunchedEffect(open) {
        if (open) {
            val now = playback()
            if (now.isPlaying) {
                paused = now.media?.uri.orEmpty()
                toggle()
            }
            return@LaunchedEffect
        }
        val media = paused ?: return@LaunchedEffect
        // A panel closed at once: the pause may not have been reported yet.
        withTimeoutOrNull(PAUSE_REPORT_MS) { snapshotFlow { playback().status }.first { it != PlaybackStatus.Playing } }
        val now = playback()
        if (!asked && now.status == PlaybackStatus.Paused && now.media?.uri.orEmpty() == media) toggle()
        paused = null
    }
}

/** How long a pause may take to show in the state. */
private const val PAUSE_REPORT_MS = 1_000L

/** How long a volume or brightness bar stays after the finger lifts, to read the level (the owner). */
private const val LEVEL_LINGERS_MS = 5_000L

/** A vertical bar filled to [level] (0 to 1), with what it is and the level in numbers. */
@Composable
private fun LevelBar(name: String, level: Float, modifier: Modifier) {
    val percent = (level.coerceIn(0f, 1f) * 100).roundToInt()
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(Overlay.panel).padding(horizontal = 12.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$name $percent" },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("$percent", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Box(Modifier.size(width = 12.dp, height = 160.dp).clip(RoundedCornerShape(6.dp)).background(Overlay.track), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(level.coerceIn(0f, 1f)).background(Color.White))
        }
        Text(name, color = Overlay.soft, fontSize = 12.sp)
    }
}

@Composable
private fun GestureHintBadge(hint: GestureHint, modifier: Modifier) {
    val text = when (hint) {
        is GestureHint.Seek -> {
            val sign = if (hint.deltaMs < 0) "−" else "+"
            "${formatPlaybackTime(hint.targetMs)}   ($sign${formatPlaybackTime(kotlin.math.abs(hint.deltaMs))})"
        }
        is GestureHint.Volume -> "${stringResource(Res.string.player_volume)}  ${hint.level}"
        is GestureHint.Muted -> stringResource(if (hint.muted) Res.string.player_mute else Res.string.player_unmute)
        is GestureHint.Speed -> "${stringResource(Res.string.player_speed)}  ${com.ks.utility.playbackui.player.formatSpeed(hint.speed)}"
        is GestureHint.Timing -> {
            val what = stringResource(if (hint.subtitle) Res.string.player_subtitles else Res.string.player_audio)
            "$what  ${formatDelaySeconds(hint.delayMs)}"
        }
        is GestureHint.Brightness -> "${stringResource(Res.string.player_brightness)}  ${(hint.level * 100).toInt()}"
        is GestureHint.Fill -> stringResource(if (hint.fill) Res.string.player_fill_screen else Res.string.player_fit_screen)
        GestureHint.Fast -> "2×  ▶▶"
    }
    Notice(modifier) { Text(text, color = Color.White, fontSize = 20.text) }
}

@Composable
private fun AudioOnly(state: PlaybackState) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(PlayerIcons.Audio, null, Modifier.size(72.px), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(16.px))
            Text(
                state.media?.title.orEmpty(),
                Modifier.probe("audioTitle"),
                fontSize = 22.text,
                color = Color.White,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** How long the message about unplayable audio stays on screen. */
private const val AUDIO_NOTICE_MS = 8_000L

@Composable
private fun AudioNoticeBanner(state: PlaybackState, modifier: Modifier) {
    val notice = state.audioNotice ?: return
    var shown by remember(state.media, notice) { mutableStateOf(true) }
    LaunchedEffect(state.media, notice) { delay(AUDIO_NOTICE_MS); shown = false }
    if (!shown) return
    val message = when (notice) {
        AudioNotice.OtherTrack -> Res.string.audio_notice_other_track
        AudioNotice.NoAudio -> Res.string.audio_notice_no_audio
    }
    Notice(modifier.padding(horizontal = 16.dp)) { Text(stringResource(message), color = Color.White, fontSize = 18.text) }
}

/** How long a message about seeking stays on screen. */
private const val SEEK_NOTICE_MS = 5_000L

/**
 * Says that the video allows no seeking, when that becomes known and at each try after, and that a
 * seek did not work.
 */
@Composable
private fun SeekNoticeBanner(state: PlaybackState) {
    val unseekable = !state.seekable && state.durationMs > 0
    val refused = state.refusedSeeks
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(state.media, unseekable, refused) {
        shown = unseekable || refused > 0
        if (shown) { delay(SEEK_NOTICE_MS); shown = false }
    }
    if (!shown || state.error != null) return
    val message = if (unseekable) Res.string.seek_unavailable else Res.string.seek_failed
    Notice(Modifier.padding(horizontal = 16.dp)) { Text(stringResource(message), color = Color.White, fontSize = 18.text) }
}

/** Toggleable monochrome Playback Inspector overlay (`Cmd+I` / `Ctrl+I`) driven strictly by existing state. */
@Composable
private fun PlaybackInspector(state: PlayerUiState, playback: PlaybackState, modifier: Modifier = Modifier) {
    val unknown = stringResource(Res.string.player_inspector_unknown)
    val soundValue = state.sound?.let { s ->
        val mode = stringResource(s.playing.title)
        val suffix = when {
            s.passthrough -> stringResource(Res.string.player_inspector_passthrough)
            s.toneOnly -> stringResource(Res.string.player_inspector_tone_only)
            s.output != null -> stringResource(Res.string.sound_dsp_active)
            else -> null
        }
        listOfNotNull(mode, suffix).joinToString(" · ")
    } ?: unknown
    val outputValue = state.sound?.output?.let { stringResource(it.title) } ?: unknown
    val titleFont = 13.text
    Column(
        modifier
            .widthIn(min = 240.dp, max = 340.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xE8101418))
            .border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            stringResource(Res.string.player_inspector),
            color = Color.White,
            fontSize = titleFont,
            lineHeight = (titleFont.value * KS_BILINGUAL_LINE_HEIGHT_RATIO).sp,
            fontWeight = FontWeight.SemiBold,
        )
        InspectorRow(stringResource(Res.string.player_inspector_resolution), unknown)
        InspectorRow(stringResource(Res.string.player_inspector_codec), unknown)
        InspectorRow(stringResource(Res.string.player_inspector_sound), soundValue)
        if (state.sound?.output != null) {
            InspectorRow(stringResource(Res.string.player_inspector_output), outputValue)
        }
        InspectorRow(stringResource(Res.string.player_inspector_fps), unknown)
        InspectorRow(stringResource(Res.string.player_inspector_dropped_frames), unknown)
        InspectorRow(stringResource(Res.string.player_inspector_speed), com.ks.utility.playbackui.player.formatSpeed(playback.speed))
    }
}

@Composable
private fun InspectorRow(label: String, value: String) {
    val labelFont = 12.text
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = Overlay.faint,
            fontSize = labelFont,
            lineHeight = (labelFont.value * KS_BILINGUAL_LINE_HEIGHT_RATIO).sp,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            value,
            color = Color.White,
            fontSize = labelFont,
            lineHeight = (labelFont.value * KS_BILINGUAL_LINE_HEIGHT_RATIO).sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
