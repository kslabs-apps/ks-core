package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import com.ks.utility.playbackui.PlayerFormFactor

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal actual fun controlInsets(form: PlayerFormFactor): WindowInsets =
    if (form == PlayerFormFactor.Phone) WindowInsets.safeDrawing.union(WindowInsets.systemBarsIgnoringVisibility) else WindowInsets.safeDrawing
