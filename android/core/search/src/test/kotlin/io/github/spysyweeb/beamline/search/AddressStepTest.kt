package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.search.address.AddressIndex
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Audit F53: the address step of [SearchService] never throws away the engine's answer. A made-up town
 * ([MiniPack]): "120 example rd, exampleton" with the census range of Example Rd pointing at an edge row the
 * file lacks, and with an address file the lookup cannot query.
 */
class AddressStepTest {
    @TempDir
    lateinit var dir: File

    private fun sub(name: String) = File(dir, name).also { it.mkdirs() }

    private fun street() = SearchResult(
        101, SearchResult.Kind.STREET, "Example Road", "Exampleton, Example County", "secondary", "Street",
        MiniPack.LAT, MiniPack.LON - 0.001, null, null, AddressInfo("120", "Example Road", AddressInfo.Accuracy.STREET),
        1.2345, "name", "exact",
    )

    private fun response(q: String) = SearchResponse(q, emptyList(), listOf(street()), 1.0, null, false, "120",
        NamedPlace("Exampleton", MiniPack.LAT, MiniPack.LON))

    @Test
    fun aRangeOnAMissingEdgeIsSkipped() {
        val q = "120 example rd, exampleton"
        // the fixture works: with its edge, the range places the house and it goes first
        val ok = sub("ok")
        SearchService(SearchEngine(MiniPack.search(ok).path), AddressIndex(MiniPack.addresses(ok).path)).use { s ->
            val got = s.withAddress(response(q), null, null, 10)
            assertEquals(SearchResult.Kind.ADDRESS, got.results[0].kind)
            assertEquals(AddressInfo.Accuracy.INTERPOLATED, got.results[0].address!!.accuracy)
        }
        // the edge row missing: the range is skipped (today a NullPointerException), the engine's rows stay
        val gone = sub("gone")
        SearchService(SearchEngine(MiniPack.search(gone).path), AddressIndex(MiniPack.addresses(gone, edgeThere = false).path)).use { s ->
            val r = response(q)
            assertEquals(r.results, s.withAddress(r, null, null, 10).results)
            assertTrue(s.addresses!!.geocode(q).none { it.accuracy == "interpolated" })
        }
    }

    @Test
    fun anAddressStepThatFailsKeepsTheEnginesAnswer() {
        val d = sub("broken")
        SearchService(SearchEngine(MiniPack.search(d).path), AddressIndex(MiniPack.addresses(d, rangesOk = false).path)).use { s ->
            val q = "120 example rd, exampleton"
            val engine = s.engine.search(q, null, null, 10)
            assertTrue(engine.results.any { it.id == 101L }, "the engine finds the street")
            assertEquals("120", engine.houseNumber)
            // the lookup's query fails (no hn_lo column): today the exception leaves search(); now the engine's answer
            val got = s.search(q, null, null, 10)
            assertEquals(engine.results, got.results)
            assertEquals(engine.houseNumber, got.houseNumber)
        }
    }
}
