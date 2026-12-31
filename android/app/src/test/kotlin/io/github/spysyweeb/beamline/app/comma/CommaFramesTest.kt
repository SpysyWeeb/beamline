package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.zip.InflaterInputStream

/** The frames of docs/comma-link.md against the sample frames both sides share (the bad streams: CommaLinkTest). */
class CommaFramesTest {

    private fun frame(type: Int, payload: ByteArray) = ByteArrayOutputStream().also { CommaFrames.write(it, type, payload) }.toByteArray()
    private fun read(bytes: ByteArray) = CommaFrames.read(DataInputStream(bytes.inputStream()))
    private fun parsed(payload: ByteArray) = Json.parseToJsonElement(payload.toString(Charsets.UTF_8)).jsonObject
    private fun inflated(payload: ByteArray) = InflaterInputStream(payload.inputStream()).readBytes()

    /** What the app writes for a sample frame of the phone. */
    private fun written(f: JsonObject): ByteArray {
        val o = f["json"]?.jsonObject
        return when (f.getValue("type").jsonPrimitive.int) {
            CommaFrames.HELLO -> CommaFrames.hello(o!!.getValue("build").jsonPrimitive.int, o.text("maps"), o.getValue("zoom").jsonPrimitive.int)
            CommaFrames.ROUTE -> CommaFrames.route(guidedRoute(o!!))
            CommaFrames.STATE -> {
                fun JsonObject.n(k: String) = getValue(k).jsonPrimitive.long
                val fix = (o!!["fix"] as? JsonObject)?.let {
                    Fix(it.n("lat") / 1e6, it.n("lon") / 1e6, it.n("accuracy") / 100f, 1_000 - it.n("age"), it.n("speed") / 100f, it.n("course") / 100f, "gps")
                }
                CommaFrames.state(if (o["route"] == JsonNull) null else o.n("route"), fix, nowMs = 1_000)
            }
            else -> {
                val t = TileXY(f.getValue("x").jsonPrimitive.int, f.getValue("y").jsonPrimitive.int)
                CommaFrames.tile(t, if (f.getValue("status").jsonPrimitive.int == 0) f.hex("roads_hex") else null)
            }
        }
    }

    @Test
    fun everySampleFrameIsWrittenOrReadAsTheFormatSays() {
        val seen = HashSet<Int>()
        for (e in VECTORS.getValue("frames").jsonArray) {
            val f = e.jsonObject
            val name = f.text("name")
            val type = f.getValue("type").jsonPrimitive.int
            val sample = read(f.hex("hex"))
            assertEquals(type, sample.type, name)
            seen += type
            when {
                name == "hello of the comma" -> assertEquals(CommaFrames.VERSION, CommaFrames.helloVersion(sample.payload))
                type == CommaFrames.TILES_WANTED -> assertEquals(listOf(TileXY(4550, 6172), TileXY(4551, 6172)), CommaFrames.tilesWanted(sample.payload))
                type == CommaFrames.ROUTE_OK -> assertEquals(7L, CommaFrames.routeOk(sample.payload))
                type == CommaFrames.HELLO || type == CommaFrames.STATE -> assertEquals(f.text("hex"), frame(type, written(f)).hex(), name)
                type == CommaFrames.ROUTE -> {
                    assertEquals(f.getValue("json"), parsed(inflated(written(f))), name)
                    assertEquals(inflated(sample.payload).toString(Charsets.UTF_8), inflated(written(f)).toString(Charsets.UTF_8), name)
                }
                else -> {
                    val ours = written(f)
                    assertArrayEquals(sample.payload.copyOf(9), ours.copyOf(9), name)
                    if (sample.payload[8].toInt() == 1) assertEquals(9, ours.size, "$name: nothing follows")
                    else assertArrayEquals(gunzip(sample.payload.drop(9).toByteArray()), gunzip(ours.drop(9).toByteArray()), name)
                }
            }
        }
        assertEquals((1..6).toSet(), seen)
    }

    @Test
    fun numbersAreWholeAndInRange() {
        fun fix(bearing: Float?, speed: Float? = 13.404f, accuracy: Float? = 4.8f) =
            parsed(CommaFrames.state(1, Fix(40.4417034, -79.9981116, accuracy, 880, speed, bearing), 1_000)).getValue("fix")
        val f = fix(90.5f).jsonObject
        assertEquals("""{"lon":-79998112,"lat":40441703,"speed":1340,"course":9050,"accuracy":480,"age":120}""", f.toString())
        assertEquals("0", fix(359.999f).jsonObject.text("course"), "north again, never 36000")
        assertEquals(JsonNull, fix(null).jsonObject["course"])
        assertEquals(JsonNull, fix(90f, speed = null), "the format has no fix without a speed")
        assertEquals(JsonNull, fix(90f, accuracy = null))
        // a limit in mph becomes whole km/h; a route without any has an empty list; a maneuver the format does not know is none
        val r = madeUpRoute(9)
        fun sent(limits: List<Double?>) = parsed(inflated(CommaFrames.route(GuidedRoute(9, r.shape, listOf(GuidedRoute.Turn(0, 45)), limits))))
        assertEquals("[40,0]", sent(listOf(25 * 1.609344, null)).getValue("limits").toString())
        assertEquals("[]", sent(listOf(null, null)).getValue("limits").toString())
        assertEquals("[[0,0]]", sent(listOf(null, null)).getValue("turns").toString())
    }

    @Test
    fun aRouteLongerThanTheFormatAllowsIsNotForTheLink() {
        assertTrue(CommaFrames.fits(madeUpRoute(1, points = 200_000)))
        assertFalse(CommaFrames.fits(madeUpRoute(1, points = 200_001)))
        assertTrue(CommaFrames.route(madeUpRoute(1, points = 200_000)).size < 4_194_304, "the longest fits into a frame")
    }

    @Test
    fun aListThatCannotBeReadIsBad() {
        for (bad in listOf("[]", "{}", """{"tiles":[[1]]}""", """{"tiles":[[1,-2]]}""", """{"tiles":[["a",2]]}""", """{"tiles":3}""",
            """{"tiles":[${(0..1000).joinToString { "[$it,1]" }}]}""")) {
            assertThrows(BadFrame::class.java, { CommaFrames.tilesWanted(bad.toByteArray()) }, bad.take(40))
        }
        assertEquals(1000, CommaFrames.tilesWanted("""{"more":1,"tiles":[${(1..1000).joinToString { "[$it,1]" }}]}""".toByteArray()).size)
    }

    @Test
    fun aLongFrameGoesOutPartByPart() {
        val calls = mutableListOf<String>()
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = super.write(b, off, len).also { calls += "write" }
            override fun flush() { calls += "flush" }
        }
        val payload = ByteArray(40_000) { it.toByte() }
        CommaFrames.write(out, CommaFrames.TILE, payload) { calls += "part" }
        assertEquals(List(3) { listOf("part", "write", "flush") }.flatten(), calls)
        assertArrayEquals(payload, read(out.toByteArray()).payload)
    }
}
