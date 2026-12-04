package io.github.spysyweeb.beamline.app.map

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Audit F62 parts 1-3 (0.1.44, rules K1, K4): was a touch a drag? Each list below is what MapLibre 13.7.1 reported for
 * a touch on an Android emulator (MapLibreControllerDeviceTest.whatMapLibreReportsForEachGesture logs it), word for
 * word, replayed callback for callback as PackMap passes them on: `moveBegin p=2` (or more), `scaleBegin` and
 * `rotateBegin` call paired(); `move p=N ... dx dy` calls moved(N, dx, dy); `started reason=1` (REASON_API_GESTURE)
 * calls userMoveStarted(); `started reason=3` (an animation) nothing; `idle` calls rested(zoom). `down` (a first
 * finger on the map, from the MapView's own touch events) calls touchDown().
 */
class GestureWatchTest {
    private val z = 16.0

    private fun replay(record: String, w: GestureWatch = GestureWatch()): List<GestureWatch.End?> {
        val ends = mutableListOf<GestureWatch.End?>()
        for (line in record.split(", ")) {
            val p = line.substringAfter("p=", "").substringBefore(' ').toIntOrNull()
            fun num(key: String) = line.substringAfter(" $key=").substringBefore(' ').toFloat()
            when {
                line.startsWith("moveBegin ") -> if (p!! >= 2) w.paired()
                line.startsWith("move ") -> w.moved(p!!, num("dx"), num("dy"))
                line == "scaleBegin" || line == "rotateBegin" -> w.paired()
                line == "started reason=1" -> w.userMoveStarted()
                line == "started reason=3" -> Unit
                line == "idle" -> ends += w.rested(z)
                line == "down" -> w.touchDown()
                else -> error("not in the record: $line")
            }
        }
        return ends
    }

    @Test
    fun aOneFingerDragIsADrag() {
        val a = "moveBegin p=1, move p=1 d=10.0 dx=0.0 dy=-10.0, started reason=1, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, idle"
        assertEquals(listOf(GestureWatch.End(true, z)), replay(a))
    }

    @Test
    fun bAnEvenPinchIsNotADrag() {
        assertEquals(listOf(GestureWatch.End(false, z)), replay("moveBegin p=2, scaleBegin, started reason=1, idle"))
    }

    @Test
    fun b2APinchWithOneFingerHeldStillIsNotADrag() {
        assertEquals(listOf(GestureWatch.End(false, z)), replay("scaleBegin, started reason=1, idle"))
    }

    @Test
    fun b3APinchWhoseFirstFingerSlippedIsNotADrag() {
        assertEquals(listOf(GestureWatch.End(false, z)),
            replay("moveBegin p=1, move p=1 d=5.0 dx=0.0 dy=-5.0, started reason=1, scaleBegin, idle"))
    }

    @Test
    fun cATwoFingerTurnIsNotADrag() {
        val c = "moveBegin p=2, rotateBegin, move p=2 d=0.0 dx=-0.0 dy=0.0, started reason=1, move p=2 d=0.0 dx=0.0 dy=0.0, " +
            "move p=2 d=0.0 dx=0.0 dy=-0.0, move p=2 d=0.0 dx=0.0 dy=0.0, idle"
        assertEquals(listOf(GestureWatch.End(false, z)), replay(c))
    }

    @Test
    fun dADoubleTapIsNotADrag() {
        assertEquals(listOf(GestureWatch.End(false, z)), replay("started reason=1, idle"))
    }

    @Test
    fun eADragThatStoppedAnEaseIsADragAndTheEasesIdleReportsNothing() {
        val e = "started reason=3, idle, moveBegin p=1, move p=1 d=10.0 dx=0.0 dy=-10.0, started reason=1, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, move p=1 d=10.0 dx=0.0 dy=-10.0, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, idle"
        assertEquals(listOf(null, GestureWatch.End(true, z)), replay(e))
    }

    @Test
    fun aLoneFingerThatCarriesTheMapOnAfterAPinchIsADrag() {
        val w = GestureWatch()
        w.moved(2, 3f, 10f)
        w.userMoveStarted()
        w.moved(1, 0f, 30f)
        assertEquals(GestureWatch.End(true, 17.5), w.rested(17.5))
    }

    @Test
    fun aRestWithoutAUsersMoveReportsNothingAndForgetsItsMoves() {
        val w = GestureWatch()
        w.moved(1, 0f, 50f)
        w.paired()
        assertNull(w.rested(17.0))
        w.userMoveStarted()
        assertEquals(GestureWatch.End(false, 17.0), w.rested(17.0))
    }

    /**
     * Audit F62 parts 1, 2: a slow two-finger touch that moved nothing (its span grew slower than MapLibre's 0.6 dp a
     * millisecond, its middle point still: `moveBegin p=2` only, no camera move and no idle) leaves no pair behind. The
     * next touch, one finger carrying the map 20 dp, is a drag.
     */
    @Test
    fun aPairThatMovedNothingIsForgottenWhenTheNextTouchBegins() {
        val w = GestureWatch()
        assertEquals(emptyList<GestureWatch.End?>(), replay("down, moveBegin p=2", w))
        assertEquals(listOf(GestureWatch.End(true, z)), replay("down, moveBegin p=1, move p=1 d=10.0 dx=0.0 dy=-10.0, started reason=1, " +
            "move p=1 d=10.0 dx=0.0 dy=-10.0, idle", w))
    }

    /** A touch-down while a fling of the touch before still runs: the idle it causes ends that touch, as it was. */
    @Test
    fun aFlingStillRunningAtTheNextTouchEndsAsItsOwnTouch() {
        val w = GestureWatch()
        assertEquals(listOf(GestureWatch.End(false, z)), replay("moveBegin p=2, scaleBegin, started reason=1, down, idle", w))
        assertEquals(listOf(GestureWatch.End(true, z)), replay("moveBegin p=1, move p=1 d=10.0 dx=0.0 dy=-10.0, started reason=1, idle", w))
    }

    /**
     * Audit F62 part 3 (rule K4): fingers held on the map are repeated as the user's gesture only while a move MapLibre
     * announced goes on. A touch that moved nothing (a slow two-finger touch, held) is not a gesture: repeated, it ended
     * following with no end to give it back.
     */
    @Test
    fun onlyAMoveMapLibreAnnouncedIsRepeated() {
        val w = GestureWatch()
        w.touchDown()
        w.paired()
        assertEquals(false, w.userMoving, "a pair, no camera move")
        w.userMoveStarted()
        assertEquals(true, w.userMoving, "the camera moves")
        w.rested(z)
        assertEquals(false, w.userMoving, "at rest")
    }
}
