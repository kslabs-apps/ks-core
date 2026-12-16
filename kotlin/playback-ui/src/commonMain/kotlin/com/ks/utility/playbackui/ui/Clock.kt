package com.ks.utility.playbackui.ui

/** Milliseconds since 1970. */
internal expect fun currentTimeMs(): Long

/** [timeMs] as the device writes a time of day. */
internal expect fun clockText(timeMs: Long): String
