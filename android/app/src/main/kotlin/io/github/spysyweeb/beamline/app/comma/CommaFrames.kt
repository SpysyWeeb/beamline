package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** What came does not follow docs/comma-link.md: the connection closes. */
internal class BadFrame : IOException("not a frame of the comma link")

/** One frame of the stream: its type and its payload. */
internal class CommaFrame(val type: Int, val payload: ByteArray)

/** A map tile at the link's zoom level. */
internal data class TileXY(val x: Int, val y: Int)

/** The frames of docs/comma-link.md, version 1: what the phone writes and what it reads. */
internal object CommaFrames {
    const val VERSION = 1

    const val HELLO = 1
    const val ROUTE = 2
    const val STATE = 3
    const val TILES_WANTED = 4
    const val TILE = 5
    const val ROUTE_OK = 6

    private const val MAX_LENGTH = 4_194_304
    /** Bytes in one write. */
    private const val PART = 16_384
    private const val MAX_POINTS = 200_000
    private const val MAX_TILES = 1000
    /** The last maneuver type the format knows; the ones after it are not for cars. */
    private const val MAX_TURN = 43

    /** [onPart]: called before each part of the frame is written; a long route takes a weak connection many seconds. */
    fun write(out: OutputStream, type: Int, payload: ByteArray, onPart: () -> Unit = {}) {
        if (payload.size >= MAX_LENGTH) throw IOException("too large for a frame")
        val frame = ByteArrayOutputStream(5 + payload.size)
        DataOutputStream(frame).apply {
            writeInt(1 + payload.size)
            writeByte(type)
            write(payload)
        }
        val bytes = frame.toByteArray()
        for (from in bytes.indices step PART) {
            onPart()
            out.write(bytes, from, minOf(PART, bytes.size - from))
            out.flush() // on a Bluetooth socket this waits until the part is on its way
        }
    }

    fun read(input: DataInputStream): CommaFrame {
        val length = input.readInt()
        if (length !in 1..MAX_LENGTH) throw BadFrame()
        val type = input.readUnsignedByte()
        return CommaFrame(type, ByteArray(length - 1).also { input.readFully(it) })
    }

    // ------------------------------------------------------------------ what the phone writes

    fun hello(build: Int, maps: String, zoom: Int): ByteArray = buildJsonObject {
        put("v", VERSION)
        put("app", "beamline")
        put("build", build)
        put("maps", maps)
        put("zoom", zoom)
    }.bytes()

    /** Whether the format can hold [r]; a longer route is not sent. */
    fun fits(r: GuidedRoute): Boolean = r.shape.size in 2..MAX_POINTS

    /** Written straight into the compressor: a long route's text is several megabytes. */
    fun route(r: GuidedRoute): ByteArray {
        val packed = ByteArrayOutputStream()
        DeflaterOutputStream(packed).bufferedWriter().use { w ->
            w.append("""{"id":${r.id},"points":[""")
            r.shape.forEachIndexed { i, p -> w.append(if (i == 0) "[" else ",[").append("${micro(p.lon)},${micro(p.lat)}]") }
            w.append("""],"turns":[""")
            r.turns.forEachIndexed { i, t -> w.append(if (i == 0) "[" else ",[").append("${t.shapeIndex},${if (t.type in 0..MAX_TURN) t.type else 0}]") }
            w.append("""],"limits":[""")
            if (r.limitsKmh.any { it != null }) r.limitsKmh.joinTo(w, ",") { (it ?: 0.0).roundToInt().toString() }
            w.append("]}")
        }
        return packed.toByteArray()
    }

    /** [routeId]: the route being guided, null: none. A fix without a speed or an accuracy is not sent: the format has no word for that. */
    fun state(routeId: Long?, fix: Fix?, nowMs: Long): ByteArray {
        val speed = fix?.speedMps
        val accuracy = fix?.accuracyM
        return buildJsonObject {
            put("route", routeId)
            put("fix", if (fix == null || speed == null || accuracy == null) JsonNull else buildJsonObject {
                put("lon", micro(fix.lon))
                put("lat", micro(fix.lat))
                put("speed", (speed * 100).roundToInt())
                put("course", fix.bearingDeg?.let { (it * 100).roundToInt().mod(36_000) })
                put("accuracy", (accuracy * 100).roundToInt())
                put("age", nowMs - fix.elapsedMs)
            })
        }.bytes()
    }

    /** [roads]: the roads of the tile as the maps have them (empty: none there); null: no installed map has the tile. */
    fun tile(t: TileXY, roads: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeInt(t.x)
            writeInt(t.y)
            writeByte(if (roads == null) 1 else 0)
        }
        if (roads != null) GZIPOutputStream(out).use { it.write(roads) }
        return out.toByteArray()
    }

    private fun micro(degrees: Double): Long = (degrees * 1e6).roundToLong()

    private fun JsonObject.bytes(): ByteArray = toString().toByteArray()

    // ------------------------------------------------------------------ what the phone reads

    /** The format version of the comma's HELLO. */
    fun helloVersion(payload: ByteArray): Int = (json(payload)["v"] as? JsonPrimitive)?.intOrNull ?: throw BadFrame()

    fun tilesWanted(payload: ByteArray): List<TileXY> {
        val tiles = json(payload)["tiles"] as? JsonArray ?: throw BadFrame()
        if (tiles.size > MAX_TILES) throw BadFrame()
        return tiles.map { t ->
            val xy = (t as? JsonArray)?.map { (it as? JsonPrimitive)?.intOrNull ?: -1 }
            if (xy == null || xy.size != 2 || xy.any { it < 0 }) throw BadFrame()
            TileXY(xy[0], xy[1])
        }
    }

    fun routeOk(payload: ByteArray): Long = (json(payload)["id"] as? JsonPrimitive)?.longOrNull ?: throw BadFrame()

    private fun json(payload: ByteArray): JsonObject = try {
        Json.parseToJsonElement(payload.toString(Charsets.UTF_8)) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw BadFrame()
}
