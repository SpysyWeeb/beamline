package io.github.spysyweeb.beamline.search

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Paths handed to the tests by build.gradle.kts (from android/local.properties). */
object TestEnv {
    val repoRoot: File get() = File(System.getProperty("beamline.repoRoot") ?: "../../..")
    val searchDb: String get() = System.getProperty("beamline.searchDb") ?: ""
    val addressesDb: String get() = System.getProperty("beamline.addressesDb") ?: ""
    val conformanceDir: File get() = File(System.getProperty("beamline.conformanceDir") ?: File(repoRoot, "data/search-conformance").path)
    val outDir: File get() = File(System.getProperty("beamline.outDir") ?: File(conformanceDir, "kotlin").path).also { it.mkdirs() }

    /**
     * Strict mode (BEAMLINE_TESTS_STRICT=1 or -Pbeamline.strict=true): a missing input fails the
     * test instead of skipping it, so a run without the packs or the reference cannot pass green.
     */
    val strict: Boolean get() = System.getProperty("beamline.strict") == "true"

    /** Skips the test when [ok] is false, or fails it in strict mode. */
    fun need(ok: Boolean, why: String) {
        if (!ok && strict) fail<Unit>("strict mode: $why")
        assumeTrue(ok, why)
    }

    fun requireSearchDb(): String {
        need(searchDb.isNotEmpty() && File(searchDb).isFile, "beamline.searchDb not set in android/local.properties")
        return searchDb
    }

    /**
     * A PA search database with the streets' lines (street_line, packs built since 2026-11-22): the configured one when
     * it has them, else the local build data/r3-packs/pa-search.sqlite (the round's data/search copy predates them).
     */
    fun requireSearchDbWithLines(): String {
        fun hasLines(p: String) = p.isNotEmpty() && File(p).isFile && io.github.spysyweeb.beamline.search.db.SqlDb.openReadOnly(p).use {
            it.first("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'street_line'") != null
        }
        if (hasLines(searchDb)) return searchDb
        val local = File(repoRoot, "data/r3-packs/pa-search.sqlite").path
        need(hasLines(local), "no PA search database with street_line (beamline.searchDb or data/r3-packs/pa-search.sqlite)")
        return local
    }

    fun requireAddressesDb(): String {
        need(addressesDb.isNotEmpty() && File(addressesDb).isFile, "beamline.addressesDb not set in android/local.properties")
        return addressesDb
    }

    /** 0.1.44: a street with census ranges and no address point, with a number its widest range covers, in its town. */
    data class RangeOnly(val number: Int, val street: String, val city: String)

    /**
     * 0.1.44: the first street of a fixed query on the address database (census ranges, no point, a
     * plain one-word name ending in "St", in a one-word town named by the source, no second street row of that name in the
     * town) whose number (the widest range's hn_lo + 2 when not past hn_hi, else hn_lo) no address point of a street of the
     * same core has anywhere in the state, so the engine cannot locate "the house" on a namesake. None: the test fails.
     */
    fun rangeOnlyExample(addressesDb: String): RangeOnly {
        io.github.spysyweeb.beamline.search.db.SqlDb.openReadOnly(addressesDb).use { db ->
            val rows = db.query(
                "SELECT s.id, s.street, s.street_core, l.city " +
                    "FROM streets s JOIN localities l ON l.id = s.locality_id " +
                    "WHERE s.n_points = 0 AND s.n_ranges >= 6 " +
                    "AND l.city_src = 'source' AND l.city GLOB '[A-Z][a-z][a-z][a-z]*' AND l.city NOT LIKE '% %' " +
                    "AND s.street GLOB '[A-Z][a-z][a-z][a-z]* St' AND s.street NOT LIKE '% % %' " +
                    "AND NOT EXISTS (SELECT 1 FROM streets s2 JOIN localities l2 ON l2.id = s2.locality_id " +
                    "WHERE s2.street_core = s.street_core AND l2.city_key = l.city_key AND s2.id <> s.id) " +
                    "ORDER BY s.n_ranges DESC, s.id LIMIT 40",
            )
            for (r in rows) {
                val id = (r[0] as Number).toLong()
                val w = db.first("SELECT hn_lo, hn_hi FROM ranges WHERE street_id = ? ORDER BY hn_hi - hn_lo DESC, id LIMIT 1", id) ?: continue
                val lo = (w[0] as Number).toInt()
                val hi = (w[1] as Number).toInt()
                val number = if (lo + 2 <= hi) lo + 2 else lo
                val namesake = db.first("SELECT 1 FROM addresses a JOIN streets s ON s.id = a.street_id WHERE s.street_core = ? AND a.hn_int = ?",
                    r[2] as String, number)
                if (namesake == null) return RangeOnly(number, r[1] as String, r[3] as String)
            }
        }
        fail<Unit>("no street with ranges and no points in the address database")
        throw IllegalStateException("unreachable")
    }

