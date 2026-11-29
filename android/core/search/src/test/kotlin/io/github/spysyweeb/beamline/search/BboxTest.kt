package io.github.spysyweeb.beamline.search

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Audit F56: a search pack whose meta bbox is not four finite numbers reads as having none (made-up pack, [MiniPack]). */
class BboxTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun aShortOrBrokenBboxIsNoBbox() {
        for ((i, bad) in listOf("41.4,41.6,-77.7", "41.4,41.6,-77.7,-77.5,0", "41.4,41.6,-77.7,east", "41.4,nan,-77.7,-77.5", "41.4,41.6,-77.7,inf", "").withIndex()) {
            val f = MiniPack.search(File(dir, "$i").also { it.mkdirs() }, bbox = bad)
            SearchEngine(f.path).use { e ->
                assertNull(e.bbox, bad)
                // position queries work (today a 3-number bbox throws on each, a word in it fails the open)
                val r = e.search("example", MiniPack.LAT, MiniPack.LON)
                assertTrue(r.results.isNotEmpty(), bad)
                assertNull(r.outOfCoverage, bad)
                e.warmUp()
            }
        }
        val ok = MiniPack.search(File(dir, "ok").also { it.mkdirs() }, bbox = " 41.4, 41.6 ,-77.7,-77.5")
        SearchEngine(ok.path).use { e ->
            assertEquals(listOf(41.4, 41.6, -77.7, -77.5), e.bbox!!.toList())
            assertEquals(false, e.search("example", MiniPack.LAT, MiniPack.LON).outOfCoverage)
            assertEquals(true, e.search("example", 40.0, -75.0).outOfCoverage)
        }
    }
}
