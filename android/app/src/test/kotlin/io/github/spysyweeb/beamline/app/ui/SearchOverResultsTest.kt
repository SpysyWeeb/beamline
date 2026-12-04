package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.feature.search.ResultRowUi
import io.github.spysyweeb.beamline.feature.search.ResultsUi
import io.github.spysyweeb.beamline.feature.search.StopResultsUi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Audit F10 (0.1.44): a search opened over the results and closed without an answer or a pick puts them back. Made-up places. */
class SearchOverResultsTest {
    private val pump = Place("Gas One", GeoPoint(42.1292, -80.0851), PlaceSource.SEARCH)
    private val other = Place("Gas Two", GeoPoint(42.1301, -80.0832), PlaceSource.SEARCH)
    private val results = ResultsUi(
        "gas",
        listOf(ResultRowUi("r0", "fuel", "Gas One", null, null, null), ResultRowUi("r1", "fuel", "Gas Two", null, null, null)),
        listOf(pump, other),
        selected = 1,
    )

    @Test
    fun backFromASearchOpenedOverResultsPutsThemBack() {
        val s = SearchOverResults()
        s.opened(7, results, fromGrid = true)
        assertEquals(SearchOverResults.Kept(results, fromGrid = true), s.closed(7, Phase.IDLE))
        assertNull(s.closed(7, Phase.IDLE), "once")
    }

    @Test
    fun anAnswerOrAPickDropsThem() {
        val s = SearchOverResults()
        s.opened(7, results, fromGrid = false)
        s.drop()
        assertNull(s.closed(7, Phase.IDLE))
    }

    @Test
    fun anotherLayerClosingKeepsThem() {
        val s = SearchOverResults()
        s.opened(7, results, fromGrid = false)
        assertNull(s.closed(8, Phase.IDLE), "a search opened over this one")
        assertEquals(SearchOverResults.Kept(results, fromGrid = false), s.closed(7, Phase.RESUME_OFFERED))
    }

    @Test
    fun notWhileATripIsPlanned() {
        val s = SearchOverResults()
        s.opened(7, results, fromGrid = false)
        assertNull(s.closed(7, Phase.PLANNING))
        assertNull(s.closed(7, Phase.IDLE), "forgotten")
    }

    @Test
    fun stopResultsAreNeverKept() {
        val s = SearchOverResults()
        s.opened(7, results.copy(stop = StopResultsUi(requestId = 3, working = false)), fromGrid = false)
        assertNull(s.closed(7, Phase.IDLE))
        s.opened(9, null, fromGrid = false)
        assertNull(s.closed(9, Phase.IDLE), "no results behind the search")
    }
}
