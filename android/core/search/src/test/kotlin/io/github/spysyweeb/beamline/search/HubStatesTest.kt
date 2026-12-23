package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.search.address.AddressIndex
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * Which states [SearchHub] opens and how long it keeps them: only those a call needs, chosen by their boxes
 * ([PackInfo.bounds]), each closed again [SearchHub.IDLE_CLOSE_MS] after its last use; what is found stays what it is with
 * every state open. Made-up states ([MiniPack]) in a row from west to east, each with the same town, road and diner in its box:
 * "us-home"; "us-next", whose box begins 42 km east of the middle of home's; "us-far", 830 km east.
 */
class HubStatesTest {
    @TempDir
    lateinit var dir: File

    private val home = GeoPoint(MiniPack.LAT, MiniPack.LON)
    private val far = GeoPoint(MiniPack.LAT, MiniPack.LON + 10.0)

    /** The states opened, in order; and the last handle of each. */
    private val opened = ArrayList<String>()
    private val handles = HashMap<String, SearchService>()

    private var now = 0L
    /** The hub's waiting checks: when each is due, and what it runs. */
    private val waiting = ArrayList<Pair<Long, () -> Unit>>()

    private fun hub(open: (PackInfo) -> SearchService = { SearchService.open(it.searchFile!!, null) }) = SearchHub(
        expectedFingerprint = null, warmUp = false, clock = { now }, later = { ms, run -> waiting += now + ms to run },
        opener = { p ->
            opened += p.packId
            open(p).also { handles[p.packId] = it }
        },
    )

    /** Lets the time pass until [to], running the checks that come due on the way. */
    private fun passTo(to: Long) {
        while (true) {
            val next = waiting.filter { it.first <= to }.minByOrNull { it.first } ?: break
            waiting.remove(next)
            now = next.first
            next.second()
        }
        now = to
    }

    private fun box(east: Double) = MiniPack.BOUNDS.let { Bounds(it.west + east, it.south, it.east + east, it.north) }

    private fun state(id: String, east: Double, vararg extra: String): PackInfo {
        val b = box(east)
        val folder = File(dir, id).also { it.mkdirs() }
        val f = MiniPack.search(folder, "search.sqlite", "${b.south},${b.north},${b.west},${b.east}", *extra, lines = true, east = east)
        return MiniPack.pack(id, f, b)
    }

    /** A state whose search file is no database. */
    private fun damaged(id: String, east: Double) =
        MiniPack.pack(id, File(dir, "$id.sqlite").also { it.writeText("damaged ".repeat(1000)) }, box(east))

    private fun poi(id: Long, name: String, east: Double) = arrayOf(
        "INSERT INTO entry VALUES ($id, 3, '$name', '${name.lowercase()}', NULL, 'restaurant', ${MiniPack.LAT}, ${MiniPack.LON + east}, 0.3, 1, NULL, NULL, 'Exampleton')",
        "INSERT INTO poi(entry_id, osm) VALUES ($id, 'n$id')",
        "INSERT INTO entry_rtree VALUES ($id, ${MiniPack.LAT}, ${MiniPack.LAT}, ${MiniPack.LON + east}, ${MiniPack.LON + east})",
        "INSERT INTO entry_fts(rowid, names) VALUES ($id, '${name.lowercase()}')",
    )

    private fun homeNextFar() = MiniPack.set(1, state("us-far", 10.0, *poi(301, "Quokka Museum", 10.0)), state("us-home", 0.0), state("us-next", 0.6))

    // ---------------------------------------------------------------- which states are opened
    @Test
    fun aSearchOpensTheStateAtThePositionAndTheNeighbourItsBoxNames() {
        val set = homeNextFar()
        hub().use { hub ->
            // what the search screen asks when it opens, then for a typed text
            hub.prepare(set, home)
            assertTrue(hub.hasSearchData(set, home))
            assertEquals(listOf("us-home", "us-next"), opened)
            val r = hub.search(set, "example", home)
            assertEquals(listOf("us-home", "us-next"), r.packsAsked)
            assertEquals(setOf("us-home", "us-next"), r.results.map { it.packId }.toSet())
            assertEquals(listOf("us-home", "us-next"), opened)
            // the search moves to a state with no neighbour: only that one is opened now
            assertEquals(listOf("us-far"), hub.search(set, "example", far).packsAsked)
            assertEquals(listOf("us-home", "us-next", "us-far"), opened)
        }
        // the first question of a hub with nothing open opens no other state either
        opened.clear()
        hub().use { hub ->
            assertTrue(hub.hasSearchData(set, home))
            assertEquals(listOf("us-home", "us-next"), opened)
        }
    }

