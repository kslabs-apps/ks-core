package com.ks.utility.playbackengine.android

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import com.ks.utility.playbackengine.ffmpeg.FfmpegLibrary
import com.ks.utility.playbackengine.player.AudioCodecSupport
import com.ks.utility.playbackengine.player.HdrOutput
import com.ks.utility.playbackengine.player.PlaybackCapabilities
import com.ks.utility.playbackengine.player.VideoCodecSupport

private val videoCodecs = mapOf(
    "h264" to MimeTypes.VIDEO_H264, "hevc" to MimeTypes.VIDEO_H265, "vp8" to MimeTypes.VIDEO_VP8,
    "vp9" to MimeTypes.VIDEO_VP9, "av1" to MimeTypes.VIDEO_AV1, "mpeg2" to MimeTypes.VIDEO_MPEG2,
    "mpeg4" to MimeTypes.VIDEO_MP4V, "dolbyvision" to MimeTypes.VIDEO_DOLBY_VISION,
)

private val audioCodecs = mapOf(
    "aac" to MimeTypes.AUDIO_AAC, "mp3" to MimeTypes.AUDIO_MPEG, "ac3" to MimeTypes.AUDIO_AC3,
    "eac3" to MimeTypes.AUDIO_E_AC3, "dts" to MimeTypes.AUDIO_DTS, "truehd" to MimeTypes.AUDIO_TRUEHD,
    "flac" to MimeTypes.AUDIO_FLAC, "opus" to MimeTypes.AUDIO_OPUS, "vorbis" to MimeTypes.AUDIO_VORBIS,
)

@androidx.annotation.OptIn(UnstableApi::class)
private val passthroughEncodings = mapOf("ac3" to C.ENCODING_AC3, "eac3" to C.ENCODING_E_AC3, "dts" to C.ENCODING_DTS, "truehd" to C.ENCODING_DOLBY_TRUEHD)

/** This device's decoders, the app's own, and what the current audio output takes still encoded. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun androidCapabilities(context: Context): PlaybackCapabilities {
    val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot { it.isEncoder }
    fun decodersOf(mime: String) = decoders.filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }

    val video = videoCodecs.mapNotNull { (name, mime) ->
        val found = decodersOf(mime).mapNotNull { info -> runCatching { info to info.getCapabilitiesForType(mime) }.getOrNull() }
        if (found.isEmpty()) return@mapNotNull null
        val sizes = found.mapNotNull { it.second.videoCapabilities }
        VideoCodecSupport(
            codec = name,
            maxWidth = sizes.maxOfOrNull { it.supportedWidths.upper } ?: 0,
            maxHeight = sizes.maxOfOrNull { it.supportedHeights.upper } ?: 0,
            hdr = name == "dolbyvision" || found.any { (_, caps) -> caps.profileLevels.any { isHdrProfile(mime, it.profile) } },
            hardware = found.any { isHardware(it.first) },
        )
    }

    val output = AudioCapabilities.getCapabilities(
        context,
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        null,
    )
    val audio = audioCodecs.mapNotNull { (name, mime) ->
        val decode = decodersOf(mime).isNotEmpty() || (FfmpegLibrary.supportsFormat(mime))
        val passthrough = passthroughEncodings[name]?.let(output::supportsEncoding) ?: false
        if (decode || passthrough) AudioCodecSupport(name, decode, passthrough) else null
    } + AudioCodecSupport("pcm", decode = true)

    return PlaybackCapabilities(
        containers = setOf("mp4", "mkv", "webm", "avi", "ts", "ps", "flv", "ogg", "wav", "mp3", "flac", "aac", "amr", "hls"),
        video = video,
        audio = audio,
        hdrOutput = HdrOutput.Platform,
        pinnedStreams = true,
    )
}

private fun isHdrProfile(mime: String, profile: Int): Boolean = when (mime) {
    MimeTypes.VIDEO_H265 -> profile == CodecProfileLevel.HEVCProfileMain10HDR10 || profile == 0x2000 // HDR10+
    MimeTypes.VIDEO_VP9 -> profile in setOf(0x1000, 0x2000, 0x4000, 0x8000) // profiles 2 and 3, HDR
    MimeTypes.VIDEO_AV1 -> profile == 0x1000 || profile == 0x2000 // Main10 HDR10 and HDR10+
    else -> false
}

private fun isHardware(info: MediaCodecInfo): Boolean = if (Build.VERSION.SDK_INT >= 29) {
    info.isHardwareAccelerated
} else {
    !info.name.startsWith("OMX.google.", ignoreCase = true) && !info.name.startsWith("c2.android.", ignoreCase = true)
}
