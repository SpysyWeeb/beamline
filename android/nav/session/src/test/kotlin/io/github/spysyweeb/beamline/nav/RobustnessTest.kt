package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.RouteOptions
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.routing.banner.BannerRules
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * What the session does when something underneath it fails: it must never end the app in the
 * middle of a drive (an exception on the session's thread would), and it must never be left half
 * way (a pack-change hold taken, a busy flag for ever). docs/architecture.md 1.2, 2.4, 3.
 */
class RobustnessTest {

    /** A follower that throws on its [failAt]th update (a stand-in for a native follower's error). */
    private class FailOn(val inner: RouteFollower, val failAt: Int) : RouteFollower by inner {
        var n = 0
        override fun update(fix: Fix): FollowerProgress {
            if (++n == failAt) throw IllegalStateException("follower failed")
            return inner.update(fix)
        }
    }

    @Test
    fun `a follower that fails on one fix does not end guidance - the next fixes are handled`() = sessionTest(
        followers = { r, rules -> FailOn(GeometricFollower(r.route, rules), failAt = 3) },
    ) { h ->
        h.guideExit24()
        h.drive(500.0, 600.0)                                 // five fixes; the third one fails in the follower
        assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures, "caught, class name only")
        h.session.core.failures.clear()
        assertEquals(Phase.GUIDING, h.phase())
        assertEquals(600.0, h.state.vehicleAlong(), 1.0, "the fixes after it moved the vehicle")
        h.drive(625.0, 700.0)
        assertEquals(700.0, h.state.vehicleAlong(), 1.0)
    }

    @Test
    fun `a follower that cannot be made from the route refuses Start with ENGINE and releases the hold`() = sessionTest(
        followers = { _, _ -> throw IllegalArgumentException("no follower for this answer") },
    ) { h ->
        h.planExit24()
        h.send(NavIntent.Start())
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
        assertTrue(h.state.problem!!.canRetry)
        assertEquals(false, h.state.replanning)
        assertEquals(1, h.holds)
        assertEquals(1, h.released, "the pack-change hold is given back")
        assertNull(h.store.load())
        assertTrue(h.session.core.failures.isEmpty(), "an expected failure, handled where it happens")
    }

    @Test
    fun `a simulated drive with an unknown script name is refused before guidance starts`() = sessionTest { h ->
        h.planExit24()
        h.send(NavIntent.Start(io.github.spysyweeb.beamline.api.nav.Simulation(scriptName = "wrongtrun")))
        assertEquals(Phase.CHOOSING, h.phase())
        assertEquals("There is no simulated drive with that name.", h.state.problem!!.text)
        assertEquals(0, h.holds, "no hold taken")
        assertNull(h.store.load())
        h.send(NavIntent.Start(io.github.spysyweeb.beamline.api.nav.Simulation(scriptName = "wrongturn")))
        assertEquals(Phase.GUIDING, h.phase(), "a known name starts")
    }

    @Test
    fun `a trip json that cannot be written does not stop guidance`() = runTest {
        val dir = Files.createTempDirectory("nav-unwritable").toFile()
        val blocker = File(dir, "not-a-folder").apply { writeText("x") }   // trip.json's folder is a file: every write fails
        val h = Harness(this, dir = dir, tripFile = File(blocker, "trip.json"))
        try {
            h.guideExit24()
            assertEquals(Phase.GUIDING, h.phase())
            assertTrue(h.session.core.tripWriteFailures >= 1, "the write at Start failed")
            h.drive(500.0, 500.0 + 25.0 * 35)                  // past a resume.refresh_s rewrite
            assertEquals(Phase.GUIDING, h.phase())
            assertTrue(h.session.core.tripWriteFailures >= 2)
            h.send(NavIntent.End)
            assertEquals(Phase.IDLE, h.phase())
            assertEquals(1, h.released)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `P5 close while Start waits for the engine gives the pack-change hold back and guides nothing`() = sessionTest { h ->
        h.planExit24()
        h.routingGate.gated = true                             // the OSRM answer has not come yet
        h.send(NavIntent.Start())
        assertEquals(1, h.holds)
        assertEquals(0, h.released)
        h.session.close()
        h.run()
        h.routingGate.release()                                // the engine work that was waiting runs (and the engine closes)
        h.run()
        h.advance(2_000)
        assertEquals(1, h.released, "the hold Start took is given back: installs are not refused for ever")
        assertEquals(Phase.CHOOSING, h.phase(), "no guidance begins after close")
        assertNull(h.store.load())
    }

    @Test
    fun `R3 close while Resume waits for the engine gives the pack-change hold back - trip json stays`() = runTest {
        val dir = Files.createTempDirectory("close-resume").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(TripSnapshot(wall - 60_000L, listOf(TripStop(Data.DOWNS_DRIVE)), "simpler", RouteOptions()))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            h.gps(Data.EXIT24_ORIGIN.point.lat, Data.EXIT24_ORIGIN.point.lon, 8f, 10f, 57f)
            h.routingGate.gated = true
            h.send(NavIntent.Resume)
            assertEquals(1, h.holds)
            h.session.close()
            h.run()
            h.routingGate.release()
            h.run()
            h.advance(2_000)
            assertEquals(1, h.released, "the hold Resume took is given back")
            assertEquals(Phase.RESUME_OFFERED, h.phase(), "no guidance begins after close")
            assertNotNull(h.store.load(), "kept for the next start (R2)")
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `close releases the hold, stops the drive and closes the engine - trip json stays for the resume offer`() = sessionTest { h ->
        h.guideExit24()
        h.drive(500.0, 550.0)
        val handled = h.rows.size
        h.close()
        assertEquals(1, h.released)
        assertTrue(h.engine.closed >= 1, "the engine is closed on the routing thread")
        h.at(600.0)
        h.advance(5_000)
        assertEquals(handled, h.rows.size, "no fix handled after close")
        assertNotNull(h.store.load(), "kept: the next start of the app offers to resume (R2)")
        h.send(NavIntent.End)                                  // ignored after close
        assertEquals(Phase.GUIDING, h.phase())
    }

    // ---------------------------------------------------------------------------------- audit F82, F37

    @Test
    fun `settings that cannot be written do not stop a trip - PlanTo with a stored type that is not offered plans`() = runTest {
        val dir = Files.createTempDirectory("nav-settings").toFile()
        File(dir, "settings.json").writeText("{\"route_type\":\"eco\"}")
        File(dir, "settings.json.tmp").mkdirs()                // the store writes there first: every write fails (a full disk)
        val h = Harness(this, dir = dir)
        try {
            assertEquals("eco", h.settings.settings.value.routeType)
            h.planExit24()
            assertEquals(Phase.CHOOSING, h.phase(), "${h.state.problem}")
            assertEquals("fastest", h.state.routeType, "Eco is not offered: the default type")
            assertTrue(h.state.choices.isNotEmpty())
            assertEquals("eco", h.settings.settings.value.routeType, "the write failed: the stored value stays")
            assertTrue(h.session.core.failures.isNotEmpty(), "counted")
            assertTrue(h.session.core.failures.all { it.endsWith("Exception") && !it.contains(' ') }, "class names only: ${h.session.core.failures}")
            h.session.core.failures.clear()
            h.send(NavIntent.Start())
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            h.session.core.failures.clear()
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /** Banner rules whose road-name table fails while [broken]: a route the card code cannot read (audit F37). */
    private class BreakableRules {
        var broken = false
        private val base = BannerRules.bundled()
        val rules: BannerRules = base.copy(roadAbbreviations = object : Map<String, String> by base.roadAbbreviations {
            override fun get(key: String): String? = if (broken) throw IllegalStateException("no card") else base.roadAbbreviations[key]
        })
    }

    @Test
    fun `a plan whose cards cannot be made ends CHOOSING with a problem Retry can clear, never PLANNING for ever`() = runTest {
        val r = BreakableRules()
        val h = Harness(this, bannerRules = r.rules)
        try {
            r.broken = true
            h.planExit24()
            assertEquals(Phase.CHOOSING, h.phase(), "planning ended")
            assertFalse(h.state.replanning)
            assertTrue(h.state.choices.isEmpty())
            assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
            assertEquals("The route could not be planned.", h.state.problem!!.text)
            assertTrue(h.state.problem!!.canRetry)
            assertTrue(h.session.core.failures.isNotEmpty() && h.session.core.failures.all { it == IllegalStateException::class.java.name },
                "${h.session.core.failures}")
            h.session.core.failures.clear()
            r.broken = false
            h.send(NavIntent.Retry)
            h.advance(1_000)
            assertEquals(Phase.CHOOSING, h.phase())
            assertTrue(h.state.choices.isNotEmpty())
            assertNull(h.state.problem)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    /**
     * Audit F37 and F89 part 4 (rule C3): a change that fails unexpectedly is undone, and its notice offers Retry only while a
     * re-route runs, the one phase in which Retry does something.
     */
    @Test
    fun `a change that fails unexpectedly offers Retry only while a re-route runs`() = runTest {
        var closeFails = false
        // the guided route's follower fails when it is closed for the changed route: the new route cannot be installed
        val h = Harness(this, followers = { route, rules ->
            object : RouteFollower by GeometricFollower(route.route, rules) {
                override fun close() {
                    if (closeFails) throw IllegalStateException("follower close failed")
                }
            }
        })
        try {
            h.guideExit24()
            h.drive(1000.0, 1100.0)
            closeFails = true
            h.send(NavIntent.AddStop(PEACH_STOP))
            assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures)
            h.session.core.failures.clear()
            assertEquals(Phase.GUIDING, h.phase())
            assertEquals(1, h.state.stops.size, "undone")
            assertFalse(h.state.replanning)
            assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
            assertFalse(h.state.problem!!.canRetry, "in GUIDING the button would do nothing")
            // the same while a re-route runs (Reroute, its answer held back): Retry asks the re-route again
            h.routingGate.gated = true
            h.send(NavIntent.Reroute)
            assertEquals(Phase.REROUTING, h.phase())
            h.send(NavIntent.AddStop(PEACH_STOP))
            h.routingGate.release()
            h.run()
            closeFails = false
            assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures)
            h.session.core.failures.clear()
            assertEquals(Phase.REROUTING, h.phase())
            assertEquals(1, h.state.stops.size, "undone")
            assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
            assertTrue(h.state.problem!!.canRetry, "Retry asks the re-route again")
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `a re-route whose answer cannot be guided counts as a failed attempt and is asked again after retry_s`() = runTest {
        var closes = 0
        // the follower of the first route fails once when it is closed for the new route
        val h = Harness(this, followers = { route, rules ->
            object : RouteFollower by GeometricFollower(route.route, rules) {
                override fun close() {
                    if (++closes == 1) throw IllegalStateException("follower close failed")
                }
            }
        })
        try {
            h.guideExit24()
            h.drive(500.0, 600.0)
            val routeId = h.state.guidance!!.route.id
            for (i in 0 until 5) h.at(625.0 + 25.0 * i, sideM = 80.0)   // off I-90: re-routed (OffRouteTest.leaveI90)
            assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures)
            h.session.core.failures.clear()
            assertEquals(Phase.REROUTING, h.phase())
            assertFalse(h.state.replanning, "not left working for ever")
            assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
            assertEquals(1, h.state.guidance!!.rerouteAttempts)
            assertEquals(1, h.eventsOf(TripEvent.RerouteFailed::class.java).size)
            assertEquals(routeId, h.state.guidance!!.route.id)
            // still off the route: asked again after reroute.retry_s (O7), from where the car is then (OffRouteTest O4's point)
            var s = 0
            while (h.phase() == Phase.REROUTING && s++ < 20) h.at(1000.0, sideM = 250.0)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            assertTrue(s >= 14, "after retry_s, not at once ($s s)")
            assertEquals(1, h.eventsOf(TripEvent.RouteReplaced::class.java).size)
            assertFalse(h.state.replanning)
            assertNull(h.state.problem)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }

    @Test
    fun `a Resume that fails half way is offered again with a problem, and Continue works again`() = runTest {
        val dir = Files.createTempDirectory("resume-fails").toFile()
        val wall = 1_763_280_000_000L
        TripStore(File(dir, "trip.json")).save(TripSnapshot(wall - 60_000L, listOf(TripStop(Data.DOWNS_DRIVE)), "fastest", RouteOptions()))
        val h = Harness(this, dir = dir, wallStartMs = wall)
        try {
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            h.gps(Data.EXIT24_ORIGIN.point.lat, Data.EXIT24_ORIGIN.point.lon, 8f, 10f, 57f)
            h.holdThrows = true
            h.send(NavIntent.Resume)
            h.advance(500)
            assertEquals(listOf(IllegalStateException::class.java.name), h.session.core.failures)
            h.session.core.failures.clear()
            assertEquals(Phase.RESUME_OFFERED, h.phase())
            assertFalse(h.state.replanning, "Continue is not left off for ever")
            assertEquals(ProblemKind.ENGINE, h.state.problem!!.kind)
            assertTrue(h.state.problem!!.canRetry)
            h.holdThrows = false
            h.gps(Data.EXIT24_ORIGIN.point.lat, Data.EXIT24_ORIGIN.point.lon, 8f, 10f, 57f)
            h.send(NavIntent.Resume)
            h.advance(500)
            assertEquals(Phase.GUIDING, h.phase(), "${h.state.problem}")
            assertEquals(1, h.holds)
            h.assertAllRecorded()
        } finally {
            h.close()
        }
    }
}
