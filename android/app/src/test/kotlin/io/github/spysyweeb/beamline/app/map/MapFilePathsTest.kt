package io.github.spysyweeb.beamline.app.map

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.app.AppStyles
import io.github.spysyweeb.beamline.packs.ComposeRules
import io.github.spysyweeb.beamline.packs.StyleComposer
import io.github.spysyweeb.beamline.packs.Theme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Item 61 (docs/architecture.md 2.2 rule 5): an updated state's map file is read at an address of its own, so the
 * style of an updated state reads differently and is loaded, and MapLibre reads nothing it kept of the old file.
 * Made-up builds of Rhode Island and Connecticut; the style from the app's real style assets, as the app composes it.
 */
class MapFilePathsTest {

    private val appDir = File(System.getProperty("beamline.appDir") ?: ".")
    private fun asset(path: String) = File(appDir, "src/main/assets/$path").readText(Charsets.UTF_8)

    private val packsDir = "/storage/emulated/0/Android/data/io.github.spysyweeb.beamline/files/packs"

    private fun pack(id: String, version: Long?, dir: String = packsDir): PackInfo {
        val (name, state, bounds) = when (id) {
            "us-ri" -> Triple("Rhode Island", "RI", Bounds(-71.91, 41.09, -71.12, 42.02))
            else -> Triple("Connecticut", "CT", Bounds(-73.73, 40.95, -71.78, 42.05))
        }
        return PackInfo(
            packId = id, name = name, state = state, osmSnapshot = "2026-12-01", bounds = bounds,
            attribution = "© OpenStreetMap contributors", folder = "$dir/$id", mapFile = "$dir/$id/map.pmtiles",
            mapMinZoom = 0, mapMaxZoom = 14, searchFile = null, addressesFile = null, addressesSkipped = false,
            searchProblem = null, searchRankingSha256 = null, inRoutingSet = true, verified = true, bytesOnDisk = 1L,
            packVersion = version,
        )
    }

    private val riA = pack("us-ri", 202612100710)
    private val riB = pack("us-ri", 202612100739)
    private val riC = pack("us-ri", 202612110800)
    private val ctA = pack("us-ct", 202612100710)

    private fun MapFilePaths.path(p: PackInfo) = of(listOf(p)).single().mapFile

    @Test
    fun theFirstBuildOfAPackIsReadAtItsPlainPath() {
        val paths = MapFilePaths()
        val out = paths.of(listOf(riA, ctA))
        assertSame(riA, out[0], "a phone that is not updated composes the same style as before")
        assertSame(ctA, out[1])
    }

    @Test
    fun anUpdatedPackIsReadAtAPathOfItsOwnThatNamesTheSameFile(@TempDir tmp: File) {
        val file = File(tmp, "packs/us-ri/map.pmtiles")
        file.parentFile.mkdirs()
        val bytes = ByteArray(300) { (it * 7).toByte() }
        file.writeBytes(bytes)
        val dir = File(tmp, "packs").absolutePath
        val paths = MapFilePaths()
        val read = listOf(202612100710L, 202612100739L, 202612110800L).map { paths.path(pack("us-ri", it, dir = dir)) }

        assertEquals(3, read.toSet().size, "each build at a path of its own: $read")
        for (p in read) {
            assertEquals(file.canonicalFile, File(p).canonicalFile, "$p names the pack's file")
            assertArrayEquals(bytes, File(p).readBytes(), "$p reads the file's bytes")
            assertTrue(p.startsWith("/"), p)
            for (bad in listOf("//", "?", "#")) assertFalse(p.contains(bad), "$p has no $bad")
        }
    }

    @Test
    fun theStyleOfAnUpdatedPackIsLoaded() {
        val rules = ComposeRules.parse(asset("rules/map-compose.json"))
        val style = AppStyles.appStyle(::asset, rules)
        val paths = MapFilePaths()
        fun compose(packs: List<PackInfo>) = StyleComposer.compose(style, Theme.DAY, AppStyles.overview(null), packs).styleJson
        fun url(styleJson: String, id: String) =
            Json.parseToJsonElement(styleJson).jsonObject["sources"]!!.jsonObject["${rules.tileSource}-$id"]!!
                .jsonObject["url"]!!.jsonPrimitive.content

        val a = compose(paths.of(listOf(riA, ctA)))
        val afterUpdate = paths.of(listOf(riB, ctA))
        val b = compose(afterUpdate)

        assertNotEquals(a, b, "the style of the updated set reads differently")
        val riPath = afterUpdate.first { it.packId == "us-ri" }.mapFile
        assertEquals("pmtiles://file://$riPath", url(b, "us-ri"))
        assertTrue(url(b, "us-ri").endsWith("/us-ri/./map.pmtiles"), "the new address reaches the style: ${url(b, "us-ri")}")
        assertEquals(url(a, "us-ct"), url(b, "us-ct"), "Connecticut was not updated: its address stays")

        val loads = StyleLoads()
        assertEquals(StyleLoads.Step.WITH_OWN, loads.next(a))
        loads.loaded(a)
        assertEquals(StyleLoads.Step.WITH_OWN, loads.next(b), "the updated set's style is loaded, not skipped")
    }

    @Test
    fun aStateRemovedAndAddedAgainAtAnotherBuildGetsAPathOfItsOwn() {
        val paths = MapFilePaths()
        assertEquals(riA.mapFile, paths.path(riA))
        assertEquals(emptyList<PackInfo>(), paths.of(emptyList()))   // the state removed
        assertNotEquals(riA.mapFile, paths.path(riC), "added again at another build: not the address build A was read at")
        assertEquals(riA.mapFile, paths.path(riA), "build A again: the address it had")
    }

    @Test
    fun aBuildSeenBeforeGetsThePathItHad() {
        val paths = MapFilePaths()
        val first = paths.path(riA)
        val second = paths.path(riB)
        assertNotEquals(first, second, "build B is read at a path of its own")
        assertEquals(first, paths.path(riA), "build A again")
        assertEquals(second, paths.path(riB), "build B again")
    }

    @Test
    fun aPackWithoutAVersionIsToldApartByItsDataDate() {
        val paths = MapFilePaths()
        val november = pack("us-ri", null).copy(osmSnapshot = "2026-11-01")
        val december = pack("us-ri", null).copy(osmSnapshot = "2026-12-01")
        val first = paths.path(november)
        assertNotEquals(first, paths.path(december), "newer map data without a version is read at a path of its own")
        assertEquals(first, paths.path(november), "the first data date again: the address it had")
    }

    @Test
    fun theSamePacksAskedAgainKeepTheirPaths() {
        val paths = MapFilePaths()
        paths.of(listOf(riA, ctA))
        assertEquals(paths.of(listOf(riB, ctA)), paths.of(listOf(riB, ctA)), "Try again and a theme change load nothing new")
    }

    @Test
    fun anotherStateOrAHouseNumberChangeMovesNoPath() {
        val paths = MapFilePaths()
        val ri = paths.path(riA)
        assertEquals(ri, paths.of(listOf(riA, ctA)).first { it.packId == "us-ri" }.mapFile, "Connecticut added")
        assertEquals(ri, paths.path(riA.copy(addressesFile = "$packsDir/us-ri/addresses.sqlite")), "house numbers added")
        assertEquals(ri, paths.path(riA), "house numbers removed")
    }
}
