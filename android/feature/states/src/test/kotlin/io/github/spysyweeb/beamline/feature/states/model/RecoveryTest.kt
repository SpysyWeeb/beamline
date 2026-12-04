package io.github.spysyweeb.beamline.feature.states.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * F68 part 4: a second onAppVisible while the first one's recovery still runs must not say "looked for"
 * (it let the map show for a moment before the first-run picker of an unfinished first-run download).
 */
class RecoveryTest {
    @Test
    fun aSecondCallWaitsForTheFirstRecovery() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val r = Recovery {
            calls++
            gate.await()
        }
        val first = launch { r.run() }
        yield() // the first is inside the recovery, waiting
        val second = launch { r.run() }
        repeat(3) { yield() }
        assertFalse(r.done.value, "done before the recovery ended")
        gate.complete(Unit)
        joinAll(first, second)
        assertTrue(r.done.value)
        assertEquals(1, calls, "recovered once")
    }
}
