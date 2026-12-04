package io.github.spysyweeb.beamline.app.map

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Audit F61 (0.1.43): a style MapLibre refused is tried without the own-changes layer, and later again. */
class StyleLoadsTest {
    @Test
    fun theFirstFailureTriesTheStyleWithoutTheOwnLayer() {
        val s = StyleLoads()
        assertEquals(StyleLoads.Step.WITH_OWN, s.next("day-1"))
        assertEquals(StyleLoads.Step.PLAIN, s.failed())
        assertEquals(StyleLoads.Step.FAILED, s.failed(), "the plain style failed too: the failed-map card")
    }

    @Test
    fun aStyleThatFailedIsLoadedAgainWhenItIsAskedAgain() {
        val s = StyleLoads()
        s.next("day-1")
        s.failed()
        s.failed()
        assertEquals(StyleLoads.Step.WITH_OWN, s.next("day-1"), "the same style later: loaded again, not skipped")
    }

    @Test
    fun aShownStyleIsNotLoadedTwiceAndAPlainLoadCountsAsShown() {
        val s = StyleLoads()
        s.next("day-1")
        assertEquals(StyleLoads.Step.SKIP, s.next("day-1"), "already loading")
        s.loaded("day-1")
        assertEquals(StyleLoads.Step.SKIP, s.next("day-1"), "shown")
        assertEquals(StyleLoads.Step.WITH_OWN, s.next("night-1"))
        assertEquals(StyleLoads.Step.PLAIN, s.failed())
        s.loaded("night-1")
        assertEquals(StyleLoads.Step.SKIP, s.next("night-1"))
    }
    /** Audit F23 part 4 (0.1.44): the failed-map card says what the screen shows; a style that could not be made can be tried again. */
    @Test
    fun theFailedMapCardSaysWhatTheScreenShows() {
        assertEquals(StyleLoads.MapCard("The map could not be shown, so the screen stays blank.", tryAgain = true),
            StyleLoads.mapCard(composeFailed = true, loadFailed = false, hidden = false, everShown = false))
        assertEquals(StyleLoads.MapCard("The map could not be updated, so it stays as it was.", tryAgain = true),
            StyleLoads.mapCard(composeFailed = true, loadFailed = false, hidden = false, everShown = true))
        assertNull(StyleLoads.mapCard(composeFailed = true, loadFailed = false, hidden = true, everShown = false), "OK hid it")
        assertEquals(StyleLoads.MapCard(StyleLoads.FAILED_TEXT, tryAgain = false),
            StyleLoads.mapCard(composeFailed = false, loadFailed = true, hidden = false, everShown = true), "F61's card as it is")
        assertNull(StyleLoads.mapCard(composeFailed = false, loadFailed = false, hidden = false, everShown = true), "nothing failed")
        assertEquals("The map still could not be shown.", StyleLoads.STILL_FAILED)
    }
}
