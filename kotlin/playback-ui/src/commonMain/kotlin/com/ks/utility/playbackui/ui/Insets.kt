package com.ks.utility.playbackui.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import com.ks.utility.playbackui.PlayerFormFactor

/**
 * What the controls keep clear of. On a phone that is the system bars even while they are hidden:
 * bars a swipe reveals over a full screen are not reported, and would cover the top and bottom rows.
 */
@Composable
internal expect fun controlInsets(form: PlayerFormFactor): WindowInsets
