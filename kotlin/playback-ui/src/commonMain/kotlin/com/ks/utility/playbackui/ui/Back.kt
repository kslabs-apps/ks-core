package com.ks.utility.playbackui.ui

import androidx.compose.runtime.Composable

/** The system's Back, where there is one apart from the keys of [actionForKey]. */
@Composable
internal expect fun PlatformBackHandler(onBack: () -> Unit)
