package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Origin
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.ManeuverType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Many made-up errands in a made-up town, the same ones in every run: whatever the car does, a stop is reached, and the
 * trip ends, only when the car has been there, and every stop it did visit is reached. "There" is the distance of rule A4:
 * arrival.reach_m in a straight line from the end of the leg. The town is one main road (a single line that every route uses
 * both ways, or a divided road with openings every 250 m) with side streets to the north. The driver turns into lots
 * beside the road, first goes the other way, turns round early or misses a turn; the engine
 * answers every new route, in some errands seconds late, and in some the first fix comes late.
 */
class MadeUpErrandsTest {

    /** Metres to the east and to the north of the town's middle. */
    private data class Spot(val x: Double, val y: Double) {
        fun to(o: Spot) = hypot(o.x - x, o.y - y)
        fun at() = RouteGeometry.move(RouteGeometry.move(MIDDLE, 90.0, x), 0.0, y).let { LatLon(RouteSimulator.round6(it.lat), RouteSimulator.round6(it.lon)) }
    }

    /** A way through the town: its line, the points where it turns, and whether it ends eastbound on the main road (null: either way is open). */
    private class Way(val line: List<Spot>, val turns: Map<Int, ManeuverType>, val east: Boolean?)

    /** [apartM]: how far the westbound side of the main road lies north of the eastbound one, 0 on a single line; [pointsM]: the longest straight piece of a line. */
    private class Town(val apartM: Double, val streets: List<Double>, val pointsM: Double) {
        private fun y(east: Boolean) = if (east) 0.0 else apartM

        /** The place on a road nearest to [p]: up a side street, or on the side of the main road that goes [east] (null: the nearer side). */
        fun onRoad(p: Spot, east: Boolean? = null): Spot {
            val street = streets.minByOrNull { abs(it - p.x) }
            val main = Spot(p.x, y(east ?: (p.y < apartM / 2)))
            return if (street != null && p.y > apartM + 5.0 && abs(street - p.x) < abs(p.y - apartM)) Spot(street, p.y) else main
        }

        /** From [from], where the car is eastbound on the main road or not (null: either), to [to]; on the main road it turns round at the openings only. */
        fun way(from: Spot, eastbound: Boolean?, to: Spot): Way {
            val line = arrayListOf(from)
            val turns = HashMap<Int, ManeuverType>()
            var x = from.x
            var east = eastbound ?: if (apartM > 0.0) from.y == 0.0 else to.x > x
            val toStreet = to.y > apartM
            if (from.y > apartM) {
                if (toStreet && to.x == from.x) return Way(line + to, turns, null)
                east = if (toStreet || apartM == 0.0) to.x > x else if (to.x == x) to.y == 0.0 else to.x > x
                line += Spot(x, y(east))
                turns[1] = if (east) ManeuverType.LEFT else ManeuverType.RIGHT
            }
            fun roundAt(opening: Double) {
                line += Spot(opening, y(east))
                turns[line.lastIndex] = ManeuverType.UTURN_LEFT
                east = !east
                if (apartM > 0.0) line += Spot(opening, y(east))
                x = opening
            }
            fun opening(after: Double) = if (east) ceil((after + 30.0) / 250.0) * 250.0 else floor((after - 30.0) / 250.0) * 250.0
            if (to.x != x && east != to.x > x) roundAt(opening(x))
            if (!toStreet && apartM > 0.0 && y(east) != to.y) roundAt(opening(to.x))   // the place is on the other side: past it, and back
            val corner = Spot(to.x, y(east))
            val pieces = ceil(abs(to.x - x) / pointsM).toInt()
            for (k in 1..pieces) line += Spot(x + (to.x - x) * k / pieces, corner.y)
            if (!toStreet) return Way(line, turns, if (apartM > 0.0) east else null)
            turns[line.lastIndex] = if (east) ManeuverType.LEFT else ManeuverType.RIGHT
            return Way(line + to, turns, null)
        }

        /** The engine's answer: from where the car is, in its direction, over the stops asked for. */
        fun answer(request: JsonObject): String {
            if ("shape" in request || "format" in request) return "{}"      // no lights, lanes or speed limits
            val asked = request["locations"]!!.jsonArray.map { it.jsonObject }
            val spots = asked.map { it.latLon() }.map { Spot((it.lon - MIDDLE.lon) * 111_320.0 * cos(Math.toRadians(MIDDLE.lat)), (it.lat - MIDDLE.lat) * 110_574.0) }
            val course = asked[0]["heading"]?.jsonPrimitive?.double
            var east = if (course == null || abs(cos(Math.toRadians(course))) > 0.7) null else course < 180.0
            var at = onRoad(spots[0], east)
            val ways = spots.drop(1).map { onRoad(it) }.map { to -> way(at, east, to).also { at = to; east = it.east } }
            return madeUpRoute(ways.map { w -> w.line.map { it.at() } }, ways.map { it.turns })
        }
    }

