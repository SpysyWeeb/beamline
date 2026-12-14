package io.github.spysyweeb.beamline.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The rows of an answer as the search screen lists them, and its "None in" line. Made-up places; [row]'s km is from the ranking position. */
class ListRuleTest {
    private val rules = SearchAppRules.bundled()

    private fun row(id: Long, km: Double?, tier: String?, inPlace: Boolean? = null) = PackResult(
        "us-xx",
        SearchResult(id, SearchResult.Kind.POI, "Example Place $id", "Exampleton", null, null, 41.0, -78.0, km, null, null, 1.0, "t", tier, inPlace),
    )

    private fun answer(rows: List<PackResult>, place: NamedPlace? = null) =
        MultiSearchResponse("example", rows, listOf("us-xx"), true, null, false, 1.0, place)

    private fun ids(r: MultiSearchResponse) = r.results.map { it.result.id }

    /** A name, a street or an address: the engine's best match first, then the others nearest first (ties and rows without a distance in the engine's order). */
    @Test
    fun theBestMatchThenTheNearest() {
        val km = listOf(9.0, 7.0, 3.0, null, 5.0, 1.0, 3.0, 8.0, 2.0, 0.5)
        val rows = km.mapIndexed { i, d -> row(i + 1L, d, if (i == 0) "exact" else "prefix") }
        val shown = ListRule.shaped(answer(rows), rules)
        assertEquals(listOf(1L, 10L, 6L, 9L, 3L, 7L, 5L, 2L, 8L, 4L), ids(shown))
    }

    /** A category's answer: its own places nearest first within 25 miles, then the rows that only matched by name, within 25 miles, nearest first. */
    @Test
    fun aCategoryAnswerListsItsOwnPlacesFirst() {
        val rows = listOf(row(1, 12.0, "category"), row(2, 0.5, "prefix"), row(3, 3.0, "category"), row(4, 50.0, "category"),
            row(5, 30.0, "word_prefix"), row(6, 1.0, "brand"), row(7, 45.0, "prefix"))
        assertEquals(listOf(6L, 3L, 1L, 2L, 5L), ids(ListRule.shaped(answer(rows), rules)))
        // at most on_map.max_results rows
        val many = (1..25).map { row(it.toLong(), 26.0 - it, "category") } + row(26, 0.1, "prefix")
        assertEquals((25 downTo 6).map { it.toLong() }, ids(ListRule.shaped(answer(many), rules)))
    }

    /** "None in <town>. Nearest shown." only when the words name a place, there are rows, and every row is known to be outside it. */
    @Test
    fun noneInOnlyWhenEveryRowIsOutside() {
        val town = NamedPlace("Exampleton", 41.0, -78.0)
        assertTrue(ListRule.noneIn(answer(listOf(row(1, 1.0, "category", false), row(2, 2.0, "category", false)), town)))
        assertFalse(ListRule.noneIn(answer(listOf(row(1, 1.0, "category", false), row(2, 2.0, "category", null)), town)))
        assertFalse(ListRule.noneIn(answer(listOf(row(1, 1.0, "category", false), row(2, 2.0, "category", true)), town)))
        assertFalse(ListRule.noneIn(answer(emptyList(), town)))
        assertFalse(ListRule.noneIn(answer(listOf(row(1, 1.0, "category", false)))))
    }
}
