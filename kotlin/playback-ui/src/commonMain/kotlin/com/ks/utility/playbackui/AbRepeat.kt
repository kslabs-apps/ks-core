package com.ks.utility.playbackui

import androidx.compose.runtime.Immutable

/**
 * A–B repeat points in milliseconds. Active once both [startMs] and [endMs] are set with `endMs > startMs`.
 */
@Immutable
public data class AbRepeat(
    public val startMs: Long? = null,
    public val endMs: Long? = null,
) {
    public val active: Boolean
        get() = startMs != null && endMs != null && endMs > startMs
}

/** Cycles A–B repeat: none → set A → set B (if past A) → clear. */
internal fun cycleAbRepeat(current: AbRepeat, positionMs: Long): AbRepeat {
    val at = positionMs.coerceAtLeast(0L)
    return when {
        current.startMs == null -> AbRepeat(startMs = at)
        current.endMs == null && at > current.startMs -> AbRepeat(startMs = current.startMs, endMs = at)
        else -> AbRepeat()
    }
}

/** Where playback should jump back to when [repeat] is active and [positionMs] reaches B; null otherwise. */
internal fun abLoopTarget(repeat: AbRepeat, positionMs: Long): Long? =
    if (repeat.active && positionMs >= repeat.endMs!!) repeat.startMs else null
