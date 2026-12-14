package io.github.spysyweeb.beamline.search

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import java.io.File

/**
 * A tiny search pack and address file for the failure tests (made-up names and points; no real place): the
 * schema of packbuilder/search/build.py, with the town Exampleton, its "Example Road" and a diner on it, and an
 * address file whose ranges can point at an edge that is not there.
 */
object MiniPack {
    const val LAT = 41.5
    const val LON = -77.6
    val BOUNDS = Bounds(-77.7, 41.4, -77.5, 41.6)

    fun exec(f: File, vararg sql: String) {
        val c = BundledSQLiteDriver().open(f.path, SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE)
        try {
            for (s in sql) c.execSQL(s)
        } finally {
            c.close()
        }
    }

    /** A street_line blob (packbuilder/search/lines.py encode) of one line given as (lat, lon) pairs in degrees. */
    fun lineBlob(vararg pts: Pair<Double, Double>): String {
        val out = java.io.ByteArrayOutputStream()
        fun varint(v0: Long) {
            var v = v0
            while (v >= 0x80) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        fun zigzag(n: Long) = if (n >= 0) n shl 1 else ((-n) shl 1) - 1
        varint(1)
        varint(pts.size.toLong())
        var plat = 0L
        var plon = 0L
        for ((la, lo) in pts) {
            val a = Math.round(la * 1e5)
            val b = Math.round(lo * 1e5)
            varint(zigzag(a - plat))
            varint(zigzag(b - plon))
            plat = a
            plon = b
        }
        return out.toByteArray().joinToString("") { "%02x".format(it) }
    }

    /**
     * The search file, with [bbox] as its meta bbox (null: none) and [extra] SQL run after it: the town Exampleton
     * (entry 1) and its ZIP 16998 (entry 2), Example Road (101, along y = [LAT] from [LON] - 0.005 to [LON] + 0.005,
     * with its line when [lines]) and Example Diner (201). [east]: degrees of longitude every point is moved by
     * (negative: west); the meta [bbox] is written as given.
     */
    fun search(dir: File, name: String = "search.sqlite", bbox: String? = "41.4,41.6,-77.7,-77.5", vararg extra: String, lines: Boolean = false,
               east: Double = 0.0): File {
        val lon = LON + east
        val f = File(dir, name)
        f.delete()
        exec(f,
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT) WITHOUT ROWID",
            "INSERT INTO meta VALUES ('schema_version', '1'), ('state', 'PA'), ('addr_key', '{\"table_version\": \"2\"}')" +
                (bbox?.let { ", ('bbox', '$it')" } ?: ""),
            "CREATE TABLE entry(id INTEGER PRIMARY KEY, kind INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL, alt_keys TEXT, " +
                "type TEXT, lat REAL NOT NULL, lon REAL NOT NULL, importance REAL NOT NULL, muni_id INTEGER, county_id INTEGER, brand_id INTEGER, subtitle TEXT)",
            "CREATE TABLE street(entry_id INTEGER PRIMARY KEY, way_count INTEGER, length_m INTEGER, osm_way INTEGER, addr_key TEXT)",
            "CREATE TABLE poi(entry_id INTEGER PRIMARY KEY, osm TEXT, cats TEXT, brand TEXT, brand_wikidata TEXT, operator TEXT, " +
                "opening_hours TEXT, phone TEXT, website TEXT, addr_housenumber TEXT, addr_street TEXT, addr_city TEXT, addr_postcode TEXT, is_area INTEGER)",
            "CREATE TABLE poi_cat(cat_id INTEGER, entry_id INTEGER, PRIMARY KEY(cat_id, entry_id)) WITHOUT ROWID",
            "CREATE TABLE context(entry_id INTEGER, place_id INTEGER, source INTEGER, weight REAL, PRIMARY KEY(entry_id, place_id)) WITHOUT ROWID",
            "CREATE TABLE category(id INTEGER PRIMARY KEY, code TEXT UNIQUE, label TEXT, grp TEXT, umbrella INTEGER, pa INTEGER)",
            "CREATE TABLE category_term(term TEXT, cat_id INTEGER, weight REAL, PRIMARY KEY(term, cat_id)) WITHOUT ROWID",
            "CREATE TABLE brand(id INTEGER PRIMARY KEY, wikidata TEXT, name TEXT, poi_count INTEGER)",
            "CREATE TABLE brand_alias(alias TEXT, brand_id INTEGER, count INTEGER, PRIMARY KEY(alias, brand_id)) WITHOUT ROWID",
            "CREATE TABLE vocab(id INTEGER PRIMARY KEY, word TEXT NOT NULL, freq INTEGER NOT NULL)",
            "CREATE TABLE spell_del(h INTEGER, word_id INTEGER, PRIMARY KEY(h, word_id)) WITHOUT ROWID",
            "CREATE VIRTUAL TABLE entry_rtree USING rtree(id, minlat, maxlat, minlon, maxlon)",
            "CREATE VIRTUAL TABLE entry_fts USING fts5(names, content='', columnsize=0, detail=full, prefix='2 3', tokenize='unicode61 remove_diacritics 0')",
            "CREATE INDEX entry_name_key ON entry(name_key)",
            "CREATE INDEX entry_place_key ON entry(name_key) WHERE kind = 1",
            "CREATE UNIQUE INDEX vocab_word ON vocab(word)",
            "INSERT INTO entry VALUES (1, 1, 'Exampleton', 'exampleton', NULL, 'town', $LAT, $lon, 0.5, NULL, NULL, NULL, 'Town, Example County')",
            "INSERT INTO entry VALUES (2, 1, '16998', '16998', NULL, 'zip', $LAT, $lon, 0.2, NULL, NULL, NULL, 'ZIP code, Exampleton')",
            "INSERT INTO entry VALUES (101, 2, 'Example Road', 'example road', NULL, 'secondary', $LAT, ${lon - 0.001}, 0.4, 1, NULL, NULL, 'Exampleton, Example County')",
            "INSERT INTO street VALUES (101, 1, 900, 1, 'example rd')",
            "INSERT INTO entry VALUES (201, 3, 'Example Diner', 'example diner', NULL, 'restaurant', ${LAT + 0.001}, $lon, 0.3, 1, NULL, NULL, 'Exampleton')",
            "INSERT INTO poi(entry_id, osm) VALUES (201, 'n1')",
            "INSERT INTO entry_rtree VALUES (1, $LAT, $LAT, $lon, $lon), (2, $LAT, $LAT, $lon, $lon), (101, $LAT, $LAT, ${lon - 0.005}, ${lon + 0.005}), (201, ${LAT + 0.001}, ${LAT + 0.001}, $lon, $lon)",
            "INSERT INTO entry_fts(rowid, names) VALUES (1, 'exampleton'), (2, '16998'), (101, 'example road'), (201, 'example diner')",
            "INSERT INTO vocab VALUES (1, 'example', 2), (2, 'road', 1), (3, 'diner', 1), (4, 'exampleton', 1)",
            *extra,
        )
        if (lines) exec(f, "CREATE TABLE street_line(entry_id INTEGER PRIMARY KEY, line BLOB NOT NULL)",
            "INSERT INTO street_line VALUES (101, X'${lineBlob(LAT to lon - 0.005, LAT to lon + 0.005)}')")
        return f
    }

