package io.github.spysyweeb.beamline.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The rows of an answer as the search screen lists them, and its "None in" line. Made-up places; [row]'s km is from the ranking position. */
class ListRuleTest {
    private val rules = SearchAppRules.bundled()

    private fun row(id: Long, km: Double?, tier: String?, inPlace: Boolean? = null, lead: Int? = null) = PackResult(
        "us-xx",
        SearchResult(id, SearchResult.Kind.POI, "Example Place $id", "Exampleton", null, null, 41.0, -78.0, km, null, null, 1.0, "t", tier, inPlace, lead),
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

    /** Leading address rows stand first in their own order, whatever their distances. */
    @Test
    fun leadingRowsAreNotReordered() {
        val rows = listOf(row(1, 9.0, "address", lead = 1), row(2, 1.0, "address", lead = 2), row(3, 5.0, "address", lead = 3),
            row(4, 0.5, "prefix"), row(5, 3.0, "exact"), row(6, null, "prefix"))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), ids(ListRule.shaped(answer(rows), rules)))
    }

    /** After the leading rows every other row is listed nearest first: the best of them is not kept first. */
    @Test
    fun afterLeadingRowsTheRestIsNearestFirst() {
        val rows = listOf(row(1, 6.0, "address", lead = 1), row(2, 3.0, "address", lead = 2), row(3, 8.0, "exact"),
            row(4, 2.0, "prefix"), row(5, null, "prefix"), row(6, 4.0, "exact"), row(7, 2.0, "prefix"))
        assertEquals(listOf(1L, 2L, 4L, 7L, 6L, 3L, 5L), ids(ListRule.shaped(answer(rows), rules)))
    }

    /** The row kept last (the house outside the typed town) is the last of the ten, also when it is the nearest. */
    @Test
    fun theRowKeptLastIsTheLastOfTheTen() {
        val others = (2..13).map { row(it.toLong(), 20.0 - it, "prefix") }
        val last = row(14, 0.3, "address", inPlace = false, lead = SearchResult.LEAD_LAST)
        // a leading row, the best eight of the others nearest first, the row kept last
        val led = ListRule.shaped(answer(listOf(row(1, 4.0, "address", lead = 1)) + others + last), rules)
        assertEquals(listOf(1L, 9L, 8L, 7L, 6L, 5L, 4L, 3L, 2L, 14L), ids(led))
        // no leading row: the best kept first, then the best eight nearest first, then the row kept last
        val alone = ListRule.shaped(answer(others + last), rules)
        assertEquals(listOf(2L, 10L, 9L, 8L, 7L, 6L, 5L, 4L, 3L, 14L), ids(alone))
    }

    /** Guard: with no leading row and no row kept last, the list is the one shown before rows could lead. */
    @Test
    fun withNoLeadingRowTheListIsTodays() {
        val km = listOf(9.0, 7.0, 3.0, null, 5.0, 1.0, 3.0, 8.0, 2.0, 0.5, 0.1, 0.2, 6.0)
        val rows = km.mapIndexed { i, d -> row(i + 1L, d, if (i == 0) "exact" else "prefix") }
        // the engine's best ten (11 to 13 are nearer but cut), its best first, the others nearest first
        assertEquals(listOf(1L, 10L, 6L, 9L, 3L, 7L, 5L, 2L, 8L, 4L), ids(ListRule.shaped(answer(rows), rules)))
        // measured from the place the words name: all rows lie at its point, so the engine's order stays
        val town = NamedPlace("Exampleton", 41.0, -78.0)
        assertEquals((1L..10L).toList(), ids(ListRule.shaped(answer(rows, town), rules)))
        // two rows: as given
        assertEquals(listOf(2L, 1L), ids(ListRule.shaped(answer(listOf(rows[1], rows[0])), rules)))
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
