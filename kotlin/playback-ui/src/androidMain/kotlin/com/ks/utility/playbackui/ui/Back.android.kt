package com.ks.utility.playbackui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

@Composable
internal actual fun PlatformBackHandler(onBack: () -> Unit): Unit = BackHandler(onBack = onBack)