    @Test
    fun aDamagedStateFarAwayIsNotOpenedByANearSearch() {
        val near = state("us-home", 0.0)
        val alone = hub().use { it.search(MiniPack.set(1, near), "example diner", home) }
        opened.clear()
        hub().use { hub ->
            val set = MiniPack.set(1, damaged("us-bad", 10.0), near)
            hub.prepare(set, home)
            val r = hub.search(set, "example diner", home)
            assertEquals(alone.results, r.results)
            assertEquals(listOf("us-home"), opened)   // no time is spent on the damaged file
            assertEquals(emptyMap<String, String>(), hub.problems)
            // a search near it says that the maps there cannot be used by asking the nearest one that can, as before
            assertEquals(listOf("us-home"), hub.search(set, "example diner", far).packsAsked)
            assertEquals(mapOf("us-bad" to SearchHub.CANNOT_OPEN), hub.problems)
        }
    }

    @Test
    fun aLookupAtAPointOpensOnlyTheStateThere() {
        val set = homeNextFar()
        val diner = GeoPoint(MiniPack.LAT + 0.001, MiniPack.LON)
        val lookups = mapOf<String, (SearchHub) -> Any?>(
            "placeNear" to { it.placeNear(set, diner, 25.0) },
            "streetAt" to { it.streetAt(set, home) },
            "detailsAt" to { it.detailsAt(set, "Example Diner", diner) },
            "poisNear" to { it.poisNear(set, diner, 100.0).ifEmpty { null } },
        )
        for ((name, lookup) in lookups) {
            opened.clear()
            hub().use { assertNotNull(lookup(it), name) }
            assertEquals(listOf("us-home"), opened, name)
        }
        opened.clear()
        hub().use { it.doorAt(set, "Example Diner", diner) }   // these states have no doors: only what is opened counts
        assertEquals(listOf("us-home"), opened)
    }

    /** Boxes overlap at a state line: a point in two of them is looked up in the second state when the first has nothing there. */
    @Test
    fun aLookupWhereTwoBoxesOverlapAsksBothStates() {
        val diner = GeoPoint(MiniPack.LAT + 0.001, MiniPack.LON)
        // its town, road and diner are 50 km east; of its two cafes at the point one is nearer than the other state's diner, one farther
        val first = state("us-first", 0.6, *poi(301, "Near Cafe", 0.0002), *poi(302, "Far Cafe", 0.003)).copy(bounds = MiniPack.BOUNDS)
        val second = state("us-second", 0.0, "CREATE TABLE poi_door(entry_id INTEGER PRIMARY KEY, lat REAL, lon REAL)",
            "INSERT INTO poi_door VALUES (201, ${diner.lat + 0.0001}, ${diner.lon})")
        val set = MiniPack.set(1, second, first)
        val lookups = mapOf<String, Pair<Any?, (SearchHub) -> Any?>>(
            "placeNear" to ("Exampleton" to { it.placeNear(set, home, 25.0) }),
            "streetAt" to ("Example Road" to { it.streetAt(set, home)?.name }),
            "detailsAt" to ("us-second:201" to { it.detailsAt(set, "Example Diner", diner)?.first }),
            "doorAt" to (GeoPoint(diner.lat + 0.0001, diner.lon) to { it.doorAt(set, "Example Diner", diner) }),
            "poisNear" to (listOf("Near Cafe", "Example Diner", "Far Cafe") to { hub -> hub.poisNear(set, home, 300.0).map { it.name } }),
        )
        for ((name, lookup) in lookups) {
            opened.clear()
            hub().use { assertEquals(lookup.first, lookup.second(it), name) }
            assertEquals(listOf("us-first", "us-second"), opened, name)
        }
    }

    @Test
    fun theLightsAreReadFromTheStatesNearTheRouteOnly() {
        fun cell(lat: Double, lon: Double) = (Math.floor(lat * 100).toLong() + 9000) * 40000 + Math.floor(lon * 100).toLong() + 18000
        fun lights(vararg lons: Double) = arrayOf("CREATE TABLE signal(cell INTEGER, lat REAL, lon REAL)") +
            lons.map { "INSERT INTO signal VALUES (${cell(MiniPack.LAT, it)}, ${MiniPack.LAT}, $it)" }
        val lon = MiniPack.LON
        // the neighbour's file has a light 2 km before its box begins (a road over the state line)
        val set = MiniPack.set(1, state("us-far", 10.0, *lights(lon + 10.0)), state("us-home", 0.0, *lights(lon)),
            state("us-next", 0.6, *lights(lon + 0.475)))
        hub().use { hub ->
            val route = listOf(lon, lon + 0.1, lon + 0.475).map { cell(MiniPack.LAT, it) }
            assertEquals(setOf(lon, lon + 0.475), hub.signalsIn(set, route).map { it.lon }.toSet())
            assertEquals(setOf("us-home", "us-next"), opened.toSet())
            assertEquals(emptyList<GeoPoint>(), hub.signalsIn(set, emptyList()))
        }
    }

