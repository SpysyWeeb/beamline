package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.search.address.AddressIndex
import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * S10 (0.1.43): the streets of a typed town (the address lookup's fuzzy pool) are read through the indexes, never by a
 * full scan of `streets` (one query with an OR across the join was SCAN s: every street of the state, 110-190 ms). On the
 * configured address file, and on the full one when it is there (skipped without, or failed in strict mode).
 */
class LocalityStreetsTest {
    /** A plan line that reads every street, by itself or through an index ("SCAN s", "SCAN s USING INDEX ..."). */
    private fun scansStreets(line: String) = Regex("""^SCAN (s|streets)\b""").containsMatchIn(line)

    /** The review of 0.1.43: this check once had "\b" in a plain string (a backspace) and never matched. */
    @Test
    fun theScanCheckSeesAFullScan() {
        assertTrue(scansStreets("SCAN s"))
        assertTrue(scansStreets("SCAN s USING INDEX streets_locality"))
        assertTrue(scansStreets("SCAN streets"))
        assertFalse(scansStreets("SEARCH s USING INDEX streets_locality (locality_id=?)"))
        assertFalse(scansStreets("SCAN localities"))
        assertFalse(scansStreets("SCAN sx"))
    }

    @Test
    fun aTypedTownsStreetsAreReadByIndex() {
        val full = File(TestEnv.repoRoot, "data/addresses/pa-addresses.sqlite")
        val files = listOf(TestEnv.requireAddressesDb()) + listOfNotNull(full.takeIf { it.isFile }?.path)
        for (path in files) AddressIndex(path).use { idx ->
            for ((z, ck) in listOf(null to "erie", null to "philadelphia", "16501" to "erie", "16501" to null, null to "pittsburgh")) {
                val plans = idx.localityStreetsPlans(z, ck)
                assertTrue(plans.size >= 2, "$z $ck: the localities, then their streets")
                for (plan in plans) assertTrue(plan.none { scansStreets(it) }, "$z $ck: $plan")
                // the streets step reads by index only: no SCAN of any table there
                assertTrue(plans.drop(1).all { p -> p.none { it.startsWith("SCAN") } }, "$z $ck: $plans")
                assertTrue(plans.drop(1).all { p -> p.any { "streets_locality" in it } }, "$z $ck: $plans")
            }
        }
    }
}
