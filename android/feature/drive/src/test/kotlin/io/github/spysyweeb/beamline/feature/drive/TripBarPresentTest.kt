package io.github.spysyweeb.beamline.feature.drive

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.nav.LiveBanner
import io.github.spysyweeb.beamline.api.nav.ManeuverKind
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.RouteStep
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.feature.drive.Exit24.downsDrive
import io.github.spysyweeb.beamline.feature.drive.Exit24.guiding
import io.github.spysyweeb.beamline.feature.drive.Exit24.newYork
import io.github.spysyweeb.beamline.feature.drive.Exit24.now
import io.github.spysyweeb.beamline.feature.drive.Exit24.present
import io.github.spysyweeb.beamline.feature.drive.Exit24.sheetz
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

/** Rule D3: the trip bar, its clock in America/New_York in 12- and 24-hour form. */
class TripBarPresentTest {

    private val start = guiding(remainingM = 5341.6, remainingS = 12 * 60.0 + 10)

    @Test
    fun `12-hour clock - arrival is now plus the remaining time, in America New_York`() {
        val bar = present(start).guidance!!.tripBar
        assertEquals("Arrive 3:42 PM", bar.arriveText)
        assertEquals("12 min", bar.remainingTimeText)
        assertEquals("3.3 mi", bar.remainingDistanceText)
        assertNull(bar.nextStopText)
        assertTrue(bar.simulated)
    }

    @Test
    fun `24-hour clock follows the phone, not the units`() {
        assertEquals("Arrive 15:42", present(start, units = Exit24.miles24).guidance!!.tripBar.arriveText)
        // metric with the 12-hour clock keeps 3:42 PM (decision 6.32)
        val metric = present(start, units = Exit24.km).guidance!!.tripBar
        assertEquals("Arrive 3:42 PM", metric.arriveText)
        assertEquals("5.3 km", metric.remainingDistanceText)
    }

    @Test
    fun `the zone given is used, not the machine's`() {
        assertEquals("Arrive 2:42 PM", present(start, zone = ZoneId.of("America/Chicago")).guidance!!.tripBar.arriveText)
        assertEquals("Arrive 3:42 PM", present(start, zone = newYork).guidance!!.tripBar.arriveText)
    }

    @Test
    fun `across the end of daylight saving time in New York`() {
        // 2026-11-01 01:50 EDT (05:50 UTC); 20 minutes later it is 01:10 EST
        val beforeChange = Instant.parse("2026-11-01T05:50:00Z").toEpochMilli()
        val trip = guiding(remainingS = 20 * 60.0)
        assertEquals("Arrive 1:10 AM", present(trip, nowEpochMs = beforeChange).guidance!!.tripBar.arriveText)
        assertEquals("Arrive 01:10", present(trip, units = Exit24.miles24, nowEpochMs = beforeChange).guidance!!.tripBar.arriveText)
    }

    @Test
    fun `the arrival clock is rounded to the nearest minute, as the duration is`() {
        val bar = present(guiding(remainingS = 12 * 60.0 + 40)).guidance!!.tripBar
        assertEquals("Arrive 3:43 PM", bar.arriveText)
        assertEquals("13 min", bar.remainingTimeText)
        assertEquals("Arrive 3:30 PM", present(guiding(remainingS = 0.0)).guidance!!.tripBar.arriveText)
        assertEquals("< 1 min", present(guiding(remainingS = 0.0)).guidance!!.tripBar.remainingTimeText)
        assertEquals("Arrive 4:35 PM", present(guiding(remainingS = 3900.0), nowEpochMs = now).guidance!!.tripBar.arriveText)
        assertEquals("1 h 5 min", present(guiding(remainingS = 3900.0)).guidance!!.tripBar.remainingTimeText)
    }

    @Test
    fun `the next stop when it is not the destination`() {
        val stops = listOf(TripStop(sheetz), TripStop(downsDrive))
        val bar = present(guiding(stops = stops, nextStopIndex = 0, toNextStopM = 1609.344)).guidance!!.tripBar
        assertEquals("Stop 1 · 1.0 mi", bar.nextStopText)
        // after the stop: the destination is next, no stop text
        val after = present(guiding(stops = listOf(TripStop(sheetz, reached = true), TripStop(downsDrive)), nextStopIndex = 1)).guidance!!.tripBar
        assertNull(after.nextStopText)
        // numbered as the stops are, reached ones included
        val three = listOf(TripStop(sheetz, reached = true), TripStop(sheetz.copy(name = "Erie Zoo")), TripStop(downsDrive))
        assertEquals("Stop 2 · 4.1 mi", present(guiding(stops = three, nextStopIndex = 1, toNextStopM = 6600.0)).guidance!!.tripBar.nextStopText)
        assertEquals("Stop 2 · 6.6 km", present(guiding(stops = three, nextStopIndex = 1, toNextStopM = 6600.0), units = Exit24.km).guidance!!.tripBar.nextStopText)
    }

