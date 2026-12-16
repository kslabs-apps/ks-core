package com.ks.utility.playbackengine.vlc

import com.sun.jna.Pointer
import java.io.File

/**
 * A platform's own video output for libVLC's frames, in place of the app drawing them
 * ([VideoFrames] and the frame shader). macOS has one: a native layer under the Compose window
 * (`desktop/mac`, specs/plan-macos-playback.md). The Compose window must draw see-through where
 * the video is (VideoSurface clears its area while an output is in use).
 */
interface NativeVideoOutput {
    /**
     * Gives the libVLC [player] (from the libVLC in [libDir]) this output's video callbacks;
     * false when it cannot, and the app then draws the frames itself.
     */
    fun install(libDir: File, player: Pointer): Boolean

    /**
     * Like [install], and the output also calls [beforeFormat], on libVLC's own thread, each time
     * libVLC offers a video format and before the output reads the colours given to [prepare].
     * The engine waits there for a stream's colours, so a stream starts playing without waiting
     * for them and its first picture still has the right ones (AST-047). False (the default) when
     * the output cannot wait there; the engine then calls [prepare] before playback starts.
     */
    fun installGated(libDir: File, player: Pointer, beforeFormat: () -> Unit): Boolean = false

    /**
     * Before a file plays: its colours (ISO/IEC 23091-2 code points, 0 when not stated) and its
     * SMPTE ST 2086 mastering display (24 bytes) and content light level (4 bytes), if stated.
     */
    fun prepare(primaries: Int, transfer: Int, matrix: Int, fullRange: Boolean, mastering: ByteArray?, lightLevel: ByteArray?)

    /** The player screen is shown or not; [fill] crops the video to fill the window. */
    fun show(visible: Boolean, fill: Boolean)

    /** The width of the video being played, 0 for none. */
    val videoWidth: Int

    /** Frames decoded, shown and skipped so far, for JAIPLAYER_PERF. */
    fun frameCounts(): LongArray
}
