package com.ks.utility.playbackengine.vlc

import kotlin.math.abs

/** How near the asked place counts as arrived. */
private const val SEEK_NEAR_MS = 1_000L

/** How long the asked place is shown while libVLC still says the old one. */
private const val SEEK_SETTLE_NS = 1_500_000_000L

/**
 * The position to show around a seek. The viewer's thread asks, the polling one compares; a poll that began
 * before a seek knows nothing of it and must not put the old place back (KU-081).
 */
internal class SeekView(private val nanoTime: () -> Long = System::nanoTime) {
    private var target = -1L
    private var from = 0L
    private var until = 0L
    private var asked = 0

    /** A poll's result: [positionMs] null keeps the place that is shown. */
    data class Polled(val positionMs: Long?, val refused: Boolean)

    @get:Synchronized
    val settling: Boolean get() = target >= 0

    /** A number for [polled] and [isCurrent]: which seek a poll knows of. Taken before libVLC is asked anything. */
    @Synchronized fun begin(): Int = asked

    /** Whether no seek came since [begin] gave [seen]. */
    @Synchronized fun isCurrent(seen: Int): Boolean = seen == asked

    /** A seek from [shownMs] to [toMs]: called before the new place is shown. */
    @Synchronized fun ask(shownMs: Long, toMs: Long) {
        // A seek on top of a settling one still comes from where the first one did.
        if (target < 0) from = shownMs
        target = toMs
        until = nanoTime() + SEEK_SETTLE_NS
        asked++
    }

    /** Another file: what was asked of the last one is over. */
    @Synchronized fun forget() {
        target = -1
        asked++
    }

    /** libVLC says [timeMs]; [playing] when it plays and waits for no data, so that a wrong place is its answer. */
    @Synchronized fun polled(seen: Int, timeMs: Long, playing: Boolean): Polled {
        if (seen != asked) return Polled(null, refused = false)
        if (target < 0) return Polled(timeMs, refused = false)
        // Just after a seek libVLC may still report the old time; keep showing the target until it
        // arrives (or a moment passes), so the bar never jumps back and forth.
        if (nanoTime() < until && abs(timeMs - target) > SEEK_NEAR_MS) return Polled(null, refused = false)
        // The wait is over and playback went on from where it was: libVLC did not do the seek.
        val refused = playing && seekRefused(from, target, timeMs)
        target = -1
        return Polled(timeMs, refused)
    }
}
