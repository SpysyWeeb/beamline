package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.location.Clock
import io.github.spysyweeb.beamline.location.Fix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The app's link against the comma's own code: connects to 127.0.0.1:COMMA_LINK_PORT, guides the made-up trip of
 * COMMA_LINK_ROUTE (a JSON file with the keys of a ROUTE payload) and answers tiles from the map file COMMA_LINK_PACK until
 * the other side closes. Run it with `--rerun`: Gradle does not see that the variables changed.
 */
@EnabledIfEnvironmentVariable(named = "COMMA_LINK_PORT", matches = "\\d+")
class CommaLinkCrossTest {
    private fun env(name: String): String = checkNotNull(System.getenv(name)) { "$name is not set" }

    @Test
    fun theCommaTakesTheRouteAndItsTiles() {
        val route = guidedRoute(Json.parseToJsonElement(File(env("COMMA_LINK_ROUTE")).readText()).jsonObject)
        val start = route.shape.first()
        val clock = Clock { System.nanoTime() / 1_000_000 }
        val statuses = CopyOnWriteArrayList<CommaStatus>()
        val link = CommaLink(
            TcpSocket(env("COMMA_LINK_PORT").toInt()), 50, CommaMaps("c0ffee", 14, listOf(env("COMMA_LINK_PACK"))), MutableStateFlow(route),
            MutableStateFlow(Fix(start.lat, start.lon, 4f, clock.elapsedMs() - 100, 0f, null, "gps")), clock,
        ) { statuses += it }
        val end = try {
            runBlocking { link.run() }
            null
        } catch (e: IOException) {
            e
        }
        println("the comma closed the connection: ${end?.javaClass?.simpleName}; $statuses")
        assertFalse(end == null || end is BadFrame, "it must end because the other side closed it")
        assertEquals(CommaStatus.HAS_ROUTE, statuses.last())
    }
}
