package com.ks.utility.playbackengine.player

/**
 * What an engine can play here and now (specs/playback-contract.md). Codecs and containers go by
 * their short names: `h264`, `hevc`, `eac3`, `mkv`, `hls`.
 */
data class PlaybackCapabilities(
    val containers: Set<String> = emptySet(),
    val video: List<VideoCodecSupport> = emptyList(),
    val audio: List<AudioCodecSupport> = emptyList(),
    val hdrOutput: HdrOutput = HdrOutput.Platform,
    /** Whether [MediaRef.serverPins] can be enforced; without it such media is refused. */
    val pinnedStreams: Boolean = false,
    /** Whether the engine supports adjusting subtitle and audio delay in milliseconds (desktop libVLC). */
    val supportsDelays: Boolean = false,
    /** Whether the engine supports stepping one frame at a time (desktop libVLC). */
    val supportsFrameStep: Boolean = false,
    /** Whether the engine can save the current video frame to a local image file (desktop libVLC). */
    val supportsSnapshot: Boolean = false,
)

/** A video codec the engine decodes. [maxWidth] and [maxHeight] are 0 when there is no fixed limit. */
data class VideoCodecSupport(
    val codec: String,
    val maxWidth: Int = 0,
    val maxHeight: Int = 0,
    val hdr: Boolean = false,
    val hardware: Boolean = false,
)

/** An audio codec: decoded by the engine, passed through to the audio output still encoded, or both. */
data class AudioCodecSupport(val codec: String, val decode: Boolean, val passthrough: Boolean = false)

/** Who turns an HDR picture into what the screen shows. */
enum class HdrOutput {
    /** The system gets the HDR picture and shows or tone-maps it. */
    Platform,

    /** The engine converts it to SDR. */
    ToneMapped,
}
