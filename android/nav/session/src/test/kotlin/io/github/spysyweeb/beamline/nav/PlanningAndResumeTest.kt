package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.FarSnap
import io.github.spysyweeb.beamline.api.nav.GpsState
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Origin
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.ReplaceReason
import io.github.spysyweeb.beamline.api.nav.RouteOptions
import io.github.spysyweeb.beamline.api.nav.Simulation
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.routing.banner.BannerRules
import io.github.spysyweeb.beamline.routing.engine.EngineException
import io.github.spysyweeb.beamline.routing.model.Geo
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.RoadFlag
import io.github.spysyweeb.beamline.routing.model.RouteRequest
import io.github.spysyweeb.beamline.routing.model.Stop
import io.github.spysyweeb.beamline.routing.planner.PlanResult
import io.github.spysyweeb.beamline.routing.planner.RoutePlanner
import io.github.spysyweeb.beamline.routing.planner.RouteWarning
import io.github.spysyweeb.beamline.routing.preset.PresetSet
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.roundToInt

/** Rules P1-P5 (planning and Start) and R1-R3 (resume), docs/architecture.md 3.5 and 3.10, and trip.json. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlanningAndResumeTest {

    /** A fix at the exit 24 origin, moving 10 m/s on bearing 57 (the trip the recordings hold). */
    private fun Harness.fixAtOrigin(ageMs: Long = 0, accuracy: Float = 8f) =
        gps(Data.EXIT24_ORIGIN.point.lat, Data.EXIT24_ORIGIN.point.lon, accuracy, 10f, 57f, ageMs = ageMs)

    @Test
    fun `P1 the origin is a recent fix with heading when moving, otherwise wait 15 s then NO_POSITION`() = sessionTest(puck = false) { h ->
        h.send(NavIntent.PlanTo(Data.DOWNS_DRIVE))
        h.advance(1_000)
        assertEquals(Phase.PLANNING, h.phase())
        assertEquals(GpsState.WAITING, h.state.gps, "collecting positions while it waits")
        h.advance(15_000)
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals(ProblemKind.NO_POSITION, h.state.problem!!.kind)
        assertEquals("No GPS position yet. Choose a start point or try again.", h.state.problem!!.text)
        assertEquals(GpsState.OFF, h.state.gps)
        // Retry, and a fix arrives while it waits: planned from it, with heading 57 and radius 60
        h.send(NavIntent.Retry)
        h.advance(2_000)
        h.fixAtOrigin()
        h.advance(1_000)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        val origin = h.engine.routeRequests.last { "format" !in it }["locations"]!!.jsonArray[0].jsonObject
        assertEquals(57, origin["heading"]!!.jsonPrimitive.int)
        assertEquals(60, origin["radius"]!!.jsonPrimitive.int)
    }

    /** Item 47: the trip the other way round, and back; the position as it was is the swapped destination. */
    @Test
    fun `a swap plans the trip the other way round, and a second swap plans it from the position again`() = sessionTest { h ->
        h.fixAtOrigin()
        h.send(NavIntent.PlanTo(Data.DOWNS_DRIVE))
        h.advance(2_000)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        h.send(NavIntent.SwapEnds)
        h.advance(2_000)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        assertEquals(Origin.FromPlace(Data.DOWNS_DRIVE), h.state.origin)
        val back = h.state.stops.single().place
        // play test P19: a past point with its own second line, never "Your position" (the live position's name)
        assertEquals("Your starting point", back.name)
        assertEquals("Where you were when you swapped", back.subtitle)
        assertEquals(PlaceSource.MAP_PIN, back.source)
        assertEquals(Data.EXIT24_ORIGIN.point.lat, back.point.lat, 1e-9)
        assertEquals(Data.EXIT24_ORIGIN.point.lon, back.point.lon, 1e-9)
        assertTrue(h.state.choices.isNotEmpty(), "routes back")
        h.fixAtOrigin()
        h.send(NavIntent.SwapEnds)
        h.advance(2_000)
        assertEquals(Origin.CurrentPosition, h.state.origin)
        assertEquals(Data.DOWNS_DRIVE, h.state.stops.single().place)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        h.assertAllRecorded()
    }

    /** Item 47: no position, no swap (a trip from the position has nothing to end at). */
    @Test
    fun `a swap without a position says so and changes nothing`() = sessionTest(puck = false) { h ->
        h.send(NavIntent.PlanTo(Data.DOWNS_DRIVE))
        h.advance(16_000)
        assertEquals(ProblemKind.NO_POSITION, h.state.problem?.kind)
        h.send(NavIntent.SwapEnds)
        h.advance(500)
        assertEquals(Origin.CurrentPosition, h.state.origin)
        assertEquals(Data.DOWNS_DRIVE, h.state.stops.single().place)
        assertEquals(ProblemKind.NO_POSITION, h.state.problem?.kind)
    }

    /** Item 47: the place window's drive time: IDLE only, from a fix, no trip made, not asked twice, dropped with a trip. */
    @Test
    fun `an estimate gives the drive time to a place without making a trip`() = sessionTest { h ->
        // no fix yet: no answer, no waiting for one
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        assertNull(h.state.estimate)
        assertEquals(Phase.IDLE, h.phase())
        assertEquals(GpsState.OFF, h.state.gps)
        h.fixAtOrigin()
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        val e = h.state.estimate!!
        assertEquals(Data.DOWNS_DRIVE.point, e.point)
        assertTrue(e.timeS > 60 && e.lengthM > 500, "$e")
        assertEquals(Phase.IDLE, h.phase(), "no trip")
        assertTrue(h.state.stops.isEmpty())
        // asked again within a minute: not routed again
        val asked = h.engine.routeRequests.size
        h.fixAtOrigin()
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        assertEquals(asked, h.engine.routeRequests.size)
        // a trip: not answered while one exists, and the estimate goes when it ends
        h.send(NavIntent.PlanTo(Data.DOWNS_DRIVE))
        h.advance(2_000)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        val planned = h.engine.routeRequests.size
        h.send(NavIntent.Estimate(Data.EXIT24_ORIGIN))
        h.advance(1_000)
        assertEquals(planned, h.engine.routeRequests.size)
        h.send(NavIntent.End)
        h.advance(1_000)
        assertEquals(Phase.IDLE, h.phase())
        assertNull(h.state.estimate)
        h.assertAllRecorded()
    }

    /**
     * Play test (0.1.43): the place window's drive time follows the phone. The same place asked again within the minute is
     * worked out again once the phone is [SessionCore.ESTIMATE_MOVED_M] or more from where the last time was worked out;
     * a smaller move (GPS wander) is not routed again.
     */
    @Test
    fun `an estimate asked again after the phone moved is worked out from where it is now`() = sessionTest { h ->
        h.fixAtOrigin()
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        val first = h.state.estimate!!
        val asked = h.engine.routeRequests.size
        // about 30 m north, a few seconds later: the same answer, not routed again
        h.gps(Data.EXIT24_ORIGIN.point.lat + 0.00027, Data.EXIT24_ORIGIN.point.lon, 8f, 10f, 57f)
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        assertEquals(asked, h.engine.routeRequests.size, "30 m: not routed again")
        assertEquals(first, h.state.estimate)
        // on Peach St, 150 m past the left turn, well within the minute: worked out from there
        h.at(m(2) + 150.0)
        h.send(NavIntent.Estimate(Data.DOWNS_DRIVE))
        h.advance(1_000)
        val again = h.planRequests(asked)
        assertTrue(again.any { it.ownCosting() == setOf("maneuver_penalty") }, "moved: the sheet's set is asked again")
        val from = again.map { it["locations"]!!.jsonArray[0].jsonObject }.distinct().single()
        assertEquals(PEACH_STOP.point.lat, from["lat"]!!.jsonPrimitive.content.toDouble(), 1e-5, "from the new fix")
        val second = h.state.estimate!!
        assertEquals(Data.DOWNS_DRIVE.point, second.point)
        assertTrue(second.lengthM < first.lengthM - 1_000 && second.timeS < first.timeS, "$first -> $second")
        assertEquals(Phase.IDLE, h.phase(), "no trip")
        h.assertAllRecorded()
    }

    @Test
    fun `P1 a fix older than 30 s or worse than 100 m is not an origin`() = sessionTest { h ->
        h.fixAtOrigin(ageMs = 31_000)
        h.send(NavIntent.PlanTo(Data.DOWNS_DRIVE))
        h.advance(1_000)
        assertEquals(Phase.PLANNING, h.phase(), "waiting: the latest fix is too old")
        h.fixAtOrigin(accuracy = 150f)
        h.advance(1_000)
        assertEquals(Phase.PLANNING, h.phase(), "waiting: too poor")
        h.fixAtOrigin()
        h.advance(1_000)
        assertEquals(Phase.CHOOSING, h.phase())
        assertTrue(h.state.choices.isNotEmpty())
    }

    /** The planning requests asked since [from] (no OSRM form, no walk along a route). */
    private fun Harness.planRequests(from: Int = 0) = engine.routeRequests.drop(from).filter { "format" !in it }

    /** What a request's costing options have besides those every request has (presets.json every_request): nothing for Fastest. */
    private fun JsonObject.ownCosting() =
        this["costing_options"]!!.jsonObject["auto"]!!.jsonObject.keys - PresetSet.bundled().everyRequest.costingOptions.keys

    /** One plain Fastest request: no costing option of its own, no alternates. */
    private fun JsonObject.isPlainFastest() = ownCosting().isEmpty() && "alternates" !in this

    @Test
    fun `P2 one plan for the sheet - nothing is published until the set is complete, then both cards at once`() = sessionTest { h ->
        fun cards() = h.state.choices.map { it.typeIds }
        val published = mutableListOf<List<List<String>>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.session.state.collect { published += cards() } }
        val whileAsking = mutableListOf<Pair<Phase, List<List<String>>>>()
        h.engine.failWhen = { whileAsking += h.phase() to cards(); null }
        h.routingGate.gated = true
        h.askTrip("B2")
        assertTrue(h.state.replanning)
        assertEquals(Phase.PLANNING to emptyList<List<String>>(), h.phase() to cards())
        // one call on the routing thread, then the gate is closed again
        h.routingGate.release()
        h.routingGate.gated = true
        h.run()
        assertEquals(setOf(Phase.PLANNING to emptyList<List<String>>()), whileAsking.toSet(), "no card while the engine is asked")
        assertEquals(Phase.CHOOSING, h.phase(), "one call plans the whole sheet")
        val both = listOf(listOf("fastest"), listOf("simpler"))
        assertEquals(both, cards(), "in the order of the offered types")
        assertFalse(h.state.replanning)
        h.routingGate.release()
        h.advance(1_000)
        assertEquals(listOf(emptyList(), both), published.distinct(), "both cards at once")
        val requests = h.planRequests()
        assertTrue(requests.first().isPlainFastest(), "the ends are decided with Fastest first")
        assertTrue(requests.drop(1).any { it.ownCosting() == setOf("maneuver_penalty") }, "then the set: Simpler's pool")
        assertEquals(requests.distinct(), requests, "nothing asked twice")
        assertFalse(h.state.offeredTypes.any { it.id == "eco" }, "Eco is never offered")
        assertEquals(listOf("fastest", "simpler"), h.state.offeredTypes.map { it.id }, "Shortest left in batch D")
    }

    /** The public trips of the routing reference with every set of options; the harness looks at the cards of every other test's trips too ([Harness.slowFastest]). */
    @Test
    fun `the card named Fastest is never slower than another card`() = sessionTest { h ->
        val ids = Data.json("trips.json")["trips"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        for (highways in listOf(false, true)) for (tolls in listOf(false, true)) for (id in ids) {
            h.settings.update { it.copy(avoidHighways = highways, avoidTolls = tolls) }
            // the gate stays closed but for the plan: the traffic lights of these long routes are not asked
            h.routingGate.gated = true
            h.askTrip(id)
            while (h.phase() == Phase.PLANNING && h.routingGate.waiting > 0) {
                h.routingGate.release()
                h.routingGate.gated = true
                h.run()
            }
            assertEquals(Phase.CHOOSING, h.phase(), "$id: ${h.state.problem}")
            h.send(NavIntent.End)
            h.routingGate.release()
            h.run()
        }
        assertEquals(emptyList<String>(), h.slowFastest)
    }

    /**
     * The Fastest card can be an alternate of its request: guidance then asks that request again, alternates and
     * all, and must read the card's route of the answer, not the request's main route.
     */
    @Test
    fun `a Fastest card that is an alternate of its request guides as itself - its line, lights, lanes and speed limits`() {
        var followed: FollowerRoute? = null
        sessionTest(followers = { r, rules -> followed = r; GeometricFollower(r.route, rules) }) { h ->
            h.askTrip("U4")
            h.advance(1_000)
            val card = h.state.choices.single { "fastest" in it.typeIds }
            assertEquals(card.id, h.state.selectedChoiceId)
            h.send(NavIntent.Start())
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            // the route guided is the card's
            val guided = h.state.guidance!!.route
            assertEquals(listOf(card.timeS, card.lengthM, card.geometry), listOf(guided.timeS, guided.lengthM, guided.geometry))
            // asked with the card's request, its alternates kept; the card's route is the answer's second
            val request = h.engine.routeRequests.last()
            assertEquals("osrm", request["format"]!!.jsonPrimitive.content)
            assertEquals(2, request["alternates"]!!.jsonPrimitive.int)
            val routes = Json.parseToJsonElement(followed!!.osrmJson).jsonObject["routes"]!!.jsonArray.map { it.jsonObject }
            assertEquals(1, routes.indexOfFirst { abs(it["distance"]!!.jsonPrimitive.double - card.lengthM) < 1.0 })
            assertEquals(1, followed!!.osrmRouteIndex)
            val geo = RouteGeometry(followed!!.route)
            // the lane counts were asked along the card's line, up to junctions the main route does not pass
            fun points(line: JsonArray) = line.map { GeoPoint(it.jsonObject["lat"]!!.jsonPrimitive.double, it.jsonObject["lon"]!!.jsonPrimitive.double) }
            val main = Geo.decodePolyline6(routes[0]["geometry"]!!.jsonPrimitive.content).map { GeoPoint(it.lat, it.lon) }.toSet()
            val walks = h.engine.asked.filter { "edge.lane_count" in it["filters"].toString() }.map { points(it["shape"]!!.jsonArray) }
            assertTrue(walks.isNotEmpty())
            assertTrue(walks.all { card.geometry.containsAll(it) && it.last() !in main })
            // the traffic lights stand on the card's line, most of them where the main route does not pass
            h.at(10.0, speed = 15f, geo = geo)
            val lights = h.state.guidance!!.lightsAhead
            assertTrue(lights.isNotEmpty() && card.geometry.containsAll(lights))
            assertTrue(lights.count { it !in main } > lights.size / 2)
            // the speed limit of every fix is the one the answer has for that piece of the card's route
            val posted = routes[1]["legs"]!!.jsonArray.single().jsonObject["annotation"]!!.jsonObject["maxspeed"]!!.jsonArray
            assertEquals(geo.shape.size - 1, posted.size, "one entry per piece of the card's line")
            val shown = mutableListOf<Double?>()
            var along = 25.0
            while (along < geo.lengthM - 100.0) {
                h.at(along, speed = 15f, geo = geo)
                shown += h.state.guidance!!.speedLimitKmh
                assertEquals(posted[geo.indexAt(along)].jsonObject["speed"]?.jsonPrimitive?.double, shown.last(), "at $along m")
                assertNull(h.state.guidance!!.laneWarning, "no lane of this route ends in a turn")
                along += 25.0
            }
            assertTrue(shown.filterNotNull().distinct().size > 1, "limits were seen")
            assertEquals(emptyList<TripEvent>(), h.events.filterIsInstance<TripEvent.RouteReplaced>())
        }
    }

    @Test
    fun `a new route during the drive still asks the trip's own type`() = sessionTest { h ->
        h.guideExit24()
        assertEquals("fastest", h.state.routeType)
        h.drive(500.0, 600.0)
        val before = h.engine.routeRequests.size
        for (i in 0 until 5) h.at(625.0 + 25.0 * i, sideM = 80.0)
        assertEquals(ReplaceReason.REROUTE, h.events.filterIsInstance<TripEvent.RouteReplaced>().single().reason)
        val asked = h.planRequests(before)
        assertEquals(1, asked.size, "one request, not the set of the route sheet")
        assertTrue(asked.single().isPlainFastest())
    }

    /** A standing phone at [place]. */
    private fun Harness.standAt(place: Place) = gps(place.point.lat, place.point.lon, speed = 0f)

    private fun Harness.selectedCard() = state.choices.single { it.id == state.selectedChoiceId }

    /** Minutes as the screens show them. */
    private fun minutes(timeS: Double) = (timeS / 60.0).roundToInt()

    /** A trip with a Simpler card of its own, whose Fastest card is quicker than the route one plain Fastest request gives. */
    private val allentown by lazy { Data.tripPlace("allentown") }
    private val williamsport by lazy { Data.tripPlace("williamsport") }

    /** The place window's drive time is what the route sheet then opens with: the selected card's time, whichever type the settings remember. */
    @Test
    fun `the Directions time is the selected card's, with Fastest and with Simpler in the settings`() = sessionTest { h ->
        val shown = listOf("fastest", "simpler").map { type ->
            h.settings.update { it.copy(routeType = type) }
            h.standAt(allentown)
            h.send(NavIntent.Estimate(williamsport))
            h.advance(1_000)
            val e = h.state.estimate!!
            assertEquals(Phase.IDLE, h.phase())
            h.send(NavIntent.PlanTo(williamsport))
            h.advance(1_000)
            val card = h.selectedCard()
            assertEquals(listOf(type), card.typeIds)
            assertEquals(card.timeS to card.lengthM, e.timeS to e.lengthM, type)
            h.send(NavIntent.End)
            minutes(e.timeS)
        }
        val ends = listOf(allentown, williamsport).map { Stop(LatLon(it.point.lat, it.point.lon)) }
        val plain = RoutePlanner(h.engine).plan(RouteRequest(ends)) as PlanResult.Ok
        assertEquals(listOf(126, 127, 128), shown + minutes(plain.route.timeS), "Fastest's card, Simpler's, the plain request")
    }

    /** A store large enough for its front door to count, and that door. */
    private val store = Place("Walmart Supercenter", GeoPoint(42.0520658, -80.0798629), PlaceSource.SEARCH, subtitle = "1825 Downs Drive, Erie",
        categoryId = "grocery")
    private val storeDoor = GeoPoint(42.0518263, -80.0804005)
    private val acrossTown = Place("West 26th Street", GeoPoint(42.1050, -80.1080), PlaceSource.MAP_PIN)

    @Test
    fun `the window's estimate ends where the plan ends - by a large store's front door`() = runTest {
        val read = mutableListOf<Place>()
        val h = Harness(this, doorOf = { p, _ -> read += p; storeDoor.takeIf { p == store } })
        try {
            fun end() = h.planRequests().last()["locations"]!!.jsonArray.last()
            h.standAt(acrossTown)
            h.send(NavIntent.Estimate(store))
            h.advance(1_000)
            assertEquals(listOf(store), read, "the door is read before the estimate is planned")
            val e = h.state.estimate!!
            val estimated = end()
            h.send(NavIntent.PlanTo(store))
            h.advance(1_000)
            assertEquals(end(), estimated)
            assertEquals(h.selectedCard().timeS, e.timeS)
            assertEquals(listOf(store), read, "one read serves both")
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `an estimate uses the maps installed once the door is read`() = runTest {
        val h = Harness(this, doorOf = { _, _ -> storeDoor })
        try {
            h.standAt(acrossTown)
            h.routingGate.gated = true
            h.send(NavIntent.Estimate(store))
            // the maps go while the read waits for the routing thread
            h.installed.value = InstalledSet(generation = 2, scanned = true, routing = null)
            h.run()
            h.routingGate.release()
            h.advance(1_000)
            assertEquals(0, h.engine.asked.size, "nothing is asked of maps no longer installed")
            assertEquals(0, h.opens)
            assertNull(h.state.estimate)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /** "+N min" of a stop looked at before the drive is what the selected card's time then grows by when the stop is added. */
    @Test
    fun `the added time of a looked-at stop compares a card with the like card`() = sessionTest { h ->
        val onTheWay = Data.tripPlace("erie_presque_isle")
        h.askTrip("B4")
        h.advance(1_000)
        for (type in listOf("fastest", "simpler")) {
            h.send(NavIntent.SetRouteType(type))
            val without = h.selectedCard()
            assertEquals(listOf(type), without.typeIds)
            h.send(NavIntent.PreviewStop(onTheWay))
            h.advance(1_000)
            val look = h.state.stopPreview!!
            h.send(NavIntent.AddStop(onTheWay))
            h.advance(1_000)
            val with = h.selectedCard()
            assertEquals(listOf(type), with.typeIds)
            assertEquals(with.timeS to with.lengthM, look.route!!.timeS to look.route!!.lengthM, type)
            assertEquals(with.timeS - without.timeS, look.addedS!!, 1e-6, type)
            h.send(NavIntent.RemoveStop(0))
            h.advance(1_000)
        }
    }

    /**
     * Asks for the drive time to [place]; while the engine works on its second request the session handles [intent]
     * (on the phone the two threads run side by side). The routing thread takes nothing new until its gate is released.
     */
    private fun Harness.estimateInterrupted(place: Place, intent: NavIntent) {
        val second = engine.asked.size + 2
        engine.failWhen = {
            if (engine.asked.size == second && !routingGate.gated) {
                routingGate.gated = true
                send(intent)
            }
            null
        }
        send(NavIntent.Estimate(place))
        engine.failWhen = null
        assertEquals(second, engine.asked.size, "the request under way was the estimate's last")
        routingGate.release()
    }

    @Test
    fun `an estimate under way stops between two requests when a trip begins, the trip asks its own`() = sessionTest { h ->
        h.standAt(allentown)
        h.estimateInterrupted(williamsport, NavIntent.PlanTo(williamsport))
        assertEquals(Phase.PLANNING, h.phase())
        h.advance(1_000)
        assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
        assertEquals(listOf(listOf("fastest"), listOf("simpler")), h.state.choices.map { it.typeIds })
        assertEquals(h.engine.asked.take(2), h.engine.asked.drop(2).take(2), "what the estimate had asked is asked again")
        assertNull(h.state.estimate)
    }

    @Test
    fun `an estimate under way stops when an ended trip is taken back`() = sessionTest { h ->
        h.guideExit24()
        h.fixAtOrigin()
        h.send(NavIntent.End)
        h.estimateInterrupted(Data.DOWNS_DRIVE, NavIntent.UndoEnd)
        h.advance(500)
        assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
        assertNull(h.state.estimate)
    }

    @Test
    fun `P3 the same route from several types is one choice with every type id`() = sessionTest { h ->
        h.planExit24()
        val ids = h.state.choices.flatMap { it.typeIds }
        assertEquals(listOf("fastest", "simpler").sorted(), ids.sorted(), "each type once")
        assertTrue(h.state.choices.size < 2 || h.state.choices.map { it.lengthM }.distinct().size == 2)
        h.state.choices.forEach { c -> assertEquals(c.typeIds, listOf("fastest", "simpler").filter { it in c.typeIds }, "presets order") }
        // the exit 24 trip: Simpler gives Fastest's route
        assertTrue(h.state.choices.any { it.typeIds.containsAll(listOf("fastest", "simpler")) }, "${h.state.choices.map { it.typeIds }}")
    }

    @Test
    fun `P4 the trip's type comes from settings when offered, else the default, all failing is the first type's problem`() = sessionTest { h ->
        h.settings.update { it.copy(routeType = "simpler") }
        h.planExit24()
        assertEquals("simpler", h.state.routeType)
        assertTrue("simpler" in h.state.choices.first { it.id == h.state.selectedChoiceId }.typeIds)
        h.send(NavIntent.End)
        // a stored Shortest (batch D: no longer a type) is Fastest, in the trip and in settings
        h.settings.update { it.copy(routeType = "shortest") }
        h.planExit24()
        assertEquals("fastest", h.state.routeType, "a stored Shortest becomes Fastest")
        assertEquals("fastest", h.settings.settings.value.routeType)
        assertTrue(h.engine.routeRequests.none { (it["costing_options"]?.jsonObject?.get("auto") as? kotlinx.serialization.json.JsonObject)?.get("shortest") != null })
        h.send(NavIntent.End)
        h.settings.update { it.copy(routeType = "eco") }
        h.planExit24()
        assertEquals("fastest", h.state.routeType, "Eco is not offered: the presets' default")
        h.send(NavIntent.End)
        h.engine.failWhen = { EngineException(171, "No suitable edges near location") }
        h.planExit24()
        assertEquals(Phase.CHOOSING, h.phase())
        assertTrue(h.state.choices.isEmpty())
        assertEquals(ProblemKind.NO_ROAD_NEAR_STOP, h.state.problem!!.kind)
        assertFalse(h.state.problem!!.canRetry, "audit F89: the same stops give the same answer")
    }

    /**
     * An offered type can still be without a card beside another card: when the card of its route cannot be made
     * (a stand-in: a road-name table that fails for a word only Fastest's route has).
     */
    @Test
    fun `P4 a type whose card could not be made - the other card is chosen and keeps the trip's type`() = runTest {
        val base = BannerRules.bundled()
        val h = Harness(this, bannerRules = base.copy(roadAbbreviations = object : Map<String, String> by base.roadAbbreviations {
            override fun get(key: String): String? = if (key == "Boulevard") throw IllegalStateException("no card") else base.roadAbbreviations[key]
        }))
        try {
            h.askTrip("B2")
            h.advance(1_000)
            assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures.distinct())
            h.session.core.failures.clear()
            assertEquals(Phase.CHOOSING, h.phase())
            assertNull(h.state.problem)
            val card = h.state.choices.single()
            assertEquals(listOf("simpler"), card.typeIds)
            fun chosen() = listOf(h.state.selectedChoiceId, h.state.routeType)
            assertEquals(listOf(card.id, "simpler"), chosen(), "the trip was asked as Fastest: it takes the card there is")
            assertEquals("simpler", h.settings.settings.value.routeType)
            h.send(NavIntent.SetRouteType("fastest"))
            assertEquals(listOf(card.id, "simpler"), chosen(), "no card holds it: the trip's type stays the selected card's")
            assertEquals("fastest", h.settings.settings.value.routeType, "the choice is written to settings (C4)")
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /** Audit F89 part 4: before guidance Retry shows for an engine failure only; a state added re-plans by itself (C5). */
    @Test
    fun aPlanningFailureOffersRetryOnlyWhenAskingAgainCanHelp() = sessionTest { h ->
        h.engine.failWhen = { EngineException(500, "x") }
        h.planExit24()
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
        assertTrue(h.state.problem!!.canRetry, "an engine failure can come out differently")
        h.send(NavIntent.End)
        h.engine.failWhen = null
        h.installed.value = InstalledSet(generation = 2, scanned = true, routing = null)
        h.run()
        h.planExit24()
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals("No state with routes is installed. Add a state.", h.state.problem!!.text)
        assertFalse(h.state.problem!!.canRetry, "no routing set: nothing to ask again")
    }

    @Test
    fun `P5 Start takes the hold first, asks the OSRM form, saves trip json, GUIDING and GuidanceStarted`() = sessionTest { h ->
        h.planExit24()
        h.holdBusy = true
        h.send(NavIntent.Start())
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals(ProblemKind.PACKS_BUSY, h.state.problem!!.kind)
        assertEquals("A state is being installed. Start again when it has finished.", h.state.problem!!.text)
        h.holdBusy = false
        h.send(NavIntent.Start())
        assertEquals(Phase.GUIDING, h.phase())
        assertEquals(1, h.holds)
        val osrm = h.engine.routeRequests.last()
        assertEquals("osrm", osrm["format"]!!.jsonPrimitive.content)
        assertTrue(h.planRequests().any { "alternates" in it }, "the sheet's set was asked with alternates")
        assertFalse("alternates" in osrm, "the card is the main route of its request: guided with the request without them")
        assertNotNull(h.store.load())
        val started = h.events.filterIsInstance<TripEvent.GuidanceStarted>().single()
        assertEquals(h.state.guidance!!.route.id, started.routeId)
        assertFalse(started.simulated)
        assertTrue(h.state.choices.isEmpty())
        h.send(NavIntent.End)
        assertEquals(Phase.IDLE, h.phase())
        assertEquals(1, h.released)
        assertNull(h.store.load())
    }

    @Test
    fun `P5 a simulated drive starts on the route and ignores real fixes`() = sessionTest { h ->
        h.planExit24()
        h.send(NavIntent.Start(Simulation()))
        assertTrue(h.events.filterIsInstance<TripEvent.GuidanceStarted>().single().simulated)
        h.advance(3_000)
        val along = h.state.vehicleAlong()
        val far = EXIT24.offset(3000.0, 400.0)
        h.gps(far.lat, far.lon)                                // a real fix far away
        assertEquals(along, h.state.vehicleAlong(), 1e-6)
        assertFalse(h.state.guidance!!.offRouteSuspected)
        assertTrue(h.state.guidance!!.simulated)
        assertTrue(h.rows.all { it.first.provider == "simulated" })
        assertTrue(h.store.load()!!.simulated, "play test P27: trip.json says it is a simulated drive")
    }

    // ---------------------------------------------------------------------------------- R

    @Test
    fun `R1 trip json at Start, every 30 s while guiding, deleted on End`() = sessionTest { h ->
        h.guideExit24()
        val first = h.store.load()!!
        assertEquals((h.wallStartMs + h.scheduler.currentTime).toDouble(), first.savedEpochMs.toDouble(), 1_000.0)
        assertEquals(listOf("Downs Drive"), first.stops.map { it.place.name })
        h.drive(500.0, 500.0 + 25.0 * 31)
        val later = h.store.load()!!
        assertTrue(later.savedEpochMs >= first.savedEpochMs + 30_000, "rewritten every resume.refresh_s")
        h.send(NavIntent.End)
        assertNull(h.store.load())
    }

    private fun snapshotAt(wallMs: Long, type: String = "fastest") =
        TripSnapshot(wallMs, listOf(TripStop(Data.DOWNS_DRIVE)), type, RouteOptions())

    @Test
    fun `R2 a 45-minute trip killed at minute 40 - offered 10 minutes later, deleted 31 minutes later`() = runTest {
        val start = 1_763_280_000_000L
        val killedAt = start + 40 * 60_000L                   // the last write of the 45-minute trip
        val dir1 = Files.createTempDirectory("r2a").toFile()
        TripStore(File(dir1, "trip.json")).save(snapshotAt(killedAt))
        val offered = Harness(this, dir = dir1, wallStartMs = killedAt + 10 * 60_000L)
        try {
            assertEquals(Phase.RESUME_OFFERED, offered.phase())
            assertEquals(listOf("Downs Drive"), offered.state.stops.map { it.place.name })
        } finally {
            offered.close()
        }
        val dir2 = Files.createTempDirectory("r2b").toFile()
        TripStore(File(dir2, "trip.json")).save(snapshotAt(killedAt))
        val late = Harness(this, dir = dir2, wallStartMs = killedAt + 31 * 60_000L)
        try {
            assertEquals(Phase.IDLE, late.phase())
            assertNull(late.store.load(), "older than resume.max_age_s: deleted")
        } finally {
            late.close()
        }
    }

    @Test
    fun `R2 a snapshot written at a later wall-clock reading (the clock stepped back since) is offered, not deleted`() = runTest {
        val wall = 1_763_280_000_000L
        val dir = Files.createTempDirectory("r2c").toFile()
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall + 2_000L))   // a network time correction of 2 s after the process died
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase(), "age -2 s is within resume.max_age_s")
            assertNotNull(h.store.load())
        } finally {
            h.close()
        }
    }

    @Test
    fun `R3 Resume re-plans the trip's type from the current position and guides - GuidanceStarted then RouteReplaced(RESUMED)`() = runTest {
        val dir = Files.createTempDirectory("r3").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall - 60_000L, type = "simpler"))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            assertEquals("simpler", h.state.routeType)
            h.fixAtOrigin()
            h.send(NavIntent.Resume)
            h.advance(500)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            val kinds = h.events.map { it::class.simpleName }
            assertEquals(listOf("GuidanceStarted", "RouteReplaced"), kinds)
            assertEquals(ReplaceReason.RESUMED, (h.events[1] as TripEvent.RouteReplaced).reason)
            assertTrue(h.engine.routeRequests.filter { "format" !in it }.any { "maneuver_penalty" in it["costing_options"]!!.jsonObject["auto"]!!.jsonObject },
                "the trip's Simpler (C7)")
            assertEquals("simpler", h.store.load()!!.routeType)
            assertEquals(1, h.holds)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /**
     * Audit F12: Continue tapped again while the first one waits for a fix (or plans) is not a new Resume: the wait of
     * planning.wait_for_fix_s is not started again, and Retry does nothing meanwhile either.
     */
    @Test
    fun `R3 a second Resume while the first waits for a fix does not restart the wait`() = runTest {
        val dir = Files.createTempDirectory("r3-twice").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall - 60_000L))
        val h = Harness(this, dir = dir, wallStartMs = wall, puck = false)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            h.send(NavIntent.Resume)
            h.advance(1_000)
            assertTrue(h.state.replanning, "working")
            assertEquals(GpsState.WAITING, h.state.gps)
            val revision = h.state.revision
            h.advance(9_000)
            h.send(NavIntent.Resume)                           // 10 s after the first
            h.send(NavIntent.Retry)
            assertEquals(revision, h.state.revision, "ignored while the first one works")
            assertTrue(h.state.replanning)
            h.advance(5_500)                                   // 15.5 s after the first: its wait is over
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            assertEquals(ProblemKind.NO_POSITION, h.state.problem?.kind, "the first Resume's wait ended at 15 s")
            assertFalse(h.state.replanning)
            assertEquals(GpsState.OFF, h.state.gps)
            // Continue again: the next one works, and guidance begins with the first fix
            h.send(NavIntent.Resume)
            h.advance(1_000)
            h.fixAtOrigin()
            h.advance(500)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            assertEquals(1, h.events.count { it is TripEvent.GuidanceStarted })
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /** Play test P27: a simulated drive restored after the app was killed says it is simulated, and Resume simulates it again. */
    @Test
    fun `P27 a simulated drive is offered as one and Resume drives it simulated`() = runTest {
        val dir = Files.createTempDirectory("p27").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall - 60_000L).copy(simulated = true))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            assertTrue(h.state.resumeSimulated, "offered as a simulated drive")
            h.fixAtOrigin()
            h.send(NavIntent.Resume)
            h.advance(500)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            assertTrue((h.events.first() as TripEvent.GuidanceStarted).simulated, "Resume drives it simulated again")
            assertTrue(h.state.guidance!!.simulated)
            assertFalse(h.state.resumeSimulated, "false once guidance starts")
            assertTrue(h.store.load()!!.simulated)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `R3 a trip saved with Shortest resumes as Fastest - Shortest left in batch D`() = runTest {
        val dir = Files.createTempDirectory("r3-shortest").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall - 60_000L, type = "shortest"))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            assertEquals("fastest", h.state.routeType)
            h.fixAtOrigin()
            h.send(NavIntent.Resume)
            h.advance(500)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            val every = io.github.spysyweeb.beamline.routing.preset.PresetSet.bundled().everyRequest.costingOptions.keys
            val req = h.engine.routeRequests.first { "format" !in it }
            assertEquals(setOf<String>(), req["costing_options"]!!.jsonObject["auto"]!!.jsonObject.keys - every, "Fastest's request")
            assertEquals("fastest", h.store.load()!!.routeType)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `R1 DiscardResume deletes trip json`() = runTest {
        val dir = Files.createTempDirectory("r1d").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(snapshotAt(wall - 60_000L))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            h.send(NavIntent.DiscardResume)
            assertEquals(Phase.IDLE, h.phase())
            assertNull(h.store.load())
        } finally {
            h.close()
        }
    }

    @Test
    fun `trip json round trip keeps saved places (PlaceSource SAVED, savedId) and the reached flags`() {
        val dir = Files.createTempDirectory("trip").toFile()
        val store = TripStore(File(dir, "trip.json"))
        assertNull(store.load())
        val home = Place("Home", GeoPoint(42.1292, -80.0851), PlaceSource.SAVED, subtitle = "Perry Square, Erie", savedId = "s0123456789abcdef")
        val search = Place("Erie Maritime Museum", GeoPoint(42.1365, -80.0870), PlaceSource.SEARCH, "150 East Front Street", "museum", 42L, "us-pa")
        val snap = TripSnapshot(1_763_280_000_000L, listOf(TripStop(search, reached = true), TripStop(home)), "simpler", RouteOptions(true, false))
        store.save(snap)
        assertEquals(snap, store.load())
        val text = File(dir, "trip.json").readText()
        assertTrue(text.contains("\"format\":\"beamline-trip/1\""))
        assertTrue(text.contains("\"saved_id\":\"s0123456789abcdef\""))
        assertFalse(File(dir, "trip.json.tmp").exists())
        // a broken or foreign file is no trip
        File(dir, "trip.json").writeText("{\"format\":\"beamline-trip/2\"}")
        assertNull(store.load())
        File(dir, "trip.json").writeText("not json")
        assertNull(store.load())
        store.save(snap)
        store.clear()
        assertNull(store.load())
        assertFalse(File(dir, "trip.json").exists())
        // the redacted toString of :core:api: no name or point of the saved place (PV2)
        assertFalse(snap.toString().contains("Home") || snap.toString().contains("42.1292"))
        // play test P27: a simulated drive says so ("simulated": true); a real trip's file has no such key, and reads as not simulated
        store.save(snap)
        assertFalse(File(dir, "trip.json").readText().contains("simulated"), "a real trip's file is as before")
        val sim = snap.copy(simulated = true)
        store.save(sim)
        assertEquals(sim, store.load())
        assertTrue(File(dir, "trip.json").readText().contains("\"simulated\":true"))
        File(dir, "trip.json").writeText(File(dir, "trip.json").readText().replace(",\"simulated\":true", ""))
        assertEquals(false, store.load()!!.simulated, "a file without the key (an older one) is not simulated")
    }

    /** Audit F89 part 1: a stop tied to a road far from it is data (the route sheet writes it with the user's units and the stop's name). */
    @Test
    fun aFarSnapIsCarriedAsDataNotAsASentence() {
        val warnings = listOf(RouteWarning.StopSnappedFar(1, 1_450.0), RouteWarning.OptionFallback(setOf(RoadFlag.TOLL), setOf(RoadFlag.TOLL)))
        val c = Views.choice(1, listOf("fastest"), Data.exit24, warnings, BannerRules.bundled())
        assertEquals(listOf(FarSnap(1, 1_450.0)), c.farSnaps)
        assertEquals(listOf("No route to this place avoids toll roads. This route uses them."), c.warnings, "only the fallback's sentence")
    }
}
