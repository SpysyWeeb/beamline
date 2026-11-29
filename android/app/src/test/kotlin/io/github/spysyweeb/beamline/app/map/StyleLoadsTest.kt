package io.github.spysyweeb.beamline.app.map

import org.junit.jupiter.api.Assertions.assertEquals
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
}
