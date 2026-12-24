package io.github.spysyweeb.beamline.search

import androidx.sqlite.SQLiteException
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The state's word at the end of a typed text: "pizza akron ohio" is pizza in Akron, "pizza new york" keeps its words;
 * and a name with a connecting word inside ("Mill-on-River"), with that word and without. The cases are
 * packbuilder/search/tests/state_words.json, which the Python engine's test_state_words.py reads too: made-up search
 * files, one for each state.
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

    /** The search file of one state; every entry is at one point, but for a poi with its own (test_state_words.py pack()). */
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
        fun entry(kind: Int, name: String, type: String?, muni: Int?, at: LatLon = this.at, other: String? = null) {
            id++
            val alt = other?.let { norm.key(it) }
            sql += "INSERT INTO entry VALUES ($id, $kind, ${q(name)}, ${q(norm.key(name))}, ${q(alt)}, ${q(type)}, ${at.lat}, ${at.lon}, 0.5, $muni, NULL, NULL, '')"
            sql += "INSERT INTO entry_fts(rowid, names) VALUES ($id, ${q("${norm.key(name)} ${alt ?: ""}")})"
            sql += "INSERT INTO entry_rtree VALUES ($id, ${at.lat}, ${at.lat}, ${at.lon}, ${at.lon})"
            if (kind == 3 && type != null) sql += "INSERT INTO poi_cat VALUES (${terms.indexOf(type) + 1}, $id)"
        }
        val towns = s.list("places").map { it.jsonArray[0].text()!! }
        for ((i, p) in s.list("places").withIndex()) entry(1, towns[i], p.jsonArray[1].text(), i + 1)
        for (n in s.list("streets")) entry(2, n.text()!!, "residential", null)
        for (p in s.list("pois")) entry(3, p.jsonArray[0].text()!!, p.jsonArray[1].text(), p.jsonArray[2].text()?.let { towns.indexOf(it) + 1 },
            (p.jsonArray.getOrNull(3) as? JsonArray)?.let { LatLon(it[0].jsonPrimitive.double, it[1].jsonPrimitive.double) } ?: at, p.jsonArray.getOrNull(4)?.text())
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
                val titles = c.drop(4).map { it.text() }
                val want = listOf(c[1].jsonPrimitive.boolean, c[2].text(), c[3].text(), titles)
                val got = listOf(r.ownState, r.what, r.namedPlace?.name, r.results.take(titles.size).map { it.title })
                if (got != want) wrong += "${s["state"]} ${c[0]}: $got, not $want"
            }
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    private val townOhio = "INSERT INTO entry VALUES (999, 1, 'Ohio', 'ohio', NULL, 'town', 41.0, -80.0, 0.5, NULL, NULL, NULL, '')"
    private fun ohio() = pack("ohio.sqlite", doc.list("states").first { it.jsonObject["state_name"]?.text() == "Ohio" }.jsonObject)
    private fun SearchEngine.namesTheState(text: String) = search(text, at.lat, at.lon).ownState

    /**
     * The file is changed behind the open engine: one that looked again would see it. With a town "Ohio" in the pack, neither
     * a hamlet alone nor words that are no place name the state. The second text is another one: the answer to the same words
     * is kept too.
     */
    @Test
    fun aStatesWordThatIsATownIsLookedUpOnceWhileTheFileIsOpen() {
        val path = ohio()
        SearchEngine(path).use { e ->
            MiniPack.exec(File(path), townOhio)
            assertEquals(false, e.namesTheState("tinyville ohio"), "looked up at the first search, not when the file was opened")
            MiniPack.exec(File(path), "DELETE FROM entry WHERE id = 999")
            assertEquals(false, e.namesTheState("quokka chapel ohio"), "not looked up again")
        }
        SearchEngine(path).use { assertEquals(true, it.namesTheState("quokka chapel ohio"), "a file opened anew is asked anew") }
    }

    /** The other way round, as in most packs: there the lookup finds no such place, and that answer is kept too. */
    @Test
    fun aStatesWordThatIsNoTownIsLookedUpOnceWhileTheFileIsOpen() {
        val path = ohio()
        SearchEngine(path).use { e ->
            assertEquals(true, e.namesTheState("tinyville ohio"))
            MiniPack.exec(File(path), townOhio)
            assertEquals(true, e.namesTheState("quokka chapel ohio"), "not looked up again")
        }
        SearchEngine(path).use { assertEquals(false, it.namesTheState("quokka chapel ohio"), "a file opened anew is asked anew") }
    }

    /** One search can read its text twice, the first time for two streets that meet: the second time asks nothing. */
    @Test
    fun theSameWordsBeforeTheStatesWordAreNotAskedAgain() {
        val path = ohio()
        SearchEngine(path).use { e ->
            assertEquals(false, e.namesTheState("quokka ohio"))
            MiniPack.exec(File(path), "INSERT INTO entry VALUES (998, 1, 'Quokka', 'quokka', NULL, 'town', 41.0, -80.0, 0.5, NULL, NULL, NULL, '')")
            assertEquals(false, e.namesTheState("quokka ohio"), "the same words, not asked again")
            assertEquals(true, e.namesTheState("hall quokka ohio"), "other words are asked")
        }
    }

    /** A hamlet of the Ohio file with [others], the keys of its other names. */
    private fun hamlet(id: Int, name: String, vararg others: String) = arrayOf(
        "INSERT INTO entry VALUES ($id, 1, '$name', '${norm.key(name)}', '${others.joinToString("|")}', 'hamlet', 41.0, -80.0, 0.5, NULL, NULL, NULL, '')",
        "INSERT INTO entry_fts(rowid, names) VALUES ($id, '${norm.key(name)} ${others.joinToString(" ")}')",
    )

    /**
     * The step of the place lookup that reads every entry with a word: without the index behind it, it would fail.
     * The ZIP at the end is in no file here, so only a place before the state's word can name the state.
     */
    @Test
    fun aWordThatIsNoPlacesOtherNameIsNotLookedForAmongAllTheEntries() {
        val path = ohio()
        // "dingo trail" is another name of a street, "hill" a part of a place's other name
        MiniPack.exec(File(path), *hamlet(901, "Quokkaburg", "bilby hill"),
            "INSERT INTO entry VALUES (902, 2, 'Dingo Road', 'dingo road', 'dingo trail', 'residential', 41.0, -80.0, 0.5, NULL, NULL, NULL, '')")
        SearchEngine(path).use { e ->
            MiniPack.exec(File(path), "DROP TABLE entry_fts")
            for (words in listOf("street", "ohio street", "dingo trail", "hill")) assertEquals(false, e.parse("$words ohio 88888").ownState, words)
            assertThrows(SQLiteException::class.java, { e.parse("bilby hill ohio 88888") }, "a place's other name is looked for there")
        }
    }

    /** The file is changed behind the open engine, and the ZIP is in no file here, as above. */
    @Test
    fun thePlacesOtherNamesAreReadOnceAtTheFirstLookupThatNeedsThem() {
        val path = ohio()
        SearchEngine(path).use { e ->
            MiniPack.exec(File(path), *hamlet(901, "Quokkaburg", "bilby hill", "numbatville"))
            for (words in listOf("bilby hill", "numbatville")) assertEquals(true, e.namesTheState("pizza $words ohio 88888"), "$words: not read when the file was opened")
            MiniPack.exec(File(path), *hamlet(903, "Wombatburg", "dingoville"))
            assertEquals(false, e.namesTheState("pizza dingoville ohio 88888"), "not read again")
        }
        SearchEngine(path).use { assertEquals(true, it.namesTheState("pizza dingoville ohio 88888"), "a file opened anew is asked anew") }
    }

    /** Each of the two places has the words of the other one's other name, but not that name. */
    @Test
    fun aPlaceIsFoundByItsOtherNameAndNotByTheSameWordsInAnotherOrder() {
        val path = ohio()
        MiniPack.exec(File(path), *hamlet(901, "Wombatburg", "hill bilby"), *hamlet(902, "Quokkaburg", "bilby hill"))
        SearchEngine(path).use { e ->
            for ((text, place) in listOf("pizza bilby hill ohio" to "Quokkaburg", "pizza hill bilby ohio" to "Wombatburg"))
                assertEquals(place, e.search(text, at.lat, at.lon).namedPlace?.name, text)
        }
    }
}
