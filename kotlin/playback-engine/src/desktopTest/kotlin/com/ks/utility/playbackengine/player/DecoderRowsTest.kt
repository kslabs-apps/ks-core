package com.ks.utility.playbackengine.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecoderRowsTest {
    private val mtk = "c2.mtk.vp9.decoder"

    // issue: KU-028
    @Test fun aPictureAsTallAsItsStreamAndAlignedLosesNothing() {
        for (height in listOf(1, 720, 1080, 1088, 2160)) assertEquals(0, paddedBottomRows(mtk, height, height), "$height")
    }

    // issue: KU-028
    @Test fun anUnalignedBigPictureLosesTheRowsPastTheLastWhole16() {
        // The TV's finding: 3840x2026, correct crop, green rows at the bottom right.
        assertEquals(10, paddedBottomRows(mtk, 2026, 2026))
        assertEquals(10, paddedBottomRows("OMX.MTK.VIDEO.DECODER.VP9", 2026, 2026))
        assertEquals(10, paddedBottomRows(mtk, 0, 2026))
        // 1080 is not touched, nor anything below 4K class.
        assertEquals(0, paddedBottomRows(mtk, 1080, 1080))
        assertEquals(0, paddedBottomRows(mtk, 1000, 1000))
    }

    // issue: KU-023, KU-028
    @Test fun rowsTheDecoderPutsOutBeyondTheStreamAreCovered() {
        assertEquals(6, paddedBottomRows(mtk, 2026, 2032))
        assertEquals(22, paddedBottomRows(mtk, 2026, 2048))
        assertEquals(8, paddedBottomRows(mtk, 1080, 1088))
        // A difference too large to be padding is a stream changing its size.
        assertEquals(0, paddedBottomRows(mtk, 1080, 1600))
    }

    // issue: KU-023, KU-028
    @Test fun otherDecodersAndRotatedPicturesLoseNothing() {
        assertEquals(0, paddedBottomRows("c2.mtk.hevc.decoder", 2026, 2026))
        assertEquals(0, paddedBottomRows("c2.android.vp9.decoder", 2026, 2026))
        assertEquals(0, paddedBottomRows(null, 2026, 2026))
        assertEquals(0, paddedBottomRows(mtk, 2026, 2026, rotated = true))
        assertEquals(0, paddedBottomRows(mtk, 2026, 0))
    }

    // issue: KU-029
    @Test fun aPausedPictureIsAskedForAgainOnlyWhenItsSurfaceCameBack() {
        assertTrue(redrawsOnNewSurface(wasGone = true, width = 1920, height = 1080, playing = false, ready = true, seekable = true))
        assertFalse(redrawsOnNewSurface(wasGone = false, width = 1920, height = 1080, playing = false, ready = true, seekable = true))
        assertFalse(redrawsOnNewSurface(wasGone = true, width = 0, height = 0, playing = false, ready = true, seekable = true))
        assertFalse(redrawsOnNewSurface(wasGone = true, width = 1920, height = 1080, playing = true, ready = true, seekable = true))
        assertFalse(redrawsOnNewSurface(wasGone = true, width = 1920, height = 1080, playing = false, ready = false, seekable = true))
        assertFalse(redrawsOnNewSurface(wasGone = true, width = 1920, height = 1080, playing = false, ready = true, seekable = false))
    }
}
