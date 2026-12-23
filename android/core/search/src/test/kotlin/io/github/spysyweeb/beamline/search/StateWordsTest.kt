package io.github.spysyweeb.beamline.search

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The state's word at the end of a typed text: "pizza akron ohio" is pizza in Akron, "pizza new york" keeps its words. The
 * cases are packbuilder/search/tests/state_words.json, which the Python engine's test_state_words.py reads too: made-up
 * search files, one for each state.
 */
class StateWordsTest {
    @TempDir
    lateinit var dir: File

    private val doc = Json.parseToJsonElement(File(TestEnv.repoRoot, "packbuilder/search/tests/state_words.json").readText()).jsonObject
    private val norm = SearchNormalizer(SearchTables.load())
    private val at = LatLon(41.0, -80.0)

    private fun JsonElement.text(): String? = jsonPrimitive.contentOrNull
    private fun JsonObject.list(key: String): JsonArray = this[key]?.jsonArray ?: JsonArray(emptyList())
    private fun q(s: String?) = if (s == null) "NULL" else "'" + s.replace("'", "''") + "'"

    /** The search file of one state; every entry is at one point (test_state_words.py pack()). */
    private fun pack(name: String, s: JsonObject): String {
        val sql = ArrayList(doc.list("schema").map { it.text()!! })
        sql += "INSERT INTO meta VALUES ('schema_version', '1')"
        for (k in listOf("state", "state_name")) s.getValue(k).text()?.let { sql += "INSERT INTO meta VALUES ('$k', ${q(it)})" }
        val terms = s.list("terms").map { it.text()!! }
        for ((i, t) in terms.withIndex()) {
            sql += "INSERT INTO category VALUES (${i + 1}, ${q(t)}, ${q(t)})"
            sql += "INSERT INTO category_term VALUES (${q(t)}, ${i + 1}, 1.0)"
        }
        for ((i, b) in s.list("brands").withIndex()) {
            sql += "INSERT INTO brand VALUES (${i + 1}, NULL, ${q(b.text())}, 50)"
            sql += "INSERT INTO brand_alias VALUES (${q(norm.key(b.text()))}, ${i + 1}, 50)"
        }
        var id = 0
        fun entry(kind: Int, name: String, type: String?, muni: Int?) {
            id++
            sql += "INSERT INTO entry VALUES ($id, $kind, ${q(name)}, ${q(norm.key(name))}, NULL, ${q(type)}, ${at.lat}, ${at.lon}, 0.5, $muni, NULL, NULL, '')"
            sql += "INSERT INTO entry_fts(rowid, names) VALUES ($id, ${q(norm.key(name))})"
            sql += "INSERT INTO entry_rtree VALUES ($id, ${at.lat}, ${at.lat}, ${at.lon}, ${at.lon})"
            if (kind == 3 && type != null) sql += "INSERT INTO poi_cat VALUES (${terms.indexOf(type) + 1}, $id)"
        }
        val towns = s.list("places").map { it.jsonArray[0].text()!! }
        for ((i, p) in s.list("places").withIndex()) entry(1, towns[i], p.jsonArray[1].text(), i + 1)
        for (n in s.list("streets")) entry(2, n.text()!!, "residential", null)
        for (p in s.list("pois")) entry(3, p.jsonArray[0].text()!!, p.jsonArray[1].text(), p.jsonArray[2].text()?.let { towns.indexOf(it) + 1 })
        val f = File(dir, name)
        MiniPack.exec(f, *sql.toTypedArray())
        return f.path
    }

    private fun eachState(run: (JsonObject, SearchEngine) -> Unit) {
        for ((i, s) in doc.list("states").withIndex()) SearchEngine(pack("$i.sqlite", s.jsonObject)).use { run(s.jsonObject, it) }
    }

    @Test
    fun theWordsLeftAndWhetherTheStateWasNamed() {
        val wrong = ArrayList<String>()
        var n = 0
        eachState { s, e ->
            for (c in s.list("cases").map { it.jsonArray }) {
                n++
                val p = e.parse(c[0].text()!!)
                val want = Triple(c[1].jsonArray.map { it.text() }, c[2].jsonPrimitive.boolean, c[3].jsonPrimitive.boolean)
                val got = Triple(p.tokens, p.stateDropped, p.ownState)
                if (got != want) wrong += "${s["state"]} ${c[0]}: $got, not $want"
            }
        }
        assertTrue(n > 100, "$n cases")
        assertEquals("", wrong.joinToString("\n"), "${wrong.size} of $n cases")
    }

    @Test
    fun theAnswerSaysItToo() {
        val wrong = ArrayList<String>()
        eachState { s, e ->
            for (c in s.list("answers").map { it.jsonArray }) {
                val r = e.search(c[0].text()!!, at.lat, at.lon)
                val want = listOf(c[1].jsonPrimitive.boolean, c[2].text(), c[3].text(), c[4].text())
                val got = listOf(r.ownState, r.what, r.namedPlace?.name, r.results[0].title)
                if (got != want) wrong += "${s["state"]} ${c[0]}: $got, not $want"
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }
}
