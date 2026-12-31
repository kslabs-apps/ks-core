package com.ks.utility.playbackui

import androidx.compose.runtime.Immutable
import com.ks.utility.playbackengine.audio.AudioChain
import com.ks.utility.playbackengine.audio.AudioOutput
import com.ks.utility.playbackengine.audio.AudioPreset
import com.ks.utility.playbackengine.audio.AudioSettings
import com.ks.utility.playbackengine.audio.BAND_HZ
import com.ks.utility.playbackengine.audio.BAND_MAX_DB
import com.ks.utility.playbackengine.audio.CONTROL_MAX
import com.ks.utility.playbackengine.audio.MediaKind
import com.ks.utility.playbackengine.audio.automaticPreset

/** A mode of the Sound panel. [Auto] is Cinema for videos and Music for songs. */
public enum class SoundMode {
    Auto, Cinema, ClearDialogue, Night, LoudClear, Music, BassBoost, Vocals, Original,

    /** The viewer's own equalizer, [SoundSettings.equalizer]. */
    Custom,
}

/** The viewer's sound choices, which each app keeps: one mode for videos and one for music. */
@Immutable
public data class SoundSettings(
    public val video: SoundMode = SoundMode.Auto,
    public val music: SoundMode = SoundMode.Auto,
    /** Extra bass and dialogue, 0 to 10, on top of any mode but Original. */
    public val bass: Int = 0,
    public val dialogue: Int = 0,
    /** The custom equalizer: dB per band of the engine's `BAND_HZ`, -12 to 12; missing bands are 0. */
    public val equalizer: List<Int> = emptyList(),
)

/** Where the app keeps [SoundSettings]. The screen shows its Sound button when it has this. */
public interface SoundStore {
    public fun load(): SoundSettings
    public fun save(settings: SoundSettings)
}

/** What the Sound panel shows for what plays now. */
@Immutable
public data class SoundState(
    /** The viewer's choice for this kind of file. */
    public val mode: SoundMode,
    /** The mode heard: [mode], or what Auto stands for. */
    public val playing: SoundMode,
    public val music: Boolean = false,
    public val bass: Int = 0,
    public val dialogue: Int = 0,
    /** Where the sound comes out; null where the engine does not know. */
    public val output: AudioOutput? = null,
    /** The engine changes the tone only (desktop): no compression, centre channel or width. */
    public val toneOnly: Boolean = false,
    /** The sound goes out still encoded to a TV or receiver, so no mode applies. */
    public val passthrough: Boolean = false,
    public val comparing: Boolean = false,
    /** The custom equalizer, one level in dB per band. */
    public val equalizer: List<Int> = emptyList(),
)

private fun SoundMode.preset(kind: MediaKind): AudioPreset = when (this) {
    SoundMode.Auto -> automaticPreset(kind)
    SoundMode.Cinema -> AudioPreset.Cinema
    SoundMode.ClearDialogue -> AudioPreset.Dialogue
    SoundMode.Night -> AudioPreset.Night
    SoundMode.LoudClear -> AudioPreset.LoudClear
    SoundMode.Music -> AudioPreset.Music
    SoundMode.BassBoost -> AudioPreset.BassBoost
    SoundMode.Vocals -> AudioPreset.Vocal
    SoundMode.Original -> AudioPreset.Original
    SoundMode.Custom -> AudioPreset.Custom
}

/**
 * The modes an engine that changes the tone only does well (desktop, the plan's U2e). Includes
 * [SoundMode.Night] using its safe EQ curve (rumble cut + speech lift) without libVLC 3's
 * non-live compressor. The others need compression, a centre channel or stereo width, and are
 * not offered there.
 */
internal val TONE_ONLY_MODES: Set<SoundMode> =
    setOf(SoundMode.ClearDialogue, SoundMode.Night, SoundMode.Music, SoundMode.BassBoost, SoundMode.Vocals, SoundMode.Original, SoundMode.Custom)

/**
 * The mode heard for [kind]. With [toneOnly], Auto leaves videos as they are (Cinema is not
 * offered there), and a choice made on another device that is not offered counts as Auto.
 */
internal fun SoundSettings.playing(kind: MediaKind, toneOnly: Boolean = false): SoundMode {
    val chosen = if (kind == MediaKind.Video) video else music
    if (chosen != SoundMode.Auto && (!toneOnly || chosen in TONE_ONLY_MODES)) return chosen
    return when {
        kind == MediaKind.Music -> SoundMode.Music
        toneOnly -> SoundMode.Original
        else -> SoundMode.Cinema
    }
}

/** What the engine applies for [kind]; null leaves the sound as it is. */
internal fun SoundSettings.chain(kind: MediaKind, toneOnly: Boolean = false): AudioChain? = AudioSettings(
    videoPreset = playing(MediaKind.Video, toneOnly).preset(MediaKind.Video),
    musicPreset = playing(MediaKind.Music, toneOnly).preset(MediaKind.Music),
    bass = bass.coerceIn(0, CONTROL_MAX), dialogue = dialogue.coerceIn(0, CONTROL_MAX),
    customDb = bands().map { it.toFloat() },
).chain(kind)

/** [SoundSettings.equalizer] with every band, within range. */
internal fun SoundSettings.bands(): List<Int> = List(BAND_HZ.size) { (equalizer.getOrNull(it) ?: 0).coerceIn(-BAND_LIMIT, BAND_LIMIT) }

internal val BAND_LIMIT: Int = BAND_MAX_DB.toInt()
