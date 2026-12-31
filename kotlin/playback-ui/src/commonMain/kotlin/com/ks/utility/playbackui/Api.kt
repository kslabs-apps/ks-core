package com.ks.utility.playbackui

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ks.utility.playbackengine.player.PlaybackState
import com.ks.utility.playbackui.rotation.PlayerRotation

/*
 * The player screen's public API (specs/playback-ui.md): the screen takes an immutable
 * PlayerUiState and sends PlayerEvents; the app configures it, fills its slots and gives it its
 * colours. Everything else is internal.
 */

/** Which kind of device the screen is laid out for; each has its own sizes, keys and gestures. */
public enum class PlayerFormFactor { Desktop, Phone, Tv }

/** The brightness of the app's own window, 0 to 1, for the phone's left-side swipe. */
public interface BrightnessControl {
    public fun current(): Float
    public fun set(level: Float)
}

/** What one app, on one device, switches on. New options come with defaults. */
@Immutable
public class PlayerConfig(
    public val formFactor: PlayerFormFactor,
    public val speedMenu: Boolean = true,
    public val trackMenus: Boolean = true,
    /** A button that lists the episodes to jump to. */
    public val episodeMenu: Boolean = false,
    public val volumeControls: Boolean = true,
    public val gestures: Boolean = true,
    /** Offers "Add subtitle file" in the subtitle menu; the app answers [PlayerEvent.AddSubtitle]. */
    public val addSubtitle: Boolean = false,
    /** Shows the full screen button (desktop); the app answers [PlayerEvent.ToggleFullScreen]. */
    public val fullScreenButton: Boolean = false,
    public val fullScreen: Boolean = false,
    /**
     * The viewer's languages, first in the subtitle list (the app's language for this profile
     * and English); empty for the interface's language and English.
     */
    public val subtitleLanguages: List<String> = emptyList(),
    /** The Sound button; it shows when the holder was given a [SoundStore]. */
    public val soundMenu: Boolean = true,
    /** The time of day, and when playback will end, at the top. */
    public val clock: Boolean = true,
    /** In a picture-in-picture window the system draws the buttons: the screen's are hidden. */
    public val inPictureInPicture: Boolean = false,
    /** The system's Reduce Motion setting: controls appear without fading. */
    public val reduceMotion: Boolean = false,
    /** Height of a title bar drawn over the picture (macOS), kept free at the top. */
    public val titleBarInset: Dp = 0.dp,
    public val brightness: BrightnessControl? = null,
    /**
     * Playback pauses while the audio, subtitle or speed panel is open, and goes on when it
     * closes if it was playing before. The screen does this with [PlayerEvent.TogglePlay]. The
     * Sound panel does not pause: its modes are judged by ear.
     */
    public val pauseWhilePanelOpen: Boolean = true,
    /**
     * Phone only: the player turns (specs/playback-ui.md, "Phone rotation"). Upright, the picture
     * stands on top in 16:9 with [PlayerSlots.details] below it and a Rotate and a Full screen
     * button; sideways it fills the screen with a lock button and Exit full screen. The app keeps
     * the state, feeds every event to [PlayerRotation.handle] and holds the orientation it asks
     * for. Null: the player is as before (the picture fills the screen, held either way).
     */
    public val rotation: PlayerRotation? = null,
    /** Shows subtitle and audio timing offset rows (±0.1 s, Reset) in track panels when the engine supports them. */
    public val delayControls: Boolean = false,
    /** Shows frame-step forward/back actions inside More when the engine supports them. */
    public val frameStepControls: Boolean = false,
    /** Shows "Save picture" inside More when the engine and host support local snapshots. */
    public val snapshotControls: Boolean = false,
)

/**
 * The places an app fills with its own things. [video] draws the picture, usually the engine's
 * `VideoSurface(engine, modifier, fill)`. App logic stays in the app.
 *
 * Note: to keep fast-moving position ticks from recomposing host slots, [top], [extras],
 * [overlay], and [details] receive `playback.positionMs = 0`. Read live position from the
 * engine's `StateFlow` when a slot genuinely needs it.
 */
