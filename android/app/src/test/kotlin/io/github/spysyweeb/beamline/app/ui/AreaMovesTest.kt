package io.github.spysyweeb.beamline.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Audit F51 (0.1.44, rule S11b): a map moved while an area is searched is offered again when the answer is in. */
class AreaMovesTest {
    @Test
    fun aMoveBeforeTheTapIsForgottenAtTheTap() {
        val m = AreaMoves()
        m.userMoved(searching = false)
        m.rested()
        m.searchStarted()
        assertEquals(AreaAfter(null, false), m.after(found = 3, sameResults = false), "as today")
    }

    @Test
    fun aMoveWhileSearchingIsOfferedAtRest() {
        val m = AreaMoves()
        m.searchStarted()
        m.userMoved(searching = true)
        m.rested()
        assertEquals(AreaAfter(AppFlows.AreaSearch.OFFERED, false), m.after(found = 0, sameResults = true))
    }

    @Test
    fun aMoveStillGoingIsOfferedAtTheNextRest() {
        val m = AreaMoves()
        m.searchStarted()
        m.userMoved(searching = true)
        assertEquals(AreaAfter(null, true), m.after(found = 3, sameResults = false))
    }

    @Test
    fun theNextSearchStartsClean() {
        val m = AreaMoves()
        m.searchStarted()
        m.userMoved(searching = true)
        m.rested()
        m.after(found = 3, sameResults = false)
        m.searchStarted()
        assertEquals(AreaAfter(AppFlows.AreaSearch.NONE_HERE, false), m.after(found = 0, sameResults = true))
    }
}
