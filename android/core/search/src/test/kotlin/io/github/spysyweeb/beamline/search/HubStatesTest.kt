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

    // ---------------------------------------------------------------- the state named after a town
    private fun named(code: String, name: String) =
        arrayOf("UPDATE meta SET value = '$code' WHERE key = 'state'", "INSERT INTO meta VALUES ('state_name', '$name')")

    /** Two states side by side with a town of the same name each: the one named after it answers, also when the other is asked first. */
    @Test
    fun theStateNamedAfterATownAnswers() {
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey")), state("us-oh", 0.3, *named("OH", "Ohio")))
        val ohio = MiniPack.LON + 0.3
        hub().use { hub ->
            for (text in listOf("diner exampleton ohio", "Diner, Exampleton, OH 16998-1234, USA", "exampleton ohio", "example road exampleton oh")) {
                val r = hub.search(set, text, home)
                assertEquals(listOf("us-aa", "us-oh"), r.packsAsked, text)
                assertEquals(setOf("us-oh"), r.results.map { it.packId }.toSet(), text)
                assertTrue(r.ownState, text)
            }
            assertEquals(ohio, hub.search(set, "diner exampleton ohio", home).namedPlace!!.lon, 1e-9)
            assertEquals(setOf("us-aa"), hub.search(set, "diner exampleton new jersey", home).results.map { it.packId }.toSet())
            // no state named: both, as before
            assertEquals(setOf("us-aa", "us-oh"), hub.search(set, "diner exampleton", home).results.map { it.packId }.toSet())
        }
    }

    /** A place and the state, no town: the state that is named answers when it has the place, though the neighbour has one too. */
    @Test
    fun theStateNamedAfterAPlaceAnswers() {
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka Museum", 0.0)),
            state("us-oh", 0.3, *named("OH", "Ohio"), *poi(302, "Quokka Museum", 0.3), *poi(303, "Wombat Hall", 0.3)))
        hub().use { hub ->
            for (text in listOf("quokka museum ohio", "Quokka Museum, OH, USA", "quokka museum in ohio")) {
                val r = hub.search(set, text, home)
                assertEquals(listOf("us-aa", "us-oh"), r.packsAsked, text)
                assertEquals(listOf("us-oh" to 302L), r.results.map { it.packId to it.result.id }, text)
                assertTrue(r.ownState, text)
            }
            assertEquals(listOf("us-aa" to 301L), hub.search(set, "quokka museum nj", home).results.map { it.packId to it.result.id })
            // no state named: both, as before; a state that does not have it: the neighbour's is still found
            assertEquals(setOf("us-aa", "us-oh"), hub.search(set, "quokka museum", home).results.map { it.packId }.toSet())
            assertTrue(hub.search(set, "wombat hall new jersey", home).results.any { it.result.id == 303L })
        }
    }

    /** Pennsylvania's word is taken off in every state's file; named, Pennsylvania answers alone like any other state. */
    @Test
    fun pennsylvaniaNamedAfterAPlaceAnswers() {
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("OH", "Ohio"), *poi(301, "Quokka Museum", 0.0), *poi(303, "Wombat PA", 0.0)),
            state("us-pa", 0.3, *poi(302, "Quokka Museum", 0.3), *poi(304, "Wombat Hall", 0.3)))
        hub().use { hub ->
            for (text in listOf("quokka museum pa", "Quokka Museum, PA, USA", "quokka museum in pa"))
                assertEquals(listOf("us-pa" to 302L), hub.search(set, text, home).results.map { it.packId to it.result.id }, text)
            assertEquals(setOf(303L, 304L), hub.search(set, "wombat pa", home).results.map { it.result.id }.toSet(), "a name in the other state")
        }
    }

    /** "Quokka MD" is a name in one state; the letters are also another's: both answer, the name first. */
    @Test
    fun aNameThatEndsInTheLettersOfAnotherStateIsFound() {
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka MD", 0.0)),
            state("us-md", 0.3, *named("MD", "Maryland"), *poi(302, "Quokka Museum", 0.3)))
        hub().use { hub ->
            for (text in listOf("quokka md", "Quokka MD, USA", "quokka md u.s.a.", "quokka md united states", "quokka md near me")) {
                val r = hub.search(set, text, home)
                assertEquals(listOf("us-aa" to 301L, "us-md" to 302L), r.results.map { it.packId to it.result.id }, text)
                assertFalse(r.ownState, text)
            }
        }
    }

    /** The same name typed on a trip: the last point along the route is too far from the state that has it and asks the other one alone. */
    @Test
    fun aNameThatEndsInTheLettersOfAnotherStateIsFoundAlongARoute() {
        val md = state("us-md", 0.3, *named("MD", "Maryland"), *poi(302, "Quokka Museum", 0.3))
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka MD", 0.0)),
            md.copy(bounds = md.bounds.copy(east = md.bounds.east + 1.0)))
        val east = (0..80).map { GeoPoint(MiniPack.LAT, MiniPack.LON + it * 0.01) }
        hub().use { hub ->
            val asked = ArrayList<List<String>>()
            fun along(text: String) = AlongRoute.search(east, SearchAppRules.bundled(), 10) { at -> hub.search(set, text, at).also { asked += it.packsAsked } }.response
            val r = along("quokka md")
            assertEquals(listOf("us-md"), asked.last())
            assertEquals(setOf("us-aa" to 301L, "us-md" to 302L), r.results.map { it.packId to it.result.id }.toSet())
            assertFalse(r.ownState)
            // a place and the state: the state named answers alone, also along a route
            assertEquals(listOf("us-md" to 302L), along("quokka museum md").results.map { it.packId to it.result.id })
        }
    }

    /** The named town has no such place: the neighbour's nearer one is found, by its own words and around the town. */
    @Test
    fun aNearerPlaceOfTheNeighbourShowsWhenTheNamedTownHasNone() {
        val quokka = "INSERT INTO vocab VALUES (5, 'quokka', 1), (6, 'museum', 1)"
        val ohioTown = arrayOf(
            "UPDATE entry SET name = 'Lineville', name_key = 'lineville' WHERE id = 1",
            "INSERT INTO entry_fts(rowid, names) VALUES (5001, 'lineville')", "INSERT INTO vocab VALUES (7, 'lineville', 1)")
        // Ohio's museum is 30 km east of its town and in no municipality; the neighbour has one 8 km west of that town
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka Museum", 0.2), quokka),
            state("us-oh", 0.3, *named("OH", "Ohio"), *ohioTown, *poi(302, "Quokka Museum", 0.66), "UPDATE entry SET muni_id = NULL WHERE id = 302", quokka))
        hub().use { hub ->
            val r = hub.search(set, "quokka museum lineville ohio", home)
            assertEquals("Lineville", r.namedPlace?.name)
            assertTrue(r.results.any { it.packId == "us-aa" && it.result.id == 301L }, "the nearer one across the line")
            assertTrue(r.results.any { it.packId == "us-oh" && it.result.id == 302L })
            assertTrue(ListRule.noneIn(r))
            val near = r.results.single { it.result.id == 301L }.result
            assertEquals(Geo.haversineKm(home.lat, home.lon, near.lat, near.lon), near.distanceKm!!, 0.01, "the distance is still from the position")
        }
        // a brand Ohio does not know: its pack answers with the town itself, which is not what was asked for
        val brand = arrayOf("INSERT INTO brand VALUES (1, NULL, 'Quokka Museum', 50)", "INSERT INTO brand_alias VALUES ('quokka museum', 1, 50)",
            "UPDATE entry SET brand_id = 1 WHERE id = 301")
        val without = MiniPack.set(2, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka Museum", 0.2), quokka, *brand),
            state("us-ohio", 0.3, *named("OH", "Ohio")))
        hub().use { hub ->
            val r = hub.search(without, "quokka museum exampleton ohio", home)
            assertEquals(MiniPack.LON + 0.3, r.namedPlace!!.lon, 1e-9)
            assertEquals(listOf("us-aa" to 301L), r.results.map { it.packId to it.result.id })
            assertTrue(ListRule.noneIn(r))
        }
    }

    /** The neighbour does not know the brand and guesses a name one letter off: the nearest branch leads the list, not the guess. */
    @Test
    fun aGuessedSpellingOfTheNeighbourDoesNotComeBeforeTheNearestBranch() {
        val brand = arrayOf(*poi(301, "Quokka", 0.1), "UPDATE entry SET brand_id = 1, muni_id = NULL WHERE id = 301",
            "INSERT INTO brand VALUES (1, NULL, 'Quokka', 50)", "INSERT INTO brand_alias VALUES ('quokka', 1, 50)", "INSERT INTO vocab VALUES (5, 'quokka', 1)")
        val guess = arrayOf(*poi(302, "Quokko", 0.12), "INSERT INTO vocab VALUES (5, 'quokko', 1)",
            *SearchNormalizer.deletes1("quokko").map { "INSERT INTO spell_del VALUES (${SearchNormalizer.fnv1a32(it)}, 5)" }.toTypedArray())
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *brand), state("us-bb", 0.3, *named("NY", "New York"), *guess))
        hub().use { hub ->
            assertEquals("fuzzy", hub.search(MiniPack.set(2, set.packs[1]), "quokka", home).results.first { it.result.id == 302L }.result.tier, "the neighbour alone guesses")
            val r = ListRule.shaped(hub.search(set, "quokka exampleton new jersey", home), SearchAppRules.bundled())
            assertEquals(listOf("us-aa", "us-bb"), r.packsAsked)
            assertEquals(listOf("us-aa" to 301L), r.results.map { it.packId to it.result.id })
            assertTrue(ListRule.noneIn(r))
        }
    }

    /** A misspelled brand: the state named knows its branch only by name, the neighbour has the brand. The nearest branch is still listed. */
    @Test
    fun aBranchKnownOnlyByItsNameIsNotLostWhenTheBrandIsMisspelled() {
        val word = arrayOf("INSERT INTO vocab VALUES (5, 'quokka', 1)",
            *SearchNormalizer.deletes1("quokka").map { "INSERT INTO spell_del VALUES (${SearchNormalizer.fnv1a32(it)}, 5)" }.toTypedArray())
        val brand = arrayOf("INSERT INTO brand VALUES (1, NULL, 'Quokka', 50)", "INSERT INTO brand_alias VALUES ('quokka', 1, 50)",
            "UPDATE entry SET brand_id = 1 WHERE id = 301")
        val set = MiniPack.set(1, state("us-aa", 0.0, *named("NJ", "New Jersey"), *poi(301, "Quokka", 0.1), *word, *brand),
            state("us-bb", 0.3, *named("NY", "New York"), *poi(302, "Quokka", 0.18), "UPDATE entry SET muni_id = NULL WHERE id = 302", *word))
        hub().use { hub ->
            assertEquals("fuzzy", hub.search(MiniPack.set(2, set.packs[1]), "quoka", home).results.first { it.result.id == 302L }.result.tier, "the state named alone guesses")
            val r = ListRule.shaped(hub.search(set, "quoka exampleton new york", home), SearchAppRules.bundled())
            assertEquals(listOf("us-bb" to 302L, "us-aa" to 301L), r.results.map { it.packId to it.result.id })
            assertTrue(ListRule.noneIn(r))
        }
        // no town typed: the state named has the place, so it answers alone, as when the brand is typed right
        val pa = MiniPack.set(3, set.packs[0], state("us-pa", 0.3, *poi(304, "Quokka", 0.3), *word))
        hub().use { hub ->
            for (text in listOf("quokka pa", "quoka pa", "quoka pennsylvania"))
                assertEquals(listOf("us-pa" to 304L), hub.search(pa, text, home).results.map { it.packId to it.result.id }, text)
        }
    }

    /** Before a ZIP that is not Indiana's, "in" is the word and not the state: the place is the ZIP of the state that has it. */
    @Test
    fun inBeforeTheZipOfAnotherStateIsNotIndiana() {
        val otherZip = "UPDATE entry SET name = '46999', name_key = '46999' WHERE id = 2"
        val set = MiniPack.set(1, state("us-in", 0.0, *named("IN", "Indiana"), otherZip),
            state("us-oh", 0.3, *named("OH", "Ohio"), "INSERT INTO context VALUES (201, 2, 1, 1.0)"))
        hub().use { hub ->
            val r = hub.search(set, "diner in 16998", home)
            assertEquals(listOf("us-in", "us-oh"), r.packsAsked)
            assertEquals("16998", r.namedPlace?.name)
            assertEquals(MiniPack.LON + 0.3, r.namedPlace!!.lon, 1e-9)
            assertEquals(listOf<Boolean?>(true), r.results.filter { it.packId == "us-oh" && it.result.title == "Example Diner" }.map { it.result.inPlace })
        }
    }

    /** "west virginia" and a ZIP: Virginia is not the state named, also when it is asked first and has a part of that ZIP. */
    @Test
    fun westVirginiaBeforeAZipIsNotVirginia() {
        val otherTown = "UPDATE entry SET name = 'Sampleville', name_key = 'sampleville' WHERE id = 1"
        val set = MiniPack.set(1, state("us-va", 0.0, *named("VA", "Virginia"), otherTown), state("us-wv", 0.3, *named("WV", "West Virginia")))
        hub().use { hub ->
            for (text in listOf("diner exampleton west virginia 16998", "diner exampleton w va 16998")) {
                val r = hub.search(set, text, home)
                assertEquals(listOf("us-va", "us-wv"), r.packsAsked, text)
                assertEquals(MiniPack.LON + 0.3, r.namedPlace!!.lon, 1e-9, text)
                assertEquals(setOf("us-wv"), r.results.map { it.packId }.toSet(), text)
                assertTrue(r.results.any { it.result.title == "Example Diner" && it.result.inPlace == true }, text)
            }
        }
    }

    /** A house number in the state named: the address step's rows, that state's alone. */
    @Test
    fun aHouseInTheStateNamedLeads() {
        fun open(p: PackInfo): SearchService {
            val east = p.bounds.west - MiniPack.BOUNDS.west
            val f = MiniPack.addresses(File(dir, p.packId), east = east)
            if (p.packId == "us-oh") MiniPack.exec(f, "UPDATE meta SET value = 'OH' WHERE key = 'state'")
            return SearchService(SearchEngine(p.searchFile!!), AddressIndex(f.path))
        }
        val set = MiniPack.set(1, state("us-aa", 0.0), state("us-oh", 0.3, *named("OH", "Ohio")))
        hub(::open).use { hub ->
            val r = hub.search(set, "120 example road, exampleton, ohio", home)
            assertEquals(1, r.results[0].result.lead)
            assertEquals("120", r.results[0].result.address?.houseNumber)
            assertEquals(setOf("us-oh"), r.results.map { it.packId }.toSet())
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
