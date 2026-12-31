package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.Simulation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The guided route for a device beside the phone (docs/comma-link.md): BeamlineNavigationSession.guidedRoute. */
class GuidedRouteTest {

    private val Harness.route: GuidedRoute? get() = session.guidedRoute.value

    @Test
    fun `the route being guided - its line, its maneuvers and the posted limits - and none before and after the trip`() = sessionTest { h ->
        h.planExit24()
        assertNull(h.route, "a planned trip is not guided yet")
        h.send(NavIntent.Start())
        val r = h.route!!
        assertTrue(r.id >= 1)
        assertEquals(Data.exit24.shape, r.shape)
        // depart, keep right for exit 24, left onto Peach St, right onto Downs Dr, arrive
        assertEquals(listOf(1, 23, 15, 10, 4), r.turns.map { it.type })
        assertEquals(EXIT24.maneuverShapeIndex.toList(), r.turns.map { it.shapeIndex })
        assertEquals(r.shape.size - 1, r.limitsKmh.size)
        assertEquals(listOf(89.0, null, 72.0, null), listOf(0, 40, 50, 58).map { r.limitsKmh[it] })
        h.drive(500.0, 600.0)
        assertEquals(r, h.route, "the same route while it is driven")
        h.send(NavIntent.End)
        assertNull(h.route)
    }

    @Test
    fun `none from the arrival on, while the arrival still shows`() = sessionTest { h ->
        h.guideExit24()
        h.drive(500.0, EXIT24.lengthM - 100.0)
        assertNotNull(h.route)
        h.drive(EXIT24.lengthM - 75.0, EXIT24.lengthM)
        assertEquals(Phase.ARRIVED, h.phase())
        assertNull(h.route)
    }

    @Test
    fun `a re-route is a new route with its own id`() = sessionTest { h ->
        h.guideExit24()
        h.drive(500.0, 600.0)
        val before = h.route!!
        for (i in 0 until 5) h.at(625.0 + 25.0 * i, sideM = 80.0)
        assertEquals(Phase.GUIDING, h.phase())
        val after = h.route!!
        assertTrue(after.id > before.id)
        assertTrue(after.shape != before.shape)
    }

    @Test
    fun `a stop added is a new route through it, its legs one after another`() = sessionTest { h ->
        h.guideExit24()
        h.drive(1000.0, 1100.0)
        val before = h.route!!
        h.send(NavIntent.AddStop(PEACH_STOP))
        val after = h.route!!
        assertTrue(after.id > before.id)
        val joint = after.turns.indexOfFirst { it.type in 4..6 }
        assertEquals(after.turns[joint].shapeIndex + 1, after.turns[joint + 1].shapeIndex, "the second leg begins at its own first point")
        assertEquals(after.shape.lastIndex, after.turns.last().shapeIndex)
        assertNull(after.limitsKmh[after.turns[joint].shapeIndex], "no limit on the step between two legs")
    }

    @Test
    fun `a simulated drive is not a route for anyone else, a real trip after it is`() = sessionTest { h ->
        h.guideExit24(Simulation())
        h.advance(3_000)
        assertNull(h.route)
        h.send(NavIntent.End)
        h.guideExit24()
        assertNotNull(h.route)
    }
}
