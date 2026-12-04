package io.github.spysyweeb.beamline.feature.states

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** F67: "Free up space" opens Android's storage page, else the storage settings, else says so. */
class StatesLaunchTest {
    @Test
    fun theNextWayOpensWhenOneIsRefused() {
        var opened = false
        assertTrue(firstThatOpens({ throw SecurityException() }, { opened = true }))
        assertTrue(opened, "the second way was tried")
        var second = false
        assertTrue(firstThatOpens({}, { second = true }))
        assertFalse(second, "only the first that opens is used")
        assertFalse(firstThatOpens({ throw SecurityException() }, { throw SecurityException() }), "none opened: the screen says so")
    }
}