    /** What the car does: where it is every second, its speed and its course (null while it stands), and at which second it leaves each stop. */
    private class Drive(start: Spot) {
        class Second(val car: Spot, val speed: Double, val course: Double?)
        val seconds = arrayListOf(Second(start, 0.0, null), Second(start, 0.0, null))
        val leaves = ArrayList<Int>()
        val car get() = seconds.last().car

        fun along(line: List<Spot>, speed: Double) {
            for (to in line) {
                val from = car
                val m = from.to(to)
                if (m < 0.1) continue
                val course = Math.toDegrees(atan2(to.x - from.x, to.y - from.y)).let { if (it < 0) it + 360.0 else it }
                val n = ceil(m / speed).toInt()
                for (k in 1..n) seconds += Second(Spot(from.x + (to.x - from.x) * k / n, from.y + (to.y - from.y) * k / n), m / n, course)
            }
        }

        fun stand(s: Int) = repeat(s) { seconds += Second(car, 0.0, null) }
    }

    private class Errand(val town: Town, val stops: List<Spot>, val drive: Drive)

    private fun errand(r: Random): Errand {
        fun within(a: Double, b: Double) = a + r.nextDouble() * (b - a)
        fun <T> oneOf(vararg of: T) = of[r.nextInt(of.size)]
        val streets = List(3) { within(-1500.0, 1500.0) }
        val town = Town(oneOf(0.0, 0.0, 8.0, 12.0, 14.0), streets, oneOf(400.0, 5000.0))
        val start = Spot(0.0, 0.0)
        val stops = ArrayList<Spot>()
        while (stops.size < 2 + r.nextInt(3)) {
            val before = stops.lastOrNull() ?: start
            val next = when (r.nextInt(5)) {
                0, 1 -> Spot(oneOf(*streets.toTypedArray()), town.apartM + within(55.0, 500.0))
                2 -> when {                                                                            // close to the one before
                    stops.isEmpty() -> continue
                    before.y > town.apartM -> Spot(before.x, before.y + within(25.0, 60.0))
                    else -> Spot(before.x + oneOf(-1, 1) * within(25.0, 60.0), before.y)
                }
                else -> Spot(within(-1500.0, 1500.0), oneOf(0.0, town.apartM))
            }
            if (next.to(start) > 120.0 && (next.to(before) > 120.0 || next.to(before) < 61.0)) stops += next
        }
        val drive = Drive(start)
        val speed = oneOf(5.0, 9.0, 14.0)
        var east: Boolean? = null
        fun drive(to: Spot) {
            val way = town.way(town.onRoad(drive.car), east, to)
            drive.along(way.line, speed)
            east = way.east
        }
        for ((n, stop) in stops.withIndex()) {
            val at = town.onRoad(drive.car)
            val towards = if (stop.x > at.x) 1.0 else -1.0
            fun main(x: Double) = town.onRoad(Spot(x, 0.0), east = x > drive.car.x)
            if (at.to(stop) > 120.0) when (r.nextInt(5)) {
                0 -> if (at.y <= town.apartM) drive(main(at.x - towards * within(15.0, 250.0)))   // first the other way
                1 -> if (at.y <= town.apartM) {                                                       // the right way, back past where it was, again
                    drive(main(at.x + towards * within(20.0, 0.8 * abs(stop.x - at.x) + 21.0)))
                    drive(main(at.x - towards * within(0.0, 200.0)))
                }
                2, 3 -> if (stop.y > town.apartM) drive(main(stop.x + towards * within(20.0, 300.0)))   // misses the turn into the side street
            }
            val way = town.way(town.onRoad(drive.car), east, stop)
            east = way.east
            if (r.nextBoolean()) {                                                                    // a lot beside the road, its entrance a little before the stop
                val from = way.line.last { it.to(stop) > 0.1 }
                val shortM = within(0.0, minOf(30.0, from.to(stop) / 2))
                val (ex, ey) = (stop.x - from.x) / from.to(stop) to (stop.y - from.y) / from.to(stop)
                val entrance = Spot(stop.x - ex * shortM, stop.y - ey * shortM)
                val side = oneOf(-1.0, 1.0) * within(town.apartM + 8.0, town.apartM + 15.0)
                val alongM = within(-100.0, 30.0)
                val gate = Spot(entrance.x + ey * side, entrance.y - ex * side)
                val parked = Spot(gate.x + ex * alongM, gate.y + ey * alongM)
                drive.along(way.line.dropLast(1) + entrance, speed)
                drive.along(listOf(gate, parked), 3.0)
                drive.stand(oneOf(5, 40))
                if (n < stops.lastIndex) drive.along(listOf(gate, entrance), 3.0)
            } else {
                drive.along(way.line, speed)
                drive.stand(10)
            }
            drive.leaves += drive.seconds.lastIndex
        }
        return Errand(town, stops, drive)
    }

