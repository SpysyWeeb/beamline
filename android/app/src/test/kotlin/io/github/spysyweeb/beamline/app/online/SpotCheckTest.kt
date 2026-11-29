package io.github.spysyweeb.beamline.app.online

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * 0.1.43, audit F75: once OSM's map of the spot was read, a node of the pack inside that box that OSM did not return is
 * gone from OSM (the pack is older): it is no "Already on the map here" and no duplicate. A way stays (the fixer's review:
 * OSM's map holds a way only when one of its nodes is in the box, so a large building around the point is not in it), and
 * so do a relation (the map answer does not always hold them) and a pack place outside the box. Made-up places only.
 */
class SpotCheckTest {
    private val lat = 42.1
    private val lon = -80.1

    private fun pack(osm: String?, dLat: Double, name: String = "Gone Threads") =
        NearbyPlace(osm, name, "clothes", "Clothing store", lat + dLat, lon, SpotCheck.metres(lat, lon, lat + dLat, lon), fromOsm = false)

    @Test
    fun aPackPlaceOsmDidNotReturnInsideTheBoxIsDropped() {
        val osm = listOf(
            NearbyPlace("n2", "Here Threads", "clothes", "Clothing store", lat, lon + 0.0001, 8.0, fromOsm = true,
                tags = mapOf("shop" to "clothes", "name" to "Here Threads")),
        )
        val packs = listOf(
            pack("n1", 0.0001),                       // inside the box, not on OSM now: gone
            pack("w3", 0.0002),                       // a way: kept (the fixer's review: OSM may hold it though not return it)
            pack("r4", 0.0001),                       // a relation: kept
            pack("n2", 0.0, "Here Threads"),          // on OSM: OSM's object
            pack("n5", 0.0010),                       // outside the box (110 m north): kept
            pack(null, 0.0001, "No Id Threads"),      // no OSM id: kept
        )
        val merged = SpotCheck.merge(packs, osm, SpotCheck.box(lat, lon))
        assertEquals(setOf("n2", "w3", "r4", "n5", null), merged.map { it.osm }.toSet())
        assertEquals(listOf("n2"), merged.filter { it.fromOsm }.map { it.osm })
        assertEquals(listOf("n2", "r4", null, "w3"), SpotCheck.here(merged).map { it.osm }, "the gone one is not 'already here'")
        // OSM not read (offline): the pack alone, as before
        assertEquals(6, SpotCheck.merge(packs, null, SpotCheck.box(lat, lon)).size)
    }

    /**
     * The fixer's review: a big-box store mapped as one building way, about 150 m by 100 m around the pressed point, has none
     * of its corners in OSM's 120 m box, so OSM's map answer does not hold it. It is still "Already on the map here" and
     * still a duplicate of the same store added again.
     */
    @Test
    fun aLargeBuildingWithNoNodeInTheBoxStays() {
        // OSM's answer for the box: an ATM, and no corner of the store's outline (all of them are 50 m and 75 m out)
        val answer = """{"version":"0.6","elements":[""" +
            """{"type":"node","id":9,"lat":${lat + 0.0001},"lon":$lon,"version":1,"tags":{"amenity":"atm"}}]}"""
        val osm = SpotCheck.fromMap(answer, lat, lon)!!
        assertEquals(listOf("n9"), osm.map { it.osm })
        val store = NearbyPlace("w7", "Big Box Market", "grocery", "Grocery store", lat + 0.00003, lon,
            SpotCheck.metres(lat, lon, lat + 0.00003, lon), fromOsm = false)
        val merged = SpotCheck.merge(listOf(store), osm, SpotCheck.box(lat, lon))
        assertEquals(listOf("w7", "n9"), merged.map { it.osm })
        assertEquals(listOf("w7", "n9"), SpotCheck.here(merged).map { it.osm }, "the store is already here")
        assertEquals(listOf("w7"), SpotCheck.duplicates(PlaceTypes.byCode("grocery")!!, "Big Box Market", merged).map { it.osm })
    }
}