    /** Named bias points of packbuilder/search/tests/points.json. */
    val points: Map<String, LatLon> by lazy {
        val f = File(repoRoot, "packbuilder/search/tests/points.json")
        val o = kotlinx.serialization.json.Json.parseToJsonElement(f.readText()).let { (it as kotlinx.serialization.json.JsonObject)["points"] as kotlinx.serialization.json.JsonObject }
        o.mapValues { (_, v) ->
            val p = v as kotlinx.serialization.json.JsonObject
            LatLon((p["lat"] as kotlinx.serialization.json.JsonPrimitive).content.toDouble(), (p["lon"] as kotlinx.serialization.json.JsonPrimitive).content.toDouble())
        }
    }

    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }

    /** SHA-256 of a text file with CRLF read as LF (as make_reference.py's fingerprint). */
    fun lfSha256(b: ByteArray): String {
        val out = java.io.ByteArrayOutputStream(b.size)
        var i = 0
        while (i < b.size) {
            if (b[i] == '\r'.code.toByte() && i + 1 < b.size && b[i + 1] == '\n'.code.toByte()) i++
            out.write(b[i].toInt())
            i++
        }
        return hex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()))
    }

    private val fileShaCache = HashMap<String, String>()

    /** SHA-256 of a (large) file's bytes, once per test JVM. */
    @Synchronized
    fun fileSha256(path: String): String = fileShaCache.getOrPut(File(path).absolutePath) {
        val md = MessageDigest.getInstance("SHA-256")
        File(path).inputStream().buffered(1 shl 20).use { s ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        hex(md.digest())
    }

    /**
     * Why a reference document of make_reference.py no longer describes what is being tested:
     * a reference source (query.py, addrlib, the rule files, the checker, the query list) changed
     * since it was made, or the configured pack files are not the ones it was made from.
     * Empty when it is current.
     */
    fun staleReference(ref: JsonObject): List<String> {
        val fp = ref["fingerprint"]?.jsonObject
            ?: return listOf("the reference has no fingerprint (made by an older make_reference.py): run it again")
        val out = ArrayList<String>()
        for ((path, sha) in fp["code"]!!.jsonObject) {
            val f = File(repoRoot, path)
            val now = if (f.isFile) lfSha256(f.readBytes()) else "missing"
            if (now != sha.jsonPrimitive.content) out.add("$path changed since the reference was made")
        }
        for ((role, info) in fp["inputs"]!!.jsonObject) {
            val path = when (role) {
                "search_db" -> searchDb
                "addresses_db" -> addressesDb
                else -> continue   // e2e_cases: read by make_reference.py only
            }
            val want = info.jsonObject["sha256"]!!.jsonPrimitive.content
            if (path.isEmpty() || !File(path).isFile || fileSha256(path) != want) {
                out.add("$role ($path) is not the file the reference was made from (${info.jsonObject["name"]?.jsonPrimitive?.content})")
            }
        }
        return out
    }
}
