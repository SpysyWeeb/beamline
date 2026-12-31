package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.packs.PartHeaders
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * The installed maps as the link names them (docs/comma-link.md, HELLO): [id] changes with every map added,
 * removed or updated, [zoom] is the highest zoom level in them.
 */
internal data class CommaMaps(val id: String, val zoom: Int, val files: List<String>) {
    companion object {
        fun of(packs: List<PackInfo>): CommaMaps {
            val sorted = packs.sortedBy { it.packId }
            val names = sorted.joinToString("\n") { "${it.packId} ${it.packVersion} ${it.osmSnapshot}" }
            val id = MessageDigest.getInstance("SHA-256").digest(names.toByteArray()).joinToString("") { "%02x".format(it) }
            return CommaMaps(id, sorted.maxOfOrNull { it.mapMaxZoom } ?: 0, sorted.map { it.mapFile })
        }
    }
}

/** The roads of map tiles from the installed maps' [files]. Reads files: one thread, never the main one. */
internal class RoadTiles(files: List<String>) : Closeable {
    private val maps = files.mapNotNull { readable { PmTiles(File(it)) } }

    /** The `roads` layers of the tile, one map's after the other's, byte for byte; empty: no roads there; null: no map has the tile. */
    fun roads(zoom: Int, t: TileXY): ByteArray? =
        maps.mapNotNull { m -> readable { m.tile(zoom, t)?.let(::roadsOf) } }.reduceOrNull { a, b -> a + b }

    override fun close() = maps.forEach { it.close() }

    /** A map file that is damaged or gone counts as one without the tile: the other maps still answer. */
    private fun <T> readable(read: () -> T?): T? = try {
        read()
    } catch (_: IOException) {
        null
    }

    companion object {
        /** The `roads` layer of an unpacked vector tile with its tag and length; empty when it has none. */
        fun roadsOf(tile: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val all = Bytes(tile)
            while (!all.atEnd) {
                val from = all.at
                val layer = all.field()
                if (layer?.number == LAYER && layerName(tile, layer) == "roads") out.write(tile, from, all.at - from)
            }
            return out.toByteArray()
        }

        private fun layerName(tile: ByteArray, layer: Bytes.Field): String? {
            val inside = Bytes(tile, layer.from, layer.to)
            while (!inside.atEnd) {
                val f = inside.field()
                if (f?.number == LAYER_NAME) return String(tile, f.from, f.to - f.from, Charsets.UTF_8)
            }
            return null
        }

        private const val LAYER = 3
        private const val LAYER_NAME = 1
    }
}

