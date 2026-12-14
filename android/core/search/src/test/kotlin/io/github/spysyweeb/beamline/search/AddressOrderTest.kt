package io.github.spysyweeb.beamline.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The order of house-number rows: the street match, then the distance with a credit for an exact point. Made-up rows. */
class AddressOrderTest {
    /** A house-number row: its name, how its street matched (0 the typed key, 1 a compatible core, 2 a near spelling), exact or estimated, km. */
    private data class House(val name: String, val match: Int, val exact: Boolean, val km: Double?)

    private fun order(vararg h: House) =
        AddressOrder.sorted(h.toList(), { it.match }, { it.exact }, { it.km }).map { it.name }

    @Test
    fun anExactPointBeatsAnEstimateLessThanFiveKmNearer() {
        assertEquals(1.0, AddressOrder.workingKm(true, 6.0))
        assertEquals(2.0, AddressOrder.workingKm(false, 2.0))
        assertNull(AddressOrder.workingKm(true, null))
        // 4 km nearer is not enough: the exact point first
        assertEquals(listOf("exact", "estimate"), order(House("estimate", 0, false, 2.0), House("exact", 0, true, 6.0)))
        // exactly 5 km nearer: equal working distances, the exact point first
        assertEquals(listOf("exact", "estimate"), order(House("estimate", 0, false, 2.0), House("exact", 0, true, 7.0)))
        // no distance at all (no ranking position): exact first, then the order given
        assertEquals(listOf("exact", "estimate a", "estimate b"),
            order(House("estimate a", 0, false, null), House("exact", 0, true, null), House("estimate b", 0, false, null)))
        // a row without a distance comes after the rows with one
        assertEquals(listOf("estimate", "exact"), order(House("exact", 0, true, null), House("estimate", 0, false, 30.0)))
    }

    @Test
    fun anEstimateMoreThanFiveKmNearerComesFirst() {
        assertEquals(listOf("estimate", "exact"), order(House("exact", 0, true, 8.0), House("estimate", 0, false, 2.0)))
        // two estimates, two exact points: the nearer first
        assertEquals(listOf("near", "far"), order(House("far", 0, false, 3.0), House("near", 0, false, 1.0)))
        assertEquals(listOf("near", "far"), order(House("far", 0, true, 3.0), House("near", 0, true, 1.0)))
    }

    @Test
    fun theTypedKeyComesBeforeACompatibleCore() {
        // the typed key's estimate 30 km off before a compatible core's exact point next door, and both before a near spelling
        assertEquals(listOf("typed key", "compatible core", "near spelling"),
            order(House("near spelling", 2, true, 0.1), House("compatible core", 1, true, 0.2), House("typed key", 0, false, 30.0)))
    }
}
