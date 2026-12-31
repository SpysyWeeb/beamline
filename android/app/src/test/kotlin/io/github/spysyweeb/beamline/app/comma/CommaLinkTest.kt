package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.location.Clock
import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.InflaterInputStream
import kotlin.random.Random

/** The phone's side of the link (docs/comma-link.md) with a made-up comma at the other end of a connection on this computer. */
class CommaLinkTest {
    @TempDir
    lateinit var tmp: File

    private val route = MutableStateFlow<GuidedRoute?>(null)
    private val statuses = CopyOnWriteArrayList<CommaStatus>()
    @Volatile
    private var laterMs = 0L
    private val clock = Clock { System.nanoTime() / 1_000_000 + laterMs }
    private val fix = MutableStateFlow<Fix?>(Fix(40.44, -80.0, 4f, clock.elapsedMs() - 100, 10f, 0f, "gps"))

    /** The comma's end: reads the phone's frames one after another. */
    private inner class Comma(server: ServerSocket) {
        private val socket = server.accept().apply { soTimeout = 5_000 }
        private val input = DataInputStream(socket.getInputStream())

        fun next(): CommaFrame = CommaFrames.read(input)
        fun next(type: Int): JsonObject = next().also { assertEquals(type, it.type) }.json()
        fun say(type: Int, json: String) = CommaFrames.write(socket.getOutputStream(), type, json.toByteArray())
        /** A frame read in parts, with a pause after each. */
        fun nextSlowly(pause: () -> Unit): JsonObject {
            val bytes = ByteArray(input.readInt())
            for (from in bytes.indices step 40_000) {
                input.readFully(bytes, from, minOf(40_000, bytes.size - from))
                pause()
            }
            return CommaFrame(bytes[0].toInt(), bytes.copyOfRange(1, bytes.size)).json()
        }
        fun raw(bytes: ByteArray) = socket.getOutputStream().write(bytes)
        fun closed(): Boolean = try {
            input.read() < 0
        } catch (_: SocketException) {
            true
        }

        /** Both HELLOs, then the first route and state. */
        fun begin(): JsonObject {
            assertEquals("beamline", next(CommaFrames.HELLO).text("app"))
            say(CommaFrames.HELLO, """{"v":1,"app":"comma"}""")
            val r = next(CommaFrames.ROUTE)
            assertEquals(r["id"], next(CommaFrames.STATE)["route"])
            return r
        }
    }

    private fun CommaFrame.json() = Json.parseToJsonElement(
        (if (type == CommaFrames.ROUTE) InflaterInputStream(payload.inputStream()).readBytes() else payload).toString(Charsets.UTF_8)).jsonObject

    private fun link(maps: List<String>, body: suspend CoroutineScope.(Comma, Deferred<Unit>) -> Unit) = runBlocking {
        // small buffers: what the phone has written and the comma has not read yet is a tile or two
        ServerSocket().use { server ->
            server.receiveBufferSize = 4_096
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            supervisorScope {
                val link = CommaLink(TcpSocket(server.localPort, sendBuffer = 4_096), 50, CommaMaps("3f9a00", 14, maps), route,
                    fix, clock) { statuses += it }
                val running = async(Dispatchers.Default) { link.run() }
                withContext(Dispatchers.IO) { withTimeout(20_000) { body(Comma(server), running) } }
            }
        }
    }

    private suspend fun Deferred<Unit>.failure(): Throwable? = try {
        await()
        null
    } catch (e: Exception) {
        e
    }

    @Test
    fun theRouteAndEveryNewOneThenTheStateEachSecondUntilTheTripEnds() = link(emptyList()) { comma, running ->
        route.value = madeUpRoute(7)
        assertEquals("7", comma.begin().text("id"))
        comma.say(99, "something newer") // an unknown type is skipped
        comma.say(CommaFrames.ROUTE_OK, """{"id":7}""")
        val from = clock.elapsedMs()
        repeat(2) { assertEquals("7", comma.next(CommaFrames.STATE).text("route")) }
        assertTrue(clock.elapsedMs() - from in 1_500..3_900, "one state a second")
        assertEquals(CommaStatus.HAS_ROUTE, statuses.last())

        route.value = madeUpRoute(8)
        val changed = clock.elapsedMs()
        assertEquals("8", comma.next(CommaFrames.ROUTE).text("id"))
        val state = comma.next(CommaFrames.STATE)
        assertEquals("8", state.text("route"))
        assertEquals("-80000000", state.getValue("fix").jsonObject.text("lon"))
        assertTrue(clock.elapsedMs() - changed < 800, "at once")
        assertEquals(CommaStatus.CONNECTED, statuses.last(), "the comma has not taken the new one yet")

        // positions that come faster than one a second: none waits for the second to be over
        for (k in 1..5) {
            val moved = clock.elapsedMs()
            fix.value = Fix(40.44, -80.0 + k / 1e4, 4f, moved - 100, 10f, 0f, "gps")
            assertEquals("${-80_000_000 + k * 100}", comma.next(CommaFrames.STATE).getValue("fix").jsonObject.text("lon"))
            assertTrue(clock.elapsedMs() - moved < 400, "at once")
        }

        route.value = null
        assertEquals(JsonNull, comma.next(CommaFrames.STATE)["route"])
        assertTrue(comma.closed())
        assertEquals(null, running.failure(), "a trip that ends is no failure")
    }

