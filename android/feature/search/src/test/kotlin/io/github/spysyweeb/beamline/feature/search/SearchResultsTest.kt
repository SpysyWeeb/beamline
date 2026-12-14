package io.github.spysyweeb.beamline.feature.search

import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.search.ListRule
import io.github.spysyweeb.beamline.search.PackResult
import io.github.spysyweeb.beamline.search.PoiDetails
import io.github.spysyweeb.beamline.search.RecentPlaces
import io.github.spysyweeb.beamline.search.SearchHub
import io.github.spysyweeb.beamline.search.SearchResult
import io.github.spysyweeb.beamline.search.awaitStoreWrites
import io.github.spysyweeb.beamline.search.hours.OpenState
import io.github.spysyweeb.beamline.search.saved.SavedPlaces
import io.github.spysyweeb.beamline.search.saved.SavedRules
import io.github.spysyweeb.beamline.ui.theme.SheetHeight
import java.io.File
import java.time.LocalDateTime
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * Rule S11 (results on the map after Enter) and the controller part of S10 (hours, Call and Website
 * on rows and the sheet), batch B. A virtual clock, a fake of the packs, made-up chain stores at
 * points around downtown Erie.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchResultsTest {
    @TempDir
    lateinit var dir: File

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val installed = MutableStateFlow(SearchFeatureTest.withMaps())
    private val fake = FakeSearcher()
    private lateinit var recents: RecentPlaces
    private lateinit var f: SearchFeature
    private lateinit var saved: SavedPlaces
    private val outputs = ArrayList<SearchOutput>()

    /** Wednesday 2026-11-18, 16:30 on the phone's clock. */
    private var now = LocalDateTime.of(2026, 11, 18, 16, 30)

    /** Store [i] lies i * 0.01 degrees north of the zoo; the engine answers them farthest first (by score). */
    /** A Sheetz found by its brand ([tier] "brand": a class answer, shown nearest first); [tier] "exact": found by its name. */
    private fun store(i: Int, km: Double, tier: String? = "brand") = PackResult(
        "us-pa",
        SearchResult(100L + i, SearchResult.Kind.POI, "Sheetz", "Erie", "fuel", "Gas station",
            SearchFeatureTest.ZOO.lat + i * 0.01, SearchFeatureTest.ZOO.lon, km, null, null, 10.0 - i, "t", tier),
    )

    /** S11b (a tester, 2026-11-25): pins already shown and still in the window are never dropped by "Search this area". */
    @Test
    fun searchThisAreaKeepsThePinsStillInTheWindow() {
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble()) } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        scope.testScheduler.advanceUntilIdle()
        f.onEvent(SearchEvent.Submit)
        scope.testScheduler.advanceUntilIdle()
        val shown = f.results.value!!.rows.map { it.key }.toSet()
        assertEquals(20, shown.size)
        // zoomed out: all 25 in the window, and from the new centre the engine ranks the other end first
        fake.answers = { (1..25).map { i -> store(i, km = i.toDouble()) } }
        val zoo = SearchFeatureTest.ZOO
        val window = Bounds(west = zoo.lon - 0.01, south = zoo.lat, east = zoo.lon + 0.01, north = zoo.lat + 0.26)
        var found: Int? = -1
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 0.13, zoo.lon), window) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(20, found)
        assertEquals(shown, f.results.value!!.rows.map { it.key }.toSet(), "every pin still in the window kept")
    }

    /** S1b (the owner, 2026-11-25): a moved map is searched around its centre; the distances stay from the user. */
    @Test
    fun aMovedMapIsSearchedWithDistancesFromTheUser() {
        fake.answers = { (1..3).map { i -> store(i, km = i.toDouble()) } }
        val zoo = SearchFeatureTest.ZOO
        val far = GeoPoint(zoo.lat + 1.0, zoo.lon)
        f.open(SearchMode.GO_TO, SearchContext(far, NearSource.MAP_CENTER, distanceFrom = zoo))
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        scope.testScheduler.advanceUntilIdle()
        assertEquals(far, fake.nears.last(), "ranked from the map's centre")
        assertTrue(f.ui.value.results.isNotEmpty() && f.ui.value.results.all { it.distanceText != null }, "distances from the user")
        // the map centre without the user's position (no fix): no distances, as before
        f.open(SearchMode.GO_TO, SearchContext(far, NearSource.MAP_CENTER))
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        scope.testScheduler.advanceUntilIdle()
        assertTrue(f.ui.value.results.isNotEmpty() && f.ui.value.results.all { it.distanceText == null })
    }

    /** S11b (the owner, 2026-11-24): "Search this area" asks again around the map's centre and keeps the places in the window. */
    @Test
    fun searchThisAreaKeepsThePlacesInTheWindow() {
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble()) } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        scope.testScheduler.advanceUntilIdle()
        f.onEvent(SearchEvent.Submit)
        scope.testScheduler.advanceUntilIdle()
        f.onResultsEvent(ResultsEvent.Select(0))
        val zoo = SearchFeatureTest.ZOO
        // the window holds stores 3 to 7 (0.03 to 0.07 degrees north of the zoo)
        val window = Bounds(west = zoo.lon - 0.01, south = zoo.lat + 0.025, east = zoo.lon + 0.01, north = zoo.lat + 0.075)
        val centre = GeoPoint(zoo.lat + 0.05, zoo.lon)
        var found: Int? = -1
        scope.launch { found = f.searchArea(centre, window) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(5, found)
        assertEquals(centre, fake.nears.last(), "asked around the map's centre")
        val after = f.results.value!!
        assertEquals("sheetz", after.query)
        assertEquals((103..107).map { "r:us-pa:$it" }.toSet(), after.rows.map { it.key }.toSet(), "only the window's")
        assertEquals("r:us-pa:105", after.rows.first().key, "nearest the map's centre first")
        assertNull(after.selected, "a new list: nothing selected")
        // a window with none of them: the results stay as they were
        val far = Bounds(west = zoo.lon + 1.0, south = zoo.lat + 1.0, east = zoo.lon + 1.1, north = zoo.lat + 1.1)
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 1.05, zoo.lon + 1.05), far) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(0, found)
        assertEquals(after, f.results.value)
        // the results closed: nothing to search again
        f.onResultsEvent(ResultsEvent.Close)
        scope.launch { found = f.searchArea(centre, window) }
        scope.testScheduler.advanceUntilIdle()
        assertNull(found)
        assertNull(f.results.value)
    }

    /** Audit F42 part 3 (0.1.44): "Search this area" keeps the height the list was left at (rule D10). */
    @Test
    fun searchThisAreaKeepsTheListsHeight() {
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble()) } }
        enter("sheetz")
        ResultsHeightMemory.remember(ResultsHeightMemory.keyOf(f.results.value!!), SheetHeight.LOW)
        val zoo = SearchFeatureTest.ZOO
        val window = Bounds(west = zoo.lon - 0.01, south = zoo.lat + 0.025, east = zoo.lon + 0.01, north = zoo.lat + 0.075)
        var found: Int? = -1
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 0.05, zoo.lon), window) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(5, found)
        assertEquals(SheetHeight.LOW, ResultsHeightMemory.heightFor(ResultsHeightMemory.keyOf(f.results.value!!)))
    }

    /** Audit F42 part 3 (0.1.44): a new answer, also for the same words, opens at the middle height (rule D10). */
    @Test
    fun aNewAnswerForTheSameWordsOpensAtTheMiddle() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        ResultsHeightMemory.remember(ResultsHeightMemory.keyOf(f.results.value!!), SheetHeight.LOW)
        f.onResultsEvent(ResultsEvent.Close)
        enter("sheetz")
        assertEquals(SheetHeight.MIDDLE, ResultsHeightMemory.heightFor(ResultsHeightMemory.keyOf(f.results.value!!)))
    }

    /**
     * Audit F10 (0.1.44, guard): the controller's half of the app's fix. Results kept before a search opened over
     * them come back, selection and all, when that search closes without an answer.
     */
    @Test
    fun resultsComeBackAfterASearchOverThemCloses() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        f.onResultsEvent(ResultsEvent.Select(1))
        val kept = f.results.value!!
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.Close)
        assertTrue(f.restoreResults(kept))
        assertEquals(kept.places, f.results.value!!.places)
        assertEquals(1, f.results.value!!.selected)
    }

    /** The owner, 2026-11-21: the list while typing and the map after Enter show the same places in the same order. */
    @Test
    fun theListAndTheMapShowTheSamePlaces() {
        // a brand: nearest first in the list already, and Enter asks nothing again
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble()) } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        scope.testScheduler.advanceUntilIdle()
        val listed = f.ui.value.results.map { it.key }
        assertEquals(20, listed.size)
        assertEquals("r:us-pa:${100 + 25}", listed.first())
        val asked = fake.limits.size
        f.onEvent(SearchEvent.Submit)
        scope.testScheduler.advanceUntilIdle()
        assertEquals(asked, fake.limits.size, "Enter shows the list's own rows")
        assertEquals(listed, f.results.value!!.rows.map { it.key })
        // a name (not a category or a brand): the engine's best ten, far ones too, its best first and the others
        // nearest first (P6, 0.1.40), in the list and on the map
        f.onResultsEvent(ResultsEvent.Close)
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble(), tier = "exact") } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        scope.testScheduler.advanceUntilIdle()
        val named = f.ui.value.results.map { it.key }
        assertEquals(listOf("r:us-pa:101") + (110 downTo 102).map { "r:us-pa:$it" }, named)
        f.onEvent(SearchEvent.Submit)
        scope.testScheduler.advanceUntilIdle()
        assertEquals(named, f.results.value!!.rows.map { it.key })
    }

    @BeforeEach
    fun setUp() {
        recents = RecentPlaces(File(dir, "recents.json"))
        saved = SavedPlaces(File(dir, "saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        f = SearchFeature(installed, recents, saved, MutableStateFlow(SearchFeatureTest.units), scope, dispatcher, fake)
        f.hoursClock = { now }
        scope.launch { f.later.collect { outputs.add(it) } }
        scope.runCurrent()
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

    private fun enter(text: String, ctx: SearchContext = SearchFeatureTest.gps, mode: SearchMode = SearchMode.GO_TO, driving: Boolean = false) {
        f.open(mode, ctx, driving = driving)
        f.onEvent(SearchEvent.QueryChanged(text))
        f.onEvent(SearchEvent.Submit)
        settle()
    }

    @Test
    fun enterShowsTheNearestUpToTwentyOnTheMap() {
        // 25 matches, the engine's order not by distance: the 20 nearest, nearest first
        fake.answers = { (1..25).map { i -> store(i, km = (26 - i).toDouble()) } }
        enter("sheetz")
        assertEquals(100, fake.limits.last())                      // asked for on_map.candidates (batch C2), then cut
        val r = f.results.value!!
        assertEquals(20, r.rows.size)
        assertEquals("sheetz", r.query)
        assertEquals(r.rows.size, r.places.size)
        assertEquals("r:us-pa:${100 + 25}", r.rows.first().key)    // the 20 truly nearest of the 25, nearest (1 km) first
        assertEquals("r:us-pa:${100 + 6}", r.rows.last().key)      // 20 km; the 5 farther ones left out
        assertEquals(r.places.map { it.searchId }, r.rows.map { it.key.substringAfterLast(':').toLong() })
        assertNull(r.selected)
        assertEquals(SearchUi(), f.ui.value)                       // the search screen is done
        assertEquals(listOf<SearchOutput>(SearchOutput.ShowResults(r.places)), outputs)
    }

    @Test
    fun aSingleMatchIsPicked() {
        fake.answers = { listOf(store(1, 1.0)) }
        enter("sheetz")
        assertNull(f.results.value)
        val o = outputs.single() as SearchOutput.Picked
        assertEquals(SearchMode.GO_TO, o.mode)
        assertEquals(101L, o.place.searchId)
        assertEquals(101L, recents.places.value.first().searchId)
    }

    @Test
    fun noMatchStaysOnTheScreen() {
        fake.answers = { emptyList() }
        enter("nothing here")
        assertNull(f.results.value)
        assertTrue(outputs.isEmpty())
        assertEquals(SearchPhase.NO_RESULTS, f.ui.value.phase)
    }

    @Test
    fun notOfferedOutsideGoToOrWhileDriving() {
        // GO_TO while driving: Enter shows nothing on the map (ADD_STOP has its own stop results since item 51)
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz", mode = SearchMode.GO_TO, driving = true)
        assertNull(f.results.value)
        assertTrue(outputs.isEmpty())
        assertEquals(1, fake.limits.size)                         // only the typing search ran: Enter asked nothing and showed nothing
        enter("sheetz", mode = SearchMode.SET_START)
        assertNull(f.results.value)
        assertTrue(outputs.isEmpty())
    }

    /** A made-up or public place found for a query: [tier] says how it matched, [km] its distance from the ranking position. */
    private fun hit(id: Long, title: String, km: Double, tier: String, cat: String? = null,
                    at: GeoPoint = GeoPoint(SearchFeatureTest.ZOO.lat + km / 111.0, SearchFeatureTest.ZOO.lon)) =
        PackResult("us-pa", SearchResult(id, SearchResult.Kind.POI, title, "Erie", cat, null, at.lat, at.lon, km, null, null, 1.0, "t", tier))

    /** P6 (a): a name, a street or an address: the engine's best match first, then the others nearest first. */
    @Test
    fun theBestMatchThenTheNearest() {
        fake.answers = {
            listOf(hit(1, "100 State Street", 0.6, "exact"), hit(2, "100 East State Street", 35.0, "exact_alt"), hit(3, "State Street", 4.1, "exact"),
                hit(4, "State Street Market", 0.5, "prefix"), hit(5, "9th & State Beer Store", 0.3, "word_prefix"))
        }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("100 state street"))
        settle()
        val listed = f.ui.value.results.map { it.key }
        assertEquals(listOf(1, 5, 4, 3, 2).map { "r:us-pa:$it" }, listed)
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals(listed, f.results.value!!.rows.map { it.key })
        // leading address rows (made-up places) stand first in their order, the others follow nearest first
        f.onResultsEvent(ResultsEvent.Close)
        fun led(id: Long, km: Double, lead: Int) = hit(id, "12 Example Street", km, "address").let { it.copy(result = it.result.copy(subtitle = "Exampleton", lead = lead)) }
        fake.answers = {
            listOf(led(11, 2.0, 1), led(12, 1.2, 2), hit(13, "Example Street", 0.6, "exact"), hit(14, "Example Street Market", 0.3, "prefix"),
                hit(15, "Example Street Park", 4.1, "prefix"))
        }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("12 example street"))
        settle()
        val withLead = f.ui.value.results.map { it.key }
        assertEquals(listOf(11, 12, 14, 13, 15).map { "r:us-pa:$it" }, withLead)
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals(withLead, f.results.value!!.rows.map { it.key })
    }

    /** P6 (b): words that name a place ("coffee in corry") are ranked, cut and named from that place; distances stay from the user. */
    @Test
    fun wordsThatNameAPlaceAreRankedFromIt() {
        fake.namedPlace = io.github.spysyweeb.beamline.search.NamedPlace("Corry", 41.9203, -79.6403)
        fake.answers = {
            listOf(hit(1, "Corner Cafe", 43.4, "category", at = GeoPoint(41.9210, -79.6400)), hit(2, "Main Street Coffee", 42.5, "category", at = GeoPoint(41.9230, -79.6250)),
                hit(3, "Bayfront Coffee", 0.1, "category", at = GeoPoint(42.1290, -80.0850)), hit(4, "Perry Square Coffee", 0.2, "category", at = GeoPoint(42.1250, -80.0870)))
        }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("coffee in corry"))
        settle()
        assertEquals(listOf("r:us-pa:1", "r:us-pa:2"), f.ui.value.results.map { it.key })   // Erie's are 43 km from Corry
        assertTrue(f.ui.value.results.all { it.distanceText != null && it.distanceText!!.endsWith("mi") })
        assertEquals("Near Corry", f.ui.value.nearText)
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals("Near Corry", f.results.value!!.nearText)
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        assertEquals("Near your position", f.ui.value.nearText)
    }

    /** S4 (item 29): words that name a town where no row is: the line says so above the nearest; a row in it keeps "Near Corry". */
    @Test
    fun aTownWithNoneOfThemSaysSo() {
        fake.namedPlace = io.github.spysyweeb.beamline.search.NamedPlace("Corry", 41.9203, -79.6403)
        var inCorry = false
        fake.answers = {
            listOf(hit(1, "Union City Coffee", 15.0, "category", at = GeoPoint(41.8995, -79.8453)), hit(2, "Spartansburg Cafe", 18.0, "category", at = GeoPoint(41.8237, -79.6831)))
                .map { it.copy(result = it.result.copy(inPlace = inCorry && it.result.id == 2L)) }
        }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("coffee in corry"))
        settle()
        assertEquals(2, f.ui.value.results.size)
        assertEquals("None in Corry. Nearest shown.", f.ui.value.nearText)   // today "Near Corry"
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals("None in Corry. Nearest shown.", f.results.value!!.nearText)
        // one row in Corry: as before
        inCorry = true
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("coffee in corry "))
        settle()
        assertEquals("Near Corry", f.ui.value.nearText)
        // rows without the flag (no entry's: an address answer) never say "None in"
        fake.answers = { listOf(hit(3, "12 Example Street", 1.0, "address")) }
        f.onEvent(SearchEvent.QueryChanged("12 example street corry"))
        settle()
        assertEquals("Near Corry", f.ui.value.nearText)
    }

    /**
     * The review of 0.1.43 (S4): a row the engine cannot place (inPlace null: near a village that has no boundary of its
     * own, not linked to it) may be in it, so the line keeps "Near <village>"; only rows all known to be outside say none.
     */
    @Test
    fun aRowThatMayBeInTheVillageKeepsNear() {
        fake.namedPlace = io.github.spysyweeb.beamline.search.NamedPlace("Smallville", 42.0, -80.0)
        var maybe = true
        fake.answers = {
            listOf(hit(1, "Edge Diner", 3.0, "category"), hit(2, "Far Diner", 20.0, "category"))
                .map { it.copy(result = it.result.copy(inPlace = if (maybe && it.result.id == 1L) null else false)) }
        }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("diner in smallville"))
        settle()
        assertEquals("Near Smallville", f.ui.value.nearText)   // before the fix: "None in Smallville. Nearest shown."
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals("Near Smallville", f.results.value!!.nearText)
        // every row known to be outside: says so
        maybe = false
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("diner in smallville "))
        settle()
        assertEquals("None in Smallville. Nearest shown.", f.ui.value.nearText)
    }

    /** P6 (a) and P2: the order helpers. */
    @Test
    fun orderHelpers() {
        val rules = io.github.spysyweeb.beamline.search.SearchAppRules.bundled()
        assertEquals(listOf(5.0, 1.0, 3.0, 9.0, null), ListRule.bestThenNearest(listOf(5.0, 9.0, 1.0, null, 3.0)) { it })
        assertEquals(listOf<Double?>(null, null, null), ListRule.bestThenNearest(listOf<Double?>(null, null, null)) { it })
        assertEquals(listOf(9.0, 1.0), ListRule.bestThenNearest(listOf(9.0, 1.0)) { it })
        assertEquals(listOf(1.0, 2.0), ListRule.withinNearest(listOf(50.0, 2.0, null, 1.0), { it }, rules))
        assertEquals(listOf<Double?>(null, null), ListRule.withinNearest(listOf<Double?>(null, null), { it }, rules))
    }

    /** P6 (e): the results window says where its list is ranked from when that is not the user's position. */
    @Test
    fun theResultsWindowSaysWhereItIsRanked() {
        val zoo = SearchFeatureTest.ZOO
        val corry = SearchContext(GeoPoint(41.9203, -79.6403), NearSource.MAP_CENTER, distanceFrom = zoo)
        fake.answers = { (1..3).map { store(it, km = it.toDouble()) } }
        fake.area = "Corry"
        f.open(SearchMode.GO_TO, corry)
        settle()
        f.onEvent(SearchEvent.ShortcutTapped("gas"))
        settle()
        assertEquals("Near Corry", f.results.value!!.nearText)
        // a typed list's row (P44), the same place
        f.onResultsEvent(ResultsEvent.Close)
        fake.answers = { (1..3).map { store(it, km = it.toDouble(), tier = "exact") } }
        f.open(SearchMode.GO_TO, corry)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        settle()
        f.onEvent(SearchEvent.RowTapped(f.ui.value.results[1].key))
        assertEquals("Near Corry", f.results.value!!.nearText)
        // from the user's position: no line
        f.onResultsEvent(ResultsEvent.Close)
        fake.answers = { (1..3).map { store(it, km = it.toDouble()) } }
        enter("sheetz")
        assertNull(f.results.value!!.nearText)
        // "Search this area": the town at the centre, else "Near the map center"
        var found: Int? = -1
        val window = Bounds(west = zoo.lon - 0.01, south = zoo.lat, east = zoo.lon + 0.01, north = zoo.lat + 0.1)
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 0.05, zoo.lon), window) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(3, found)
        assertEquals("Near Corry", f.results.value!!.nearText)
        fake.area = null
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 0.05, zoo.lon), window) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals("Near the map center", f.results.value!!.nearText)
    }

    /** P44 (decisions.md): a row of a typed list in GO_TO keeps the list on the map with that row's sheet open, like a chip's. */
    @Test
    fun aTypedRowKeepsItsListOnTheMap() {
        fake.answers = { (1..5).map { store(it, km = it.toDouble(), tier = "exact") } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        settle()
        val listed = f.ui.value.results.map { it.key }
        assertEquals((101..105).map { "r:us-pa:$it" }, listed)
        val out = f.onEvent(SearchEvent.RowTapped(listed[2])) as SearchOutput.ShowPlace
        assertEquals(103L, out.place.searchId)
        val r = f.results.value!!
        assertEquals("sheetz on peach", r.query)
        assertEquals(listed, r.rows.map { it.key })
        assertEquals(2, r.selected)
        assertEquals(SearchUi(), f.ui.value)
        assertEquals(103L, recents.places.value.first().searchId)
        assertNull(f.onResultsEvent(ResultsEvent.Deselect))       // the sheet closed: back to the list
        assertNull(f.results.value!!.selected)
        assertEquals(listed, f.results.value!!.rows.map { it.key })
        // one row: the pick as before
        f.onResultsEvent(ResultsEvent.Close)
        fake.answers = { listOf(store(1, 1.0, "exact")) }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        settle()
        assertTrue(f.onEvent(SearchEvent.RowTapped(f.ui.value.results[0].key)) is SearchOutput.Picked)
        assertNull(f.results.value)
        // ADD_STOP: the stop results with that row's card (item 51)
        fake.answers = { (1..5).map { store(it, km = it.toDouble(), tier = "exact") } }
        f.open(SearchMode.ADD_STOP, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        settle()
        val stop = f.onEvent(SearchEvent.RowTapped(f.ui.value.results[2].key)) as SearchOutput.ShowStopResults
        assertEquals(0, stop.selected)
        f.onResultsEvent(ResultsEvent.Close)
        // GO_TO while driving: the pick
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps, driving = true)
        f.onEvent(SearchEvent.QueryChanged("sheetz on peach"))
        settle()
        assertTrue(f.onEvent(SearchEvent.RowTapped(f.ui.value.results[2].key)) is SearchOutput.Picked)
        assertNull(f.results.value)
    }

    /** P2: a category's own places first (nearest within 25 miles), then the rows that only matched by name, under "Other matches". */
    @Test
    fun aCategorysOwnPlacesComeBeforeNameMatches() {
        val hospitals = listOf(
            hit(1, "UPMC Hamot", 0.5, "category", "hospital"), hit(2, "Saint Vincent Hospital", 2.0, "category", "hospital"),
            hit(3, "LECOM Medical Center", 6.2, "category", "hospital"), hit(4, "Corry Memorial Hospital", 44.5, "category", "hospital"),
            hit(5, "Hospitality Place", 8.9, "prefix"), hit(6, "Animal Kingdom Pet Hospital", 5.5, "word_prefix", "veterinary"),
            hit(7, "Hospital Drive", 82.1, "prefix"),
        )
        fake.answers = { hospitals }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("hospital"))
        settle()
        val keys = listOf(1, 2, 3, 6, 5).map { "r:us-pa:$it" }
        val flags = listOf(false, false, false, true, true)
        assertEquals(keys, f.ui.value.results.map { it.key })
        assertEquals(flags, f.ui.value.results.map { it.otherMatch })
        f.onEvent(SearchEvent.Submit)
        settle()
        assertEquals(keys, f.results.value!!.rows.map { it.key })
        assertEquals(flags, f.results.value!!.rows.map { it.otherMatch })
        // a search in SAVE mode over the results does not change their flags (the code review's path)
        f.openToSave(SaveTarget.NewPlace, SearchFeatureTest.gps)
        fake.answers = { t -> if (t == "hospital") hospitals else listOf(hit(9, "Hospital Road", 1.0, "prefix")) }
        f.onEvent(SearchEvent.QueryChanged("hos"))
        settle()
        f.close()
        // "Search this area": the hospitals nearest the centre first, then the name matches
        val zoo = SearchFeatureTest.ZOO
        var found: Int? = -1
        scope.launch { found = f.searchArea(GeoPoint(zoo.lat + 0.05, zoo.lon), Bounds(west = zoo.lon - 0.01, south = zoo.lat, east = zoo.lon + 0.01, north = zoo.lat + 0.1)) }
        scope.testScheduler.advanceUntilIdle()
        assertEquals(5, found)
        assertEquals(listOf(3, 2, 1, 6, 5).map { "r:us-pa:$it" }, f.results.value!!.rows.map { it.key })
        assertEquals(flags, f.results.value!!.rows.map { it.otherMatch })
    }

    /** P46 (Back from directions): the results kept while a route preview ran come back; never over others, never from a removed state. */
    @Test
    fun resultsKeptForAPreviewComeBack() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        f.onResultsEvent(ResultsEvent.Select(1))
        val kept = f.results.value!!
        f.open(SearchMode.SET_START, SearchFeatureTest.gps)        // Change start during the preview
        assertNull(f.results.value)
        f.close()
        assertTrue(f.restoreResults(kept))
        assertEquals(kept, f.results.value)
        assertEquals(1, f.results.value!!.selected)
        assertTrue(!f.restoreResults(kept.copy(query = "x")))     // other results show: nothing changes
        assertEquals(kept, f.results.value)
        f.onResultsEvent(ResultsEvent.Close)
        installed.value = installed.value.copy(generation = installed.value.generation + 1, packs = emptyList())
        assertTrue(!f.restoreResults(kept))                       // its state was removed meanwhile
        assertNull(f.results.value)
    }

    @Test
    fun typingWithoutEnterKeepsTheList() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        f.onEvent(SearchEvent.QueryChanged("sheetz"))
        settle()
        assertEquals(SearchPhase.RESULTS, f.ui.value.phase)
        assertEquals(5, f.ui.value.results.size)
        assertNull(f.results.value)
    }

    @Test
    fun selectDeselectAndClose() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        val o = f.onResultsEvent(ResultsEvent.Select(2)) as SearchOutput.ShowPlace
        assertEquals(103L, o.place.searchId)
        assertEquals(2, f.results.value!!.selected)
        assertEquals(103L, recents.places.value.first().searchId)
        assertNull(f.onResultsEvent(ResultsEvent.Deselect))       // the sheet closed: back to the list
        assertNull(f.results.value!!.selected)
        assertEquals(5, f.results.value!!.rows.size)
        assertNull(f.onResultsEvent(ResultsEvent.Close))
        assertNull(f.results.value)                                // pins and list gone
        assertNull(f.onResultsEvent(ResultsEvent.Select(0)))       // nothing to select any more
    }

    @Test
    fun aNewSearchEndsTheResults() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        assertNull(f.results.value)
    }

    @Test
    fun hoursOnRowsAndSheetCallAndWebsite() {
        fake.answers = { (1..3).map { store(it, it.toDouble()) } }
        fake.details = mapOf(
            101L to PoiDetails("Mo-Fr 08:00-17:00", "+1 814-555-0100; +1 814-555-0101", "example.com/store"),
            102L to PoiDetails("24/7", null, null),
            103L to PoiDetails("by appointment", null, "ftp://example.com"),
        )
        enter("sheetz")
        val rows = f.results.value!!.rows
        assertEquals(HoursUi(OpenState.CLOSING_SOON, "Closing soon", "closes at 5 PM"), rows[0].hours)
        assertEquals(HoursUi(OpenState.OPEN, "Open now", "open 24 hours"), rows[1].hours)
        assertNull(rows[2].hours)                                  // unreadable: nothing, never a guess

        val place = f.results.value!!.places[0]
        val sheet = f.placeSheet(place, SearchFeatureTest.gps, tripActive = false)
        assertEquals(OpenState.CLOSING_SOON, sheet.hours!!.state)
        assertEquals(7, sheet.hours!!.week.size)
        assertEquals(HoursDayUi("Wed", "8 AM–5 PM", today = true), sheet.hours!!.week[2])
        assertEquals(HoursDayUi("Sun", "Closed", today = false), sheet.hours!!.week[6])
        assertEquals("+1 814-555-0100", sheet.phone)
        assertEquals("https://example.com/store", sheet.website)
        assertEquals(listOf(PlaceAction.DIRECTIONS, PlaceAction.SAVE, PlaceAction.CALL, PlaceAction.WEBSITE), sheet.actions)

        val driving = f.placeSheet(place, SearchFeatureTest.gps, tripActive = true, driving = true)
        assertEquals(listOf(PlaceAction.ADD_STOP, PlaceAction.DIRECTIONS), driving.actions)
        assertNull(driving.phone)
        assertNull(driving.website)

        val third = f.placeSheet(f.results.value!!.places[2], SearchFeatureTest.gps, tripActive = false)
        assertNull(third.hours)
        assertNull(third.website)                                  // not http(s): not offered

        now = LocalDateTime.of(2026, 11, 18, 17, 0)                // at closing
        f.refreshHours()
        // audit F44 (0.1.44): the next opening is tomorrow, so it names the day
        assertEquals(HoursUi(OpenState.CLOSED, "Closed now", "opens Thu at 8 AM"), f.results.value!!.rows[0].hours)
        now = LocalDateTime.of(2026, 11, 21, 12, 0)                // Saturday noon
        f.refreshHours()
        assertEquals("opens Mon at 8 AM", f.results.value!!.rows[0].hours!!.next)
    }

    /** Audit F44 part 1 (0.1.44): "opens" names the day for any other day by the calendar; "until" keeps its 24-hour rule. */
    @Test
    fun closedForTheDayNamesTheDayItOpens() {
        val weekdays = "Mo-Fr 08:00-17:00"
        assertEquals("opens Mon at 8 AM", HoursTexts.ui(weekdays, LocalDateTime.of(2026, 11, 22, 10, 0), withWeek = false)!!.next)   // Sunday
        assertEquals("opens at 8 AM", HoursTexts.ui(weekdays, LocalDateTime.of(2026, 11, 23, 6, 0), withWeek = false)!!.next)       // Monday
        val late = HoursTexts.ui("Fr-Sa 18:00-02:00", LocalDateTime.of(2026, 11, 20, 23, 0), withWeek = false)!!                   // Friday
        assertEquals(OpenState.OPEN, late.state)
        assertEquals("until 2 AM", late.next)
    }

    /** Audit F44 part 3 (0.1.44): a place whose hours leave holidays out says so on its row, not only with the week. */
    @Test
    fun aHolidayRuleLeftOutIsSaidOnTheRowToo() {
        fake.answers = { (1..3).map { store(it, it.toDouble()) } }
        fake.details = mapOf(101L to PoiDetails("Mo-Fr 08:00-17:00; PH off", null, null))
        enter("sheetz")
        assertEquals("Holiday hours may differ", f.results.value!!.rows[0].hours!!.holidayNote)
        assertEquals("Open now, until 5 PM, holiday hours may differ", hoursWords(HoursUi(OpenState.OPEN, "Open now", "until 5 PM", holidayNote = "Holiday hours may differ")))
    }

    /** Audit F45 part 1 (0.1.44): a details read that failed (the file busy) leaves no "none" mark: it is asked again. */
    @Test
    fun aFailedDetailsReadIsAskedAgain() {
        fake.detailsByName = mapOf("Sheetz" to PoiDetails("Mo-Su 06:00-22:00", null, null))
        val tapped = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_POI)
        val before = f.detailsLoaded.value
        fake.failDetails = true
        f.loadDetails(tapped)
        settle()
        assertEquals(before, f.detailsLoaded.value)
        fake.failDetails = false
        f.loadDetails(tapped)
        settle()
        assertEquals(before + 1, f.detailsLoaded.value)
        assertEquals(OpenState.OPEN, f.placeSheet(tapped, SearchFeatureTest.gps, tripActive = false).hours!!.state)
        assertEquals(2, fake.askedAt.size)
    }

    /** Audit F45 part 1 (0.1.44): the answer's details read failed: its rows stay unasked, a sheet's read gets them by id. */
    @Test
    fun aFailedAnswerDetailsReadLeavesItsRowsUnasked() {
        fake.answers = { (1..3).map { store(it, it.toDouble()) } }
        fake.details = mapOf(101L to PoiDetails("24/7", null, null))
        fake.failDetails = true
        enter("sheetz")
        val place = f.results.value!!.places[0]
        assertNull(f.results.value!!.rows[0].hours)
        fake.failDetails = false
        f.loadDetails(place)
        settle()
        assertEquals("open 24 hours", f.placeSheet(place, SearchFeatureTest.gps, tripActive = false).hours!!.next)
    }

    /** Audit F45 part 1 (0.1.44): a pack that cannot be opened or read for now answers a details read with a failure, not "none". */
    @Test
    fun aRefusedPackFailsADetailsReadInsteadOfSayingNone() {
        val busy = HubSearcher { SearchHub(expectedFingerprint = null, opener = { throw IllegalStateException("busy") }, warmUp = false) }
        val set = SearchFeatureTest.withMaps()
        assertThrows<IllegalStateException> { busy.detailsAt(set, "Sheetz", SearchFeatureTest.ZOO) }
        assertThrows<IllegalStateException> { busy.detailsOf(set, "us-pa", 101L, "Sheetz", SearchFeatureTest.ZOO) }
        // nothing installed: no refusal, a plain "none"
        val none = HubSearcher { SearchHub(expectedFingerprint = null, warmUp = false) }
        assertNull(none.detailsAt(io.github.spysyweeb.beamline.api.data.InstalledSet(4, true, emptyList(), null), "Sheetz", SearchFeatureTest.ZOO))
    }

    /**
     * Audit F45: only a pack refused for now that could have answered (its bounds hold the point, or it is the place's own
     * pack) turns "no details" into a failure. A refusal elsewhere leaves a true "none", so the place is not read again at
     * every key and every minute.
     */
    @Test
    fun aRefusalElsewhereLeavesATrueNone() {
        val oh = SearchFeatureTest.pa().copy(packId = "us-oh", name = "Ohio", state = "OH", folder = "packs/us-oh", searchFile = "oh-search.sqlite",
            bounds = Bounds(-84.82, 38.40, -80.52, 41.98))
        val set = io.github.spysyweeb.beamline.api.data.InstalledSet(6, true, listOf(SearchFeatureTest.pa(searchFile = null), oh), null)
        val hub = HubSearcher { SearchHub(expectedFingerprint = null, opener = { throw IllegalStateException("busy") }, warmUp = false) }
        assertNull(hub.detailsAt(set, "Sheetz", SearchFeatureTest.ZOO))
        assertNull(hub.detailsOf(set, "us-pa", 101L, "Sheetz", SearchFeatureTest.ZOO))
        // the place's own pack refused, or a point the refused pack covers (Cleveland's Public Square): a failure
        assertThrows<IllegalStateException> { hub.detailsOf(set, "us-oh", 101L, "Sheetz", SearchFeatureTest.ZOO) }
        assertThrows<IllegalStateException> { hub.detailsAt(set, "Sheetz", GeoPoint(41.4993, -81.6944)) }
    }

    /** Audit F50 part 6 (0.1.44): a recent and a saved place matching the words show whether they are open, read once. */
    @Test
    fun recentsAndSavedMatchesShowTheirHours() {
        fake.details = mapOf(101L to PoiDetails("Mo-Su 06:00-22:00", null, null))
        recents.add(io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.SEARCH,
            "Erie", "fuel", 101L, "us-pa"))
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        settle()
        assertEquals("Open now", f.ui.value.recents[0].hours?.label)
        fake.detailsByName = mapOf("Quokka Coffee" to PoiDetails("24/7", null, null))
        saved.save(io.github.spysyweeb.beamline.api.model.Place("Quokka Coffee", GeoPoint(42.11, -80.08), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_POI),
            io.github.spysyweeb.beamline.api.model.SavedKind.OTHER, "Morning stop")
        f.onEvent(SearchEvent.QueryChanged("morning"))
        settle()
        assertEquals("Open now", f.ui.value.savedResults.single().hours?.label)
        val asked = fake.askedAt.size
        f.onEvent(SearchEvent.QueryChanged("mornin"))
        settle()
        f.refreshHours()
        assertEquals(asked, fake.askedAt.size, "read once")
        assertEquals("Open now", f.ui.value.savedResults.single().hours?.label)
    }

    /** Audit F45 part 2 (0.1.44): the place sheet starts no read; the app's effect calls [SearchFeature.loadDetails]. */
    @Test
    fun placeSheetStartsNoRead() {
        val tapped = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_POI)
        f.placeSheet(tapped, SearchFeatureTest.gps, tripActive = false)
        settle()
        assertTrue(fake.askedAt.isEmpty())
    }

    @Test
    fun aRecentGetsItsDetailsLater() {
        fake.details = mapOf(101L to PoiDetails("Mo-Su 06:00-22:00", null, null))
        val recent = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.SEARCH,
            "Erie", "fuel", 101L, "us-pa")
        val before = f.detailsLoaded.value
        f.loadDetails(recent)                                      // audit F45: the app's effect starts the read
        assertNull(f.placeSheet(recent, SearchFeatureTest.gps, tripActive = false).hours)   // not read yet
        scope.runCurrent()
        assertEquals(before + 1, f.detailsLoaded.value)
        assertEquals(HoursUi(OpenState.OPEN, "Open now", "until 10 PM").state, f.placeSheet(recent, SearchFeatureTest.gps, tripActive = false).hours!!.state)
    }

    // ------------------------------------------------------------ batch C2: the owner's answers after batch B

    @Test
    fun theTrulyNearestTwentyWithin25MilesOrTheNearestFewAnyway() {
        // The engine's top 20 by rank are the far ones; 10 near ones come after them: those are shown.
        fake.answers = { (1..20).map { store(it, km = 100.0 + it) } + (21..30).map { store(it, km = (it - 20).toDouble()) } }
        enter("sheetz")
        val r = f.results.value!!
        assertEquals((21..30).map { "r:us-pa:${100 + it}" }, r.rows.map { it.key })    // within 40.23 km only, nearest first
        // None within 25 miles: the nearest 5 anyway, nearest first.
        f.open(SearchMode.GO_TO, SearchFeatureTest.gps)
        fake.answers = { (1..12).map { store(it, km = 200.0 - it) } }
        enter("sheetz")
        assertEquals((12 downTo 8).map { "r:us-pa:${100 + it}" }, f.results.value!!.rows.map { it.key })
        // The edge: 40.23 km is within, 40.3 km is not.
        val rules = io.github.spysyweeb.beamline.search.SearchAppRules.bundled()
        assertEquals(listOf(40.23), ListRule.nearestOnMap(listOf(40.3, 40.23), { it }, rules))
        assertEquals(listOf(1.0, 2.0), ListRule.nearestOnMap(listOf(null, 2.0, 1.0), { it }, rules))   // no distance: not within
        assertEquals(listOf(null, null), ListRule.nearestOnMap(listOf<Double?>(null, null), { it }, rules))   // no ranking position: the engine's order
    }

    @Test
    fun removingTheStateOfTheResultsEndsThem() {
        fake.answers = { (1..5).map { store(it, it.toDouble()) } }
        enter("sheetz")
        assertTrue(f.results.value != null)
        assertTrue(!f.closeResultsGoneFrom(installed.value))      // the state is still there: kept
        assertTrue(f.results.value != null)
        val without = installed.value.copy(generation = installed.value.generation + 1, packs = emptyList())
        installed.value = without
        assertTrue(f.closeResultsGoneFrom(without))                // us-pa removed: the results and their pins end
        assertNull(f.results.value)
        assertTrue(!f.closeResultsGoneFrom(without))               // nothing left to end
    }

    @Test
    fun aTappedPoiASavedPlaceAndARecentGetDetailsByNameAndPosition() {
        val sheetz = PoiDetails("Mo-Su 06:00-22:00", "+1 814-555-0100", "https://example.com")
        fake.detailsByName = mapOf("Sheetz" to sheetz)
        val tapped = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_POI)
        f.loadDetails(tapped)
        assertNull(f.placeSheet(tapped, SearchFeatureTest.gps, tripActive = false).hours)   // asked, not read yet
        scope.runCurrent()
        assertEquals(listOf("Sheetz" to GeoPoint(42.1, -80.07)), fake.askedAt)
        val sheet = f.placeSheet(tapped, SearchFeatureTest.gps, tripActive = false)
        assertEquals(OpenState.OPEN, sheet.hours!!.state)
        assertEquals("+1 814-555-0100", sheet.phone)
        assertTrue(PlaceAction.CALL in sheet.actions && PlaceAction.WEBSITE in sheet.actions)
        // A place with no sure match (the fake answers null): nothing, and it is asked once only.
        val other = io.github.spysyweeb.beamline.api.model.Place("My Garage", GeoPoint(42.11, -80.08), io.github.spysyweeb.beamline.api.model.PlaceSource.SAVED)
        f.loadDetails(other)
        f.placeSheet(other, SearchFeatureTest.gps, tripActive = false)
        scope.runCurrent()
        val again = f.placeSheet(other, SearchFeatureTest.gps, tripActive = false)
        assertNull(again.hours)
        assertNull(again.phone)
        assertEquals(2, fake.askedAt.size)
        // A place with a search id is read by its id, never by name.
        fake.details = mapOf(101L to PoiDetails("24/7", null, null))
        val recent = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.SEARCH,
            "Erie", "fuel", 101L, "us-pa")
        f.loadDetails(recent)
        f.placeSheet(recent, SearchFeatureTest.gps, tripActive = false)
        scope.runCurrent()
        assertEquals(2, fake.askedAt.size)
        assertEquals("open 24 hours", f.placeSheet(recent, SearchFeatureTest.gps, tripActive = false).hours!!.next)
    }

    @Test
    fun callAndWebsiteAgainOnceArrivedNeverWhileGuiding() {
        fake.answers = { (1..3).map { store(it, it.toDouble()) } }
        fake.details = mapOf(101L to PoiDetails("24/7", "+1 814-555-0100", "https://example.com"))
        enter("sheetz")
        val place = f.results.value!!.places[0]
        val guiding = f.placeSheet(place, SearchFeatureTest.gps, tripActive = true, driving = true, guiding = true)
        assertTrue(PlaceAction.CALL !in guiding.actions && PlaceAction.WEBSITE !in guiding.actions)
        assertNull(guiding.phone)
        // ARRIVED: still "driving" (no SAVE, SP4), but Call and Website are back.
        val arrived = f.placeSheet(place, SearchFeatureTest.gps, tripActive = false, driving = true, guiding = false)
        assertEquals(listOf(PlaceAction.DIRECTIONS, PlaceAction.CALL, PlaceAction.WEBSITE), arrived.actions)
        assertEquals("+1 814-555-0100", arrived.phone)
        assertEquals("https://example.com", arrived.website)
    }

    /** Batch G (item 20): the details height's lines, written out while guiding but not opening anything. */
    @Test
    fun theDetailsHeightWritesEveryNumberAndAddressOut() {
        fake.answers = { (1..3).map { store(it, it.toDouble()) } }
        fake.details = mapOf(101L to PoiDetails("Mo-Fr 08:00-17:00; PH off", "+1 814-555-0100; 814.555.0101", "https://example.com/menu/; www.example.org",
            "1 Main Street, Erie, PA 16501", "Gas station"))
        enter("sheetz")
        val place = f.results.value!!.places[0]
        val sheet = f.placeSheet(place, SearchFeatureTest.gps, tripActive = false)
        assertEquals(listOf("(814) 555-0100", "(814) 555-0101"), sheet.phones.map { it.text })
        assertEquals(listOf("+18145550100", "+18145550101"), sheet.phones.map { it.value })
        assertEquals(listOf("example.com/menu", "www.example.org"), sheet.websites.map { it.text })
        assertEquals(listOf("https://example.com/menu/", "https://www.example.org"), sheet.websites.map { it.value })
        assertEquals("1 Main Street, Erie, PA 16501", sheet.address)
        assertEquals("Gas station", sheet.category)
        assertEquals(7, sheet.hours!!.week.size)
        assertEquals("Holiday hours may differ", sheet.hours!!.holidayNote)
        assertTrue(sheet.canOpenOutside)
        val guiding = f.placeSheet(place, SearchFeatureTest.gps, tripActive = true, driving = true, guiding = true)
        assertEquals(2, guiding.phones.size)
        assertEquals(2, guiding.websites.size)
        assertTrue(!guiding.canOpenOutside)
        assertTrue(f.placeSheet(place, SearchFeatureTest.gps, tripActive = false, driving = true, guiding = false).canOpenOutside)   // ARRIVED
    }

    /** Batch G: a saved place is looked up by its own name, not the name the owner gave it; a dropped pin never. */
    @Test
    fun aSavedPlaceIsLookedUpByItsOwnName() {
        fake.detailsByName = mapOf("Sheetz" to PoiDetails("24/7", "+1 814-555-0100", null))
        val tapped = io.github.spysyweeb.beamline.api.model.Place("Sheetz", GeoPoint(42.1, -80.07), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_POI)
        saved.save(tapped, io.github.spysyweeb.beamline.api.model.SavedKind.HOME)
        val home = saved.home()!!.toPlace()
        assertEquals("Home", home.name)
        f.loadDetails(home)
        f.placeSheet(home, SearchFeatureTest.gps, tripActive = false)
        scope.runCurrent()
        assertEquals(listOf("Sheetz" to GeoPoint(42.1, -80.07)), fake.askedAt)
        assertEquals(listOf("(814) 555-0100"), f.placeSheet(home, SearchFeatureTest.gps, tripActive = false).phones.map { it.text })
        val pin = io.github.spysyweeb.beamline.api.model.Place("Dropped pin", GeoPoint(42.2, -80.1), io.github.spysyweeb.beamline.api.model.PlaceSource.MAP_PIN)
        f.loadDetails(pin)
        f.placeSheet(pin, SearchFeatureTest.gps, tripActive = false)
        scope.runCurrent()
        assertEquals(1, fake.askedAt.size)
    }

    @Test
    fun phoneAndWebsiteTexts() {
        assertEquals(listOf("(814) 555-0123"), HoursTexts.phones("+1 814-555-0123").map { it.text })
        assertEquals(listOf("(814) 555-0123"), HoursTexts.phones("1 (814) 555 0123").map { it.text })
        assertEquals(listOf("(814) 555-0123"), HoursTexts.phones("814.555.0123").map { it.text })
        // Not US-shaped: as the pack has it, dialled with its digits.
        assertEquals(listOf(ContactUi("+44 20 7946 0958", "+44 20 7946 0958", "+44 20 7946 0958")), HoursTexts.phones("+44 20 7946 0958"))
        assertEquals("+1 814-555-0123 ext. 4", HoursTexts.phones("+1 814-555-0123 ext. 4").single().text)
        // audit F44 part 2 (0.1.44): dialled up to the first character that is not part of the number
        assertEquals("+1 814-555-0123", HoursTexts.phones("+1 814-555-0123 ext. 4").single().value)
        assertEquals("+1 814 555 0100", HoursTexts.phone("+1 814 555 0100 ext 45"))
        assertEquals("(814) 555-0100", HoursTexts.phone("(814) 555-0100 #45"))
        assertEquals("814-555-0100", HoursTexts.phone("814-555-0100 x45"))
        assertEquals("+1 814 555 0100", HoursTexts.phone("Tel: +1 814 555 0100"))
        assertNull(HoursTexts.phone("1-800-FLOWERS"))
        assertEquals(ContactUi("911", null, "911"), HoursTexts.phones("911").single())
        assertEquals(emptyList<ContactUi>(), HoursTexts.phones(null))
        assertEquals(1, HoursTexts.phones("814-555-0123; +1 814 555 0123").map { it.text }.distinct().size)
        assertEquals(listOf("example.com/menu"), HoursTexts.websites("https://example.com/menu/").map { it.text })
        assertEquals(listOf("example.com"), HoursTexts.websites("HTTP://example.com").map { it.text })
        assertEquals(emptyList<ContactUi>(), HoursTexts.websites("ftp://example.com; not a site"))
        val long = HoursTexts.websites("https://orders.sheetz.com/findasheetz/store/245/menu/breakfast").single()
        assertEquals(40, long.text.length)
        assertTrue(long.text.startsWith("orders.sheetz.com") && long.text.endsWith("breakfast") && "…" in long.text)
        assertEquals("https://orders.sheetz.com/findasheetz/store/245/menu/breakfast", long.value)
    }

    @Test
    fun clockTexts() {
        assertEquals("12 AM", HoursTexts.clock(0))
        assertEquals("12 PM", HoursTexts.clock(720))
        assertEquals("9:30 PM", HoursTexts.clock(21 * 60 + 30))
        assertEquals("2 AM", HoursTexts.clock(26 * 60))
        assertEquals("12 AM", HoursTexts.clock(1440))
        assertNull(HoursTexts.phone("call us"))
        assertNull(HoursTexts.website("javascript:alert(1)"))
        assertEquals("http://example.com", HoursTexts.website("http://example.com;https://example.org"))
    }
}
