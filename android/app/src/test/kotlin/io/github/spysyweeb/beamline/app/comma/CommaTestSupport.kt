package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.nav.GuidedRoute
import io.github.spysyweeb.beamline.routing.model.LatLon
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The sample frames of docs/comma-link.md, the same file as on the comma's side. */
internal val VECTORS: JsonObject by lazy {
    Json.parseToJsonElement(CommaFrames::class.java.getResource("/comma-link-vectors.json")!!.readText()).jsonObject
}

internal fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.hex(key: String): ByteArray = hexBytes(text(key))
internal fun hexBytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

internal fun gunzip(b: ByteArray): ByteArray = GZIPInputStream(b.inputStream()).readBytes()
internal fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(b) } }.toByteArray()

/** A guided route from a ROUTE payload's JSON (its limits are whole km/h, 0: not known). */
internal fun guidedRoute(o: JsonObject): GuidedRoute {
    val points = o.getValue("points").jsonArray.map { p -> LatLon(p.jsonArray[1].jsonPrimitive.long / 1e6, p.jsonArray[0].jsonPrimitive.long / 1e6) }
    val limits = o.getValue("limits").jsonArray.map { l -> l.jsonPrimitive.int.takeIf { it > 0 }?.toDouble() }
    return GuidedRoute(
        id = o.getValue("id").jsonPrimitive.long,
        shape = points,
        turns = o.getValue("turns").jsonArray.map { GuidedRoute.Turn(it.jsonArray[0].jsonPrimitive.int, it.jsonArray[1].jsonPrimitive.int) },
        limitsKmh = limits.ifEmpty { List(points.size - 1) { null } },
    )
}

/** A made-up straight road north from the centre of Pittsburgh. */
internal fun madeUpRoute(id: Long, points: Int = 3) =
    GuidedRoute(id, List(points) { LatLon(40.44 + it * 1e-4, -80.0) }, listOf(GuidedRoute.Turn(0, 1), GuidedRoute.Turn(points - 1, 4)), List(points - 1) { null })

/** The link's connection over TCP on this computer, in place of Bluetooth. */
internal class TcpSocket(port: Int, sendBuffer: Int? = null) : CommaSocket {
    private val socket = Socket(InetAddress.getLoopbackAddress(), port).apply { sendBuffer?.let { sendBufferSize = it } }
    override fun connect() = Unit
    override val input get() = socket.getInputStream()
    override val output get() = socket.getOutputStream()
    override fun close() = socket.close()
}

// ------------------------------------------------------------------ made-up map files

private fun varint(value: Long): ByteArray {
    val out = ByteArrayOutputStream()
    var v = value
    while (v >= 0x80) {
        out.write((v and 0x7f or 0x80).toInt())
        v = v shr 7
    }
    out.write(v.toInt())
    return out.toByteArray()
}

/** A layer of a vector tile with nothing but its name and some bytes that no reader looks into. */
internal fun layer(name: String, filling: ByteArray = ByteArray(0)): ByteArray {
    val inside = byteArrayOf(0x0a) + varint(name.length.toLong()) + name.toByteArray() + byteArrayOf(0x12) + varint(filling.size.toLong()) + filling + byteArrayOf(0x78, 2)
    return byteArrayOf(0x1a) + varint(inside.size.toLong()) + inside
}

/** One stretch of tiles from the tile id [id] on that all have the same content (unpacked). */
internal class Stretch(val id: Long, val run: Long, val tile: ByteArray)

/** Writes a PMTiles version 3 file with [stretches] in leaf directories of at most [perLeaf] entries. */
internal fun writeMap(file: File, stretches: List<Stretch>, perLeaf: Int = 2): File {
    class Entry(val id: Long, val run: Long, val length: Int, val offset: Long)

    fun directory(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(varint(entries.size.toLong()))
        entries.forEachIndexed { i, e -> out.write(varint(e.id - (entries.getOrNull(i - 1)?.id ?: 0))) }
        entries.forEach { out.write(varint(it.run)) }
        entries.forEach { out.write(varint(it.length.toLong())) }
        entries.forEachIndexed { i, e ->
            val before = entries.getOrNull(i - 1)
            out.write(varint(if (before != null && before.offset + before.length == e.offset) 0 else e.offset + 1))
        }
        return gzip(out.toByteArray())
    }

    val data = ByteArrayOutputStream()
    val tiles = stretches.sortedBy { it.id }.map { s ->
        val packed = gzip(s.tile)
        Entry(s.id, s.run, packed.size, data.size().toLong()).also { data.write(packed) }
    }
    val leaves = ByteArrayOutputStream()
    val root = directory(tiles.chunked(perLeaf).map { part ->
        val leaf = directory(part)
        Entry(part.first().id, 0, leaf.size, leaves.size().toLong()).also { leaves.write(leaf) }
    })
    val h = ByteBuffer.allocate(127).order(ByteOrder.LITTLE_ENDIAN)
    h.put("PMTiles".toByteArray()).put(3)
    var at = 127L
    for (size in listOf(root.size, 0, leaves.size(), data.size())) {
        h.putLong(at).putLong(size.toLong())
        at += size
    }
    h.put(96, 1).put(97, 2).put(98, 2).put(99, 1).put(100, 0).put(101, 14)
    file.outputStream().use { out ->
        DataOutputStream(out).write(h.array())
        out.write(root)
        leaves.writeTo(out)
        data.writeTo(out)
    }
    return file
}
