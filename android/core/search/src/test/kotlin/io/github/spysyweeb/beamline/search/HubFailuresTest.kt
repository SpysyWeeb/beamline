package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.model.GeoPoint
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * Audit F9 (one failing pack does not empty a search) and F54 (a pack refused after a failure is tried again
 * 30 s later; [SearchHub.release] closes the handles) on two made-up packs over the same town ([MiniPack]).
 */
class HubFailuresTest {
    @TempDir
    lateinit var dir: File

    private val near = GeoPoint(MiniPack.LAT, MiniPack.LON)

    private fun file(name: String) = MiniPack.search(File(dir, name).also { it.mkdirs() })

    @Test
    fun aPackThatThrowsIsLeftOutAndTheOthersRowsStay() {
        val opened = ArrayList<Pair<String, SearchService>>()
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, opener = { p ->
            SearchService.open(p.searchFile!!, null).also {
                if (p.packId == "us-bad") it.engine.close()   // its search throws (a file that cannot be read now)
                opened += p.packId to it
            }
        })
        val set = MiniPack.set(1, MiniPack.pack("us-good", file("good")), MiniPack.pack("us-bad", file("bad")))
        val r = hub.search(set, "example", near)
        assertTrue(r.results.isNotEmpty(), "the healthy pack's rows (today the call throws)")
        assertTrue(r.results.all { it.packId == "us-good" })
        assertEquals(listOf("us-good"), r.packsAsked)
        assertEquals(setOf("us-bad"), hub.problems.keys)
        // refused now: the next search does not open or ask it again
        hub.search(set, "example", near)
        assertEquals(listOf("us-bad", "us-good"), opened.map { it.first }.sorted())
        hub.close()
    }

    @Test
    fun theCallThrowsOnlyWhenEveryAskedPackFailed() {
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, opener = { p ->
            SearchService.open(p.searchFile!!, null).also { it.engine.close() }
        })
        val set = MiniPack.set(1, MiniPack.pack("us-a", file("a")), MiniPack.pack("us-b", file("b")))
        assertThrows<IllegalStateException> { hub.search(set, "example", near) }
        assertEquals(setOf("us-a", "us-b"), hub.problems.keys)
        // both refused until the retry: they still have search data, and a search still fails as the first did
        assertTrue(hub.hasSearchData(set))
        assertThrows<IllegalStateException> { hub.search(set, "example", near) }
        hub.close()
    }

    /**
     * The review of 0.1.43: one pack, whose search fails once. What the search screen asks next (SearchController.typed:
     * hasSearchData, then search) must read "could not read the map data" until the retry, never "no search data" (the
     * screen keeps that line until it is opened again, and says to update the maps); 30 s later it answers.
     */
    @Test
    fun aPackWhoseSearchFailedStillHasSearchDataUntilItAnswersAgain() {
        var now = 0L
        var opens = 0
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, clock = { now }, opener = { p ->
            opens++
            SearchService.open(p.searchFile!!, null).also { if (opens == 1) it.engine.close() }
        })
        val set = MiniPack.set(1, MiniPack.pack("us-pa", file("pa")))
        assertTrue(hub.hasSearchData(set))
        assertThrows<IllegalStateException> { hub.search(set, "example", near) }
        now = 5_000
        assertTrue(hub.hasSearchData(set), "it cannot be read now, it still has search data (before the fix: false)")
        assertThrows<IllegalStateException> { hub.search(set, "example ", near) }   // before the fix: an empty answer
        assertEquals(1, opens)
        now = 31_000
        assertTrue(hub.hasSearchData(set))
        assertTrue(hub.search(set, "exampl", near).results.isNotEmpty())
        assertEquals(2, opens)
        assertEquals(emptyMap<String, String>(), hub.problems)
        hub.close()
    }
}
