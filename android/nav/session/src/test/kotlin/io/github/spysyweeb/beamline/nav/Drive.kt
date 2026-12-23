package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.Simulation
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.routing.model.LatLon
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File

/** The exit 24 route's line (the route the session guides in these tests). */
val EXIT24 = RouteGeometry(Data.exit24)

/** Along-distance of maneuver [k] of the exit 24 route (1 exit 24, 2 left onto Peach St, 3 right onto Downs Dr, 4 arrive). */
fun m(k: Int) = EXIT24.maneuverAlong[k]

/** A stop on Peach St, 150 m after the left turn (on the route: a 3-stop trip with it has two legs). */
val PEACH_STOP: Place by lazy {
    val p = EXIT24.pointAt(m(2) + 150.0)
    Place("Peach St stop", GeoPoint(RouteSimulator.round6(p.lat), RouteSimulator.round6(p.lon)), PlaceSource.MAP_PIN)
}

/** One session test: a harness on the test's virtual clock, closed at the end; every engine request must be recorded. */
fun sessionTest(rules: GuidanceRules = GuidanceRules.bundled().withoutLead(), puck: Boolean = true, followers: RouteFollowerFactory = GeometricFollowerFactory(),
                dir: File? = null, body: suspend TestScope.(Harness) -> Unit) = runTest {
    val h = Harness(this, dir = dir, rules = rules, puck = puck, followers = followers)
    try {
        body(h)
        h.assertAllRecorded()
    } finally {
        h.close()
    }
}

/** Plans the exit 24 trip and starts guidance (no simulation unless given). */
fun Harness.guideExit24(sim: Simulation? = null) {
    planExit24()
    assertAllRecorded()
    assertEquals(Phase.CHOOSING, phase(), "${state.problem}")
    send(NavIntent.Start(sim))
    assertEquals(Phase.GUIDING, phase(), "${state.problem}")
}

/**
 * A fix [alongM] metres along the exit 24 route, [sideM] metres to its right, now (after
 * [afterMs] of virtual time), with the route's bearing as course unless [bearing] is given.
 */
fun Harness.at(alongM: Double, sideM: Double = 0.0, accuracy: Float = 5f, speed: Float? = 25f, bearing: Double? = null,
               provider: String = "gps", afterMs: Long = 1_000, ageMs: Long = 0, geo: RouteGeometry = EXIT24) {
    if (afterMs > 0) advance(afterMs)
    val p = if (sideM == 0.0) geo.pointAt(alongM) else geo.offset(alongM, sideM)
    gps(p.lat, p.lon, accuracy, speed, (bearing ?: geo.bearingAt(alongM))?.toFloat(), provider, ageMs)
}

/** Fixes every [stepM] metres from [fromM] to [toM], one per second. */
fun Harness.drive(fromM: Double, toM: Double, stepM: Double = 25.0, speed: Float = 25f) {
    var a = fromM
    while (a <= toM + 1e-9) {
        at(a, speed = speed)
        a += stepM
    }
}

/** Side errors as ordinary GPS has them, metres to the right of the route (negative: left), one fix after the other: steadily to one side, or changing. */
val ORDINARY_SIDE_ERRORS = listOf(listOf(3.0), listOf(-3.0), listOf(3.0, -2.0, 4.0, -3.0))

/**
 * Drives [geo], the guided trip's line, from its start until the trip ends, a fix every second with the side errors
 * [sidesM] in turn, and checks what every trip with stops must do: never off the route, every stop reached once, in
 * order and within 60 m of its own end, then ARRIVED at the last one's.
 */
fun Harness.driveTripWithStops(geo: RouteGeometry, sidesM: List<Double>, speed: Float = 15f) {
    val ends = geo.legEndIndex.indices.map { geo.legEndAlong(it) }
    val driven = "with side errors $sidesM m at $speed m/s"
    fun reached() = eventsOf(TripEvent.StopReached::class.java).size + eventsOf(TripEvent.Arrived::class.java).size
    var a = 0.0
    var n = 0
    while (phase() != Phase.ARRIVED && a <= geo.lengthM) {
        val before = reached()
        at(a, sideM = sidesM[n++ % sidesM.size], speed = speed, geo = geo)
        assertTrue(phase() == Phase.GUIDING || phase() == Phase.ARRIVED, "$driven: ${phase()} ${a.toInt()} m along")
        assertTrue(reached() <= before + 1, "$driven: ${reached() - before} stops reached at once ${a.toInt()} m along")
        if (reached() > before) {
            val early = ends[before] - a
            assertTrue(early in -45.0..60.0, "$driven: stop ${before + 1} of ${ends.size} reached ${early.toInt()} m before it")
        }
        a += speed
    }
    assertEquals(Phase.ARRIVED, phase(), driven)
    assertEquals((0 until ends.lastIndex).toList(), eventsOf(TripEvent.StopReached::class.java).map { (it as TripEvent.StopReached).stopIndex }, driven)
}

/** The vehicle's distance along the exit 24 route. */
fun TripState.vehicleAlong(geo: RouteGeometry = EXIT24): Double {
    val v = guidance!!.vehicle!!.point
    return geo.project(LatLon(v.lat, v.lon)).alongM
}

val TripState.u: Int? get() = guidance?.banner?.view?.maneuverIndex
val TripState.shown: Double? get() = guidance?.banner?.distanceM