@Immutable
public class PlayerSlots(
    public val video: @Composable (modifier: Modifier, fill: Boolean) -> Unit,
    /** Beside the title, at the top end. */
    public val top: @Composable RowScope.(PlayerUiState) -> Unit = {},
    /**
     * The app's own buttons: bottom left on TV, in the middle of the bar on a computer, at the
     * top on a phone. Use [PlayerControlButton] and [PlayerControlMenu].
     */
    public val extras: @Composable RowScope.(PlayerUiState) -> Unit = {},
    /** Drawn over the picture, under the controls: the app's own panels and information. */
    public val overlay: @Composable BoxScope.(PlayerUiState) -> Unit = {},
    /** Added to the screen's root (dropping files on it, say). */
    public val modifier: Modifier = Modifier,
    /** A picture of an episode, for the next episode card; nothing is drawn without it. */
    public val artwork: (@Composable (episode: EpisodeItem, modifier: Modifier) -> Unit)? = null,
    /** A key the screen does not use; true when the app handled it. */
    public val onKey: (Key) -> Boolean = { false },
    /**
     * Phone, upright ([PlayerConfig.rotation]): what stands below the picture. Without it the screen
     * writes the title and its line.
     */
    public val details: (@Composable ColumnScope.(PlayerUiState) -> Unit)? = null,
)

/** The app's own look; the screen has none of any app's built in. */
@Immutable
public class PlayerTheme(
    public val colors: ColorScheme = darkColorScheme(primary = Color(0xFF4C8DFF), onPrimary = Color.White),
    public val typography: Typography = Typography(),
    /** The app's logo, beside the title. */
    public val logo: (@Composable () -> Unit)? = null,
)

/** The card that offers the next episode; [secondsLeft] is null when it does not play by itself. */
@Immutable
public data class NextEpisodeCard(
    public val episode: EpisodeItem,
    public val secondsLeft: Int?,
    /** Skip intro was pressed on this episode, so the next starts after its intro. */
    public val startsAfterIntro: Boolean = false,
)

/** The question asked of a video that was started before: where it stopped, and its length if known. */
@Immutable
public data class ResumePrompt(public val positionMs: Long, public val durationMs: Long)

/** What to do with a saved position when a video is opened again; each app keeps the viewer's choice. */
public enum class ResumePolicy { Ask, AlwaysResume, AlwaysStartOver }

/** A choice already made before the player opened (a Resume button on the app's own page). */
public enum class ResumeChoice { Resume, StartOver }

/** A subtitle file from outside the video, which the app offers as one more track. */
@Immutable
public data class ExternalSubtitle(
    public val uri: String,
    /** A language code (`hi`, `eng`), if known. */
    public val language: String? = null,
    /** What tells it from the others ("SDH"), if anything. */
    public val label: String? = null,
)

/**
 * Told where playback is, so the app can keep it: every 10 seconds of playing, on pause, when the
 * item changes, on leaving and when the app goes to the background.
 */
public fun interface ProgressListener {
    public fun progress(itemId: String, positionMs: Long, durationMs: Long)
}

/** Everything the screen draws. A [PlayerStateHolder] makes it from the engine and the app's data. */
@Immutable
public data class PlayerUiState(
    public val playback: PlaybackState = PlaybackState(),
    public val episodes: EpisodeList? = null,
    /** The intro or recap playing now, which the screen offers to skip; null otherwise. */
    public val skippable: PlaybackMark? = null,
    public val nextEpisode: NextEpisodeCard? = null,
    /** Playback is paused to ask "Are you still watching?". */
    public val askStillWatching: Boolean = false,
    /** Playback waits for the viewer to resume or start over. */
    public val resume: ResumePrompt? = null,
    /** The current item's marks, shown on the seek bar. */
    public val marks: List<PlaybackMark> = emptyList(),
    /** The Sound panel's state; null without a [SoundStore] or an engine that has effects. */
    public val sound: SoundState? = null,
    /** Outside subtitles not loaded yet; a loaded one is among the engine's tracks. */
    public val outsideSubtitles: List<ExternalSubtitle> = emptyList(),
    /** The outside file each loaded subtitle track came from, by the track's id. */
    public val loadedSubtitles: Map<Int, ExternalSubtitle> = emptyMap(),
    /** Active A–B repeat segment, if any. */
    public val abRepeat: AbRepeat = AbRepeat(),
)

