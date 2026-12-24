package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Origin
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.Simulation
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.routing.engine.EngineException
import io.github.spysyweeb.beamline.routing.model.Geo
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.ManeuverType
import io.github.spysyweeb.beamline.routing.valhalla.ValhallaResponses
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A route that uses a road twice, or crosses itself: a fix a few metres beside the line lies about equally near to two
 * places of the route, and the car is at the one it is expected at, never hundreds of metres further along (a stop ticked
 * off early, the trip ended). The roads, places and drives are made up.
 */
class SameRoadTwiceTest {

    /** A line from [start] over stretches of (bearing in degrees, metres), with six decimals as the engine writes it. */
    private fun line(vararg stretches: Pair<Double, Double>, start: LatLon = LatLon(41.2, -78.2)): List<LatLon> =
        stretches.toList().runningFold(start) { p, (bearing, m) -> RouteGeometry.move(p, bearing, m) }
            .map { LatLon(RouteSimulator.round6(it.lat), RouteSimulator.round6(it.lon)) }

    /** Out from the trip's start to its stop, about 1.9 km with gentle bends; the way back is the same line. */
    private val out = line(70.0 to 210.0, 62.0 to 260.0, 75.0 to 180.0, 88.0 to 320.0, 81.0 to 240.0, 66.0 to 300.0, 72.0 to 390.0)

    private fun place(name: String, p: LatLon) = Place(name, GeoPoint(p.lat, p.lon), PlaceSource.MAP_PIN)

    /** [madeUpRoute] over [legs] with turns in one of them: [turns] at the points of leg [turnsIn]. */
    private fun answer(legs: List<List<LatLon>>, turns: Map<Int, ManeuverType> = emptyMap(), turnsIn: Int = 0): String =
        madeUpRoute(legs, legs.indices.map { if (it == turnsIn) turns else emptyMap() })

    /** The made-up road's engine: from the asked start (the trip's, or the car on its way out) to the stop, then back to the trip's start. */
    private fun engine(request: JsonObject): String {
        if ("shape" in request || "format" in request) return "{}"      // no lights, lanes or speed limits
        val from = request["locations"]!!.jsonArray.first().jsonObject.latLon()
        val ahead = out.drop(1 + out.zipWithNext().indexOfFirst { (a, b) -> Geo.distanceM(a, from) + Geo.distanceM(from, b) < Geo.distanceM(a, b) + 1.0 })
        return answer(listOf(listOf(from) + ahead, out.reversed()))
    }

    /** Plans and starts the trip over [legs] (a stop at the end of each, the destination at the last one's); its line. */
    private fun Harness.guide(
        legs: List<List<LatLon>>, turns: Map<Int, ManeuverType> = emptyMap(), turnsIn: Int = 0, simulation: Simulation? = null,
        engineAnswer: (JsonObject) -> String = { if ("shape" in it || "format" in it) "{}" else answer(legs, turns, turnsIn) },
    ): RouteGeometry {
        engine.roadAnswer = engineAnswer
        send(NavIntent.PlanTo(place("Trip end", legs.last().last())))
        send(NavIntent.SetOrigin(Origin.FromPlace(place("Trip start", legs.first().first()))))
        for (leg in legs.dropLast(1)) send(NavIntent.AddStop(place("Stop", leg.last())))
        advance(1_000)
        assertEquals(Phase.CHOOSING, phase(), "${state.problem}")
        send(NavIntent.Start(simulation))
        assertEquals(Phase.GUIDING, phase(), "${state.problem}")
        assertEquals(legs.size, state.guidance!!.route.legEnds.size)
        return RouteGeometry(ValhallaResponses.parseRoute(answer(legs, turns, turnsIn)).main)
    }

    /** Plans and starts the trip out to the stop and back; its line. */
    private fun Harness.guideOutAndBack(simulation: Simulation? = null) = guide(listOf(out, out.reversed()), simulation = simulation, engineAnswer = ::engine)

