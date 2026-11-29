package io.github.spysyweeb.beamline.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** S9 (0.1.43): MapStyleSheetBarsTest's poll waits for the whole condition, not a frame in the middle of a change. */
class SheetBarCheckTest {
    private val day = 0xFFFFFF

    @Test
    fun aFrameWhereBarAndSheetAgreeButAreNotYetTheSurfaceIsNotSettled() {
        val midFade = 0x9A9EA3   // the scrim fading: bar and sheet alike, both still grey
        assertFalse(SheetBarCheck.settled(midFade, midFade + 0x010101, day))
        assertTrue(SheetBarCheck.settled(0xFEFEFE, 0xFFFFFF, day))
        assertFalse(SheetBarCheck.settled(0x151C23, 0xFFFFFF, day), "the bar shows the night colour")
    }

    @Test
    fun eachSampleIsTheMedianOfThreePixels() {
        assertEquals(0xFFFFFF, SheetBarCheck.median(listOf(0xFFFFFF, 0x000000, 0xFFFFFF)), "one odd pixel (a ripple, a glyph) is left out")
        assertEquals(0x102030, SheetBarCheck.median(listOf(0x102030, 0x102030, 0x405060)))
    }
}
