package com.ks.utility.playbackengine.player

enum class PlaybackStatus { Idle, Opening, Playing, Paused, Ended, Error }

/** Why playback failed; the interface turns each into a sentence in the user's language. */
enum class PlayerError {
    /** The native engine (libVLC on desktop) could not be found or loaded. */
    EngineMissing,

    /** The file could not be opened or decoded. */
    CannotOpen,

    /** Playback stopped part way through. */
    Playback,

    /** A stream's server cannot be reached, or the connection failed. */
    Network,

    /** A stream's server refused the request (401 or 403). */
    Unauthorized,

    /** The server's key or certificate is not accepted, or its pins cannot be enforced here. */
    Untrusted,

    /** The device's decoder failed, or the video is beyond what it can decode. */
    Decoder,

    /** The container or codec cannot be played. */
    Unsupported,
}

/** An audio or subtitle track. [name] and [language] are as the file states them, if at all. */
data class Track(val id: Int, val name: String? = null, val language: String? = null)

/** A chapter as the file states it: its name, if it has one, and where it starts. */
data class Chapter(val name: String?, val startMs: Long)

data class PlaybackState(
    val status: PlaybackStatus = PlaybackStatus.Idle,
    val media: MediaRef? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Int = 100,
    val muted: Boolean = false,
    val speed: Float = 1f,
    val hasVideo: Boolean = false,
    val audioTracks: List<Track> = emptyList(),
    val subtitleTracks: List<Track> = emptyList(),
    val audioTrackId: Int? = null,
    /** The subtitle track shown, or null for none. */
    val subtitleTrackId: Int? = null,
    val error: PlayerError? = null,
    /**
     * The audio goes out still encoded (Dolby or DTS passthrough to a TV or receiver), so audio
     * effects cannot apply to it.
     */
    val audioPassthrough: Boolean = false,
    /** Set when audio could not be played and the engine carried on without it, or with another track. */
    val audioNotice: AudioNotice? = null,
    /** Waiting for data: opening, or a stream that ran short. */
    val buffering: Boolean = false,
    /**
     * With [error] `Network`: the stream did not start in time and was given up (desktop; specs/playback-contract.md).
     */
    val timedOut: Boolean = false,
    /** The file's chapters in order; empty when it states none, or the engine cannot read them (Android). */
    val chapters: List<Chapter> = emptyList(),
    /** Where the sound comes out, for the sound modes' tuning; null where it is not known (desktop). */
    val audioOutput: com.ks.utility.playbackengine.audio.AudioOutput? = null,
    /**
     * False once the media is known to allow no seeking (a stream without ranges, a file without
     * an index); true until then. [durationMs] may still be known.
     */
    val seekable: Boolean = true,
    /** Counts the seeks of this media that were not carried out, so a host can say so. */
    val refusedSeeks: Int = 0,
    /**
     * False from when a picture is asked for (the media opens, or its surface comes back after
     * Home) until a frame is on the screen, so a host can show it is loading and offer Play only
     * then, instead of a black screen. True where there is no such wait (audio, desktop).
     */
    val pictureReady: Boolean = true,
    /**
     * With [error] `Unsupported` (Android): a Matroska/WebM file whose Tracks stand after its first
     * Cluster, which Media3 cannot play (it never creates a decoder), so a host may say the file
     * can't be played on this device (KU-042; specs/playback-contract.md).
     */
    val unsupportedLayout: Boolean = false,
    /** Subtitle timing offset in milliseconds (negative shows subtitles earlier; desktop libVLC). */
    val subtitleDelayMs: Long = 0L,
    /** Audio timing offset in milliseconds (negative plays audio earlier; desktop libVLC). */
    val audioDelayMs: Long = 0L,
) {
    val isPlaying: Boolean get() = status == PlaybackStatus.Playing
    val canSeek: Boolean get() = durationMs > 0 && seekable
}
