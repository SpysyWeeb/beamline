package io.github.spysyweeb.beamline.app.location

import io.github.spysyweeb.beamline.location.Heading
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Audit F58 parts 5, 6 (0.1.44, rule K1a): the fast compass sensor runs only while the map follows it and the app is on screen. */
class CompassFeedTest {
    @Test
    fun theSensorRunsOnlyWhileTheMapFollowsTheCompassAndTheAppIsStarted() = runTest {
        var listening = 0
        val headings: () -> Flow<Heading> = {
            flow {
                listening++
                try {
                    emit(Heading(90f, 0L))
                    awaitCancellation()
                } finally {
                    listening--
                }
            }
        }
        val follow = MutableStateFlow(true)
        val visible = MutableStateFlow(true)
        val seen = mutableListOf<Float>()
        val job = launch { compassReadings(follow, visible, headings).collect { seen += it.degrees } }
        runCurrent()
        assertEquals(1, listening, "following the compass, the app on screen")
        visible.value = false
        runCurrent()
        assertEquals(0, listening, "the app left the screen: the sensor stops")
        visible.value = true
        runCurrent()
        assertEquals(1, listening, "back on screen")
        follow.value = false
        runCurrent()
        assertEquals(0, listening, "no longer following the compass")
        assertEquals(listOf(90f, 90f), seen)
        job.cancel()
    }
}
