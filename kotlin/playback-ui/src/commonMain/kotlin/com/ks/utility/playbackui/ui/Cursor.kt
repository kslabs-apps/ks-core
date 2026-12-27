package com.ks.utility.playbackui.ui

import androidx.compose.ui.input.pointer.PointerIcon

/** A transparent cursor for hiding the idle pointer over video on desktop; null on touch/TV platforms. */
internal expect fun hiddenPointerIcon(): PointerIcon?