    /** A thousand tiles take a while over Bluetooth: states and a new route go out between two of them, and a new list replaces the rest. */
    @Test
    fun neitherAStateNorANewRouteWaitsForTheTiles() {
        val first = PmTiles.tileId(14, TileXY(4550, 6172))
        val roads = layer("roads", Random(1).nextBytes(20_000))
        val map = writeMap(File(tmp, "m"), listOf(Stretch(first, 1, roads))).path
        link(listOf(map)) { comma, running ->
            /** The frame of [type] that comes after a few tiles at most: those already on their way. */
            fun soon(type: Int): JsonObject = generateSequence { comma.next() }.take(20).first { f ->
                assertTrue(f.type == type || f.type == CommaFrames.TILE, "type ${f.type}")
                f.type == type
            }.json()

            route.value = madeUpRoute(7)
            comma.begin()
            comma.say(CommaFrames.TILES_WANTED, """{"tiles":[${List(300) { "[4550,6172]" }.joinToString()}]}""")
            repeat(20) { assertEquals(CommaFrames.TILE, comma.next().type) }
            Thread.sleep(1_100)
            assertEquals("7", soon(CommaFrames.STATE).text("route"))
            route.value = madeUpRoute(8)
            assertEquals("8", soon(CommaFrames.ROUTE).text("id"))
            assertEquals("8", comma.next(CommaFrames.STATE).text("route"))

            comma.say(CommaFrames.TILES_WANTED, """{"tiles":[[1,2],[4550,6172]]}""")
            val answers = generateSequence { comma.next() }.filter { it.type == CommaFrames.TILE }.map { it.payload }
                .dropWhile { ByteBuffer.wrap(it).int == 4550 }.take(2).toList()
            assertEquals("000000010000000201", answers[0].hex(), "no map has it")
            assertArrayEquals(roads, gunzip(answers[1].drop(9).toByteArray()))
            assertEquals(CommaFrames.STATE, comma.next().type, "nothing is left of the first list")
            running.cancelAndJoin()
        }
    }

    @Test
    fun aStreamThatDoesNotFollowTheFormatClosesTheConnection() {
        route.value = madeUpRoute(7)
        for (e in VECTORS.getValue("bad_streams").jsonArray) {
            val bad = e.jsonObject
            link(emptyList()) { comma, running ->
                assertEquals(CommaFrames.HELLO, comma.next().type, "the phone's own hello goes out first")
                comma.raw(bad.hex("hex"))
                assertTrue(running.failure() is BadFrame, bad.text("name"))
                assertTrue(comma.closed(), "${bad.text("name")}: nothing more is sent")
            }
        }
        assertTrue(statuses.isEmpty())
    }

    @Test
    fun aCommaThatGoesAwayIsAFailureAndACancelledLinkClosesAtOnce() {
        route.value = madeUpRoute(7)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            runBlocking {
                supervisorScope {
                    val running = async(Dispatchers.Default) { CommaLink(TcpSocket(server.localPort), 50, CommaMaps("", 14, emptyList()), route, MutableStateFlow(null), clock) {}.run() }
                    withContext(Dispatchers.IO) { server.accept().close() }
                    withTimeout(5_000) { assertTrue(running.failure() is IOException) }
                }
            }
        }
        link(emptyList()) { comma, running ->
            comma.begin()
            // the comma reads no more: the phone's writes block
            comma.say(CommaFrames.TILES_WANTED, """{"tiles":[${List(1000) { "[1,1]" }.joinToString()}]}""")
            Thread.sleep(200)
            withTimeout(2_000) { running.cancelAndJoin() }
            assertTrue(try { generateSequence { comma.next() }.count() < 0 } catch (_: EOFException) { true })
        }
    }

    /** It hangs while the radio stays connected: the end of the trip cannot reach the phone's blocked write. */
    @Test
    fun aCommaThatReadsNoMoreIsAFailureAfterHalfAMinute() = link(emptyList()) { comma, running ->
        route.value = madeUpRoute(7)
        comma.begin()
        comma.say(CommaFrames.TILES_WANTED, """{"tiles":[${List(1000) { "[1,1]" }.joinToString()}]}""")
        Thread.sleep(200)
        route.value = null
        laterMs = 25_000
        Thread.sleep(1_500)
        assertTrue(running.isActive, "a slow write has its time")
        laterMs = 30_000
        withTimeout(5_000) { assertTrue(running.failure() is IOException) }
    }

    @Test
    fun aLongRouteOverAWeakConnectionHasItsTime() = link(emptyList()) { comma, running ->
        route.value = madeUpRoute(7, points = 50_000)
        comma.next(CommaFrames.HELLO)
        comma.say(CommaFrames.HELLO, """{"v":1,"app":"comma"}""")
        // 25 s for each part, more than half a minute for the whole route
        val slowly = comma.nextSlowly { laterMs += 25_000; Thread.sleep(1_200) }
        assertEquals("7", slowly.text("id"))
        assertTrue(laterMs >= 75_000 && running.isActive)
        running.cancelAndJoin()
    }
}
