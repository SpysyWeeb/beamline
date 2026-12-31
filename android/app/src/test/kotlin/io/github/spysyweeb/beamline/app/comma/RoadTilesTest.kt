package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The road tiles of the installed maps (docs/comma-link.md, TILE), from made-up map files and, where it is there, a real one. */
class RoadTilesTest {
    @TempDir
    lateinit var tmp: File

    private val zoom = 14
    private fun id(x: Int, y: Int) = PmTiles.tileId(zoom, TileXY(x, y))
    private fun map(name: String, vararg stretches: Stretch) = writeMap(File(tmp, name), stretches.toList()).path

    @Test
    fun theTileIdsAreThoseOfPmtiles() {
        assertEquals(listOf(0L), listOf(PmTiles.tileId(0, TileXY(0, 0))))
        assertEquals(listOf(1L, 2, 3, 4), listOf(0 to 0, 0 to 1, 1 to 1, 1 to 0).map { (x, y) -> PmTiles.tileId(1, TileXY(x, y)) })
        assertEquals(5L, PmTiles.tileId(2, TileXY(0, 0)))
        assertEquals(19_078_479L, PmTiles.tileId(12, TileXY(3423, 1763))) // the example of the PMTiles specification
    }

    @Test
    fun theRoadsAreCutByteForByte() {
        for (e in VECTORS.getValue("roads_of_a_tile").jsonArray) {
            val v = e.jsonObject
            val tiles = v["tiles_hex"]?.jsonArray?.map { hexBytes(it.jsonPrimitive.content) } ?: listOf(v.hex("tile_hex"))
            val files = tiles.mapIndexed { i, t -> map("${v.text("name")} $i", Stretch(id(4550, 6172), 1, t)) }
            RoadTiles(files).use { assertEquals(v.text("roads_hex"), it.roads(zoom, TileXY(4550, 6172))!!.hex(), v.text("name")) }
        }
    }

    @Test
    fun aTileIsFoundInItsLeafAndInARunOfEqualTiles() {
        val first = id(4550, 6172)
        val tiles = (0..9L).map { Stretch(first + 10 * it, if (it == 4L) 5 else 1, layer("water") + layer("roads", byteArrayOf(it.toByte()))) }
        RoadTiles(listOf(map("m", *tiles.toTypedArray()))).use { r ->
            // every tile of the area, found again by its id
            val byId = (4500..4620).flatMap { x -> (6120..6240).map { y -> TileXY(x, y) } }.associateBy { id(it.x, it.y) }
            fun roads(tileId: Long) = r.roads(zoom, byId.getValue(tileId))
            for (k in 0..9L) assertArrayEquals(layer("roads", byteArrayOf(k.toByte())), roads(first + 10 * k), "tile $k")
            for (k in 40..44L) assertArrayEquals(layer("roads", byteArrayOf(4)), roads(first + k), "the run")
            for (k in listOf(-1L, 1, 45, 91)) assertNull(roads(first + k), "$k")
        }
    }

    @Test
    fun aTileNoMapHasOrOutsideTheWorldIsNull() {
        RoadTiles(emptyList()).use { assertNull(it.roads(zoom, TileXY(4550, 6172))) }
        RoadTiles(listOf(map("m", Stretch(0, 1L shl 40, layer("roads"))))).use {
            assertEquals(layer("roads").hex(), it.roads(zoom, TileXY(16_383, 0))!!.hex())
            assertNull(it.roads(zoom, TileXY(16_384, 0)))
            assertNull(it.roads(zoom, TileXY(0, Int.MAX_VALUE)))
        }
    }

    /** One bad file must not end the link: the others answer, and without another the tile is one that no map has. */
    @Test
    fun aDamagedMapCountsAsOneWithoutTheTile() {
        val good = map("good", Stretch(id(4550, 6172), 1, layer("roads")))
        val cut = File(tmp, "cut").apply { writeBytes(File(good).readBytes().dropLast(9).toByteArray()) }.path
        val junk = File(good).readBytes().also { b -> for (i in b.size - 20 until b.size) b[i] = 0x55 }
        val spoiled = File(tmp, "spoiled").apply { writeBytes(junk) }.path
        val noTile = map("not a tile", Stretch(id(4550, 6172), 1, byteArrayOf(0x1a, 0x7f, 1)))
        for (bad in listOf(cut, spoiled, noTile, File(tmp, "gone").path)) {
            RoadTiles(listOf(bad)).use { assertNull(it.roads(zoom, TileXY(4550, 6172)), bad) }
            RoadTiles(listOf(bad, good)).use { assertEquals(layer("roads").hex(), it.roads(zoom, TileXY(4550, 6172))?.hex(), bad) }
        }
    }

    @Test
    fun theMapsIdChangesWithEveryMapAddedRemovedOrUpdated() {
        fun pack(id: String, version: Long?) = PackInfo(id, id, "", "2026-12-01", Bounds(0.0, 0.0, 1.0, 1.0), "", "", "/$id/map.pmtiles", 0, 14,
            null, null, false, null, null, true, true, 1, version)
        val pa = pack("us-pa", 202612010000)
        val oh = pack("us-oh", 202612010000)
        val both = CommaMaps.of(listOf(pa, oh))
        assertEquals(both, CommaMaps.of(listOf(oh, pa)), "in any order")
        assertTrue(both.id.matches(Regex("[0-9a-f]{1,64}")))
        assertEquals(14, both.zoom)
        assertEquals(4, setOf(both.id, CommaMaps.of(listOf(pa)).id, CommaMaps.of(listOf(oh)).id, CommaMaps.of(listOf(pa.copy(packVersion = 202612080000), oh)).id).size)
        assertNotEquals(both.id, CommaMaps.of(emptyList()).id)
    }

    /** The Pennsylvania map of data/ (or COMMA_LINK_PACK), only read: the tiles around the centre of Pittsburgh. */
    @Test
    fun aRealMapHasRoadsInEveryTileOfACity() {
        val file = File(System.getenv("COMMA_LINK_PACK") ?: File(System.getProperty("beamline.appDir"), "../../data/audit-routing/exp/map-tiles/pack/map.pmtiles").path)
        assumeTrue(file.isFile, "no real map file")
        RoadTiles(listOf(file.path)).use { r ->
            for (x in 4546..4555) for (y in 6171..6180) {
                val roads = r.roads(zoom, TileXY(x, y))!!
                assertEquals(0x1a, roads[0].toInt(), "$x $y")
                assertArrayEquals(roads, RoadTiles.roadsOf(roads), "$x $y: nothing but roads")
            }
            assertTrue(r.roads(zoom, TileXY(4551, 6176))!!.size > 20_000)
            assertNull(r.roads(zoom, TileXY(2620, 6332)), "San Francisco is not in it")
        }
    }
}