    /** Drives errand [seed] and returns what went wrong; [silentS]: how long no fix comes at first, [answerS]: how long the engine takes for a new route. */
    private fun wrongs(seed: Int, errorM: Double, courses: Boolean, silentS: Int, answerS: Int): List<String> {
        val r = Random(seed * 7919L)
        val e = errand(r)
        val errand = "errand $seed (error $errorM m, courses $courses, first fix after $silentS s, answers after $answerS s)"
        val out = ArrayList<String>()
        fun place(name: String, p: Spot) = Place(name, p.at().let { GeoPoint(it.lat, it.lon) }, PlaceSource.MAP_PIN)
        sessionTest { h ->
            h.engine.roadAnswer = e.town::answer
            h.send(NavIntent.PlanTo(place("Trip end", e.stops.last())))
            h.send(NavIntent.SetOrigin(Origin.FromPlace(place("Trip start", e.drive.seconds.first().car))))
            e.stops.dropLast(1).forEachIndexed { n, s -> h.send(NavIntent.AddStop(place("Stop $n", s))) }
            h.advance(1_000)
            h.send(NavIntent.Start())
            check(h.phase() == Phase.GUIDING) { "${h.state.problem}" }
            val offM = ERROR_LIMIT * errorM                                                       // a fix lies at most so far from the car, each way
            val reachM = GuidanceRules.bundled().arriveReachM + hypot(offM, offM)
            val silent = minOf(silentS, e.drive.seconds.indexOfFirst { it.car.to(e.stops[0]) < 2 * reachM })   // not past the first stop
            var nearest = Double.MAX_VALUE
            var reached = 0
            var waitedS = 0
            var dx = 0.0
            var dy = 0.0
            for ((s, now) in e.drive.seconds.withIndex()) {
                dx = (0.9 * dx + 0.44 * errorM * r.nextGaussian()).coerceIn(-offM, offM)   // it wanders, as a phone's does
                dy = (0.9 * dy + 0.44 * errorM * r.nextGaussian()).coerceIn(-offM, offM)
                h.advance(1_000)
                h.routingGate.gated = answerS > 0
                if (h.routingGate.waiting > 0 && ++waitedS >= answerS) {
                    h.routingGate.release()
                    h.run()
                    waitedS = 0
                }
                if (s < silent) continue
                val seen = RouteGeometry.move(RouteGeometry.move(MIDDLE, 90.0, now.car.x + dx), 0.0, now.car.y + dy)
                h.gps(seen.lat, seen.lon, speed = now.speed.toFloat(), bearing = now.course?.toFloat()?.takeIf { courses })
                val total = h.eventsOf(TripEvent.StopReached::class.java).size + h.eventsOf(TripEvent.Arrived::class.java).size
                while (reached < total) {
                    nearest = minOf(nearest, now.car.to(e.stops[reached]))
                    if (nearest > reachM) out += "$errand, second $s: stop ${reached + 1} of ${e.stops.size} reached, the car was never nearer than ${nearest.toInt()} m"
                    nearest = Double.MAX_VALUE
                    reached++
                }
                if (reached < e.stops.size) nearest = minOf(nearest, now.car.to(e.stops[reached]))
                val left = e.drive.leaves.indexOf(s)
                if (left >= reached) out += "$errand, second $s: stop ${left + 1} of ${e.stops.size} visited and not reached"
                if (out.isNotEmpty() || h.phase() == Phase.ARRIVED) break
            }
        }
        return out
    }

    @Test
    fun `a stop is reached when the car has been there, and only then`() {
        val wrong = (1..ERRANDS).flatMap { wrongs(it, errorM = listOf(0.0, 3.0, 4.0)[it % 3], courses = it % 4 != 0, silentS = listOf(0, 0, 5, 0, 30)[it % 5], answerS = listOf(0, 0, 2, 0, 0, 4, 0)[it % 7]) }
        assertTrue(wrong.isEmpty(), "${wrong.size} of $ERRANDS errands:\n${wrong.take(10).joinToString("\n")}")
    }

    private companion object {
        val MIDDLE = LatLon(41.2, -78.2)
        const val ERRANDS = 200

        /** So many times the ordinary error is the most a fix has. */
        const val ERROR_LIMIT = 2.5
    }
}
