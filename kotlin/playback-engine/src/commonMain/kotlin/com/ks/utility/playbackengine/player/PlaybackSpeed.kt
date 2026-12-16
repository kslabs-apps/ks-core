package com.ks.utility.playbackengine.player

/** The slowest and fastest speeds; both engines keep sound and picture going across this range. */
const val MIN_SPEED = 0.25f
const val MAX_SPEED = 4f

/**
 * The speeds offered, slowest first (the owner's list, the same in every app): 0.25×, 0.5×, then
 * 1× to 4× in steps of 0.25. The sound keeps its pitch on both engines.
 */
val playbackSpeeds = listOf(0.25f, 0.5f) + List(13) { 1f + it * 0.25f }

/** [speed] kept within [MIN_SPEED]..[MAX_SPEED], rounded to hundredths. */
fun clampSpeed(speed: Float): Float = kotlin.math.round(speed.coerceIn(MIN_SPEED, MAX_SPEED) * 100) / 100

/** How far a seek step goes, forwards or back. */
const val SEEK_STEP_MS = 10_000L
