package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.routing.planner.RoutingProblem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Audit F89: a planning failure in the driver's words, with the stops' names (Problems). */
class ProblemsTest {
    /** The phone at Perry Square, Erie (the emulators' start), and a stop in Cleveland, Ohio. */
    private val here = StopLabel(GeoPoint(42.1292, -80.0851), null)
    private val market = StopLabel(GeoPoint(41.4847, -81.7030), "West Side Market")
    private val labels = listOf(here, market)

    private val unnamed = "A stop is outside the installed maps. Install the map of the state it is in."

    /** An installed state with Pennsylvania's box, its routing tiles only around Erie (Perry Square's tile). */
    private val packs = listOf(pack(Bounds(-80.6, 39.7, -74.6, 42.6)))
    private val tiles = setOf(RoutingSet.level2TileId(GeoPoint(42.10, -80.05)))

    private fun pack(bounds: Bounds) = PackInfo(
        packId = "us-pa", name = "Pennsylvania", state = "PA", osmSnapshot = "2026-11-30", bounds = bounds, attribution = "OpenStreetMap",
        folder = "/packs/us-pa", mapFile = "/packs/us-pa/map.pmtiles", mapMinZoom = 0, mapMaxZoom = 14, searchFile = null, addressesFile = null,
        addressesSkipped = false, searchProblem = null, searchRankingSha256 = null, inRoutingSet = true, verified = true, bytesOnDisk = 0L,
    )

    private fun of(p: RoutingProblem, stops: List<StopLabel> = labels, retry: RetryWhen = RetryWhen.ENGINE_ONLY): TripProblem =
        Problems.of(p, stops, packs, tiles, retry)

    @Test
    fun theSentenceNamesTheStopNotItsNumber() {
        fun outside(vararg i: Int, stops: List<StopLabel> = labels) = of(RoutingProblem.OutsideInstalledMaps(i.toList(), 171), stops)
        val one = outside(1)
        assertEquals(ProblemKind.OUTSIDE_INSTALLED_MAPS, one.kind)
        assertEquals("West Side Market is outside the installed maps. Install the map of the state it is in.", one.text)
        assertEquals("You are outside the installed maps. Install the map of the state you are in.", outside(0).text)
        assertEquals("Your position and West Side Market are outside the installed maps. Install the maps of the states they are in.",
            outside(0, 1).text)
        val three = labels + StopLabel(GeoPoint(41.4822, -82.6835), "Cedar Point")
        assertEquals("Your position, West Side Market and Cedar Point are outside the installed maps. Install the maps of the states they are in.",
            outside(0, 1, 2, stops = three).text)
        // not known which (no tiles to compare with), or a caller that cannot name its stops: as before
        assertEquals(unnamed, outside().text)
        assertEquals(unnamed, outside(1, stops = emptyList()).text)
        assertEquals(ProblemKind.OUTSIDE_INSTALLED_MAPS, outside(1, stops = emptyList()).kind)
        // the planner's own sentences carry no place, and stay word for word
        assertEquals("No road connects these stops.", of(RoutingProblem.NoRoute(170)).text)
        assertEquals("No road was found near one of the stops. Move the stop closer to a road.", of(RoutingProblem.NoRoadNearStop(171)).text)
        assertEquals("This trip is too long to plan in one go. Add a stop in between.", of(RoutingProblem.TooLong(154)).text)
        assertEquals("Too many stops for one trip.", of(RoutingProblem.TooManyStops(null, 150)).text)
        assertEquals("The route could not be planned.", of(RoutingProblem.EngineFailure("x", 500)).text)
    }

