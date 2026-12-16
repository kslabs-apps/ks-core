package com.ks.utility.playbackengine.android

import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.ks.utility.playbackengine.net.isUntrusted
import com.ks.utility.playbackengine.player.PlayerError

/** Media3's error as one a host can act on (specs/playback-contract.md). [played]: playback had begun. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playerErrorOf(error: PlaybackException, played: Boolean): PlayerError {
    val status = generateSequence<Throwable>(error) { it.cause }.take(10)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
    return when {
        isUnsupportedLayout(error) -> PlayerError.Unsupported
        isUntrusted(error) -> PlayerError.Untrusted
        status == 401 || status == 403 -> PlayerError.Unauthorized
        else -> when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            -> PlayerError.Network
            // Plain http that the app's own rules forbid.
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> PlayerError.Untrusted
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            -> PlayerError.Decoder
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            -> PlayerError.Unsupported
            else -> if (played) PlayerError.Playback else PlayerError.CannotOpen
        }
    }
}

/**
 * Raised by the Matroska extractor when a file's Tracks stand after its first Cluster (KU-042).
 * A [ParserException], so Media3 gives up at once (no retries) with a container-unsupported error.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class UnsupportedLayoutException :
    ParserException("Matroska Tracks stand after the first Cluster", null, false, C.DATA_TYPE_MEDIA)

/** True when [error] came from an [UnsupportedLayoutException]. */
internal fun isUnsupportedLayout(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(10).any { it is UnsupportedLayoutException }
