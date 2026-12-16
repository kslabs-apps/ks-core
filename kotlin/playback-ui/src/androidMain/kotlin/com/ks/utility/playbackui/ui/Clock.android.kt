package com.ks.utility.playbackui.ui

internal actual fun currentTimeMs(): Long = System.currentTimeMillis()

internal actual fun clockText(timeMs: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(timeMs))