    /** Audit F89 part 4: Retry only where asking again can give another answer. */
    @Test
    fun retryOnlyWhereItCanHelp() {
        val sameAnswerAgain = listOf(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), RoutingProblem.NoRoute(170), RoutingProblem.NoRoadNearStop(171),
            RoutingProblem.TooLong(154), RoutingProblem.TooManyStops(null, 150), RoutingProblem.NeedTwoStops)
        val engine = RoutingProblem.EngineFailure("x", 500)
        for (p in sameAnswerAgain) assertFalse(of(p, retry = RetryWhen.ENGINE_ONLY).canRetry, "$p")
        assertTrue(of(engine, retry = RetryWhen.ENGINE_ONLY).canRetry)
        for (p in sameAnswerAgain + engine) {
            assertTrue(of(p, retry = RetryWhen.ALWAYS).canRetry, "$p")
            assertFalse(of(p, retry = RetryWhen.NEVER).canRetry, "$p")
        }
    }

    /**
     * Audit F89 part 6: a point with no tile of its own, inside an installed state's box and beside an installed tile (a lake, empty
     * land, or the first tiles across a state line: a box cannot tell them apart) is "no road near", not "install another state".
     */
    @Test
    fun aRoadlessTileOfAnInstalledStateIsNotCalledAnotherState() {
        val lake = GeoPoint(42.30, -80.05)   // Lake Erie north of Presque Isle: the tile north of the installed one
        assertTrue(Problems.roadlessTile(lake, packs, tiles))
        val pin = listOf(here, StopLabel(lake, "Dropped pin"))
        val near = of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), pin)
        assertEquals(ProblemKind.NO_ROAD_NEAR_STOP, near.kind)
        assertEquals("No road on the installed maps is near Dropped pin. If it is in another state, install that state's map.", near.text)
        assertEquals("No road on the installed maps is near you. If you are in another state, install that state's map.",
            of(RoutingProblem.OutsideInstalledMaps(listOf(0), 171), listOf(StopLabel(lake, null), StopLabel(GeoPoint(42.10, -80.05), "Erie"))).text)
        val unconnected = of(RoutingProblem.OutsideInstalledMaps(listOf(1), 170), pin)
        assertEquals(ProblemKind.NO_ROUTE, unconnected.kind)
        assertEquals("No road connects these stops.", unconnected.text)
        // outside every box: another state
        assertFalse(Problems.roadlessTile(market.point, packs, tiles))
        val ohio = of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171))
        assertEquals(ProblemKind.OUTSIDE_INSTALLED_MAPS, ohio.kind)
        assertEquals("West Side Market is outside the installed maps. Install the map of the state it is in.", ohio.text)
        // inside the box with no installed tile around it: outside too
        val middle = StopLabel(GeoPoint(40.5, -77.0), "State College stop")
        assertFalse(Problems.roadlessTile(middle.point, packs, tiles))
        assertEquals(ProblemKind.OUTSIDE_INSTALLED_MAPS, of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), listOf(here, middle)).kind)
        // a point on an installed tile has its tile
        assertFalse(Problems.roadlessTile(here.point, packs, tiles))
        // some roadless, some outside: the sentence names only those outside
        val mixed = of(RoutingProblem.OutsideInstalledMaps(listOf(1, 2), 171), pin + market)
        assertEquals(ProblemKind.OUTSIDE_INSTALLED_MAPS, mixed.kind)
        assertEquals("West Side Market is outside the installed maps. Install the map of the state it is in.", mixed.text)
        // two roadless stops: both named
        val two = of(RoutingProblem.OutsideInstalledMaps(listOf(0, 1), 171), listOf(StopLabel(lake, null), StopLabel(GeoPoint(42.30, -80.10), "Dropped pin")))
        assertEquals(ProblemKind.NO_ROAD_NEAR_STOP, two.kind)
        assertEquals("No road on the installed maps is near you and Dropped pin. If they are in another state, install that state's map.", two.text)
    }

    /**
     * Audit F89: a name can be any length (a saved place's own name), and a long one must not push the advice off a short
     * note (the guidance chip, the route sheet's peek): over 30 characters it is cut at a word and ends in "…".
     */
    @Test
    fun aLongNameIsShortenedSoTheAdviceStays() {
        val park = StopLabel(GeoPoint(41.2626, -81.5592), "Cuyahoga Valley National Park Visitor Ctr")
        assertEquals("Cuyahoga Valley National Park… is outside the installed maps. Install the map of the state it is in.",
            of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), listOf(here, park)).text)
        val pin = StopLabel(GeoPoint(42.30, -80.05), "Presque Isle State Park Beach 6 lookout")
        assertEquals("No road on the installed maps is near Presque Isle State Park Beach…. If it is in another state, install that state's map.",
            of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), listOf(here, pin)).text)
        // one long word is cut where the limit is; a name of 30 characters stays whole
        val word = StopLabel(park.point, "A".repeat(40))
        assertEquals("${"A".repeat(29)}… is outside the installed maps. Install the map of the state it is in.",
            of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), listOf(here, word)).text)
        val thirty = StopLabel(park.point, "Cuyahoga Valley Scenic Railway")
        assertEquals(30, thirty.name!!.length)
        assertEquals("Cuyahoga Valley Scenic Railway is outside the installed maps. Install the map of the state it is in.",
            of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171), listOf(here, thirty)).text)
    }

    /**
     * Audit F89: several names share 40 characters (the user's position counted as written): the shorter stay whole, the
     * longer are cut to one length. Two long names outside the maps make a sentence no longer than one long name does.
     */
    @Test
    fun severalNamesShareTheRoomSoTheAdviceStays() {
        val park = StopLabel(GeoPoint(41.2626, -81.5592), "Cuyahoga Valley National Park Visitor Center")
        val hall = StopLabel(GeoPoint(41.5085, -81.6954), "Rock and Roll Hall of Fame and Museum")
        val lake = GeoPoint(42.30, -80.05)   // Lake Erie north of Presque Isle: a roadless tile of the installed state
        fun outside(vararg i: Int, stops: List<StopLabel>) = of(RoutingProblem.OutsideInstalledMaps(i.toList(), 171), stops).text
        val oneName = maxOf(outside(1, stops = listOf(here, park)).length, outside(1, stops = listOf(here, StopLabel(lake, park.name))).length)

        val two = outside(1, 2, stops = listOf(here, park, hall))
        assertEquals("Cuyahoga Valley… and Rock and Roll Hall… are outside the installed maps. Install the maps of the states they are in.", two)
        assertTrue(two.length <= oneName, "${two.length} characters, one long name makes $oneName")
        val withYou = outside(0, 1, stops = listOf(here, park))
        assertEquals("Your position and Cuyahoga Valley National… are outside the installed maps. Install the maps of the states they are in.", withYou)
        assertTrue(withYou.length <= oneName, "${withYou.length} characters, one long name makes $oneName")
        // a short name stays whole beside a long one
        assertEquals("West Side Market and Cuyahoga Valley… are outside the installed maps. Install the maps of the states they are in.",
            outside(1, 2, stops = listOf(here, market, park)))
        // the same in "no road near" (stops on the lake)
        assertEquals("No road on the installed maps is near Cuyahoga Valley… and Rock and Roll Hall…. If they are in another state, install that state's map.",
            outside(1, 2, stops = listOf(here, StopLabel(lake, park.name), StopLabel(GeoPoint(42.30, -80.10), hall.name))))
        // however many there are, the names take 40 characters together
        val five = listOf("North", "South", "East", "West", "Main").mapIndexed { i, side ->
            StopLabel(GeoPoint(41.20 + i * 0.01, -81.55), "$side Lookout of the National Park")
        }
        val names = outside(1, 2, 3, 4, 5, stops = listOf(here) + five)
            .removeSuffix(" are outside the installed maps. Install the maps of the states they are in.")
        assertEquals("North…, South…, East…, West… and Main…", names)
        assertTrue(names.split(", ", " and ").sumOf { it.length } <= 40, names)
    }

    /** Rule PV2: the problem's text can name a place, its toString (and TripState's) does not; nor does a stop's label. */
    @Test
    fun aProblemsToStringNamesNoPlace() {
        val p = of(RoutingProblem.OutsideInstalledMaps(listOf(1), 171))
        assertTrue("West Side Market" in p.text, "the sentence names the place (else this test proves nothing)")
        assertFalse("West Side Market" in p.toString(), p.toString())
        assertFalse("West Side Market" in TripState(problem = p).toString())
        val label = market.toString()
        assertFalse("West Side Market" in label || "41.4847" in label || "-81.703" in label, label)
        assertFalse("41.4847" in listOf(here, market).toString(), "a list of labels (a log of a request's stops)")
    }
}
