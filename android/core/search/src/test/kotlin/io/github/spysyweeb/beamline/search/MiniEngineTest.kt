package io.github.spysyweeb.beamline.search

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The review of 0.1.43 on the engine itself, on a made-up pack ([MiniPack] and a few more made-up entries; no real
 * place): S2 (a town of two words before a ZIP), S6 (a half-typed word is not folded into a shorter prefix) and S4
 * (in_place for a named place that is not a municipality). query.py has the same rules (packbuilder/search/tests).
 */
class MiniEngineTest {
    @TempDir
    lateinit var dir: File

    private val lat = MiniPack.LAT
    private val lon = MiniPack.LON

    private fun poi(id: Long, name: String, la: Double, lo: Double, muni: Long) = arrayOf(
        "INSERT INTO entry VALUES ($id, 3, '$name', '${name.lowercase()}', NULL, 'restaurant', $la, $lo, 0.3, $muni, NULL, NULL, '$name')",
        "INSERT INTO poi(entry_id, osm) VALUES ($id, 'n$id')",
        "INSERT INTO entry_rtree VALUES ($id, $la, $la, $lo, $lo)",
        "INSERT INTO entry_fts(rowid, names) VALUES ($id, '${name.lowercase()}')",
    )

    private fun engine(vararg extra: String): SearchEngine =
        SearchEngine(MiniPack.search(dir, "mini.sqlite", "41.4,41.6,-77.7,-77.5", *extra).path)

    private fun places(r: SearchResponse) = r.parse.filter { it.role == "place" }.map { it.match }

    /** S2: "west exampleton, pa 16998" is the borough West Exampleton in that ZIP, not the town Exampleton with "west". */
    @Test
    fun aTownOfTwoWordsBeforeTheZipIsTheTown() {
        engine(
            "INSERT INTO entry VALUES (3, 1, 'West Exampleton', 'west exampleton', NULL, 'borough', ${lat + 0.02}, $lon, 0.5, 3, NULL, NULL, 'Borough, Example County')",
            "INSERT INTO entry_rtree VALUES (3, ${lat + 0.01}, ${lat + 0.03}, ${lon - 0.01}, ${lon + 0.01})",
            "INSERT INTO entry_fts(rowid, names) VALUES (3, 'west exampleton')",
            "INSERT INTO vocab VALUES (5, 'west', 1)",
        ).use { e ->
            val r = e.search("west exampleton, pa 16998", lat, lon, 10)
            assertEquals(listOf<String?>("16998"), places(r), "the ZIP is the place (the pre-fix split read Exampleton)")
            assertEquals("West Exampleton", r.results[0].title)
            assertEquals("exact", r.results[0].tier)
            // a street before the town keeps the town and ZIP split (S2 as it was)
            val s = e.search("example road, exampleton, pa 16998", lat, lon, 10)
            assertEquals(listOf<String?>("Exampleton", "16998"), places(s))
            assertEquals("Example Road", s.results[0].title)
        }
    }

    /** S6: "cars" as typed finds Carson and the whole word "car" (its plural), not every name that starts with "car". */
    @Test
    fun aHalfTypedWordIsNotFoldedIntoAShorterPrefix() {
        engine(
            *poi(202, "Carnegie Diner", lat + 0.002, lon, 1),
            *poi(203, "Car Wash", lat + 0.003, lon, 1),
            *poi(204, "Carson Tire", lat + 0.004, lon, 1),
            "INSERT INTO vocab VALUES (5, 'carnegie', 1), (6, 'car', 1), (7, 'wash', 1), (8, 'carson', 1), (9, 'tire', 1)",
        ).use { e ->
            val titles = e.search("cars", lat, lon, 10).results.map { it.title }
            assertFalse("Carnegie Diner" in titles, "$titles: 'car' is no prefix of what was typed")
            assertTrue("Carson Tire" in titles, "$titles")
            assertTrue("Car Wash" in titles, "$titles: the singular as a whole word")
            // a finished word is folded as before
            assertTrue("Car Wash" in e.search("cars ", lat, lon, 10).results.map { it.title })
        }
    }

    /**
     * S4: a village in a township is no row's municipality. A row the pack links to it is in it, one more than
     * search.in_place_far_km away is not, and one near it but not linked to it is not known (null), so the screen keeps
     * "Near Smallville". A township is a municipality: its rows are in it, the others not (as before).
     */
    @Test
    fun aVillagesRowsAreInItAndOnlyFarOnesAreNot() {
        val vLat = 41.56
        val vLon = -77.56
        engine(
            "INSERT INTO entry VALUES (5, 1, 'Example Township', 'example township', NULL, 'township', ${lat - 0.05}, $lon, 0.4, 5, NULL, NULL, 'Township, Example County')",
            "INSERT INTO entry_rtree VALUES (5, ${lat - 0.09}, ${lat + 0.09}, ${lon - 0.09}, ${lon + 0.09})",
            "INSERT INTO entry_fts(rowid, names) VALUES (5, 'example township')",
            "INSERT INTO entry VALUES (6, 1, 'Smallville', 'smallville', NULL, 'village', $vLat, $vLon, 0.3, 5, NULL, NULL, 'Village in Example Township')",
            "INSERT INTO entry_rtree VALUES (6, $vLat, $vLat, $vLon, $vLon)",
            "INSERT INTO entry_fts(rowid, names) VALUES (6, 'smallville')",
            *poi(205, "Smallville Diner", vLat + 0.001, vLon, 5),
            *poi(206, "Far Diner", 41.42, -77.68, 5),
            *poi(207, "Edge Diner", vLat - 0.027, vLon, 5),
            "INSERT INTO context VALUES (205, 6, 3, 0.9)",
            "INSERT INTO vocab VALUES (5, 'smallville', 1), (6, 'township', 1), (7, 'far', 1), (8, 'edge', 1)",
        ).use { e ->
            val r = e.search("diner in smallville", lat, lon, 10)
            assertEquals(listOf<String?>("Smallville"), places(r))
            val flag = r.results.associate { it.title to it.inPlace }
            assertEquals(true, flag["Smallville Diner"], "$flag: linked to the village (the pre-fix rule: false)")
            assertTrue("Edge Diner" in flag && flag["Edge Diner"] == null, "$flag: 3 km off, not linked: not known")
            assertEquals(false, flag["Far Diner"], "$flag")
            assertEquals(false, flag["Example Diner"], "$flag: 7 km off")
            val t = e.search("diner in example township", lat, lon, 10).results.associate { it.title to it.inPlace }
            assertEquals(true, t["Smallville Diner"], "$t")
            assertEquals(true, t["Edge Diner"], "$t")
            assertEquals(false, t["Example Diner"], "$t: in Exampleton (entry 1), not the township")
            assertNull(e.search("diner", lat, lon, 10).results.firstNotNullOfOrNull { it.inPlace }, "no place named: no flag")
        }
    }
}
