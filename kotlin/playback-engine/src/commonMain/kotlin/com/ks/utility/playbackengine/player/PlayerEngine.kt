package com.ks.utility.playbackengine.player

import com.ks.utility.playbackengine.audio.AudioChain
import com.ks.utility.playbackengine.audio.AudioSupport
import kotlinx.coroutines.flow.StateFlow

/**
 * One playback engine per platform, behind one interface: libVLC on macOS and Windows
 * (desktopMain), Media3 ExoPlayer on Android and Google TV (androidMain).
 *
 * Calls return at once; the result shows up in [state]. An engine never throws for a file it
 * cannot play: it reports [PlaybackStatus.Error] with a [PlayerError].
 */
interface PlayerEngine {
    val state: StateFlow<PlaybackState>

    /** Opens [media] and starts playing it at [startPositionMs], replacing whatever was playing. */
    fun open(media: MediaRef, startPositionMs: Long = 0)

    /**
     * Opens a seekable encrypted [source] whose bytes are decrypted strictly in memory without
     * writing plaintext to disk, starting at [startPositionMs].
     */
    fun open(source: EncryptedMediaSource, startPositionMs: Long = 0) {
        registerEncryptedSource(source)
        open(source.toMediaRef(), startPositionMs)
    }

    /**
     * Registers [source] under [EncryptedMediaSource.uri] so calls to [open] with a matching
     * [MediaRef] (including retries from a UI state holder) resolve through [source.factory].
     */
    fun registerEncryptedSource(source: EncryptedMediaSource) {}

    /** Removes a previously registered [EncryptedMediaSource] for [uri]. */
    fun unregisterEncryptedSource(uri: String) {}

    fun play()
    fun pause()

    /** Moves to [positionMs], clamped by the engine to the media's length. */
    fun seekTo(positionMs: Long)

    /** Volume from 0 to 100. */
    fun setVolume(volume: Int)
    fun setMuted(muted: Boolean)

    /** Playback speed, 1 being normal; see [playbackSpeeds]. */
    fun setSpeed(speed: Float)

    fun selectAudioTrack(id: Int)

    /** Shows the subtitle track [id], or none when [id] is null. */
    fun selectSubtitleTrack(id: Int?)

    /** Adds an external subtitle file ([uri]) and shows it. */
    fun addSubtitle(uri: String)

    /** Adjusts subtitle timing offset in milliseconds (negative shows earlier); no-op where unsupported. */
    fun setSubtitleDelay(delayMs: Long) {}

    /** Adjusts audio timing offset in milliseconds (negative plays earlier); no-op where unsupported. */
    fun setAudioDelay(delayMs: Long) {}

    /** Pauses and steps forward one video frame; no-op where unsupported. */
    fun stepFrameForward() {}

    /** Pauses and steps back approximately one video frame; no-op where unsupported. */
    fun stepFrameBack() {}

    /** Saves the current video frame to [filePath] (local disk only); returns true only once verified non-empty on disk. */
    fun takeSnapshot(filePath: String): Boolean = false

    /** Human-readable reason the last [takeSnapshot] call failed, or null when it succeeded. */
    fun lastSnapshotError(): String? = null

    /**
     * Hints whether playback controls/HUD are currently visible; engines may reduce polling
     * cadence while hidden (for example from 5 Hz to 1 Hz during steady-state playback).
     */
    fun setHudVisible(visible: Boolean) {}

    /** What this engine can play on this device now; may take a moment on Android. */
    fun capabilities(): PlaybackCapabilities = PlaybackCapabilities()

    /** How much of the audio effects this engine can apply (specs/audio-effects.md). */
    val audioSupport: AudioSupport get() = AudioSupport.None

    /**
     * The audio effects for video files and for music (null: audio left untouched). The engine
     * uses [music] once it knows the file has no video, [video] otherwise, and keeps both for the
     * next files. Applies at once, without restarting playback.
     */
    fun setAudioEffects(video: AudioChain?, music: AudioChain?) {}

    /**
     * While [held], the sound is heard without the effects, so the difference can be judged at
     * once; releasing brings them back. Does nothing where the engine has no effects.
     */
    fun compareOriginal(held: Boolean) {}

    /**
     * On Android/Google TV, prefers decoding encoded audio (AC-3/E-AC-3/DTS) to PCM so dynamics
     * and centre-channel effects run instead of bypassing [AudioDsp] via passthrough. Soundbar
     * users can pass `false` to allow raw HDMI passthrough. Default `true` on Android/TV.
     */
    fun setPreferEffectsOverPassthrough(prefer: Boolean) {}

    /** Stops playback and forgets the media; the engine can open another file afterwards. */
    fun stop()

    /** Frees the engine. It cannot be used again. */
    fun release()
}

/**
 * Something to play: a file or a stream. [uri] is a `file:` URI (also `content:` on Android) or an
 * `http:`/`https:` URL. With [serverPins], every request must go over TLS to a server holding one
 * of those keys, or playback fails with [PlayerError.Untrusted] (specs/playback-contract.md).
 * [headers] (an authorization header, say) go with every one of those requests; they need pins.
 */
data class MediaRef(
    val uri: String,
    val title: String,
    val serverPins: Set<ServerPin> = emptySet(),
    val headers: Map<String, String> = emptyMap(),
) {
    init {
        require(headers.isEmpty() || serverPins.isNotEmpty()) { "Request headers are sent only to pinned servers" }
    }

    /** Header values are credentials: they never reach a log through this. */
    override fun toString() = "MediaRef(uri=$uri, title=$title, pins=${serverPins.size}, headers=${headers.keys})"

    /** An http(s) stream link (handed over by ks-streamflix, for example), not a file on the device. */
    val isStream: Boolean get() = uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)

    /** For a stream: the server's host name, shown where a file shows its folder. */
    val streamHost: String get() = uri.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@')
}
