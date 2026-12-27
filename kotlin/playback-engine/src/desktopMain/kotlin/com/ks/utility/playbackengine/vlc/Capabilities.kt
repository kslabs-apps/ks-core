package com.ks.utility.playbackengine.vlc

import com.ks.utility.playbackengine.player.AudioCodecSupport
import com.ks.utility.playbackengine.player.HdrOutput
import com.ks.utility.playbackengine.player.PlaybackCapabilities
import com.ks.utility.playbackengine.player.VideoCodecSupport

/**
 * What the bundled libVLC plays: software decoders (FFmpeg and dav1d) with no fixed size limit.
 * [platformHdr]: the macOS video layer hands HDR to the system; the frame path converts it to SDR.
 */
internal fun desktopCapabilities(platformHdr: Boolean) = PlaybackCapabilities(
    containers = setOf("mp4", "mkv", "webm", "avi", "ts", "ps", "flv", "ogg", "wav", "mp3", "flac", "aac", "hls"),
    video = listOf("h264", "hevc", "vp8", "vp9", "av1", "mpeg2", "mpeg4").map { VideoCodecSupport(it, hdr = it in setOf("hevc", "vp9", "av1")) },
    audio = listOf("aac", "mp3", "ac3", "eac3", "dts", "truehd", "flac", "opus", "vorbis", "pcm").map { AudioCodecSupport(it, decode = true) },
    hdrOutput = if (platformHdr) HdrOutput.Platform else HdrOutput.ToneMapped,
    // Through the module's local route (PinnedProxy).
    pinnedStreams = true,
    supportsDelays = true,
    supportsFrameStep = true,
    supportsSnapshot = true,
)
