package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import com.ks.utility.playbackui.PlayerFormFactor

@Composable
internal actual fun controlInsets(form: PlayerFormFactor): WindowInsets = WindowInsets.safeDrawing
