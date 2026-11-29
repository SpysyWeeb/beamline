package io.github.spysyweeb.beamline.feature.drive

import io.github.spysyweeb.beamline.api.nav.LaneArrow
import io.github.spysyweeb.beamline.api.nav.LaneMark
import io.github.spysyweeb.beamline.api.nav.ManeuverKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The lane strip (the owner, 2026-11-25; docs/next-round.md item 45). */
class LaneStripTest {
    private fun lane(mark: LaneMark, vararg a: LaneArrow, used: LaneArrow? = null) = LaneUi(a.toSet(), mark, used)

    @Test
    fun `the strip is for a choice of lanes, the small row for none`() {
        val pick = listOf(lane(LaneMark.NOT_FOR_ROUTE, LaneArrow.LEFT), lane(LaneMark.BEST, LaneArrow.THROUGH))
        assertTrue(laneChoice(pick))
        assertFalse(laneChoice(listOf(lane(LaneMark.BEST, LaneArrow.THROUGH), lane(LaneMark.ALLOWED, LaneArrow.THROUGH))), "every lane goes")
        assertFalse(laneChoice(listOf(lane(LaneMark.NOT_FOR_ROUTE, LaneArrow.LEFT))), "no lane goes: nothing to pick")
    }

    @Test
    fun `a lane of several arrows draws the one the route uses apart from the others`() {
        // Parade St at the Pine Ave fork: "left;slight_left", the route bearing left
        val (used, other) = DriveIcons.laneSplit(setOf(LaneArrow.LEFT, LaneArrow.SLIGHT_LEFT), LaneArrow.SLIGHT_LEFT)
        assertNotNull(other)
        assertEquals(3, used.root.size, "the stem and the bear-left arrow (shaft and head)")
        assertEquals(2, other!!.root.size, "the left arrow (shaft and head)")
        // straight or right, the route straight: the through arrow's upper half is the used part
        val (through, right) = DriveIcons.laneSplit(setOf(LaneArrow.THROUGH, LaneArrow.RIGHT), LaneArrow.THROUGH)
        assertEquals(3, through.root.size)
        assertEquals(2, right!!.root.size)
    }

    @Test
    fun `one arrow, or none used, is the whole lane as before`() {
        assertNull(DriveIcons.laneSplit(setOf(LaneArrow.LEFT), LaneArrow.LEFT).second)
        assertNull(DriveIcons.laneSplit(setOf(LaneArrow.LEFT, LaneArrow.THROUGH), null).second)
        assertNull(DriveIcons.laneSplit(setOf(LaneArrow.LEFT, LaneArrow.THROUGH), LaneArrow.RIGHT).second, "a used arrow the lane lacks")
        assertEquals(DriveIcons.lane(setOf(LaneArrow.LEFT)), DriveIcons.laneSplit(setOf(LaneArrow.LEFT), LaneArrow.LEFT).first)
    }

    /** Two lanes, the left one best: a choice, so the strip (made-up). */
    private val pick = listOf(LaneUi(setOf(LaneArrow.LEFT), LaneMark.BEST, LaneArrow.LEFT), LaneUi(setOf(LaneArrow.THROUGH), LaneMark.NOT_FOR_ROUTE, null))

    private fun banner(index: Int?, distanceM: Double) = BannerUi(
        ManeuverKind.LEFT, null, "", "Turn left", "onto Made-up St", null, null, pick, laneDistanceM = distanceM, maneuverIndex = index,
    )

    /**
     * Audit F35 (0.1.43): two maneuvers in a row with the same words ("Turn left onto Made-up St" twice, a block apart)
     * are two strips: the second's bar starts empty where its lanes appear and its arrow glows again (it started part
     * filled from the first one's start, with no glow).
     */
    @Test
    fun `F35 same words at consecutive maneuvers - the second strip starts empty`() {
        val first = banner(4, 300.0)
        val second = banner(5, 100.0)
        assertNotEquals(laneStripKey(first), laneStripKey(second), "the index tells them apart")
        val bar = LaneProgress()
        assertEquals(0f, bar.update(laneStripKey(first), 300.0)!!, 1e-6f)
        assertEquals(0.6f, bar.update(laneStripKey(first), 120.0)!!, 1e-6f)
        val starts = bar.starts
        // the next maneuver's lanes, shown at once at 100 m: its own bar from there
        assertEquals(0f, bar.update(laneStripKey(second), 100.0)!!, 1e-6f, "starts empty, not part filled")
        assertEquals(starts + 1, bar.starts, "the glow replays")
        assertEquals(0.5f, bar.update(laneStripKey(second), 50.0)!!, 1e-6f)
        // the same maneuver drawn again with the same distance changes nothing
        assertEquals(0.5f, bar.update(laneStripKey(second), 50.0)!!, 1e-6f)
        assertEquals(starts + 1, bar.starts)
    }

    /**
     * Audit F35: a live distance that grows by more than 1 m (a U-turn, or a maneuver whose index is not known) starts
     * the bar again from it and replays the glow; a metre or less (what is left of GPS jitter) does not.
     */
    @Test
    fun `F35 a growing distance starts the strip again`() {
        val key = laneStripKey(banner(null, 300.0))
        val bar = LaneProgress()
        bar.update(key, 300.0)
        assertEquals(0.5f, bar.update(key, 150.0)!!, 1e-6f)
        val starts = bar.starts
        // a metre of jitter: the bar stays where it is (start still 300 m)
        assertEquals(1.0f - 151.0f / 300.0f, bar.update(key, 151.0)!!, 1e-6f)
        assertEquals(starts, bar.starts)
        // the distance grows by 70 m: the bar starts again from 221 m
        assertEquals(0f, bar.update(key, 221.0)!!, 1e-6f)
        assertEquals(starts + 1, bar.starts)
        assertEquals(0.5f, bar.update(key, 110.5)!!, 1e-6f)
        // no distance: no bar, nothing changes
        assertNull(bar.update(key, null))
        assertEquals(0.75f, bar.update(key, 55.25)!!, 1e-6f)
        assertEquals(starts + 1, bar.starts)
    }
}