    /** A state installed without its search file is passed over; the others answer. */
    @Test
    fun aStateWithoutASearchFileIsSkipped() {
        val without = state("us-home", 0.0).copy(searchFile = null, searchProblem = "damaged")
        hub().use { hub ->
            val set = MiniPack.set(1, without, state("us-next", 0.6))
            hub.prepare(set, home)
            assertTrue(hub.hasSearchData(set, home))
            assertEquals(listOf("us-next"), hub.search(set, "example", home).packsAsked)
            assertEquals(null, hub.placeNear(set, home, 25.0))
            assertEquals(listOf("us-next"), opened)
            assertFalse(hub.hasSearchData(MiniPack.set(2, without), home))
            assertEquals(emptyMap<String, String>(), hub.problems)
        }
    }

    // ---------------------------------------------------------------- what is found
    /** With no position there is no box to choose by: every state is asked, and a place of the farthest one is found. */
    @Test
    fun aSearchWithoutAPositionAsksEveryState() {
        hub().use { hub ->
            val r = hub.search(homeNextFar(), "quokka museum", null)
            assertEquals(listOf("us-far", "us-home", "us-next"), r.packsAsked)
            assertEquals("us-far" to "Quokka Museum", r.results[0].let { it.packId to it.result.title })
        }
    }

    /**
     * The states asked and the rows are those of the rule on every state opened beforehand (rule S3 on the states that can be
     * used, then the merge): at each state, between them, past them, near a damaged one, with no position; for words that
     * name another state or a place only another state has.
     */
    @Test
    fun theAnswersAreThoseOfEveryStateOpen() {
        val rules = SearchAppRules.bundled()
        val good = homeNextFar().packs
        val set = MiniPack.set(1, *good.toTypedArray(), damaged("us-bad", 5.0), state("us-none", 5.2).copy(searchFile = null))
        val all = good.associate { it.packId to SearchService.open(it.searchFile!!, null) }
        try {
            val places = listOf(null, home, far) + listOf(-4.0, 0.3, 0.62, 5.0, 9.5, 60.0).map { GeoPoint(MiniPack.LAT, MiniPack.LON + it) }
            val texts = listOf("example", "example diner", "quokka museum", "quokka museum ohio", "example road, exampleton, ohio", "diner in exampleton")
            for (near in places) for (q in texts) {
                val asked = MultiPackSearch.packsToAsk(good, near, rules.packMarginKm)
                val answers = asked.map { it to all.getValue(it.packId).search(q, near?.lat, near?.lon, 10) }
                val rows = MultiPackSearch.merge(answers, rules.dedupeM, 10).first
                hub().use { hub ->
                    val r = hub.search(set, q, near)
                    assertEquals(asked.map { it.packId }, r.packsAsked, "$q near $near")
                    assertEquals(rows, r.results, "$q near $near")
                }
            }
        } finally {
            all.values.forEach { it.close() }
        }
    }

    // ---------------------------------------------------------------- how long a state stays open
    @Test
    fun aStateNotUsedForAWhileIsClosedAndAnswersTheSameWhenItIsOpenedAgain() {
        val set = homeNextFar()
        hub().use { hub ->
            val first = hub.search(set, "example", home)
            val old = HashMap(handles)
            passTo(60_000)
            hub.search(set, "example", far)
            passTo(SearchHub.IDLE_CLOSE_MS - 1)
            handles.getValue("us-home").search("example")                                        // still open
            passTo(SearchHub.IDLE_CLOSE_MS)
            for (id in listOf("us-home", "us-next")) assertThrows<IllegalStateException>(id) { old.getValue(id).search("example") }
            handles.getValue("us-far").search("example")                                         // used a minute later
            passTo(60_000 + SearchHub.IDLE_CLOSE_MS)
            assertThrows<IllegalStateException> { handles.getValue("us-far").search("example") }
            assertEquals(emptyList<Any>(), waiting.toList(), "nothing is open: nothing waits")
            assertEquals(emptyMap<String, String>(), hub.problems)
            // the next search opens what it needs again
            opened.clear()
            val again = hub.search(set, "example", home)
            assertEquals(first.results, again.results)
            assertEquals(first.packsAsked, again.packsAsked)
            assertEquals(listOf("us-home", "us-next"), opened)
            assertEquals(1, waiting.size)
        }
    }

