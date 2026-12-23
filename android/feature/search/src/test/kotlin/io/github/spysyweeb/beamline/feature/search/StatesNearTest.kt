package io.github.spysyweeb.beamline.feature.search

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.search.RecentPlaces
import io.github.spysyweeb.beamline.search.SearchHub
import io.github.spysyweeb.beamline.search.awaitStoreWrites
import io.github.spysyweeb.beamline.search.saved.SavedPlaces
import io.github.spysyweeb.beamline.search.saved.SavedRules
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** The search screen tells the packs where it searches, so that only the states near there are opened; it names a state without a search file. */
@OptIn(ExperimentalCoroutinesApi::class)
class StatesNearTest {
    @TempDir
    lateinit var dir: File

    /** [FakeSearcher], keeping the place each question about the states was asked for. */
    private class Asked(val fake: FakeSearcher = FakeSearcher()) : PackSearcher by fake {
        val prepared = ArrayList<GeoPoint?>()
        val checked = ArrayList<GeoPoint?>()
        override fun prepare(set: InstalledSet, near: GeoPoint?) { prepared.add(near) }
        override fun hasSearchData(set: InstalledSet, near: GeoPoint?): Boolean { checked.add(near); return true }
    }

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val asked = Asked()
    private lateinit var f: SearchFeature

    @BeforeEach
    fun setUp() {
        val saved = SavedPlaces(File(dir, "saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        f = SearchFeature(MutableStateFlow(SearchFeatureTest.withMaps()), RecentPlaces(File(dir, "recents.json")), saved,
            MutableStateFlow(SearchFeatureTest.units), scope, dispatcher, asked)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        awaitStoreWrites()
    }

    private fun settle() {
        scope.advanceTimeBy(1_000)
        scope.runCurrent()
    }

    @Test
    fun theScreenAsksOnlyAroundWhereItSearches() {
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        settle()
        f.onEvent(SearchEvent.QueryChanged("example"))
        settle()
        assertEquals(listOf<GeoPoint?>(SearchFeatureTest.ZOO), asked.prepared)
        assertEquals(listOf<GeoPoint?>(SearchFeatureTest.ZOO, SearchFeatureTest.ZOO), asked.checked)   // opening, then the typed text
        assertEquals(listOf<GeoPoint?>(SearchFeatureTest.ZOO), asked.fake.nears)
        // the words of a link: around the link's place, or without one
        asked.checked.clear()
        scope.launch { f.lookUp("example", SearchFeatureTest.PITTSBURGH); f.lookUp("example", null) }
        settle()
        assertEquals(listOf(SearchFeatureTest.PITTSBURGH, null), asked.checked)
    }

    /** A new stop is looked for along the route ahead, which may begin in another state than the car is in. */
    @Test
    fun aNewStopIsLookedForFromWhereTheRouteAheadBegins() {
        f.open(SearchMode.ADD_STOP, SearchFeatureTest.gps, driving = true, along = listOf(SearchFeatureTest.PITTSBURGH))
        settle()
        f.onEvent(SearchEvent.QueryChanged("example"))
        settle()
        assertEquals(listOf<GeoPoint?>(SearchFeatureTest.PITTSBURGH), asked.prepared)
        assertEquals(listOf<GeoPoint?>(SearchFeatureTest.PITTSBURGH, SearchFeatureTest.PITTSBURGH), asked.checked)
    }

    /** A state kept without its search file (the installed list says why) is named and never opened; one without a search part is not named. */
    @Test
    fun aStateWithoutASearchFileIsNamedAndNotOpened() {
        val pa = SearchFeatureTest.pa(searchFile = null)
        val set = InstalledSet(7, true, listOf(pa.copy(searchProblem = "damaged"), pa.copy(packId = "us-oh", name = "Ohio")), null)
        var opened = 0
        val hub = HubSearcher { SearchHub(expectedFingerprint = null, opener = { opened++; throw IllegalStateException("busy") }, warmUp = false) }
        hub.prepare(set, SearchFeatureTest.ZOO)
        assertFalse(hub.hasSearchData(set, SearchFeatureTest.ZOO))
        assertEquals(listOf("Pennsylvania"), hub.unusable(set))
        assertEquals(0, opened)
    }
}