    /**
     * A car that goes its own way, not along the route's line: from [from] over stretches of (course in degrees, metres) at
     * [speed], a fix every second, then it stands for [standS] s. Every fix lies [errorM] m to the north of the car;
     * [courses] false: a phone that gives none. [each]: called after every fix. Returns where the car is at the end.
     */
    private fun Harness.driveFreely(
        from: LatLon, vararg stretches: Pair<Double, Double>, speed: Double, standS: Int = 0, errorM: Double = 0.0, courses: Boolean = true, each: () -> Unit = {},
    ): LatLon {
        fun fix(car: LatLon, v: Double, course: Double?) {
            advance(1_000)
            val seen = RouteGeometry.move(car, 0.0, errorM)
            gps(seen.lat, seen.lon, speed = v.toFloat(), bearing = course?.toFloat()?.takeIf { courses })
            each()
        }
        var at = from
        for ((course, metres) in stretches) {
            var m = speed
            while (m < metres) { fix(RouteGeometry.move(at, course, m), speed, course); m += speed }
            at = RouteGeometry.move(at, course, metres)
        }
        repeat(standS) { fix(at, 0.0, null) }
        return at
    }

    private fun Harness.refuseNewRoutes() {
        engine.failWhen = { if ("format" in it) null else EngineException(442, "No path could be found for input") }
    }

    @Test
    fun `a trip out to a stop and back, standing at its start, does not end there`() {
        for (sides in ORDINARY_SIDE_ERRORS) sessionTest { h ->
            val geo = h.guideOutAndBack()
            for (n in 0 until 4) h.at(2.0, sideM = sides[n % sides.size], speed = 0f, geo = geo)
            assertEquals(Phase.GUIDING, h.phase(), "$sides")
            assertEquals(listOf(false, false), h.state.stops.map { it.reached }, "$sides")
            assertTrue(h.state.guidance!!.remainingM > geo.lengthM - 30.0, "$sides: ${h.state.guidance!!.remainingM} m to go")
        }
    }

    @Test
    fun `a trip out to a stop and back reaches the stop at the stop, in slow traffic`() {
        for (sides in ORDINARY_SIDE_ERRORS) sessionTest { h -> h.driveTripWithStops(h.guideOutAndBack(), sides, speed = 2.5f) }
    }

    @Test
    fun `a trip out to a stop and back reaches the stop at the stop, without a needless new route`() {
        for (sides in ORDINARY_SIDE_ERRORS) sessionTest { h -> h.driveTripWithStops(h.guideOutAndBack(), sides) }
    }

    @Test
    fun `a second stop further on the same road is not ticked off with the first`() {
        for (sides in ORDINARY_SIDE_ERRORS + listOf(listOf(0.0))) for (speed in listOf(6f, 15f)) sessionTest { h ->
            h.driveTripWithStops(h.guide(listOf(out.take(5), out.drop(4), out.reversed())), sides, speed)
        }
    }

