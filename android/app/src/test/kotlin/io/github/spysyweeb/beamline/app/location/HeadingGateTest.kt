package io.github.spysyweeb.beamline.app.location

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Audit F85 (0.1.43): no magnetic-north heading, none at low accuracy. */
class HeadingGateTest {
    @Test
    fun noHeadingUntilTheDeclinationIsKnown() {
        assertNull(HeadingGate.heading(100f, declinationDeg = null, accuracy = 3))
    }

    @Test
    fun noHeadingWhileTheAccuracyIsLow() {
        assertNull(HeadingGate.heading(100f, declinationDeg = -9f, accuracy = 1))
        assertNull(HeadingGate.heading(100f, declinationDeg = -9f, accuracy = 0))
        assertTrue(HeadingGate.low(1))
        assertFalse(HeadingGate.low(2))
    }

    @Test
    fun aMediumAccuracyHeadingIsTrueNorth() {
        assertEquals(91f, HeadingGate.heading(100f, declinationDeg = -9f, accuracy = 2)!!, 0.001f)
        assertEquals(355f, HeadingGate.heading(5f, declinationDeg = -10f, accuracy = 3)!!, 0.001f)
    }
    /** The review of F85: a rotation vector's HIGH (what Android always reports for it) does not hide a low magnetometer. */
    @Test
    fun theMagnetometersAccuracyCountsNotTheRotationVectors() {
        val a = CompassAccuracy()
        assertFalse(a.low, "nothing reported yet")
        a.onMagnetometer(1)   // SENSOR_STATUS_ACCURACY_LOW: a magnetic mount
        a.onRotationVector(3)
        assertTrue(a.low)
        assertEquals(1, a.accuracy)
        a.onRotationVector(3)
        assertNull(HeadingGate.heading(100f, declinationDeg = -9f, accuracy = a.accuracy), "no heading while it is low")
        a.onMagnetometer(2)
        a.onRotationVector(3)
        assertFalse(a.low, "back to medium")
    }

    /** The review of F85: with no last known position, it is looked up again every 5 s, not on each of 125 events a second. */
    @Test
    fun aMissingLastKnownPositionIsLookedUpAtMostEveryFiveSeconds() {
        var now = 1_000L
        val r = RetryEvery(RetryEvery.LAST_KNOWN_MS) { now }
        var lookups = 0
        repeat(125) {
            now += 8
            if (r.due()) lookups++
        }
        assertEquals(1, lookups, "one in the first second")
        now += 4_000
        assertFalse(r.due(), "not before 5 s")
        now += 1_000
        assertTrue(r.due(), "again after 5 s")
        assertFalse(r.due())
    }
}
