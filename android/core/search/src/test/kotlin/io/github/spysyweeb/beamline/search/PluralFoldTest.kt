package io.github.spysyweeb.beamline.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** S6 (0.1.43, docs/next-round.md item 43): ranking.json plural_fold, as name matching folds a query word. */
class PluralFoldTest {
    private val rule = Ranking.load().pluralFold

    @Test
    fun pluralsFoldAndSingularsStay() {
        val want = mapOf(
            "donuts" to "donut", "bagels" to "bagel", "cars" to "car", "fries" to "fry", "pies" to "pie", "cookies" to "cooky",
            "churches" to "church", "glasses" to "glass", "dishes" to "dish", "boxes" to "box", "waltzes" to "waltz",
            "glass" to "glass", "bus" to "bus", "tennis" to "tennis", "gas" to "gas", "ups" to "ups", "donut" to "donut", "1950s" to "1950",
        )
        for ((w, f) in want) assertEquals(f, SearchEngine.pluralFold(w, rule), w)
        assertEquals("donuts", SearchEngine.pluralFold("donuts", null))   // a ranking.json without the rule
        assertEquals(4, rule!!.minLength)
    }
}
