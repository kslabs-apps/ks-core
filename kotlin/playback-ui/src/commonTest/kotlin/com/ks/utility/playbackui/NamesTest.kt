package com.ks.utility.playbackui

import com.ks.utility.playbackui.ui.breakableName
import kotlin.test.Test
import kotlin.test.assertEquals

class NamesTest {
    // issue: KU-025
    @Test fun aDottedNameMayBreakAfterItsDotsAndNowhereElse() {
        assertEquals("The.\u200BGood.\u200BTaste.\u200B1080p", "The.Good.Taste.1080p".breakableName())
        assertEquals("a_\u200Bb", "a_b".breakableName())
        assertEquals("Monsoon Evening", "Monsoon Evening".breakableName())
        // Nothing is lost: without the invisible marks it reads as before.
        assertEquals("Show.Name.S01E01", "Show.Name.S01E01".breakableName().replace("\u200B", ""))
    }
}