/**
 * What the viewer did. Give every event to [PlayerStateHolder.onEvent]; on [Close],
 * [ToggleFullScreen] and [AddSubtitle] the app then does its part. Hosts handle the ones they
 * care about with an `else` branch, since later versions may add events.
 */
public sealed interface PlayerEvent {
    public data object TogglePlay : PlayerEvent
    public data class SeekTo(public val positionMs: Long) : PlayerEvent
    public data class SeekBy(public val deltaMs: Long) : PlayerEvent
    /** One press, or one repeat of a held key: a held key seeks further the longer it is held. */
    public data class SeekStep(public val forward: Boolean) : PlayerEvent
    public data class SetVolume(public val volume: Int) : PlayerEvent
    public data class SetMuted(public val muted: Boolean) : PlayerEvent
    public data class SetSpeed(public val speed: Float) : PlayerEvent
    public data class SelectAudioTrack(public val id: Int) : PlayerEvent
    public data class SelectSubtitleTrack(public val id: Int?) : PlayerEvent
    /** In an episode's first 5 seconds the earlier episode; later, the start of this one. */
    public data object Previous : PlayerEvent
    public data object Next : PlayerEvent
    public data class PlayEpisode(public val id: String) : PlayerEvent
    public data object Skip : PlayerEvent
    public data object PlayNextNow : PlayerEvent
    public data object WatchCredits : PlayerEvent
    public data object ContinueWatching : PlayerEvent
    /** The answers to [PlayerUiState.resume]. */
    public data object Resume : PlayerEvent
    public data object StartOver : PlayerEvent
    public data class SelectOutsideSubtitle(public val uri: String) : PlayerEvent
    public data class SelectSound(public val mode: SoundMode) : PlayerEvent
    public data class SetBass(public val level: Int) : PlayerEvent
    public data class SetDialogue(public val level: Int) : PlayerEvent
    /** One band of the custom equalizer, by its place in the engine's `BAND_HZ`. */
    public data class SetBand(public val band: Int, public val db: Int) : PlayerEvent
    /** Every band of the custom equalizer back to 0. */
    public data object ResetEqualizer : PlayerEvent
    /** While [held], the sound is heard as it is, to judge the difference. */
    public data class CompareSound(public val held: Boolean) : PlayerEvent
    /** The app is going to the background: it sends this so the position is reported. */
    public data object Background : PlayerEvent
    /** Opens the failed media again where it stopped. */
    public data object Retry : PlayerEvent
    /** A key, a click, a touch or a remote button that is no other event. */
    public data object UserInput : PlayerEvent
    public data object Close : PlayerEvent
    public data object ToggleFullScreen : PlayerEvent
    /** Phone: the Rotate button. The app gives it to [PlayerRotation.handle]. */
    public data object Rotate : PlayerEvent
    /** Phone, sideways: the lock button. The app gives it to [PlayerRotation.handle]. */
    public data object ToggleRotationLock : PlayerEvent
    public data object AddSubtitle : PlayerEvent
    /** Sets subtitle timing offset in milliseconds (negative shows subtitles earlier). */
    public data class SetSubtitleDelay(public val delayMs: Long) : PlayerEvent
    /** Sets audio timing offset in milliseconds (negative plays audio earlier). */
    public data class SetAudioDelay(public val delayMs: Long) : PlayerEvent
    /** Cycles A–B repeat (set A → set B → clear). */
    public data object CycleAbRepeat : PlayerEvent
    /** Clears any active A–B repeat segment. */
    public data object ClearAbRepeat : PlayerEvent
    /** Pauses and steps forward one video frame (where supported). */
    public data object StepFrameForward : PlayerEvent
    /** Pauses and steps back approximately one video frame (where supported). */
    public data object StepFrameBack : PlayerEvent
    /** Asks the host to save the current video frame to the system's Pictures folder (never sent). */
    public data object SaveSnapshot : PlayerEvent
    /** Reports whether playback controls/HUD are currently visible so the engine can adjust polling cadence. */
    public data class SetHudVisible(public val visible: Boolean) : PlayerEvent
}