/** A map file (PMTiles version 3, gzip inside): its tiles, unpacked. Keeps the root directory and the last few leaf directories. */
internal class PmTiles(file: File) : Closeable {
    private val f: RandomAccessFile
    private val leavesAt: Long
    private val tilesAt: Long
    private val root: Directory
    private val leaves = object : LinkedHashMap<Long, Directory>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Directory>) = size > KEPT_LEAVES
    }

    init {
        PartHeaders.pmtilesProblem(file)?.let { throw IOException("not a map file") }
        f = RandomAccessFile(file, "r")
        try {
            val h = ByteBuffer.wrap(ByteArray(PartHeaders.PMTILES_HEADER_BYTES).also { f.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
            if (h.get(97).toInt() != GZIP || h.get(98).toInt() != GZIP) throw IOException("not packed with gzip")
            leavesAt = h.getLong(40)
            tilesAt = h.getLong(56)
            root = Directory(unpacked(h.getLong(8), h.getLong(16)))
        } catch (e: IOException) {
            f.close()
            throw e
        }
    }

    /** The unpacked tile, or null when the map does not have it. */
    fun tile(zoom: Int, t: TileXY): ByteArray? {
        if (t.x shr zoom != 0 || t.y shr zoom != 0) return null
        val id = tileId(zoom, t)
        var directory = root
        repeat(MAX_DEPTH) {
            val k = directory.find(id)
            if (k < 0) return null
            val offset = directory.offsets[k]
            val length = directory.lengths[k]
            if (directory.runs[k] != 0L) {
                return if (id < directory.ids[k] + directory.runs[k]) unpacked(tilesAt + offset, length) else null
            }
            directory = leaves.getOrPut(offset) { Directory(unpacked(leavesAt + offset, length)) }
        }
        throw IOException("directories nested too deep")
    }

    override fun close() = f.close()

    private fun unpacked(at: Long, length: Long): ByteArray {
        if (length !in 0..MAX_BYTES) throw IOException("part too large")
        val packed = ByteArray(length.toInt())
        f.seek(at)
        f.readFully(packed)
        val out = ByteArrayOutputStream(4 * packed.size)
        val part = ByteArray(16_384)
        GZIPInputStream(ByteArrayInputStream(packed)).use { input ->
            while (true) {
                val n = input.read(part)
                if (n < 0) return out.toByteArray()
                out.write(part, 0, n)
                if (out.size() > MAX_BYTES) throw IOException("part too large")
            }
        }
    }

    /** Entries in the order of their tile ids; one with run 0 names a leaf directory. */
    private class Directory(unpacked: ByteArray) {
        val ids: LongArray
        val runs: LongArray
        val lengths: LongArray
        val offsets: LongArray

        init {
            val b = Bytes(unpacked)
            val n = b.varint()
            if (n !in 0..unpacked.size) throw IOException("damaged directory")
            var id = 0L
            ids = LongArray(n.toInt()) { id += b.varint(); id }
            runs = LongArray(ids.size) { b.varint() }
            lengths = LongArray(ids.size) { b.varint() }
            offsets = LongArray(ids.size)
            for (k in ids.indices) {
                val v = b.varint() // 0: right after the entry before
                offsets[k] = if (v == 0L && k > 0) offsets[k - 1] + lengths[k - 1] else v - 1
            }
        }

        /** The last entry that begins at or before [id], or -1. */
        fun find(id: Long): Int = ids.binarySearch(id).let { if (it >= 0) it else -it - 2 }
    }

    companion object {
        private const val GZIP = 2
        private const val MAX_DEPTH = 4
        private const val KEPT_LEAVES = 8
        /** Far above any directory or tile of a real map: what is larger is damaged. */
        private const val MAX_BYTES = 16L * 1024 * 1024

        /** The tile's place on the Hilbert curve, counted from zoom 0 on. */
        fun tileId(zoom: Int, t: TileXY): Long {
            var x = t.x.toLong()
            var y = t.y.toLong()
            var id = ((1L shl 2 * zoom) - 1) / 3
            var s = (1L shl zoom) shr 1
            while (s > 0) {
                val right = x and s != 0L
                val down = y and s != 0L
                id += s * s * (if (right) (if (down) 2 else 3) else (if (down) 1 else 0))
                if (!down) {
                    if (right) {
                        x = s - 1 - x
                        y = s - 1 - y
                    }
                    x = y.also { y = x }
                }
                s = s shr 1
            }
            return id
        }
    }
}

/** Reads varints and protobuf fields; past the end is an IOException, as for a file cut short. */
private class Bytes(private val b: ByteArray, var at: Int = 0, private val end: Int = b.size) {
    val atEnd get() = at >= end

    /** A field with bytes in it: where they are. */
    class Field(val number: Int, val from: Int, val to: Int)

    fun varint(): Long {
        var v = 0L
        var shift = 0
        while (true) {
            if (atEnd || shift > 63) throw IOException("damaged")
            val c = b[at++].toLong()
            v = v or ((c and 0x7f) shl shift)
            if (c >= 0) return v
            shift += 7
        }
    }

    /** The next field; null for one without bytes (a number). */
    fun field(): Field? {
        val tag = varint()
        if (tag and 7 == 0L) {
            varint()
            return null
        }
        val length = when (tag and 7) {
            1L -> 8L
            2L -> varint()
            5L -> 4L
            else -> throw IOException("damaged")
        }
        if (length !in 0..end - at) throw IOException("damaged")
        val from = at
        at += length.toInt()
        return Field((tag shr 3).toInt(), from, at)
    }
}
