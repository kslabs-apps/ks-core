package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.pointer.PointerIcon
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

private val blankCursor: PointerIcon? by lazy {
    runCatching {
        val img = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
        PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(img, Point(0, 0), "hidden"))
    }.getOrNull()
}

internal actual fun hiddenPointerIcon(): PointerIcon? = blankCursor
