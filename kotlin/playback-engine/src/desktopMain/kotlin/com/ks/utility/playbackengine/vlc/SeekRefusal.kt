package com.ks.utility.playbackengine.vlc

/** How far from the asked position playback may be before a seek can count as refused. */
private const val SEEK_REFUSED_MS = 10_000L

/**
 * Whether a seek from [from] to [target] was not carried out, given where playback is now: far from
 * the target and nearer to where it was. A seek that landed short on a distant keyframe is not one.
 */
internal fun seekRefused(from: Long, target: Long, now: Long): Boolean =
    kotlin.math.abs(now - target) > SEEK_REFUSED_MS && kotlin.math.abs(now - from) < kotlin.math.abs(now - target)
