package com.ks.utility.playbackui

import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackui.resources.*
import com.ks.utility.playbackui.ui.errorMessage
import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorMessageTest {
    // issue: KU-042
    @Test fun aFileLayoutThatCannotBePlayedHasItsOwnSentenceAndOtherErrorsKeepTheirs() {
        assertEquals(Res.string.error_unsupported_layout, errorMessage(PlayerError.Unsupported, timedOut = false, unsupportedLayout = true))
        assertEquals(Res.string.error_unsupported, errorMessage(PlayerError.Unsupported, timedOut = false))
        assertEquals(Res.string.error_cannot_open, errorMessage(PlayerError.CannotOpen, timedOut = false, unsupportedLayout = true))
        assertEquals(Res.string.error_timed_out, errorMessage(PlayerError.Network, timedOut = true, unsupportedLayout = true))
    }
}
