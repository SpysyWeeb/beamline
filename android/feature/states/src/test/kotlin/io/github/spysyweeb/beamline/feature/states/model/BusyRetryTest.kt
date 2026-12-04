package io.github.spysyweeb.beamline.feature.states.model

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * F68 part 5: while a repair or a removal holds the installer, the download's hand-off is tried again
 * only after a wait, not at every change of the installer's state (each try started the service).
 */
class BusyRetryTest {
    @Test
    fun aRefusedHandOffIsTriedAgainOnlyAfterAWait() {
        val b = BusyRetry(everyMs = 5_000)
        assertEquals(0, b.waitMs(1_000), "the first try at once")
        assertEquals(5_000, b.waitMs(1_000), "the refusal's own change: wait")
        assertEquals(2_000, b.waitMs(4_000))
        assertEquals(0, b.waitMs(6_000), "5 s after the last try")
        assertEquals(5_000, b.waitMs(6_000))
    }

    /**
     * F68 part 5, docs/architecture-downloads.md 6.4 rule 5: the look after the wait always tries. A main-thread
     * timer can end a moment before the clock shows the whole wait, and nothing else wakes a download that waits
     * for a busy installer, so a look that gave up left it waiting until the app was restarted.
     */
    @Test
    fun theLookAfterTheWaitAlwaysTries() = runBlocking {
        val b = BusyRetry(everyMs = 5_000)
        var now = 10_000L
        var tries = 0
        val slept = mutableListOf<Long>()
        b.tryAfterWait({ now }, { slept += it; now += it }) { tries++ }
        assertEquals(1, tries, "the first try at once")
        now = 10_010
        // the timer ends 1 ms before the clock shows the wait
        b.tryAfterWait({ now }, { slept += it; now += it - 1 }) { tries++ }
        assertEquals(listOf(4_990L), slept)
        assertEquals(2, tries, "the look after the wait tried")
        // and that try counts: the next change waits the whole time again
        now += 10
        b.tryAfterWait({ now }, { slept += it; now += it }) { tries++ }
        assertEquals(listOf(4_990L, 4_990L), slept)
        assertEquals(3, tries)
    }
}