    /**
     * The address file of Exampleton: Example Rd (street 10) with a census range 100-198 even on [edge] (edge 1000
     * along the road exists only when [edgeThere]); [rangesOk] false leaves the ranges table without its hn_lo and
     * hn_hi columns (a file the lookup cannot query). [east]: degrees of longitude every point is moved by (negative: west).
     */
    fun addresses(dir: File, name: String = "addresses.sqlite", edgeThere: Boolean = true, rangesOk: Boolean = true, along: Boolean = false,
                  east: Double = 0.0): File {
        val lon = LON + east
        val f = File(dir, name)
        f.delete()
        exec(f,
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)",
            "INSERT INTO meta VALUES ('state', 'PA'), ('normalisation_table_version', '2')",
            "CREATE TABLE places(place_key TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, zip TEXT, county_fips TEXT, n INTEGER)",
            "INSERT INTO places VALUES ('exampleton', 'Exampleton', 'municipality', '16998', '42999', 5)",
            "CREATE TABLE localities(id INTEGER PRIMARY KEY, zip TEXT, city TEXT, city_key TEXT, city_src TEXT, municipality TEXT, muni_key TEXT, county_fips TEXT NOT NULL)",
            "INSERT INTO localities VALUES (1, '16998', 'Exampleton', 'exampleton', 'source', 'Exampleton', 'exampleton', '42999')",
            "CREATE TABLE streets(id INTEGER PRIMARY KEY, street TEXT NOT NULL, street_key TEXT NOT NULL, street_core TEXT NOT NULL, locality_id INTEGER NOT NULL, " +
                "n_points INTEGER NOT NULL, n_ranges INTEGER NOT NULL, lat_e6 INTEGER, lon_e6 INTEGER)",
            "INSERT INTO streets VALUES (10, 'Example Rd', 'example rd', 'example', 1, 0, 1, ${(LAT * 1e6).toLong()}, ${((lon - 0.001) * 1e6).toLong()})",
            "CREATE TABLE addresses(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, hn TEXT NOT NULL, hn_int INTEGER, unit TEXT, lat_e6 INTEGER NOT NULL, lon_e6 INTEGER NOT NULL, source TEXT NOT NULL)",
            "CREATE TABLE edges(id INTEGER PRIMARY KEY, geom BLOB NOT NULL)",
            if (rangesOk) "CREATE TABLE ranges(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, edge_id INTEGER NOT NULL, side TEXT, hn_from INTEGER NOT NULL, " +
                "hn_to INTEGER NOT NULL, hn_lo INTEGER NOT NULL, hn_hi INTEGER NOT NULL, parity TEXT, source TEXT NOT NULL)"
            else "CREATE TABLE ranges(id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, edge_id INTEGER NOT NULL, side TEXT, hn_from INTEGER NOT NULL, " +
                "hn_to INTEGER NOT NULL, parity TEXT, source TEXT NOT NULL)",
            if (rangesOk) "INSERT INTO ranges VALUES (1, 10, 1000, 'R', 100, 198, 100, 198, 'E', 'tiger')"
            else "INSERT INTO ranges VALUES (1, 10, 1000, 'R', 100, 198, 'E', 'tiger')",
            "CREATE INDEX streets_key ON streets(street_key)",
            "CREATE INDEX streets_core ON streets(street_core)",
            "CREATE INDEX streets_locality ON streets(locality_id)",
            "CREATE INDEX places_key ON places(place_key)",
            "CREATE INDEX localities_zip ON localities(zip)",
            "CREATE INDEX localities_city ON localities(city_key)",
            "CREATE INDEX localities_muni ON localities(muni_key)",
        )
        if (edgeThere) exec(f, "INSERT INTO edges VALUES (1000, X'${edgeBlob(LAT to lon - 0.005, LAT to lon + 0.005)}')")
        if (along) {
            // item 55's case: Example Rd's own range covers 200-298 only; the census calls the road "Exampel Rd" and files its
            // range 100-198 under Othertown's ZIP 16997 (a locality of Exampleton township), 4 m north of the line
            exec(f,
                "UPDATE ranges SET hn_from = 200, hn_to = 298" + (if (rangesOk) ", hn_lo = 200, hn_hi = 298" else "") + " WHERE id = 1",
                "INSERT INTO localities VALUES (2, '16997', 'Othertown', 'othertown', 'source', 'Exampleton', 'exampleton', '42999')",
                "INSERT INTO streets VALUES (11, 'Exampel Rd', 'exampel rd', 'exampel', 2, 0, 1, ${(LAT * 1e6).toLong()}, ${(lon * 1e6).toLong()})",
                "INSERT INTO edges VALUES (1001, X'${edgeBlob(LAT + 0.00004 to lon - 0.005, LAT + 0.00004 to lon + 0.005)}')",
                "INSERT INTO ranges VALUES (2, 11, 1001, 'R', 100, 198, 100, 198, 'E', 'tiger')",
            )
        }
        return f
    }

    /** An edges.geom blob: little-endian int32 (lon, lat) micro-degree pairs; points given as (lat, lon). */
    private fun edgeBlob(vararg pts: Pair<Double, Double>): String {
        val bb = java.nio.ByteBuffer.allocate(pts.size * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for ((la, lo) in pts) {
            bb.putInt(Math.round(lo * 1e6).toInt())
            bb.putInt(Math.round(la * 1e6).toInt())
        }
        return bb.array().joinToString("") { "%02x".format(it) }
    }

    fun pack(id: String, search: File, bounds: Bounds = BOUNDS) = PackInfo(
        packId = id, name = id, state = "PA", osmSnapshot = "2026-11-14", bounds = bounds, attribution = "OpenStreetMap",
        folder = "packs/$id", mapFile = "packs/$id/map.pmtiles", mapMinZoom = 0, mapMaxZoom = 14,
        searchFile = search.absolutePath, addressesFile = null, addressesSkipped = true, searchProblem = null,
        searchRankingSha256 = "r", inRoutingSet = true, verified = true, bytesOnDisk = 0,
    )

    fun set(generation: Long, vararg packs: PackInfo) = InstalledSet(generation = generation, scanned = true, packs = packs.toList())
}