    @Test
    fun `a car that turns round just short of the stop it has reached is found on the way back at once`() {
        for (speed in listOf(4.0, 6.0, 13.0)) for (error in listOf(3.0, -3.0)) sessionTest { h ->
            val geo = h.guideOutAndBack()
            val end = geo.legEndAlong(0)
            val turn = end - 46.0                                            // a stop is reached from 50 m before it
            var m = turn % 10.0
            while (m <= turn + 0.1) { h.at(m, sideM = error, speed = 10f, geo = geo); m += 10.0 }
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size)
            m = 2 * end - turn                                               // the same place on the way back
            while (m < end + 250.0) {
                m += speed
                h.at(m, sideM = -error, speed = speed.toFloat(), geo = geo)
                assertEquals(Phase.GUIDING, h.phase(), "$speed m/s, error $error m, ${(m - end).toInt()} m from the stop")
            }
            assertEquals(geo.lengthM - m, h.state.guidance!!.remainingM, 1.0)
        }
    }

    @Test
    fun `parking in a lot that runs back beside the road at the first stop does not tick off the second on the same road`() {
        for (back in listOf(30.0, 50.0)) sessionTest { h ->
            val road = line(90.0 to 900.0, 90.0 to 600.0)
            h.guide(listOf(road.take(2), road.drop(1), road.reversed()))
            val stop = h.driveFreely(road[0], 90.0 to 900.0, speed = 10.0)
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size)
            h.driveFreely(stop, 180.0 to 15.0, 270.0 to back, speed = 3.0, standS = 20)
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size, "parked $back m back beside the road, the second stop 600 m on")
        }
    }

    @Test
    fun `a lot at the first of two stops close together does not tick off a third one further on the same road`() = sessionTest { h ->
        val road = line(90.0 to 900.0, 90.0 to 40.0, 90.0 to 600.0)
        h.guide(listOf(road.take(2), road.subList(1, 3), road.drop(2), road.reversed()))
        val entrance = h.driveFreely(road[0], 90.0 to 875.0, speed = 10.0)
        h.driveFreely(entrance, 180.0 to 15.0, 270.0 to 30.0, speed = 3.0, standS = 20)
        assertTrue(h.eventsOf(TripEvent.StopReached::class.java).size <= 2, "the third stop is 670 m on")
    }

    @Test
    fun `a car that first goes the other way at the trip's start does not tick off the stop`() {
        for (speed in listOf(4.0, 9.0)) for (besideM in listOf(0.0, 20.0)) sessionTest { h ->   // on the road, and in a lot beside it
            val start = h.driveFreely(RouteGeometry.move(h.guideEastAndHome(), 180.0, besideM), speed = speed, standS = 3)
            h.driveFreely(start, 270.0 to 150.0, speed = speed)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "$speed m/s, $besideM m beside the road, the stop 600 m the other way")
        }
    }

    /** East to a stop and home past the trip's start; a new route goes from beside the car to the same two places. */
    private fun Harness.guideEastAndHome(): LatLon {
        val road = line(90.0 to 600.0)
        val home = line(270.0 to 600.0, 270.0 to 900.0, start = road.last())
        guide(listOf(road, home)) { request ->
            if ("shape" in request || "format" in request) return@guide "{}"
            val lon = request["locations"]!!.jsonArray.first().jsonObject.latLon().lon
            answer(listOf(listOf(LatLon(road[0].lat, lon), road[1]), home))
        }
        return road[0]
    }

    @Test
    fun `a car already the other way at its first fix does not tick off the stop`() {
        for (off in listOf(20.0, 100.0)) for (speed in listOf(0.5, 10.0)) sessionTest { h ->
            val start = h.guideEastAndHome()
            h.driveFreely(RouteGeometry.move(start, 270.0, off), 270.0 to 20 * speed, speed = speed)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "$off m the other way at $speed m/s, the stop 600 m on")
        }
    }

    @Test
    fun `a new route that comes when the car is farther the other way does not tick off the stop`() = sessionTest { h ->
        val start = h.guideEastAndHome()
        h.routingGate.gated = true
        val asked = h.driveFreely(start, 270.0 to 100.0, speed = 9.0)
        assertEquals(Phase.REROUTING, h.phase())
        h.routingGate.release()
        h.driveFreely(asked, 270.0 to 9.0, speed = 9.0, standS = 3)
        assertEquals(1, h.eventsOf(TripEvent.RouteReplaced::class.java).size)
        assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "the stop is 700 m the other way")
    }

    @Test
    fun `a trip started when the car is already on a later leg leads to its first stop`() {
        for (off in listOf(150.0, 500.0)) sessionTest { h ->                    // on the way home; from 200 m a new route is asked for at once
            val start = h.guideEastAndHome()
            h.driveFreely(RouteGeometry.move(start, 270.0, off), 270.0 to 100.0, speed = 10.0)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "$off m along the way home")
            assertTrue(h.eventsOf(TripEvent.RouteReplaced::class.java).isNotEmpty(), "$off m along the way home")
            assertEquals(2, h.state.guidance!!.route.legEnds.size, "over the first stop")
        }
    }

    @Test
    fun `a second stop passed while the fixes fail is still reached, once the first lies behind the car`() = sessionTest { h ->
        val road = line(90.0 to 900.0, 90.0 to 300.0, 90.0 to 900.0)
        h.guide(listOf(road.take(2), road.subList(1, 3), road.drop(2)))
        h.driveFreely(road[0], 90.0 to 980.0, speed = 10.0)
        h.advance(20_000)
        h.driveFreely(RouteGeometry.move(road[2], 90.0, 60.0), 90.0 to 200.0, speed = 10.0) { assertEquals(Phase.GUIDING, h.phase()) }
        assertEquals(2, h.eventsOf(TripEvent.StopReached::class.java).size)
    }

    @Test
    fun `a car that misses the turn to a stop on a side street does not tick it off`() {
        val main = line(90.0 to 600.0, 90.0 to 1500.0)
        for (up in listOf(120.0, 400.0)) for (speed in listOf(8.0, 13.0)) for (error in listOf(0.0, 3.0)) sessionTest { h ->
            val side = line(0.0 to up, start = main[1])
            h.guide(listOf(main.take(2) + side.last(), side.reversed() + main.last()), mapOf(1 to ManeuverType.LEFT))
            h.driveFreely(main[0], 90.0 to 650.0, speed = speed, errorM = error)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "$speed m/s, error $error m: driven past the street, the stop $up m up it")
        }
    }

    @Test
    fun `a car that drives on where the route turns back to a stop does not tick it off`() {
        val out = line(270.0 to 200.0)
        val back = line(90.0 to 800.0, start = out.last())
        for (speed in listOf(6.0, 13.0)) sessionTest { h ->                      // the way back from the stop goes on past the turn
            h.guide(listOf(out + back.drop(1), line(270.0 to 800.0, 270.0 to 900.0, start = back.last())), mapOf(1 to ManeuverType.UTURN_LEFT))
            h.driveFreely(out[0], 270.0 to 230.0, speed = speed)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "$speed m/s: 30 m past the turn, the stop 800 m the other way")
        }
    }

    @Test
    fun `a stop passed while the fixes fail from the stop before it on is reached`() = sessionTest { h ->
        val road = line(90.0 to 900.0, 90.0 to 300.0, 90.0 to 900.0)
        h.guide(listOf(road.take(2), road.subList(1, 3), road.drop(2)))
        h.driveFreely(road[0], 90.0 to 900.0, speed = 10.0)
        h.advance(36_000)
        h.driveFreely(RouteGeometry.move(road[2], 90.0, 60.0), 90.0 to 40.0, speed = 10.0)
        assertEquals(2, h.eventsOf(TripEvent.StopReached::class.java).size)
    }

    @Test
    fun `standing in a lot 60 m and more back from a stop, without a new route, does not tick off the next one on the same road`() {
        for (back in listOf(60.0, 100.0)) sessionTest { h ->
            val road = line(90.0 to 900.0, 90.0 to 600.0)
            h.guide(listOf(road.take(2), road.drop(1), road.reversed()))
            h.refuseNewRoutes()
            val stop = h.driveFreely(road[0], 90.0 to 900.0, speed = 10.0)
            h.driveFreely(stop, 180.0 to 20.0, 270.0 to back, speed = 3.0, standS = 40)
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size, "parked $back m back beside the road, the second stop 600 m on")
        }
    }

    @Test
    fun `a stop passed at town speed during four poor fixes is reached`() {
        val road = line(90.0 to 900.0, 90.0 to 900.0)
        for (before in listOf(55.0, 65.0, 75.0)) sessionTest { h ->            // the first poor fix comes so many metres before the stop
            h.guide(listOf(road.take(2), road.drop(1)))
            h.refuseNewRoutes()
            val from = h.driveFreely(road[0], 90.0 to 900.0 - before, speed = 20.0)
            h.driveFreely(from, 90.0 to 100.0, speed = 20.0, errorM = 60.0)
            h.driveFreely(RouteGeometry.move(from, 90.0, 100.0), 90.0 to 200.0, speed = 20.0)
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size, "from $before m before the stop")
            assertEquals(Phase.GUIDING, h.phase(), "from $before m before the stop")
        }
    }

    @Test
    fun `a simulated drive goes on past two stops that lie closer together than its steps`() = sessionTest { h ->
        val road = line(90.0 to 910.0, 90.0 to 10.0, 90.0 to 900.0)
        h.guide(listOf(road.take(2), road.subList(1, 3), road.drop(2)), simulation = Simulation(speedFactor = 4.0))   // 60 m from fix to fix
        h.advance(60_000)
        assertEquals(Phase.ARRIVED, h.phase())
        assertEquals(2, h.eventsOf(TripEvent.StopReached::class.java).size)
    }

    // ------------------------------------------------------------------ a divided road: two lines a few metres apart

    /**
     * To a place on the far side of a divided road: east on the near side, past it (700 m along), round at the next opening
     * (1,100 m, [ROUND]) and back west on the far side, [apartM] m to the north.
     */
    private fun toPlaceAcross(apartM: Double) = line(90.0 to 700.0, 90.0 to 400.0, 0.0 to apartM, 270.0 to 400.0)

    @Test
    fun `a destination across a divided road, turned into directly, ends the trip`() {
        for (apart in listOf(8.0, 12.0, 14.0)) for (error in listOf(0.0, 2.0, -2.0)) for (lot in listOf(0.0 to 12.0, 90.0 to 20.0, 270.0 to 20.0)) sessionTest { h ->
            val road = toPlaceAcross(apart)
            h.guide(listOf(road), ROUND)
            val beside = h.driveFreely(road[0], 90.0 to 700.0, speed = 12.0, errorM = error)
            assertEquals(Phase.GUIDING, h.phase(), "still on the near side")
            h.driveFreely(beside, 0.0 to apart + 12.0, lot, speed = 5.0, standS = 10, errorM = error)
            assertEquals(Phase.ARRIVED, h.phase(), "$apart m apart, error $error m, parked after $lot: ${h.state.guidance?.remainingM} m to go")
        }
    }

    @Test
    fun `a stop across a divided road, turned into directly, is reached, also by a phone that gives no course`() {
        for (courses in listOf(true, false)) sessionTest { h ->
            val road = toPlaceAcross(12.0)
            h.guide(listOf(road, line(0.0 to 0.0, 270.0 to 600.0, start = road.last()).drop(1)), ROUND)
            val beside = h.driveFreely(road[0], 90.0 to 700.0, speed = 12.0, courses = courses)
            assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "still on the near side")
            h.driveFreely(beside, 0.0 to 24.0, speed = 5.0, standS = 10, courses = courses)
            assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size, "courses: $courses")
            assertEquals(Phase.GUIDING, h.phase())
        }
    }

    @Test
    fun `driving by a destination across a divided road, and waiting at a light beside it, does not end the trip`() {
        for (apart in listOf(8.0, 12.0, 14.0)) for (error in listOf(3.0, apart - 2.0)) sessionTest { h ->   // the fixes nearly on the far side
            val road = toPlaceAcross(apart)
            h.guide(listOf(road), ROUND)
            val driven = "$apart m apart, error $error m"
            val beside = h.driveFreely(road[0], 90.0 to 700.0, speed = 12.0, standS = 60, errorM = error) { assertEquals(Phase.GUIDING, h.phase(), driven) }
            h.driveFreely(beside, 90.0 to 400.0, 0.0 to apart, 270.0 to 300.0, speed = 12.0, errorM = error) { assertEquals(Phase.GUIDING, h.phase(), driven) }
            h.driveFreely(road.last(), speed = 12.0, standS = 2, errorM = error)
            assertEquals(Phase.ARRIVED, h.phase(), driven)
        }
    }

    @Test
    fun `a car that turns round on a divided road before the route does is found on the way back, without a new route`() {
        for (apart in listOf(8.0, 12.0, 14.0)) for (early in listOf(50.0, 150.0, 400.0)) for (speed in listOf(6.0, 13.0)) sessionTest { h ->
            val road = line(90.0 to 700.0, 90.0 to 400.0, 0.0 to apart, 270.0 to 1100.0, 0.0 to 500.0)
            h.guide(listOf(road), ROUND + (4 to ManeuverType.RIGHT))
            val driven = "$apart m apart, $early m early at $speed m/s"
            h.driveFreely(road[0], 90.0 to 1100.0 - early, 0.0 to apart, 270.0 to 600.0, speed = speed) { assertEquals(Phase.GUIDING, h.phase(), driven) }
            assertEquals(1100.0 - early - 600.0 + 500.0, h.state.guidance!!.remainingM, 15.0, driven)
        }
    }

    @Test
    fun `a stop shortly before the turn of a divided road is left again without a needless new route`() {
        val road = line(90.0 to 1000.0, 90.0 to 200.0, 0.0 to 12.0, 270.0 to 1200.0)
        for (sides in ORDINARY_SIDE_ERRORS + listOf(listOf(0.0))) for (speed in listOf(6f, 13f)) sessionTest { h ->
            h.driveTripWithStops(h.guide(listOf(road.take(2), road.drop(1)), mapOf(1 to ManeuverType.UTURN_LEFT), turnsIn = 1), sides, speed)
        }
    }

    @Test
    fun `a car that turns round on a divided road before a stop on its far side does not tick it off`() = sessionTest { h ->
        val road = line(90.0 to 1900.0, 0.0 to 12.0, 270.0 to 100.0)          // the stop: 100 m behind the opening, on the far side
        h.guide(listOf(road, line(270.0 to 1800.0, start = road.last())), mapOf(1 to ManeuverType.UTURN_LEFT))
        h.driveFreely(road[0], 90.0 to 1300.0, 0.0 to 12.0, 270.0 to 300.0, speed = 6.0)
        assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty(), "turned 500 m before the stop")
    }

    @Test
    fun `the route's own turn just before a stop it has reached does not take the car past the next stop`() = sessionTest { h ->
        val road = line(90.0 to 1600.0, 0.0 to 8.0, 270.0 to 60.0)            // reached from the near side, before the turn
        val back = line(270.0 to 640.0, start = road.last())
        h.guide(listOf(road, back, line(270.0 to 100.0, 180.0 to 8.0, 90.0 to 1700.0, start = back.last())), mapOf(1 to ManeuverType.UTURN_LEFT))
        h.driveFreely(road[0], 90.0 to 1600.0, 0.0 to 8.0, 270.0 to 300.0, speed = 13.0)
        assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size, "340 m before the second stop")
    }

    @Test
    fun `a simulated drive out to a stop and back goes on where the car is when the route is asked again`() = sessionTest { h ->
        val geo = h.guideOutAndBack(Simulation(lateralNoiseM = 3.0))
        for (n in 1..4) {
            h.advance(20_000)
            h.send(NavIntent.Reroute)
            h.advance(2_000)
            val odometer = 22.0 * n * 15.0
            assertEquals(Phase.GUIDING, h.phase(), "after new route $n")
            assertEquals(geo.lengthM - odometer, h.state.guidance!!.remainingM, 60.0, "after new route $n")
        }
        assertTrue(h.eventsOf(TripEvent.StopReached::class.java).isEmpty())
        h.advance(300_000)
        assertEquals(Phase.ARRIVED, h.phase())
        assertEquals(1, h.eventsOf(TripEvent.StopReached::class.java).size)
    }

    // ------------------------------------------------------------------ the follower alone

    @Test
    fun `a place is looked for between the two distances only, also within one straight piece`() {
        val geo = route(line(90.0 to 1000.0), emptyMap())
        for ((beside, found) in listOf(50.0 to 100.0, 200.0 to 200.0, 500.0 to 300.0)) {
            assertEquals(found, geo.project(geo.offset(beside, 5.0), fromM = 100.0, toM = 300.0).alongM, 0.1, "beside $beside m")
        }
    }

    private class Follow(val geo: RouteGeometry) {
        private val follower = GeometricFollower(geo.route, GuidanceRules.bundled())
        private var ms = 0L

        fun at(p: LatLon, speed: Double, course: Double? = null): FollowerProgress {
            ms += 1_000
            return follower.update(Fix(p.lat, p.lon, 5f, ms, speed.toFloat(), course?.toFloat(), "gps"))
        }

        fun along(p: FollowerProgress) = geo.alongOf(p.shapeIndex, p.snapped)
    }

    private fun route(points: List<LatLon>, turns: Map<Int, ManeuverType>) =
        RouteGeometry(ValhallaResponses.parseRoute(answer(listOf(points), turns)).main)

    @Test
    fun `a turn at a dead end without a stop - the way out, then the way back`() {
        for (road in listOf(out, out.reversed())) for (speed in listOf(3.0, 6.0, 12.0)) for (side in listOf(3.0, -3.0, 8.0, -8.0)) {
            val geo = route(road + road.dropLast(1).reversed(), mapOf(road.lastIndex to ManeuverType.UTURN_LEFT))
            val turn = geo.maneuverAlong[1]
            val f = Follow(geo)
            var m = turn - 200.0
            while (m < turn + 200.0) {
                val p = f.at(geo.offset(m, side), speed)
                // at the turn itself the two ways are one place; a few metres on it is plain which of them the car is on
                if (m < turn || m > turn + 10.0 + 3 * speed) {
                    assertEquals(m, f.along(p), 25.0, "side $side m at $speed m/s, ${(m - turn).toInt()} m from the turn")
                    assertEquals(if (m < turn) 0 else 1, p.stepIndex)
                }
                m += speed
            }
        }
    }

    /** Limit: only until it has driven back about as far as it turned before the stop; from there on it could as well have been there. */
    @Test
    fun `a car that turns round 400 m before the stop is not put on the way back in the next 120 m`() {
        val divided = line(90.0 to 1500.0)                                 // the way back 12 m beside the way out
        val roads = listOf(listOf(out, out.reversed()), listOf(divided, line(0.0 to 12.0, 270.0 to 1500.0, start = divided.last())))
        for (legs in roads) for (side in listOf(3.0, -3.0, -12.0)) {
            val geo = RouteGeometry(ValhallaResponses.parseRoute(answer(legs)).main)
            val end = geo.legEndAlong(0)
            val f = Follow(geo)
            var m = 0.0
            while (m < end - 400.0) { f.at(geo.offset(m, 3.0), 15.0, geo.bearingAt(m)); m += 15.0 }
            repeat(8) {
                m -= 15.0
                val back = f.at(geo.offset(m, side), 15.0, geo.bearingAt(m)!! + 180.0)
                assertEquals(m, f.along(back), 1.0, "side $side m: back towards the start, the stop not visited")
            }
        }
    }

    @Test
    fun `a few poor fixes, or a side street across the road, do not take the car to the far side of a divided road`() {
        val geo = route(line(90.0 to 700.0, 90.0 to 400.0, 0.0 to 12.0, 270.0 to 1100.0), ROUND)
        // (metres to the far side of the line, how many fixes in a row): three nearly on the far side; many between the two
        for ((left, fixes) in listOf(11.0 to 3, 8.0 to 8)) {
            val f = Follow(geo)
            var m = 300.0
            repeat(10) { f.at(geo.pointAt(m), 12.0, 90.0); m += 12.0 }
            repeat(fixes) { assertEquals(m, f.along(f.at(geo.offset(m, -left), 12.0, 20.0)), 1.0, "$left m"); m += 12.0 }
            repeat(5) { assertEquals(m, f.along(f.at(geo.pointAt(m), 12.0, 90.0)), 1.0, "after $fixes fixes $left m to the side"); m += 12.0 }
        }
        val f = Follow(geo)
        for (m in listOf(456.0, 470.0, 485.0, 500.0)) f.at(geo.pointAt(m), 15.0, 90.0)
        for (north in listOf(3.0, 18.0, 33.0, 48.0, 63.0, 78.0, 93.0)) {
            assertEquals(500.0, f.along(f.at(geo.offset(500.0, -north), 15.0, 0.0)), 1.0, "$north m up the side street")
        }
    }

    @Test
    fun `a car that crosses a divided road near the route's turn and comes back is found on each side`() {
        val geo = route(line(90.0 to 700.0, 90.0 to 400.0, 0.0 to 12.0, 270.0 to 1100.0), ROUND)
        val f = Follow(geo)
        var m = 900.0
        while (m < 1050.0) { f.at(geo.pointAt(m), 10.0, 90.0); m += 10.0 }
        val back = 2 * 1100.0 + 12.0 - 1050.0                              // the same place on the far side
        for (n in 1..6) f.at(geo.pointAt(back + n), 2.0, 0.0).let { if (n == 6) assertEquals(back + 6.0, f.along(it), 1.0) }
        for (n in 1..6) f.at(geo.pointAt(1044.0 + n), 2.0, 180.0).let { if (n == 6) assertEquals(1050.0, f.along(it), 1.0) }
        for (past in listOf(10.0, 20.0, 30.0)) assertEquals(1050.0 + past, f.along(f.at(geo.pointAt(1050.0 + past), 10.0, 90.0)), 1.0)
    }

    @Test
    fun `a stretch more than 2 km further along does not take a car in a lot beside it`() {
        val geo = route(line(90.0 to 1500.0, 0.0 to 50.0, 270.0 to 1500.0), mapOf(1 to ManeuverType.LEFT, 2 to ManeuverType.LEFT))
        val f = Follow(geo)
        for (m in listOf(280.0, 290.0, 300.0)) f.at(geo.pointAt(m), 10.0, 90.0)
        for (north in 5..45 step 5) assertEquals(300.0, f.along(f.at(geo.offset(300.0, -north.toDouble()), 5.0, 0.0)), 1.0, "$north m from the road")
    }

    @Test
    fun `a stop nobody moves the follower past does not hold the car back`() {
        val road = line(90.0 to 500.0, 90.0 to 900.0)
        val geo = RouteGeometry(ValhallaResponses.parseRoute(answer(listOf(road.take(2), road.drop(1)))).main)
        val f = Follow(geo)
        for (m in 0..1300 step 15) assertEquals(m.toDouble(), f.along(f.at(geo.pointAt(m.toDouble()), 15.0, 90.0)), 1.0)
    }

    @Test
    fun `waiting at a light just after a corner does not take the car to the far side of a divided road`() {
        val geo = route(line(0.0 to 500.0, 90.0 to 1100.0, 0.0 to 12.0, 270.0 to 1100.0), mapOf(1 to ManeuverType.RIGHT, 2 to ManeuverType.UTURN_LEFT))
        val f = Follow(geo)
        var m = 400.0
        while (m <= 560.0) { f.at(geo.pointAt(m), 10.0, geo.bearingAt(m - 10.0)); m += 10.0 }   // the course follows a fix late: off the route at the corner
        repeat(30) { assertEquals(560.0, f.along(f.at(geo.offset(560.0, -10.0), 0.0)), 1.0) }
    }

    /** North 400 m, round a block to the right and west across the first road at its 200th metre. */
    private val crossing = route(
        line(0.0 to 200.0, 0.0 to 200.0, 90.0 to 150.0, 180.0 to 200.0, 270.0 to 150.0, 270.0 to 500.0),
        mapOf(2 to ManeuverType.RIGHT, 3 to ManeuverType.RIGHT, 4 to ManeuverType.RIGHT),
    )

    @Test
    fun `a road the route crosses later does not take the car, 8 m of side error`() {
        for (side in listOf(8.0, -8.0)) for (speed in listOf(2.0, 13.0)) {
            val f = Follow(crossing)
            var m = 0.0
            while (m < 1200.0) {
                assertEquals(m, f.along(f.at(crossing.offset(m, side), speed)), 20.0, "side $side m at $speed m/s")
                m += speed
            }
        }
    }

    @Test
    fun `a car that leaves out a loop of the route is found on the road after it`() {
        val f = Follow(crossing)
        for (m in listOf(150.0, 165.0, 180.0, 195.0)) assertEquals(m, f.along(f.at(crossing.pointAt(m), 15.0)), 1.0)
        val again = crossing.maneuverAlong[3] + 150.0                       // over the first road again, 700 m further along
        for (past in listOf(25.0, 40.0, 55.0)) assertEquals(again + past, f.along(f.at(crossing.pointAt(again + past), 15.0)), 1.0)
    }

    @Test
    fun `the first fix is looked for on the whole first leg, on the first pass where there are two`() {
        val geo = RouteGeometry(ValhallaResponses.parseRoute(answer(listOf(out, out.reversed()))).main)
        for (side in listOf(3.0, -3.0)) for (m in listOf(0.0, 700.0, 1500.0)) {
            val f = Follow(geo)
            assertEquals(m, f.along(f.at(geo.offset(m, side), 0.0)), 1.0, "side $side m")
        }
        val f = Follow(crossing)
        val last = crossing.lengthM - 100.0                                // a stretch the route uses once
        assertEquals(last, f.along(f.at(crossing.offset(last, 3.0), 0.0)), 1.0)
    }

    private companion object {
        /** The turns of a divided road's line, by its points: round where the near side is left. */
        val ROUND = mapOf(2 to ManeuverType.UTURN_LEFT)
    }
}
