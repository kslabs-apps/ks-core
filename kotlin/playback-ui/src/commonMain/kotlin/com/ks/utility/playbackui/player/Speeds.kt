package com.ks.utility.playbackui.player

import com.ks.utility.playbackengine.player.clampSpeed
import com.ks.utility.playbackengine.player.playbackSpeeds

/** The fine step of the speed control, as in "1.35×". */
internal const val SPEED_STEP = 0.05f

/** [current] moved by one fine step, rounded to the step and kept within the range. */
internal fun stepSpeed(current: Float, faster: Boolean): Float {
    val steps = kotlin.math.round(current / SPEED_STEP) + if (faster) 1 else -1
    return clampSpeed(steps * SPEED_STEP)
}

/** The next speed up or down the list from [current], staying at the ends. */
internal fun nextSpeed(current: Float, faster: Boolean): Float {
    val i = playbackSpeeds.indexOfFirst { it >= current - 0.001f }.let { if (it < 0) playbackSpeeds.lastIndex else it }
    val exact = kotlin.math.abs(playbackSpeeds[i] - current) < 0.001f
    val target = when {
        faster -> if (exact) i + 1 else i
        else -> i - 1
    }
    return playbackSpeeds[target.coerceIn(0, playbackSpeeds.lastIndex)]
}

/** "1×", "1.25×", "0.5×". */
internal fun formatSpeed(speed: Float): String {
    val hundredths = kotlin.math.round(speed * 100).toInt()
    val whole = hundredths / 100
    val frac = (hundredths % 100).toString().padStart(2, '0').trimEnd('0')
    return if (frac.isEmpty()) "$whole×" else "$whole.$frac×"
}
