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

    /** A guard: with no town typed, the row listed first is the one listed first before (the best score). */
    @Test
    fun withNoTownTheChoiceIsTodays() {
        service().use { s ->
            // two houses the engine located: the better-scored one in Exampleton Haven, the other nearer
            val haven = row(id = 102, located = true, lat = 41.5203, score = 2.5)
            val here = row(located = true, lat = 41.5003, score = 2.0)
            val engine = response("120 example st", haven, here, poi())
            val out = s.withAddress(engine, 41.5004, -77.6, ASKED)
            assertEquals(engine.results, out.results.map { it.copy(lead = null) })
            assertEquals(102L, shown(out)[0].id)
            // a house found along the street shown: first, as before
            val along = s.withAddress(response("150 example st", row(), poi(), hn = "150"), 41.5004, -77.599, ASKED)
            val first = shown(along)[0]
            assertEquals(SearchResult.Kind.ADDRESS, first.kind)
            assertEquals("150 Example Street", first.title)
            assertEquals(Py.round(1.2 + s.engine.rk.wHouseLocated, 4), first.score)
            // a number the engine reads otherwise ("5" of "5 1/2"): its answer along the street first, as before; no row leads
            val fraction = s.withAddress(response("5 1/2 example st", row(), poi(), hn = "5"), 41.5004, -77.603, ASKED)
            assertEquals(listOf("5 Example Street", "Example Street"), fraction.results.take(2).map { it.title })
            assertTrue(fraction.results.none { it.lead != null })
        }
    }

    private companion object {
        /** What the search screen asks of the engine (on_map.candidates). */
        const val ASKED = 100
    }
}
