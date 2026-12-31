package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** When the phone connects to the comma (docs/architecture.md section 4), on a virtual clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommaConnectorTest {
    private val settings = MutableStateFlow(CommaSettings(on = true, address = "made up"))
    private val allowed = MutableStateFlow(true)
    private val bluetooth = MutableStateFlow(true)
    private val maps = MutableStateFlow(CommaMaps("a", 14, emptyList()))
    private val route = MutableStateFlow<GuidedRoute?>(null)

    /** Each connection asked for: when, with which maps. */
    private val opened = mutableListOf<Pair<Long, String>>()
    private var open = 0
    private var fails = false
    /** What the comma says before a connection fails; null: it is not there. */
    private var says: CommaStatus? = CommaStatus.CONNECTED

    private fun TestScope.connector(): CommaConnector = CommaConnector(settings, allowed, bluetooth, maps, route) { _, m, onStatus ->
        opened += currentTime to m.id
        open++
        try {
            says?.let(onStatus)
            route.first { it == null || fails }
            if (fails) throw IOException("gone")
        } finally {
            open--
        }
    }.also { c ->
        backgroundScope.launch { c.run() }
        runCurrent()
    }

    @Test
    fun nothingOfBluetoothIsAskedWhileTheSwitchIsOff() = runTest {
        settings.value = CommaSettings(on = false, address = "made up")
        route.value = madeUpRoute(1)
        val c = connector()
        assertEquals(0, bluetooth.subscriptionCount.value)
        assertEquals(CommaStatus.OFF, c.status.value)
        settings.value = CommaSettings(on = true)
        runCurrent()
        assertEquals(1, bluetooth.subscriptionCount.value)
        assertEquals(CommaStatus.NOT_CHOSEN, c.status.value)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun connectedOnlyWhileATripIsGuidedAndEverythingIsThere() = runTest {
        val c = connector()
        assertEquals(CommaStatus.NOT_CONNECTED, c.status.value)
        advanceTimeBy(60_000)
        assertTrue(opened.isEmpty(), "no trip, or a simulated one: there is no route")

        fun check(expected: CommaStatus) {
            runCurrent()
            assertEquals(expected, c.status.value)
            assertEquals(if (expected == CommaStatus.CONNECTED) 1 else 0, open, "$expected")
        }
        route.value = madeUpRoute(1)
        check(CommaStatus.CONNECTED)
        bluetooth.value = false
        check(CommaStatus.BLUETOOTH_OFF)
        bluetooth.value = true
        check(CommaStatus.CONNECTED)
        allowed.value = false
        check(CommaStatus.NOT_ALLOWED)
        allowed.value = true
        check(CommaStatus.CONNECTED)
        settings.value = settings.value.copy(on = false)
        check(CommaStatus.OFF)
        settings.value = settings.value.copy(on = true)
        check(CommaStatus.CONNECTED)
        route.value = null
        check(CommaStatus.NOT_CONNECTED)
        route.value = madeUpRoute(2, points = 200_001)
        check(CommaStatus.NOT_CONNECTED)
        route.value = madeUpRoute(3)
        check(CommaStatus.CONNECTED)
    }

    @Test
    fun aFailureIsTriedAgainWithGrowingPauses() = runTest {
        // it says hello and goes before it has taken the route, each time
        fails = true
        route.value = madeUpRoute(1)
        val c = connector()
        advanceTimeBy(100_000)
        assertEquals(listOf(0L, 5_000, 15_000, 35_000, 65_000, 95_000), opened.map { it.first })
        assertEquals(CommaStatus.NOT_CONNECTED, c.status.value)

        // once it had the route the pauses begin at 5 s again
        fails = false
        says = CommaStatus.HAS_ROUTE
        advanceTimeBy(30_000)
        assertEquals(CommaStatus.HAS_ROUTE, c.status.value)
        opened.clear()
        val lost = currentTime
        fails = true
        says = null
        route.value = madeUpRoute(2)
        advanceTimeBy(16_000)
        assertEquals(listOf(5_000L, 15_000), opened.map { it.first - lost })
    }

    @Test
    fun theUserIsToldOnceATripThatTheCommaHasTheRoute() = runTest {
        val status = MutableStateFlow(CommaStatus.NOT_CONNECTED)
        val told = mutableListOf<Boolean>()
        backgroundScope.launch { routeTaken(route, status).collect { told += it } }
        runCurrent()
        fun next(r: GuidedRoute?, s: CommaStatus) {
            route.value = r
            runCurrent()
            status.value = s
            runCurrent()
        }
        next(madeUpRoute(1), CommaStatus.CONNECTED)
        assertEquals(listOf(false), told)
        next(madeUpRoute(1), CommaStatus.HAS_ROUTE)
        assertEquals(listOf(false, true), told)
        // a re-route, and a connection lost and found again
        next(madeUpRoute(2), CommaStatus.CONNECTED)
        next(madeUpRoute(2), CommaStatus.HAS_ROUTE)
        next(madeUpRoute(2), CommaStatus.NOT_CONNECTED)
        next(madeUpRoute(2), CommaStatus.HAS_ROUTE)
        assertEquals(listOf(false, true), told)
        // the next trip
        next(null, CommaStatus.NOT_CONNECTED)
        next(madeUpRoute(3), CommaStatus.HAS_ROUTE)
        assertEquals(listOf(false, true, false, true), told)
    }

    @Test
    fun otherInstalledMapsOpenTheConnectionAnew() = runTest {
        route.value = madeUpRoute(1)
        connector()
        maps.value = CommaMaps("b", 14, emptyList())
        runCurrent()
        assertEquals(listOf("a", "b"), opened.map { it.second })
        assertEquals(1, open)
    }
}