    @Test
    fun aStateInUseStaysOpen() {
        val set = homeNextFar()
        hub().use { hub ->
            for (minute in 0L..10L) {
                passTo(minute * 60_000)
                hub.search(set, "example", home)
            }
            assertEquals(listOf("us-home", "us-next"), opened)
            assertEquals(1, waiting.size, "one check waits, however many calls came")
            // let go of by hand meanwhile: the check finds nothing to close
            hub.release()
            passTo(3_600_000)
            assertEquals(0, waiting.size)
        }
    }

    /** A state that was open before and cannot be opened again for a moment has search data: the search fails, it does not find "none". */
    @Test
    fun aStateThatCannotBeOpenedAgainForAMomentStillHasSearchData() {
        var busy = false
        val set = MiniPack.set(1, state("us-home", 0.0))
        hub { p ->
            if (busy) throw java.io.IOException("busy")
            SearchService.open(p.searchFile!!, null)
        }.use { hub ->
            assertTrue(hub.search(set, "example", home).results.isNotEmpty())
            passTo(SearchHub.IDLE_CLOSE_MS)
            busy = true
            assertTrue(hub.hasSearchData(set, home))
            assertThrows<IllegalStateException> { hub.search(set, "example", home) }
            busy = false
            passTo(now + SearchHub.OPEN_RETRY_MS)
            assertTrue(hub.search(set, "example", home).results.isNotEmpty())
        }
    }

    @Test
    fun aStateWhoseSearchFailedAndThatCannotBeOpenedAgainIsLeftOutFromTheRetryOn() = leftOutFromTheRetryOn { it.engine.close() }

    @Test
    fun aClosedStateThatCannotBeOpenedAgainIsLeftOutFromTheRetryOn() = leftOutFromTheRetryOn { passTo(now + SearchHub.IDLE_CLOSE_MS) }

    /**
     * A state whose file goes bad while the app runs ([goesBad] gets its open handle) fails the searches around it until its
     * first retry only. When it cannot be opened then either, it is left out like a state that never could be: another state
     * is asked, and alone it has no search data, so the screen offers the states screen and not one more try. It is still
     * tried again, and answers once it can be opened.
     */
    private fun leftOutFromTheRetryOn(goesBad: (SearchService) -> Unit) {
        val bad = state("us-home", 0.0)
        for (set in listOf(MiniPack.set(1, bad, state("us-far", 10.0)), MiniPack.set(1, bad))) {
            var gone = false
            hub { p ->
                if (gone && p.packId == "us-home") throw java.io.IOException("gone")
                SearchService.open(p.searchFile!!, null)
            }.use { hub ->
                assertEquals(listOf("us-home"), hub.search(set, "example", home).packsAsked)
                gone = true
                goesBad(handles.getValue("us-home"))
                assertThrows<IllegalStateException> { hub.search(set, "example", home) }
                assertTrue(hub.hasSearchData(set, home))
                val rest = set.packs.map { it.packId } - "us-home"
                repeat(2) {
                    passTo(now + SearchHub.OPEN_RETRY_MS)
                    assertEquals(rest.isNotEmpty(), hub.hasSearchData(set, home))
                    assertEquals(rest, hub.search(set, "example", home).packsAsked)
                    assertEquals(mapOf("us-home" to SearchHub.CANNOT_OPEN), hub.problems)
                }
                gone = false
                passTo(now + SearchHub.OPEN_RETRY_MS)
                assertEquals(listOf("us-home"), hub.search(set, "example", home).packsAsked)
            }
        }
    }

    // ---------------------------------------------------------------- the rule files
    @Test
    fun theRuleFilesAreParsedOnceForAllStates() {
        fun open(id: String, east: Double): SearchService {
            val d = File(dir, id).also { it.mkdirs() }
            return SearchService(SearchEngine(MiniPack.search(d, east = east).path), AddressIndex(MiniPack.addresses(d, east = east).path))
        }
        open("us-a", 0.0).use { a ->
            open("us-b", 1.0).use { b ->
                assertSame(a.engine.rk, b.engine.rk, "ranking.json")
                assertSame(a.engine.norm.tb, b.engine.norm.tb, "abbreviations.json")
                assertSame(a.addresses!!.normalizer.t, b.addresses!!.normalizer.t, "us_street_norm.json")
                assertSame(a.addresses!!.cfg, b.addresses!!.cfg, "lookup_config.json")
            }
        }
    }
}