    /**
     * Play test P5: far from the installed maps (rule O8: OUTSIDE_INSTALLED_MAPS without Retry, while re-routing) the
     * old route's arrival, times and next stop are not the trip's: the bar says "No route from here" instead.
     */
    @Test
    fun `P5 outside the installed maps the bar says there is no route from here`() {
        val stops = listOf(TripStop(sheetz), TripStop(downsDrive))
        val outside = TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, "You are outside the installed maps. Guidance goes on when you are back on them.", false)
        val bar = present(guiding(phase = Phase.REROUTING, problem = outside, stops = stops, nextStopIndex = 0)).guidance!!.tripBar
        assertEquals("No route from here", bar.noRouteText)
        assertNull(bar.nextStopText)
        // a failed stop change outside the maps keeps Retry (C3), and the bar keeps its times and next stop
        val change = present(guiding(phase = Phase.REROUTING, problem = outside.copy(canRetry = true), stops = stops, nextStopIndex = 0)).guidance!!.tripBar
        assertNull(change.noRouteText)
        assertEquals("Stop 1 · 1.2 mi", change.nextStopText)
        // an ordinary failed re-route, and plain guidance: the bar as it was
        val noRoute = TripProblem(ProblemKind.NO_ROUTE, "No route found from here.", canRetry = true)
        assertNull(present(guiding(phase = Phase.REROUTING, problem = noRoute)).guidance!!.tripBar.noRouteText)
        assertNull(present(guiding()).guidance!!.tripBar.noRouteText)
        assertNull(present(guiding(problem = outside)).guidance!!.tripBar.noRouteText, "only while re-routing")
    }

    @Test
    fun `the Simulated badge only on a simulated drive`() {
        assertTrue(present(guiding(simulated = true)).guidance!!.tripBar.simulated)
        assertFalse(present(guiding(simulated = false)).guidance!!.tripBar.simulated)
    }

    /** A made-up route of six steps: depart, four turns (the banner's maneuvers 1 to 4 of Exit24), the arrival. */
    private val stepped = Exit24.fastest.copy(
        steps = listOf(
            RouteStep(ManeuverKind.DEPART, "Head northeast", listOf("Made-up Rd"), 1200.0, GeoPoint(42.03, -80.13)),
            RouteStep(ManeuverKind.FORK_RIGHT, "Exit 24", listOf("US 19", "Peach St"), 421.6, GeoPoint(42.04, -80.11)),
            RouteStep(ManeuverKind.LEFT, "Turn left", listOf("US 19", "Peach St", "General Strong Vincent Memorial Hwy"), 356.0, GeoPoint(42.045, -80.10)),
            RouteStep(ManeuverKind.RIGHT, "Turn right", listOf("Downs Dr"), 391.0, GeoPoint(42.05, -80.09)),
            RouteStep(ManeuverKind.LEFT, "Turn left", listOf("Made-up Ln"), 0.4, GeoPoint(42.052, -80.08)),
            RouteStep(ManeuverKind.ARRIVE_RIGHT, "Arrive, on the right", emptyList(), 0.0, GeoPoint(42.053, -80.0796)),
        ),
    )

    /**
     * Audit F35 (0.1.43): the trip bar carries the steps still ahead, from the banner's maneuver (BannerView.maneuverIndex,
     * all legs flattened: route.steps has one step per maneuver) to the arrival, in the preview's words.
     */
    @Test
    fun `F35 the trip bar's steps are the route's steps from the banner's maneuver on, as the preview words them`() {
        // the preview's own rows of the same route (item 47), to compare with
        val preview = present(Exit24.choosing(choices = listOf(stepped))).planning!!.steps
        assertEquals(6, preview.size)
        // GUIDING at maneuver 3 (Exit24.rightView): steps 3..end
        val at3 = present(guiding(banner = Exit24.frame3, route = stepped)).guidance!!.tripBar.steps
        assertEquals(preview.drop(3), at3)
        assertEquals(listOf("Turn right onto Downs Dr", "Turn left onto Made-up Ln", "Arrive, on the right"), at3.map { it.text.replace(Presentation.NO_BREAK_SPACE, ' ') })
        assertEquals(listOf("0.2 mi", "", ""), at3.map { it.distanceText })
        // at maneuver 1 (the exit): five steps ahead, the exit first
        assertEquals(preview.drop(1), present(guiding(banner = Exit24.frame1, route = stepped)).guidance!!.tripBar.steps)
        // no banner yet (a start, a new route before its first fix), REROUTING, ARRIVED: none
        assertEquals(emptyList<StepUi>(), present(guiding(banner = null, route = stepped)).guidance!!.tripBar.steps)
        assertEquals(emptyList<StepUi>(), present(guiding(banner = Exit24.frame3, route = stepped, phase = Phase.REROUTING)).guidance!!.tripBar.steps)
        assertEquals(emptyList<StepUi>(), present(guiding(banner = LiveBanner(Exit24.arriveView, 10.0, false), route = stepped, phase = Phase.ARRIVED)).guidance!!.tripBar.steps)
        // a route without steps, or a banner past them: none, nothing guessed
        assertEquals(emptyList<StepUi>(), present(guiding(banner = Exit24.frame3)).guidance!!.tripBar.steps)
        val beyond = LiveBanner(Exit24.rightView.copy(maneuverIndex = 9), 300.0, false)
        assertEquals(emptyList<StepUi>(), present(guiding(banner = beyond, route = stepped)).guidance!!.tripBar.steps)
        // the list above the bar closes by itself 15 s after it opened or was last scrolled
        assertEquals(15_000L, STEPS_OPEN_MS)
    }
}
