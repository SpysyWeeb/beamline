package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.search.address.AddressIndex
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The address answer of [SearchService.withAddress]: the house of the typed number leads the list ([SearchResult.lead])
 * and stays first through the merge and the list rule. A made-up place (made-up names, numbers and points): Exampleton
 * (ZIPs 16998 and 16993) with its mail town Exampletown (16997), Exampleton Haven north of it, two towns named
 * Exampleville 60 km apart, and Othertown, a mail town that serves none of Exampleton. "Example Street" runs through
 * each of them. The engine's own answer is made by hand ([row], [response]).
 */
class AddressAnswerTest {
    private val dir: File = Files.createTempDirectory("Beamline answer test ").toFile()

    @AfterEach
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val rules = SearchAppRules.bundled()
    private var made = 0
    private lateinit var searchFile: File

    private fun service(): SearchService {
        val d = File(dir, "${made++}").also { it.mkdirs() }
        searchFile = searchDb(d)
        return SearchService(SearchEngine(searchFile.path), AddressIndex(addressDb(d).path))
    }

    /**
     * Streets 101 (Exampleton), 102 (Exampleton Haven), 103 (Exampleville near), 104 (Exampleville far), 107 ("Example Mill Road",
     * Exampleton), 108 ("J Example Lane", Exampleton).
     */
    private fun searchDb(d: File): File {
        val f = File(d, "search.sqlite")
        fun street(id: Long, name: String, key: String, muni: Long, lat: Double, lon: Double) = listOf(
            "INSERT INTO entry VALUES ($id, 2, '$name', '${name.lowercase()}', NULL, 'residential', $lat, $lon, 0.4, $muni, NULL, NULL, 'Example County')",
            "INSERT INTO street VALUES ($id, 1, 800, $id, '$key')",
            "INSERT INTO street_line VALUES ($id, X'${MiniPack.lineBlob(lat to lon - 0.005, lat to lon + 0.005)}')",
            "INSERT INTO entry_rtree VALUES ($id, $lat, $lat, ${lon - 0.005}, ${lon + 0.005})",
        )
        MiniPack.exec(f,
            "CREATE TABLE category(id INTEGER PRIMARY KEY, code TEXT, label TEXT)",
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)",
            "INSERT INTO meta VALUES ('schema_version', '1'), ('addr_key', '{\"table_version\": \"2\"}'), ('state', 'PA')",
            "CREATE TABLE entry(id INTEGER PRIMARY KEY, kind INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL, alt_keys TEXT, " +
                "type TEXT, lat REAL NOT NULL, lon REAL NOT NULL, importance REAL NOT NULL, muni_id INTEGER, county_id INTEGER, brand_id INTEGER, subtitle TEXT)",
            "CREATE TABLE street(entry_id INTEGER PRIMARY KEY, way_count INTEGER, length_m INTEGER, osm_way INTEGER, addr_key TEXT)",
            "CREATE TABLE street_line(entry_id INTEGER PRIMARY KEY, line BLOB NOT NULL)",
            "CREATE VIRTUAL TABLE entry_rtree USING rtree(id, minlat, maxlat, minlon, maxlon)",
            "INSERT INTO entry VALUES (1, 1, 'Exampleton', 'exampleton', NULL, 'township', 41.5, -77.6, 0.5, NULL, NULL, NULL, 'Township, Example County, PA')",
            "INSERT INTO entry VALUES (2, 1, 'Exampleton Haven', 'exampleton haven', NULL, 'borough', 41.52, -77.6, 0.5, NULL, NULL, NULL, 'Borough, Example County, PA')",
            "INSERT INTO entry VALUES (4, 1, 'Exampleville', 'exampleville', NULL, 'township', 41.45, -77.6, 0.5, NULL, NULL, NULL, 'Township, Example County, PA')",
            "INSERT INTO entry VALUES (5, 1, 'Exampleville', 'exampleville', NULL, 'township', 41.9, -77.1, 0.5, NULL, NULL, NULL, 'Township, Far County, PA')",
            *street(101, "Example Street", "example st", 1, 41.5, -77.6).toTypedArray(),
            *street(102, "Example Street", "example st", 2, 41.52, -77.6).toTypedArray(),
            *street(103, "Example Street", "example st", 4, 41.45, -77.6).toTypedArray(),
            *street(104, "Example Street", "example st", 5, 41.9, -77.1).toTypedArray(),
            *street(107, "Example Mill Road", "example ml rd", 1, 41.51, -77.6).toTypedArray(),
            *street(108, "J Example Lane", "j example ln", 1, 41.49, -77.62).toTypedArray(),
        )
        return f
    }

    /**
     * Localities 1 (Exampleton, 16998), 2 (Exampletown 16997, mail of Exampleton), 3 (Exampleton Haven), 4 and 5 (the
     * two Exampleville, near and far), 6 (Othertown, its own municipality), 7 (Exampleton's ZIP 16993, no place of the
     * search file). Streets 10 to 13 "Example Street" in Exampleton, Exampleton Haven, the far and the near Exampleville;
     * 15 "Example Mill Road"; 16 "Side Lane", crossing Example Street; 17 "J Example Lane" in Exampleton, south-west of
     * Example Street, with a house 12. Houses 3 m north of Example Street's line.
     */
    private fun addressDb(d: File): File {
        val f = File(d, "addresses.sqlite")
        fun e6(v: Double) = Math.round(v * 1e6)
        fun house(id: Int, street: Int, hn: String, lat: Double, lon: Double) =
            "($id, $street, '$hn', ${hn.takeWhile { it.isDigit() }}, NULL, ${e6(lat)}, ${e6(lon)}, 'nad')"
        MiniPack.exec(f,
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)",
            "INSERT INTO meta VALUES ('state', 'PA'), ('normalisation_table_version', '2')",
            "CREATE TABLE places(place_key TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, zip TEXT, county_fips TEXT, n INTEGER)",
            "INSERT INTO places VALUES ('exampleton', 'Exampleton', 'municipality', '16998', '42999', 5), " +
                "('exampletown', 'Exampletown', 'postal', '16997', '42999', 5), " +
                "('exampleton haven', 'Exampleton Haven', 'municipality', '16995', '42999', 5), " +
                "('exampleville', 'Exampleville', 'municipality', '16990', '42001', 5), " +
                "('exampleville', 'Exampleville', 'municipality', '16890', '42002', 5), " +
                "('othertown', 'Othertown', 'postal', '16996', '42999', 5)",
            "CREATE TABLE localities(id INTEGER PRIMARY KEY, zip TEXT, city TEXT, city_key TEXT, city_src TEXT, municipality TEXT, muni_key TEXT, county_fips TEXT NOT NULL)",
            "INSERT INTO localities VALUES (1, '16998', 'Exampleton', 'exampleton', 'source', 'Exampleton', 'exampleton', '42999'), " +
                "(2, '16997', 'Exampletown', 'exampletown', 'source', 'Exampleton', 'exampleton', '42999'), " +
                "(3, '16995', 'Exampleton Haven', 'exampleton haven', 'source', 'Exampleton Haven', 'exampleton haven', '42999'), " +
                "(4, '16990', 'Exampleville', 'exampleville', 'source', 'Exampleville', 'exampleville', '42001'), " +
                "(5, '16890', 'Exampleville', 'exampleville', 'source', 'Exampleville', 'exampleville', '42002'), " +
                "(6, '16996', 'Othertown', 'othertown', 'source', 'Othertown', 'othertown', '42999'), " +
                "(7, '16993', 'Exampleton', 'exampleton', 'source', 'Exampleton', 'exampleton', '42999')",
            "CREATE TABLE streets(id INTEGER PRIMARY KEY, street TEXT NOT NULL, street_key TEXT NOT NULL, street_core TEXT NOT NULL, locality_id INTEGER NOT NULL, " +
                "n_points INTEGER NOT NULL, n_ranges INTEGER NOT NULL, lat_e6 INTEGER, lon_e6 INTEGER)",
            "INSERT INTO streets VALUES (10, 'Example Street', 'example st', 'example', 1, 9, 0, ${e6(41.5)}, ${e6(-77.6)}), " +
                "(11, 'Example Street', 'example st', 'example', 3, 1, 0, ${e6(41.52)}, ${e6(-77.6)}), " +
                "(12, 'Example Street', 'example st', 'example', 5, 1, 0, ${e6(41.9)}, ${e6(-77.1)}), " +
                "(13, 'Example Street', 'example st', 'example', 4, 1, 0, ${e6(41.45)}, ${e6(-77.6)}), " +
                "(15, 'Example Mill Road', 'example ml rd', 'example ml', 1, 1, 0, ${e6(41.51)}, ${e6(-77.6)}), " +
                "(16, 'Side Lane', 'side ln', 'side', 1, 1, 0, ${e6(41.5025)}, ${e6(-77.6)}), " +
                "(17, 'J Example Lane', 'j example ln', 'j example', 1, 1, 0, ${e6(41.49)}, ${e6(-77.62)})",
            "CREATE TABLE addresses(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, hn TEXT NOT NULL, hn_int INTEGER, unit TEXT, lat_e6 INTEGER NOT NULL, lon_e6 INTEGER NOT NULL, source TEXT NOT NULL)",
            "INSERT INTO addresses VALUES " + listOf(
                house(1, 10, "120", 41.5003, -77.6), house(2, 10, "14", 41.5003, -77.604), house(3, 10, "14a", 41.5003, -77.6042),
                house(4, 10, "12", 41.5003, -77.602), house(5, 10, "5", 41.5003, -77.6031), house(6, 10, "5 1/2", 41.5003, -77.603),
                house(7, 10, "501", 41.5003, -77.596), house(8, 10, "150", 41.5003, -77.599), house(9, 11, "5", 41.5203, -77.6031),
                house(10, 12, "120", 41.9003, -77.1), house(11, 13, "120", 41.4503, -77.6), house(12, 15, "130", 41.5103, -77.6),
                // the corner house of Side Lane, 22 m from Example Street's line
                house(13, 16, "140", 41.5002, -77.5999), house(14, 17, "12", 41.4903, -77.62),
            ).joinToString(", "),
            "CREATE TABLE edges(id INTEGER PRIMARY KEY, geom BLOB NOT NULL)",
            "CREATE TABLE ranges(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, edge_id INTEGER NOT NULL, side TEXT, hn_from INTEGER NOT NULL, " +
                "hn_to INTEGER NOT NULL, hn_lo INTEGER NOT NULL, hn_hi INTEGER NOT NULL, parity TEXT, source TEXT NOT NULL)",
            "CREATE INDEX streets_key ON streets(street_key)",
            "CREATE INDEX streets_core ON streets(street_core)",
            "CREATE INDEX streets_locality ON streets(locality_id)",
            "CREATE INDEX addresses_street_hn ON addresses(street_id, hn)",
            "CREATE INDEX places_key ON places(place_key)",
            "CREATE INDEX localities_zip ON localities(zip)",
            "CREATE INDEX localities_city ON localities(city_key)",
            "CREATE INDEX localities_muni ON localities(muni_key)",
        )
        return f
    }

    /** A street row as the engine gives it: [located] puts the house [hn] on it (its point, POINT, "<hn> " in the title). */
    private fun row(id: Long = 101, name: String = "Example Street", lat: Double = 41.5, lon: Double = -77.6, score: Double = 1.2,
                    tier: String = "exact", hn: String = "120", located: Boolean = false, km: Double? = null, inPlace: Boolean? = null) = SearchResult(
        id = id, kind = SearchResult.Kind.STREET, title = if (located) "$hn $name" else name, subtitle = "Example County",
        categoryId = "residential", categoryLabel = "Street", lat = lat, lon = lon, distanceKm = km, brandId = null,
        address = AddressInfo(hn, name, if (located) AddressInfo.Accuracy.POINT else AddressInfo.Accuracy.STREET),
        score = score, how = "name", tier = tier, inPlace = inPlace,
    )

    private fun poi(id: Long = 5000, score: Double = 0.5, km: Double? = null, inPlace: Boolean? = null) = SearchResult(
        id = id, kind = SearchResult.Kind.POI, title = "Example Cafe $id", subtitle = "Exampleton", categoryId = "cafe",
        categoryLabel = "Cafe", lat = 41.501, lon = -77.601, distanceKm = km, brandId = null, address = null, score = score,
        how = "name", tier = "word_prefix", inPlace = inPlace,
    )

    private fun response(query: String, vararg rows: SearchResult, named: NamedPlace? = null, hn: String = "120") =
        SearchResponse(query, emptyList(), rows.toList(), 1.0, null, false, houseNumber = hn, namedPlace = named)

    private val exampleton = NamedPlace("Exampleton", 41.5, -77.6)
    private val exampletown = NamedPlace("Exampletown", 41.505, -77.6)

    /** The screen's list of an answer of the pack: the merge (rule S4) and the list rule, the screen's limit of 100 asked. */
    private fun listed(r: SearchResponse): MultiSearchResponse {
        val pack = MiniPack.pack("us-xx", searchFile)
        val (rows, byScore) = MultiPackSearch.merge(listOf(pack to r), rules.dedupeM, ASKED)
        return ListRule.shaped(MultiSearchResponse(r.query, rows, listOf(pack.packId), byScore, r.houseNumber, false, r.ms, r.namedPlace), rules)
    }

    private fun shown(r: SearchResponse) = listed(r).results.map { it.result }

    private fun metres(r: SearchResult, lat: Double, lon: Double) = Geo.haversineKm(r.lat, r.lon, lat, lon) * 1000.0

    @Test
    fun aLocatedHouseUnderAStreetRowOfTheTypedMailTownLeads() {
        service().use { s ->
            val house = row(located = true, lat = 41.5003, score = 1.5, inPlace = false)
            val engine = response("120 example st exampletown", house, poi(score = 2.0, inPlace = false), named = exampletown)
            val out = s.withAddress(engine, 41.505, -77.6, ASKED)
            val first = shown(out)[0]
            assertEquals(101L, first.id)
            assertEquals(1, first.lead)
            assertEquals(true, first.inPlace)
            assertEquals(true, first.address?.localityMatch)
            assertEquals("120 Example Street", first.title)
            // one house once: the lookup's point of the same house is not a second row
            assertEquals(listOf(101L, 5000L), out.results.map { it.id })
        }
    }

    @Test
    fun theHouseIsRowOneAfterElevenNearerStreets() {
        service().use { s ->
            val streets = (1..11).map { i ->
                row(id = 200L + i, name = "Example Lane $i", lat = 41.49, lon = -77.6 + i * 0.0005, score = 1.0, tier = "any_word", km = 0.05 * i)
            }
            val house = row(located = true, lat = 41.5003, score = 0.3, tier = "any_word", km = 1.15)
            val engine = response("120 example st exampleton", *(streets + house).toTypedArray(), named = exampleton)
            val list = shown(s.withAddress(engine, 41.49, -77.6, ASKED))
            assertEquals(rules.mergeLimit, list.size)
            assertEquals(101L, list[0].id)
            assertEquals(1, list[0].lead)
        }
    }

    @Test
    fun ofTwoTownsOfOneNameTheNearerHouseLeads() {
        service().use { s ->
            val far = row(id = 104, lat = 41.9, lon = -77.1, score = 1.3)
            val near = row(id = 103, lat = 41.45, lon = -77.6, score = 1.2)
            // the engine named the farther town
            val engine = response("120 example st exampleville", far, near, poi(), named = NamedPlace("Exampleville", 41.9, -77.1))
            val first = shown(s.withAddress(engine, 41.452, -77.6, ASKED))[0]
            assertEquals(1, first.lead)
            assertTrue(metres(first, 41.4503, -77.6) < 1.0, "${metres(first, 41.4503, -77.6)} m from the nearer house")
            assertEquals("Exampleville, PA 16990", first.subtitle)
        }
    }

    @Test
    fun aZipThatIsNoPlaceOfTheSearchFileLeadsItsHouse() {
        service().use { s ->
            // the engine names no place for 16993 and keeps the street only by its other words
            val house = row(located = true, lat = 41.5003, score = 0.3, tier = "any_word")
            val engine = response("120 example st 16993", house, poi(score = 1.0))
            val first = shown(s.withAddress(engine, 41.5, -77.6, ASKED))[0]
            assertEquals(101L, first.id)
            assertEquals(1, first.lead)
            assertEquals(true, first.address?.localityMatch)
        }
    }

    @Test
    fun wordsAfterTheStreetDoNotLoseTheHouse() {
        service().use { s ->
            for (q in listOf(
                "120 Example St, Exampleton, PA 16998-1234", "120 example st exampleton pa 16998 1234", "120 example st exampleton pa usa",
                "120 example st apt 4 exampleton", "120 example st exampleton p", "120 example st exampleton pa 169",
            )) {
                // one word the engine cannot read: the located row falls to the any-word tier, without the house bonus
                val house = row(located = true, lat = 41.5003, score = 0.3, tier = "any_word")
                val engine = response(q, house, row(id = 107, name = "Example Mill Road", lat = 41.51, score = 0.9, tier = "any_word"),
                    poi(score = 1.0), named = exampleton)
                val first = shown(s.withAddress(engine, 41.501, -77.6, ASKED))[0]
                assertEquals(101L, first.id, q)
                assertEquals(1, first.lead, q)
                assertEquals("120 Example Street", first.title, q)
            }
        }
    }

    /** A guard of the unfinished last word: a whole town is the town, never the beginning of a longer one. */
    @Test
    fun aWholeTownWithoutATrailingSpaceIsTheTown() {
        service().use { s ->
            val here = row(located = true, hn = "5", lat = 41.5003, lon = -77.6031, score = 2.0)
            val haven = row(id = 102, located = true, hn = "5", lat = 41.5203, lon = -77.6031, score = 2.1)
            fun answer(q: String) = s.withAddress(response(q, haven, here, poi(), named = exampleton, hn = "5"), 41.5203, -77.6031, ASKED)
            val typing = answer("5 example st exampleton")
            assertEquals(answer("5 example st exampleton ").results, typing.results)
            assertTrue(typing.results.none { it.id == 102L && it.lead != null }, "the house in Exampleton Haven does not lead")
        }
    }

    @Test
    fun aHalfTypedTownShowsNoNotInTownNote() {
        service().use { s ->
            val engine = response("120 example st exampl", row(), poi(), named = exampleton)
            val out = s.withAddress(engine, 41.501, -77.6, ASKED)
            assertTrue(out.results.none { it.address?.localityMatch == false }, out.results.map { it.title }.toString())
            val first = shown(out)[0]
            assertEquals(1, first.lead)
            assertEquals("120 Example Street", first.title)
            assertNull(first.address?.localityMatch)
        }
    }

    @Test
    fun aLeadingRowInTheMailTownSaysNear() {
        service().use { s ->
            val house = row(located = true, lat = 41.5003, score = 2.5, inPlace = false)
            val engine = response("120 example st exampletown", house, poi(inPlace = false), named = exampletown)
            val list = listed(s.withAddress(engine, 41.505, -77.6, ASKED))
            assertFalse(ListRule.noneIn(list), "no \"None in Exampletown\" above its own house")
            assertEquals(101L, list.results[0].result.id)
        }
    }

    @Test
    fun aRowWithinReachButFiledElsewhereIsTheLastRowWithTheNote() {
        service().use { s ->
            // Othertown, 1 km from Example Street, serves none of Exampleton; house 150 is filed under Exampleton
            val others = (1..11).map { i -> poi(id = 5000L + i, score = 1.0 - i * 0.05, km = 0.1 * i) }
            val engine = response("150 example st othertown", row(km = 0.5), *others.toTypedArray(),
                named = NamedPlace("Othertown", 41.51, -77.6), hn = "150")
            val list = shown(s.withAddress(engine, 41.51, -77.6, ASKED))
            assertEquals(rules.mergeLimit, list.size)
            val last = list.last()
            assertEquals("150 Example Street", last.title)
            assertEquals(false, last.address?.localityMatch)
            assertEquals(SearchResult.LEAD_LAST, last.lead)
            assertTrue(list.none { (it.lead ?: 0) > 0 })
        }
    }

    @Test
    fun aStoredLetterNumberIsFound() {
        service().use { s ->
            // "14a": the engine reads it and locates it; "14 a": the engine reads only 14 and locates house 14
            for ((q, engineHn) in listOf("14a example st exampleton" to "14a", "14 a example st exampleton" to "14")) {
                val lon = if (engineHn == "14a") -77.6042 else -77.604
                val engine = response(q, row(located = true, hn = engineHn, lat = 41.5003, lon = lon, score = 2.0), poi(), named = exampleton, hn = engineHn)
                val first = shown(s.withAddress(engine, 41.501, -77.6, ASKED))[0]
                assertEquals(1, first.lead, q)
                assertEquals("14a", first.address?.houseNumber?.lowercase(), q)
                assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy, q)
                assertTrue(metres(first, 41.5003, -77.6042) < 1.0, q)
            }
        }
    }

    @Test
    fun aLetterNumberFallsBackToTheWholeNumberAsAnEstimate() {
        service().use { s ->
            // no house 12A in the file: the engine locates nothing
            val engine = response("12A Example Street, Exampleton", row(), poi(), named = exampleton, hn = "12a")
            val first = shown(s.withAddress(engine, 41.501, -77.6, ASKED))[0]
            assertEquals("12A Example Street", first.title)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, first.address?.accuracy, "Estimated address")
            assertEquals(1, first.lead)
            assertTrue(metres(first, 41.5003, -77.602) < 1.0, "at house 12")
        }
    }

    /** A letter typed apart from the number that begins the name of a street the engine shows is the street's, not the number's. */
    @Test
    fun aLetterThatBeginsTheStreetsNameIsNotTheNumbers() {
        service().use { s ->
            // the engine reads 12 and locates house 12 on "J Example Lane"; the parser alone reads 12J on "Example Lane"
            fun lane() = row(id = 108, name = "J Example Lane", located = true, hn = "12", lat = 41.4903, lon = -77.62, score = 2.0)
            val out = s.withAddress(response("12 j example ln exampleton", lane(), poi(), named = exampleton, hn = "12"), 41.4903, -77.62, ASKED)
            val first = shown(out)[0]
            assertEquals(108L, first.id, first.title)
            assertEquals("12 J Example Lane", first.title)
            assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy)
            assertEquals(1, first.lead)
            assertEquals(true, first.inPlace)
            assertTrue(out.results.none { it.title.startsWith("12J", ignoreCase = true) }, out.results.map { it.title }.toString())
            // the same text with no town: the located row leads
            val noTown = s.withAddress(response("12 j example ln", lane(), poi(), hn = "12"), 41.4903, -77.62, ASKED)
            assertEquals(1, noTown.results.first { it.id == 108L }.lead)
        }
    }

    /** A guard: a letter typed apart stays the number's when no street the engine shows is known by the letter and the typed street ("12 a example st" is 12A). */
    @Test
    fun aLetterTypedApartStaysTheNumbersWithoutSuchAStreet() {
        service().use { s ->
            // no "A Example Street" in the files; the engine reads 12 and locates house 12 on Example Street
            val house = row(located = true, hn = "12", lat = 41.5003, lon = -77.602, score = 2.0)
            val out = s.withAddress(response("12 a example st exampleton", house, poi(), named = exampleton, hn = "12"), 41.501, -77.6, ASKED)
            // the list before: house 12's point titled with the number as typed, estimated, leading; then the cafe
            val estimate = house.copy(title = "12a Example Street", lead = 1, inPlace = true, score = 0.5001,
                address = AddressInfo("12a", "Example Street", AddressInfo.Accuracy.INTERPOLATED, true, false))
            assertEquals(listOf(estimate, poi()), out.results)
        }
    }

    @Test
    fun aFractionIsRead() {
        service().use { s ->
            // the engine reads only 5 and locates house 5, 8 m from 5 1/2
            val engine = response("5 1/2 example st exampleton", row(located = true, hn = "5", lat = 41.5003, lon = -77.6031, score = 2.0), poi(),
                named = exampleton, hn = "5")
            val first = shown(s.withAddress(engine, 41.501, -77.6, ASKED))[0]
            assertEquals(1, first.lead)
            assertEquals("5 1/2 Example Street", first.title)
            assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy)
            assertTrue(metres(first, 41.5003, -77.603) < 1.0)
        }
    }

    @Test
    fun aTypedRangeIsItsFirstNumber() {
        service().use { s ->
            // the engine reads 501 and locates it; 501-503 is not in the file
            val engine = response("501-503 example st exampleton", row(located = true, hn = "501", lat = 41.5003, lon = -77.596, score = 2.0), poi(),
                named = exampleton, hn = "501")
            val list = shown(s.withAddress(engine, 41.501, -77.6, ASKED))
            val first = list[0]
            assertEquals(1, first.lead)
            assertEquals("501-503 Example Street", first.title)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, first.address?.accuracy)
            assertTrue(metres(first, 41.5003, -77.596) < 1.0)
            assertTrue(list.none { it.title.startsWith("501 ") }, "never a title with a number that was not typed")
        }
    }

    /** A guard of today's output: no house number, the engine's answer as it is. */
    @Test
    fun withoutANumberTheListIsTodays() {
        service().use { s ->
            val engine = SearchResponse("example st exampleton", emptyList(), listOf(row().copy(address = null), poi()), 1.0, null, false)
            assertSame(engine, s.withAddress(engine, 41.501, -77.6, ASKED))
        }
    }

    /** A guard: a house the engine located on a street that only shares a word with the typed one never leads. */
    @Test
    fun aStreetThatOnlySharesWordsNeverLeads() {
        service().use { s ->
            val mill = row(id = 107, name = "Example Mill Road", located = true, hn = "130", lat = 41.5103, score = 2.0, tier = "any_word")
            val out = s.withAddress(response("130 example st exampleton", mill, poi(), named = exampleton, hn = "130"), 41.5103, -77.6, ASKED)
            assertTrue(out.results.none { it.lead != null }, out.results.map { "${it.title} ${it.lead}" }.toString())
        }
    }

    /** A guard: the crossing street's house at the corner is never shown as the typed street's, with or without a town. */
    @Test
    fun aCornerHouseFiledUnderTheCrossingStreetIsNotShown() {
        service().use { s ->
            for (q in listOf("140 example st exampleton", "140 example st")) {
                val out = s.withAddress(response(q, row(), poi(), named = exampleton.takeIf { q.endsWith("exampleton") }, hn = "140"), 41.5004, -77.5999, ASKED)
                val houses = out.results.filter { (it.address?.accuracy ?: AddressInfo.Accuracy.STREET) != AddressInfo.Accuracy.STREET }
                assertTrue(out.results.none { it.title.contains("Side") } && houses.none { metres(it, 41.5002, -77.5999) < 30.0 }, q)
            }
        }
    }

    /** A guard: another state typed, with a town or without, leads nothing. */
    @Test
    fun anotherStateLeadsNothing() {
        service().use { s ->
            for (q in listOf("120 example st exampleton oh", "120 example st oh")) {
                val out = s.withAddress(response(q, row(), poi()), 41.501, -77.6, ASKED)
                assertTrue(out.results.none { it.lead != null }, q)
                assertEquals(101L, out.results[0].id, q)
            }
        }
    }

    /** Another state typed with a town, the engine locating no house: the town's house after the engine's rows, with its note. */
    @Test
    fun anotherStateTypedWithATownKeepsTheHouseWithItsNote() {
        service().use { s ->
            val engine = response("120 example st exampleton oh", row(), poi())
            val out = s.withAddress(engine, 41.501, -77.6, ASKED)
            assertEquals(engine.results, out.results.take(2))
            assertEquals(3, out.results.size, out.results.map { it.title }.toString())
            val house = out.results[2]
            assertEquals("120 Example Street", house.title)
            assertEquals(true, house.address?.stateMismatch)
            assertEquals(false, house.address?.localityMatch)
            assertNull(house.lead)
            assertTrue(engine.results.all { house.score < it.score }, "${house.score}")
            assertTrue(shown(out).any { it.id == house.id })
        }
    }

    /** A guard: another state typed with a town, where the engine located the house: the engine's answer as it is. */
    @Test
    fun anotherStateTypedWhereTheEngineLocatedTheHouseAddsNothing() {
        service().use { s ->
            val engine = response("120 example st exampleton oh", row(located = true, lat = 41.5003, score = 2.0), poi())
            assertSame(engine, s.withAddress(engine, 41.501, -77.6, ASKED))
        }
    }

    /**
     * With no town typed: of two houses the engine located the nearer leads and the other is second, the house of the
     * number in the near Exampleville (5.6 km) third; a house found along the street shown leads, its score as before.
     */
    @Test
    fun withNoTownTheNearerLocatedHouseLeads() {
        service().use { s ->
            // two houses the engine located: the better-scored one in Exampleton Haven, the other nearer
            val haven = row(id = 102, located = true, lat = 41.5203, score = 2.5)
            val here = row(located = true, lat = 41.5003, score = 2.0)
            val engine = response("120 example st", haven, here, poi())
            val out = s.withAddress(engine, 41.5004, -77.6, ASKED)
            assertEquals(listOf(101L, 102L), out.results.take(2).map { it.id })
            assertEquals(listOf(1, 2, 3), out.results.take(3).map { it.lead })
            val third = out.results[2]
            assertEquals(SearchResult.Kind.ADDRESS, third.kind)
            assertTrue(metres(third, 41.4503, -77.6) < 1.0, "${metres(third, 41.4503, -77.6)} m from the near Exampleville's house")
            assertEquals("Exampleville, PA 16990", third.subtitle)
            assertEquals(listOf(5000L), out.results.drop(3).map { it.id })
            assertEquals(listOf(101L, 102L), shown(out).take(2).map { it.id })
            // a house found along the street shown: first, as before
            val along = s.withAddress(response("150 example st", row(), poi(), hn = "150"), 41.5004, -77.599, ASKED)
            val first = shown(along)[0]
            assertEquals(SearchResult.Kind.ADDRESS, first.kind)
            assertEquals("150 Example Street", first.title)
            assertEquals(Py.round(1.2 + s.engine.rk.wHouseLocated, 4), first.score)
            assertEquals(1, first.lead)
        }
    }

    /** No town typed and a number the engine reads otherwise ("5" of "5 1/2"): the number as typed is found, exact, leading. */
    @Test
    fun withNoTownANumberWithAFractionIsReadAsTyped() {
        service().use { s ->
            val out = s.withAddress(response("5 1/2 example st", row(), poi(), hn = "5"), 41.5004, -77.603, ASKED)
            val first = shown(out)[0]
            assertEquals("5 1/2 Example Street", first.title)
            assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy)
            assertEquals(1, first.lead)
            assertTrue(metres(first, 41.5003, -77.603) < 1.0)
            assertTrue(out.results.none { it.title.startsWith("5 Example") }, out.results.map { it.title }.toString())
        }
    }

    /** No town typed: the engine located the house 60 km away; it stays first, the houses of the name 5 and 10.6 km away after it. */
    @Test
    fun aHouseTheEngineLocatedFarAwayStaysFirstOverANearerSameNamedStreet() {
        service().use { s ->
            val far = row(id = 104, located = true, lat = 41.9003, lon = -77.1, score = 2.0)
            val engine = response("120 example st", far, poi())
            val out = s.withAddress(engine, 41.405, -77.6, ASKED).results
            assertEquals(far.copy(lead = 1), out[0])
            assertTrue(metres(out[1], 41.4503, -77.6) < 1.0, "the near Exampleville's house second")
            assertEquals("Exampleville, PA 16990", out[1].subtitle)
            assertTrue(metres(out[2], 41.5003, -77.6) < 1.0, "Exampleton's third")
            assertEquals(listOf(2, 3), out.drop(1).take(2).map { it.lead })
            assertEquals(listOf(5000L), out.drop(3).map { it.id })
        }
    }

    /**
     * No town typed: the engine located the house 60 km away but puts another row above it; the houses of the number
     * nearby lead (the near Exampleville's 5 km away, Exampleton's), the far house stays the engine's own row.
     */
    @Test
    fun aFarLocatedHouseTheEngineDidNotPutFirstGivesWayToHousesNearby() {
        service().use { s ->
            val far = row(id = 104, located = true, lat = 41.9003, lon = -77.1, score = 2.0)
            val engine = response("120 example st", poi(score = 2.5), far)
            val out = s.withAddress(engine, 41.405, -77.6, ASKED).results
            assertTrue(metres(out[0], 41.4503, -77.6) < 1.0, out.map { "${it.id} ${it.lead}" }.toString())
            assertEquals("Exampleville, PA 16990", out[0].subtitle)
            assertTrue(metres(out[1], 41.5003, -77.6) < 1.0, "Exampleton's second")
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(engine.results, out.drop(2))
        }
    }

    /**
     * Words that begin a known town ("exampleton h"): the house in Exampleton Haven first, Exampleton's second; the house
     * the engine located 60 km away in the far Exampleville, the first row of the other towns, leads nothing.
     */
    @Test
    fun withAHalfTypedTownAFarLocatedHouseOfAnotherTownLeadsNothing() {
        service().use { s ->
            val far = row(id = 104, located = true, hn = "5", lat = 41.9003, lon = -77.1, score = 2.0)
            val engine = response("5 example st exampleton h", far, poi(), hn = "5")
            val out = s.withAddress(engine, 41.501, -77.6, ASKED).results
            assertTrue(metres(out[0], 41.5203, -77.6031) < 1.0, out.map { it.title }.toString())
            assertEquals("Exampleton Haven, PA 16995", out[0].subtitle)
            assertTrue(metres(out[1], 41.5003, -77.6031) < 1.0, out.map { "${it.id} ${it.lead}" }.toString())
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(engine.results, out.drop(2))
        }
    }

    /** A guard: with no position and no place named, nothing is far: both houses the engine located lead, in its order. */
    @Test
    fun withNoPositionEveryLocatedHouseLeadsAsBefore() {
        service().use { s ->
            val here = row(located = true, lat = 41.5003, score = 2.5)
            val far = row(id = 104, located = true, lat = 41.9003, lon = -77.1, score = 2.0)
            val engine = response("120 example st", here, far, poi())
            val out = s.withAddress(engine, null, null, ASKED).results
            assertEquals(listOf(here.copy(lead = 1), far.copy(lead = 2), poi()), out)
        }
    }

    /** A town typed that two places of the file are called: both houses lead (each in the typed place), the nearer first. */
    @Test
    fun bothTownsHousesLeadTheNearerFirst() {
        service().use { s ->
            val far = row(id = 104, lat = 41.9, lon = -77.1, score = 1.3)
            val near = row(id = 103, lat = 41.45, lon = -77.6, score = 1.2)
            val engine = response("120 example st exampleville", far, near, poi(), named = NamedPlace("Exampleville", 41.9, -77.1))
            val list = shown(s.withAddress(engine, 41.452, -77.6, ASKED))
            assertTrue(metres(list[0], 41.4503, -77.6) < 1.0)
            assertTrue(metres(list[1], 41.9003, -77.1) < 1.0)
            assertEquals(listOf("Exampleville, PA 16990", "Exampleville, PA 16890"), list.take(2).map { it.subtitle })
            assertEquals(listOf(1, 2), list.take(2).map { it.lead })
            assertEquals(listOf(true, true), list.take(2).map { it.inPlace })
            assertEquals(listOf(true, true), list.take(2).map { it.address?.localityMatch })
            assertTrue(list[1].score <= list[0].score)
            assertTrue(list.drop(2).none { it.lead != null })
        }
    }

    /** Words that begin a known town ("examplev"): the house in a town that begins with them leads, the nearer one in Exampleton second. */
    @Test
    fun rowsInTownsThatBeginWithTheTypedLettersComeFirst() {
        service().use { s ->
            val out = s.withAddress(response("120 example st examplev", row(), poi()), 41.501, -77.6, ASKED).results
            assertTrue(metres(out[0], 41.4503, -77.6) < 1.0, out.map { it.title }.toString())
            assertEquals("Exampleville, PA 16990", out[0].subtitle)
            assertTrue(metres(out[1], 41.5003, -77.6) < 1.0)
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertTrue(out.none { it.address?.localityMatch == false })
        }
    }

    /** A town the address file does not know (left out of the reading): the house of the number nearby leads, with its own town. */
    @Test
    fun aTownTheAddressFileDoesNotKnowStillFindsTheHouseNearby() {
        service().use { s ->
            val engine = response("150 example st nowhereville", row(tier = "any_word"), poi(), hn = "150")
            val first = s.withAddress(engine, 41.501, -77.6, ASKED).results[0]
            assertEquals(SearchResult.Kind.ADDRESS, first.kind)
            assertEquals("150 Example Street", first.title)
            assertTrue(metres(first, 41.5003, -77.599) < 1.0)
            assertEquals("Exampleton, PA 16998", first.subtitle)
            assertEquals(1, first.lead)
            assertNull(first.inPlace)
            assertNull(first.address?.localityMatch)
        }
    }

    /** The engine names a place the address file does not know: the house is looked for around it, not around the position 60 km away. */
    @Test
    fun aPlaceOnlyTheEngineKnowsIsWhereTheHouseIsLookedFor() {
        service().use { s ->
            val engine = response("120 example st nowhereville", row(tier = "any_word"), row(id = 104, lat = 41.9, lon = -77.1, tier = "any_word"), poi(),
                named = NamedPlace("Nowhereville", 41.9, -77.1))
            val out = s.withAddress(engine, 41.501, -77.6, ASKED)
            val first = out.results[0]
            assertEquals(1, first.lead)
            assertTrue(metres(first, 41.9003, -77.1) < 1.0, "${metres(first, 41.9003, -77.1)} m from the far house")
            assertTrue(out.results.none { metres(it, 41.5003, -77.6) < 1.0 && it.lead != null }, "Exampleton's house does not lead")
            assertFalse(ListRule.noneIn(listed(out)))
        }
    }

    /** A guard: a located house that already scores above every other row leads with its own score. */
    @Test
    fun aLocatedHouseThatScoresBestKeepsItsScore() {
        service().use { s ->
            val here = row(located = true, lat = 41.5003, score = 2.7)
            val engine = response("120 example st", here, row(id = 103, lat = 41.45, score = 1.1), poi())
            assertEquals(here.copy(lead = 1), s.withAddress(engine, 41.5004, -77.6, ASKED).results[0])
        }
    }

    /** The lookup by key near the ranking point: a house of the typed street 14.5 km away (nine miles) leads, with its town. */
    @Test
    fun aHouseNineMilesOnLeadsWithItsTown() {
        county().use { s ->
            val engine = response("120 example ridge rd", row(id = 201, name = "Example Ridge Road"), poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            val first = out[0]
            assertEquals("120 Example Ridge Road", first.title)
            assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy)
            assertEquals("Examplefield, PA 16980", first.subtitle)
            assertEquals(1, first.lead)
            assertEquals(engine.results, out.drop(1))
        }
    }

    /** A guard: the only house of the number on the typed street lies 48 km away (thirty miles): the engine's answer as it is. */
    @Test
    fun aHouseThirtyMilesOnDoesNotLead() {
        county().use { s ->
            val engine = response("150 example ridge rd", row(id = 201, name = "Example Ridge Road"), poi(), hn = "150")
            assertSame(engine, s.withAddress(engine, 41.5, -77.6, ASKED))
        }
    }

    /** A census range under a name no street of the map has: its estimate leads, titled with the range's name. */
    @Test
    fun aRangeUnderANameNoMapStreetHasLeadsAnEstimate() {
        county().use { s ->
            val first = s.withAddress(response("120 example brook ln", poi()), 41.5, -77.6, ASKED).results[0]
            assertEquals("120 Example Brook Ln", first.title)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, first.address?.accuracy)
            assertEquals("Exampleton, PA 16998", first.subtitle)
            assertEquals(1, first.lead)
            assertTrue(metres(first, 41.518 - 10 / 111_195.0, -77.61 + 0.02 * 20 / 98) < 2.0)
        }
    }

    /** The typed street's address point 4 km away comes before an estimate 1 km away on a street of a compatible core. */
    @Test
    fun anExactPointBeatsANearerEstimateOnACompatibleStreet() {
        county().use { s ->
            val out = s.withAddress(response("120 example oak st", poi()), 41.5, -77.6, ASKED).results
            assertEquals("120 Example Oak Street", out[0].title)
            assertEquals(AddressInfo.Accuracy.POINT, out[0].address?.accuracy)
            assertEquals("120 E Example Oak St", out[1].title)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, out[1].address?.accuracy)
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
        }
    }

    /** An estimate 310 m from the address point of the same number on a street of its family is that house: one row, the point. */
    @Test
    fun anEstimateWithin500mOfTheExactPointOfItsFamilyIsThatHouse() {
        county().use { s ->
            val out = s.withAddress(response("150 example oak st", poi(), hn = "150"), 41.5, -77.6, ASKED).results
            assertEquals("150 Example Oak Street", out[0].title)
            assertEquals(AddressInfo.Accuracy.POINT, out[0].address?.accuracy)
            assertEquals(1, out[0].lead)
            assertEquals(listOf(5000L), out.drop(1).map { it.id })
        }
    }

    /** A guard: a number and a word the engine reads as a category, with a street of those words 32 km away: nothing leads. */
    @Test
    fun aNumberAndACategoryWordLeadNothing() {
        county().use { s ->
            val engine = response("120 example gas", poi()).copy(parse = listOf(ParseLabel("gas", "category", matches = listOf("fuel"))))
            assertSame(engine, s.withAddress(engine, 41.5, -77.6, ASKED))
        }
    }

    /** A guard: a number and a bare common word ("11 hill", no street type), with "Hill Road" 300 m away holding 11: nothing leads. */
    @Test
    fun aNumberAndABareCommonWordLeadNothing() {
        county().use { s ->
            val engine = response("11 hill", poi(), hn = "11")
            assertSame(engine, s.withAddress(engine, 41.5, -77.6, ASKED))
        }
    }

    /** A guard: a brand whose name starts with a number ("5 Example Burgers"), with a street of its words holding 5: nothing leads. */
    @Test
    fun aBrandThatStartsWithANumberLeadsNothing() {
        county().use { s ->
            val engine = response("5 example burgers", poi(), hn = "5")
                .copy(parse = listOf(ParseLabel("5 example burgers", "brand", matches = listOf("5 Example Burgers"))))
            assertSame(engine, s.withAddress(engine, 41.5, -77.6, ASKED))
        }
    }

    /** Four houses of the number on streets of the typed name 2, 4, 6 and 8 km away: the three nearest lead, the fourth is not shown. */
    @Test
    fun atMostThreeLead() {
        county().use { s ->
            val out = s.withAddress(response("120 example pine st", poi()), 41.5, -77.6, ASKED).results
            assertEquals(4, out.size, out.map { it.title }.toString())
            for ((i, km) in listOf(2, 4, 6).withIndex()) {
                assertTrue(metres(out[i], pine(km), -77.6) < 1.0, "$km km")
                assertEquals(i + 1, out[i].lead)
            }
            assertEquals(5000L, out[3].id)
        }
    }

    /** Three leading rows: their scores never rise down the list and all stand above every other row's. */
    @Test
    fun leadingRowsScoreAboveTheRestInTheirOrder() {
        county().use { s ->
            // the engine located the house 4 km away; the houses 2 and 6 km away score higher when scored anew
            val located = row(id = 260, name = "Example Pine Street", lat = pine(4), located = true, score = 2.0)
            val out = s.withAddress(response("120 example pine st", located, poi(score = 1.5)), 41.5, -77.6, ASKED).results
            val leading = out.take(3)
            assertEquals(listOf(1, 2, 3), leading.map { it.lead })
            assertEquals(260L, leading[0].id)
            assertTrue(leading.zipWithNext().all { (a, b) -> b.score <= a.score }, leading.map { it.score }.toString())
            assertTrue(out.drop(3).all { o -> leading.all { it.score > o.score } }, out.map { it.score }.toString())
        }
    }

    /** A guard: a long road whose stored position lies 48 km away, its house 120 1 km from the position: nothing leads, nothing fails. */
    @Test
    fun aLongRoadStoredFarAwaySaysNothing() {
        county().use { s ->
            val engine = response("120 example cedar pike", poi())
            assertSame(engine, s.withAddress(engine, 41.5, -77.6, ASKED))
        }
    }

    /**
     * A known town typed (Exampleton), its street without the number: the house of the number on the street of the name
     * in Examplefield, 14.5 km away, never leads; it is the last row, with its note.
     */
    @Test
    fun aKnownTownTypedKeepsOtherTownsHousesLast() {
        county().use { s ->
            val engine = response("120 example maple st exampleton", row(id = 270, name = "Example Maple Street", lat = 41.49), poi(),
                named = NamedPlace("Exampleton", 41.5, -77.6))
            val out = s.withAddress(engine, 41.49, -77.6, ASKED).results
            assertTrue(out.none { (it.lead ?: 0) > 0 }, out.map { "${it.title} ${it.lead}" }.toString())
            assertEquals(engine.results, out.dropLast(1))
            val last = out.last()
            assertEquals("120 Example Maple Street", last.title)
            assertEquals("Examplefield, PA 16980", last.subtitle)
            assertEquals(SearchResult.LEAD_LAST, last.lead)
            assertEquals(false, last.address?.localityMatch)
        }
    }

    /** No town typed: a house the engine located 60 km away does not pass the house found along the street shown. */
    @Test
    fun aFarLocatedHouseDoesNotPassTheHouseAlongTheStreetShown() {
        county().use { s ->
            val far = row(id = 272, name = "Example Maple Street", lat = north(60.0), located = true, hn = "10", score = 2.0)
            val engine = response("10 example maple st", far, row(id = 270, name = "Example Maple Street", lat = 41.49), poi(), hn = "10")
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            val first = out[0]
            assertEquals(SearchResult.Kind.ADDRESS, first.kind)
            assertEquals("10 Example Maple Street", first.title)
            assertEquals(AddressInfo.Accuracy.POINT, first.address?.accuracy)
            assertTrue(metres(first, 41.4903, -77.6) < 1.0, "${metres(first, 41.4903, -77.6)} m from the house along the street")
            assertEquals(1, first.lead)
            // it alone leads; the far house is the engine's own row, as the engine gave it
            assertEquals(engine.results, out.drop(1))
        }
    }

    /** No town typed: a house the engine located 60 km away, behind one it located 4 km away, leads nothing. */
    @Test
    fun aFarLocatedHouseBehindANearerOneLeadsNothing() {
        county().use { s ->
            val far = row(id = 261, name = "Example Pine Street", lat = pine(60), located = true, score = 2.5)
            val near = row(id = 260, name = "Example Pine Street", lat = pine(4), located = true, score = 2.0)
            val engine = response("120 example pine st", far, near, poi(score = 1.5))
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertEquals(260L, out[0].id)
            assertTrue(metres(out[1], pine(2), -77.6) < 1.0, out.map { "${it.id} ${it.lead}" }.toString())
            assertTrue(metres(out[2], pine(6), -77.6) < 1.0, "the house 6 km south third")
            assertEquals(listOf(1, 2, 3), out.take(3).map { it.lead })
            assertEquals(listOf(far, poi(score = 1.5)), out.drop(3))
        }
    }

    /**
     * No town typed: a house the engine located 60 km away does not change the order of the rows nearby: the address
     * point 4 km away first (an exact point counts 5 km nearer), the estimate 1.6 km away along the street shown second.
     */
    @Test
    fun aFarLocatedHouseDoesNotChangeTheOrderOfTheRowsNearby() {
        county().use { s ->
            val far = row(id = 281, name = "Example Birch Road", lat = north(60.0), lon = -77.65, located = true, score = 2.0)
            val engine = response("120 example birch rd", far, birch(), poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertTrue(metres(out[0], 41.5, east(-4.0)) < 1.0, out.map { "${it.id} ${it.lead}" }.toString())
            assertEquals(AddressInfo.Accuracy.POINT, out[0].address?.accuracy)
            assertTrue(metres(out[1], birchEstimate.first, birchEstimate.second) < 2.0, "${metres(out[1], birchEstimate.first, birchEstimate.second)} m")
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, out[1].address?.accuracy)
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(engine.results, out.drop(2))
            // the same two rows as without the far house (their scores stand above another best row)
            val without = s.withAddress(response("120 example birch rd", birch(), poi()), 41.5, -77.6, ASKED).results
            assertEquals(without.take(2).map { it.copy(score = 0.0) }, out.take(2).map { it.copy(score = 0.0) })
        }
    }

    /**
     * No town typed: a house the engine located 10 km away keeps the rows of the lookup by key behind it: the estimate
     * 1.6 km away along the street shown first, the located house second, the address point 4 km away third.
     */
    @Test
    fun aLocatedHouseNearbyKeepsTheLookupRowsBehindIt() {
        county().use { s ->
            val located = row(id = 282, name = "Example Birch Road", lon = east(-10.0), located = true, score = 2.0)
            val engine = response("120 example birch rd", located, birch(), poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertTrue(metres(out[0], birchEstimate.first, birchEstimate.second) < 2.0, out.map { "${it.id} ${it.lead}" }.toString())
            assertEquals(282L, out[1].id)
            assertTrue(metres(out[2], 41.5, east(-4.0)) < 1.0)
            assertEquals(listOf(1, 2, 3), out.take(3).map { it.lead })
            assertEquals(listOf(birch(), poi()), out.drop(3))
        }
    }

    /**
     * No town typed: the houses of the number at 4, 5 and 6 km come before the estimate 1.4 km away along the street
     * shown, but that estimate always has a place: the last of the three; the house 6 km away is not in the answer.
     */
    @Test
    fun theHouseAlongTheStreetShownAlwaysHasAPlace() {
        county().use { s ->
            val engine = response("120 example elm st", row(id = 285, name = "Example Elm Street", lon = -77.58), poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertTrue(metres(out[0], 41.5, east(4.0)) < 1.0, out.map { it.title }.toString())
            assertTrue(metres(out[1], 41.5, east(5.0)) < 1.0)
            assertTrue(metres(out[2], elmEstimate.first, elmEstimate.second) < 2.0, "${metres(out[2], elmEstimate.first, elmEstimate.second)} m")
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, out[2].address?.accuracy)
            assertEquals(listOf(1, 2, 3), out.take(3).map { it.lead })
            assertTrue(out.none { metres(it, 41.5, east(6.0)) < 1.0 }, "the house 6 km away is not in the answer")
            assertEquals(engine.results, out.drop(3))
        }
    }

    /** No town typed: a route typed with its class finds the road of that class first, a road of another class after it. */
    @Test
    fun aRoadOfAnotherClassStandsBehindTheTypedRoute() {
        county().use { s ->
            val out = s.withAddress(response("120 state route 998", poi()), 41.5, -77.6, ASKED).results
            assertEquals(listOf("120 State Route 998", "120 County Road 998"), out.take(2).map { it.title })
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
        }
    }

    /**
     * No town typed: a house the engine located 60 km away on a street of a like name ("E Example Oak St") leads nothing
     * once a row of the lookup by key stands before it: the point 4 km away first, the estimate 1 km away second.
     */
    @Test
    fun aFarLocatedHouseALookupRowPassesLeadsNothing() {
        county().use { s ->
            val far = row(id = 290, name = "E Example Oak St", lat = north(60.0), lon = -77.55, located = true, score = 2.0)
            val engine = response("120 example oak st", far, poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertEquals("120 Example Oak Street", out[0].title)
            assertEquals(AddressInfo.Accuracy.POINT, out[0].address?.accuracy)
            assertEquals("120 E Example Oak St", out[1].title)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, out[1].address?.accuracy)
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(engine.results, out.drop(2))
        }
    }

    /**
     * No town typed: along the street shown a range of "E Example Fir St" gives the house, and that street's address point
     * of the house, 300 m off the line, stands for it; the point keeps the street match of the street shown and comes
     * before the house of the typed name 12 km away.
     */
    @Test
    fun theHouseAlongTheStreetShownKeepsItsStreetMatchWhenItsPointIsFoundByKey() {
        county().use { s ->
            val engine = response("120 example fir st", row(id = 295, name = "Example Fir Street", lat = 41.4873, lon = -77.617), poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertTrue(metres(out[0], firPoint.first, firPoint.second) < 1.0, out.map { it.title }.toString())
            assertEquals(AddressInfo.Accuracy.POINT, out[0].address?.accuracy)
            assertTrue(metres(out[1], north(-12.0), -77.6) < 1.0)
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(engine.results, out.drop(2))
        }
    }

    /**
     * A guard: the only house of the number is one the engine located 48 km away: it leads, its row as the engine gave it
     * (scored above the rest), also when the engine puts another row above it.
     */
    @Test
    fun aFarLocatedHouseLeadsWhenItIsTheOnlyHouseOfTheNumber() {
        county().use { s ->
            val far = row(id = 202, name = "Example Ridge Road", lat = 41.934, located = true, hn = "150", score = 2.0)
            val engine = response("150 example ridge rd", poi(score = 2.5), far, hn = "150")
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertEquals(far.copy(lead = 1), out[0].copy(score = far.score))
            assertTrue(out[0].score > 2.5, "${out[0].score}")
            assertEquals(listOf(poi(score = 2.5)), out.drop(1))
        }
    }

    /** A guard: a route found only as another class's road ("us 998" finds "State Route 998") still leads, alone. */
    @Test
    fun aRoadFoundOnlyByAnotherClassStillLeads() {
        county().use { s ->
            val engine = response("120 us 998", poi())
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertEquals("120 State Route 998", out[0].title)
            assertEquals(1, out[0].lead)
            assertEquals(engine.results, out.drop(1))
        }
    }

    /** A guard: with the town typed, the houses of the route and of the road of another class rank as before: the nearer first. */
    @Test
    fun withATownTypedARoadOfAnotherClassRanksAsBefore() {
        county().use { s ->
            val engine = response("120 state route 998 exampleton", poi(), named = NamedPlace("Exampleton", 41.5, -77.6))
            val out = s.withAddress(engine, 41.5, -77.6, ASKED).results
            assertEquals(listOf("120 County Road 998", "120 State Route 998"), out.take(2).map { it.title })
            assertEquals(listOf(1, 2), out.take(2).map { it.lead })
            assertEquals(listOf(true, true), out.take(2).map { it.inPlace })
        }
    }

    /**
     * A guard of what a link's words rely on (the app opens a row the address step adds straight away only when a typed
     * town or ZIP matched it): with no town typed, each leading row the step adds, by the typed street's name near where
     * the search is ranked or along the street shown, is a row of its own (kind ADDRESS) that says no town matched
     * (localityMatch and inPlace not set); the rows found by name carry the lookup's street match, the answer along the
     * street shown the along tier.
     */
    @Test
    fun withNoTownTheRowsTheStepAddsSayNoTownMatched() {
        county().use { s ->
            fun leading(q: String, vararg rows: SearchResult) =
                shown(s.withAddress(response(q, *rows, poi()), 41.5, -77.6, ASKED)).filter { it.lead != null }
            val elm = leading("120 example elm st", row(id = 285, name = "Example Elm Street", lon = -77.58))
            val oak = leading("120 example oak st")
            val route = leading("120 state route 998")
            assertEquals(listOf("exact_key", "exact_key", AddressIndex.MATCH_ALONG), elm.map { it.tier })
            assertEquals(listOf("exact_key", "core_key"), oak.map { it.tier })
            assertEquals(listOf("exact_key", "highway_alternative"), route.map { it.tier })
            for (r in elm + oak + route) {
                assertEquals(SearchResult.Kind.ADDRESS, r.kind, r.title)
                assertNull(r.address?.localityMatch, r.title)
                assertNull(r.inPlace, r.title)
            }
        }
    }

    /** The second place's street points: house 120 of "Example Pine Street" [km] kilometres south of the position. */
    private fun pine(km: Int) = 41.5 - km / 111.195

    /** The latitude [km] kilometres north of the second place's position (south when negative). */
    private fun north(km: Double) = 41.5 + km / 111.195

    /** The longitude [km] kilometres east of the second place's position, on its parallel (west when negative). */
    private fun east(km: Double) = -77.6 + km / (111.195 * Math.cos(Math.toRadians(41.5)))

    /** The street row "Example Birch Road" 1.3 km west of the position, as the engine gives it. */
    private fun birch() = row(id = 280, name = "Example Birch Road", lon = -77.616)

    /** Where the census range along "Example Birch Road" (280) puts 120: 20/98 of the way east, 10 m south of its edge. */
    private val birchEstimate = 41.50003 - 10 / 111_195.0 to -77.621 + 0.01 * 20 / 98

    /** Where the census range along "Example Elm Street" (285) puts 120. */
    private val elmEstimate = 41.50003 - 10 / 111_195.0 to -77.585 + 0.01 * 20 / 98

    /** The address point 120 of "E Example Fir St": 300 m south of the line of "Example Fir Street" (295), beside its range's 120. */
    private val firPoint = 41.4873 - 300 / 111_195.0 to -77.622 + 0.01 * 20 / 98

    /** A point [km] kilometres north-west of the position. */
    private fun northWest(km: Double) = north(km / Math.sqrt(2.0)) to east(-km / Math.sqrt(2.0))

    /**
     * A second made-up place, for the lookup by key near where the search is ranked: the position (41.5, -77.6) in
     * Exampleton (16998), Examplefield (16980) 14.5 km north of it, Examplemoor (16970) 48 km north. Each test has its own
     * street name; the search file shows "Example Ridge Road" (201) at the position, "Example Pine Street" (260) 4 km
     * south and "Example Maple Street" (270) 1.1 km south, "Example Birch Road" (280) 1.3 km west and (282) 10 km west,
     * "Example Elm Street" (285) 1.7 km east, "Example Fir Street" (295) 2 km south-west; and far rows of names it has,
     * for the houses the engine located far away: "Example Ridge Road" (202) 48 km north, "Example Pine Street" (261) 60
     * km south, "Example Maple Street" (272), "Example Birch Road" (281) and "E Example Oak St" (290) 60 km north.
     */
    private fun county(): SearchService {
        val d = File(dir, "${made++}").also { it.mkdirs() }
        searchFile = countySearchDb(d)
        return SearchService(SearchEngine(searchFile.path), AddressIndex(countyAddressDb(d).path))
    }

    private fun countySearchDb(d: File): File {
        val f = File(d, "search.sqlite")
        fun street(id: Long, name: String, key: String, lat: Double, lon: Double) = listOf(
            "INSERT INTO entry VALUES ($id, 2, '$name', '${name.lowercase()}', NULL, 'residential', $lat, $lon, 0.4, 1, NULL, NULL, 'Example County')",
            "INSERT INTO street VALUES ($id, 1, 800, $id, '$key')",
            "INSERT INTO street_line VALUES ($id, X'${MiniPack.lineBlob(lat to lon - 0.005, lat to lon + 0.005)}')",
            "INSERT INTO entry_rtree VALUES ($id, $lat, $lat, ${lon - 0.005}, ${lon + 0.005})",
        )
        MiniPack.exec(f,
            "CREATE TABLE category(id INTEGER PRIMARY KEY, code TEXT, label TEXT)",
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)",
            "INSERT INTO meta VALUES ('schema_version', '1'), ('addr_key', '{\"table_version\": \"2\"}'), ('state', 'PA')",
            "CREATE TABLE entry(id INTEGER PRIMARY KEY, kind INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL, alt_keys TEXT, " +
                "type TEXT, lat REAL NOT NULL, lon REAL NOT NULL, importance REAL NOT NULL, muni_id INTEGER, county_id INTEGER, brand_id INTEGER, subtitle TEXT)",
            "CREATE TABLE street(entry_id INTEGER PRIMARY KEY, way_count INTEGER, length_m INTEGER, osm_way INTEGER, addr_key TEXT)",
            "CREATE TABLE street_line(entry_id INTEGER PRIMARY KEY, line BLOB NOT NULL)",
            "CREATE VIRTUAL TABLE entry_rtree USING rtree(id, minlat, maxlat, minlon, maxlon)",
            "INSERT INTO entry VALUES (1, 1, 'Exampleton', 'exampleton', NULL, 'township', 41.5, -77.6, 0.5, NULL, NULL, NULL, 'Township, Example County, PA')",
            *street(201, "Example Ridge Road", "example rdg rd", 41.5, -77.6).toTypedArray(),
            *street(260, "Example Pine Street", "example pne st", pine(4), -77.6).toTypedArray(),
            *street(270, "Example Maple Street", "example maple st", 41.49, -77.6).toTypedArray(),
            *street(202, "Example Ridge Road", "example rdg rd", 41.934, -77.6).toTypedArray(),
            *street(261, "Example Pine Street", "example pne st", pine(60), -77.6).toTypedArray(),
            *street(272, "Example Maple Street", "example maple st", north(60.0), -77.6).toTypedArray(),
            *street(280, "Example Birch Road", "example birch rd", 41.5, -77.616).toTypedArray(),
            *street(281, "Example Birch Road", "example birch rd", north(60.0), -77.65).toTypedArray(),
            *street(282, "Example Birch Road", "example birch rd", 41.5, east(-10.0)).toTypedArray(),
            *street(285, "Example Elm Street", "example elm st", 41.5, -77.58).toTypedArray(),
            *street(290, "E Example Oak St", "e example oak st", north(60.0), -77.55).toTypedArray(),
            *street(295, "Example Fir Street", "example fir st", 41.4873, -77.617).toTypedArray(),
        )
        return f
    }

    /**
     * Localities 1 Exampleton, 2 Examplefield, 3 Examplemoor. Streets: "Example Ridge Road" in each (20, 21, 22; house 10
     * at the position, 120 in Examplefield, 150 in Examplemoor); "Example Brook Ln" (30), 2 km north, a census range
     * only; "Example Oak Street" (40: 120 4 km north, 150 1.3 km north) and "E Example Oak St" (41, 1 km north, a census
     * range); "Example Cedar Pike" (50), stored in Examplemoor, its house 120 1 km north of the position; "Example Pine
     * Street" (60 to 63) with a house 120 2, 4, 6 and 8 km south; "Example Maple Street" in Exampleton (70, house 10)
     * and Examplefield (71, house 120); "Example Gas" (80) 32 km north with 120; "Example Burgers" (81) with 5;
     * "Hill Road" (82) 300 m north with 11; "Example Birch Road" (90, a census range along row 280; 91 in Examplefield, 120
     * 4 km west); "Example Elm Street" (92, a census range along row 285; 93 to 95 in the other two places, 120 at 4, 5
     * and 6 km east); "E Example Fir St" (96, a census range along row 295 and the address point 120 300 m off its line)
     * and "Example Fir Street" (97, Examplefield, 120 12 km south); "State Route 998" (98, 120 10 km north-west) and
     * "County Road 998" (99, 120 2 km north-west), both in Exampleton.
     */
    private fun countyAddressDb(d: File): File {
        val f = File(d, "addresses.sqlite")
        fun e6(v: Double) = Math.round(v * 1e6)
        fun street(id: Int, name: String, key: String, core: String, loc: Int, lat: Double, lon: Double = -77.6) =
            "($id, '$name', '$key', '$core', $loc, 1, 0, ${e6(lat)}, ${e6(lon)})"
        fun house(id: Int, street: Int, hn: String, lat: Double, lon: Double = -77.6) =
            "($id, $street, '$hn', ${hn.takeWhile { it.isDigit() }}, NULL, ${e6(lat)}, ${e6(lon)}, 'nad')"
        val streets = listOf(
            street(20, "Example Ridge Road", "example rdg rd", "example rdg", 1, 41.5), street(21, "Example Ridge Road", "example rdg rd", "example rdg", 2, 41.6305),
            street(22, "Example Ridge Road", "example rdg rd", "example rdg", 3, 41.934), street(30, "Example Brook Ln", "example brk ln", "example brk", 1, 41.518),
            street(40, "Example Oak Street", "example oak st", "example oak", 1, 41.52), street(41, "E Example Oak St", "e example oak st", "example oak", 1, 41.509),
            street(50, "Example Cedar Pike", "example cedar pike", "example cedar", 3, 41.934),
            street(70, "Example Maple Street", "example maple st", "example maple", 1, 41.49), street(71, "Example Maple Street", "example maple st", "example maple", 2, 41.6305, -77.61),
            street(80, "Example Gas", "example gas", "example gas", 1, 41.79), street(81, "Example Burgers", "example burgers", "example burgers", 1, 41.505),
            street(82, "Hill Road", "hl rd", "hl", 1, 41.503),
            street(90, "Example Birch Road", "example birch rd", "example birch", 1, 41.5, -77.616),
            street(91, "Example Birch Road", "example birch rd", "example birch", 2, 41.5, east(-4.0)),
            street(92, "Example Elm Street", "example elm st", "example elm", 1, 41.5, -77.58),
            street(93, "Example Elm Street", "example elm st", "example elm", 2, 41.5, east(4.0)),
            street(94, "Example Elm Street", "example elm st", "example elm", 3, 41.5, east(5.0)),
            street(95, "Example Elm Street", "example elm st", "example elm", 2, 41.5, east(6.0)),
            street(96, "E Example Fir St", "e example fir st", "example fir", 1, 41.4873, -77.617),
            street(97, "Example Fir Street", "example fir st", "example fir", 2, north(-12.0)),
            street(98, "State Route 998", "sr 998", "sr 998", 1, northWest(10.0).first, northWest(10.0).second),
            street(99, "County Road 998", "cr 998", "cr 998", 1, northWest(2.0).first, northWest(2.0).second),
        ) + (0..3).map { i -> street(60 + i, "Example Pine Street", "example pne st", "example pne", 1, pine(2 + 2 * i)) }
        val houses = listOf(
            house(1, 20, "10", 41.5003), house(2, 21, "120", 41.6305), house(3, 22, "150", 41.934),
            house(4, 40, "120", 41.536), house(5, 40, "150", 41.5117, -77.5998), house(6, 50, "120", 41.509, -77.61),
            house(7, 70, "10", 41.4903), house(8, 71, "120", 41.6305, -77.61), house(9, 80, "120", 41.79), house(10, 81, "5", 41.505),
            house(11, 82, "11", 41.503),
            house(30, 91, "120", 41.5, east(-4.0)), house(31, 93, "120", 41.5, east(4.0)), house(32, 94, "120", 41.5, east(5.0)),
            house(33, 95, "120", 41.5, east(6.0)), house(34, 96, "120", firPoint.first, firPoint.second), house(35, 97, "120", north(-12.0)),
            house(36, 98, "120", northWest(10.0).first, northWest(10.0).second), house(37, 99, "120", northWest(2.0).first, northWest(2.0).second),
        ) + (0..3).map { i -> house(20 + i, 60 + i, "120", pine(2 + 2 * i)) }
        MiniPack.exec(f,
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)",
            "INSERT INTO meta VALUES ('state', 'PA'), ('normalisation_table_version', '2')",
            "CREATE TABLE places(place_key TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, zip TEXT, county_fips TEXT, n INTEGER)",
            "INSERT INTO places VALUES ('exampleton', 'Exampleton', 'municipality', '16998', '42999', 5), " +
                "('examplefield', 'Examplefield', 'municipality', '16980', '42999', 5), ('examplemoor', 'Examplemoor', 'municipality', '16970', '42999', 5)",
            "CREATE TABLE localities(id INTEGER PRIMARY KEY, zip TEXT, city TEXT, city_key TEXT, city_src TEXT, municipality TEXT, muni_key TEXT, county_fips TEXT NOT NULL)",
            "INSERT INTO localities VALUES (1, '16998', 'Exampleton', 'exampleton', 'source', 'Exampleton', 'exampleton', '42999'), " +
                "(2, '16980', 'Examplefield', 'examplefield', 'source', 'Examplefield', 'examplefield', '42999'), " +
                "(3, '16970', 'Examplemoor', 'examplemoor', 'source', 'Examplemoor', 'examplemoor', '42999')",
            "CREATE TABLE streets(id INTEGER PRIMARY KEY, street TEXT NOT NULL, street_key TEXT NOT NULL, street_core TEXT NOT NULL, locality_id INTEGER NOT NULL, " +
                "n_points INTEGER NOT NULL, n_ranges INTEGER NOT NULL, lat_e6 INTEGER, lon_e6 INTEGER)",
            "INSERT INTO streets VALUES " + streets.joinToString(", "),
            "CREATE TABLE addresses(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, hn TEXT NOT NULL, hn_int INTEGER, unit TEXT, lat_e6 INTEGER NOT NULL, lon_e6 INTEGER NOT NULL, source TEXT NOT NULL)",
            "INSERT INTO addresses VALUES " + houses.joinToString(", "),
            "CREATE TABLE edges(id INTEGER PRIMARY KEY, geom BLOB NOT NULL)",
            "CREATE TABLE ranges(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, edge_id INTEGER NOT NULL, side TEXT, hn_from INTEGER NOT NULL, " +
                "hn_to INTEGER NOT NULL, hn_lo INTEGER NOT NULL, hn_hi INTEGER NOT NULL, parity TEXT, source TEXT NOT NULL)",
            // 100-198 even on the right (south) of a line from west to east: Example Brook Ln's 2 km north, E Example Oak St's 1 km north
            "INSERT INTO edges VALUES (1, X'${edge(41.518 to -77.61, 41.518 to -77.59)}'), (2, X'${edge(41.509 to -77.61, 41.509 to -77.59)}')",
            "INSERT INTO ranges VALUES (1, 30, 1, 'R', 100, 198, 100, 198, 'E', 'tiger'), (2, 41, 2, 'R', 100, 198, 100, 198, 'E', 'tiger')",
            // the same, 3 m north of the lines of rows 280, 285 and 295
            "INSERT INTO edges VALUES (3, X'${edge(41.50003 to -77.621, 41.50003 to -77.611)}'), (4, X'${edge(41.50003 to -77.585, 41.50003 to -77.575)}'), " +
                "(5, X'${edge(41.48733 to -77.622, 41.48733 to -77.612)}')",
            "INSERT INTO ranges VALUES (3, 90, 3, 'R', 100, 198, 100, 198, 'E', 'tiger'), (4, 92, 4, 'R', 100, 198, 100, 198, 'E', 'tiger'), " +
                "(5, 96, 5, 'R', 100, 198, 100, 198, 'E', 'tiger')",
            "CREATE INDEX streets_key ON streets(street_key)",
            "CREATE INDEX streets_core ON streets(street_core)",
            "CREATE INDEX streets_locality ON streets(locality_id)",
            "CREATE INDEX addresses_street_hn ON addresses(street_id, hn)",
            "CREATE INDEX places_key ON places(place_key)",
            "CREATE INDEX localities_zip ON localities(zip)",
            "CREATE INDEX localities_city ON localities(city_key)",
            "CREATE INDEX localities_muni ON localities(muni_key)",
        )
        return f
    }

    /** An edges.geom blob (hex): little-endian int32 (lon, lat) micro-degree pairs; points given as (lat, lon). */
    private fun edge(vararg pts: Pair<Double, Double>): String {
        val bb = java.nio.ByteBuffer.allocate(pts.size * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for ((la, lo) in pts) {
            bb.putInt(Math.round(lo * 1e6).toInt())
            bb.putInt(Math.round(la * 1e6).toInt())
        }
        return bb.array().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** What the search screen asks of the engine (on_map.candidates). */
        const val ASKED = 100
    }
}
