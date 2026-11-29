package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.model.GeoPoint
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/**
 * Audit F54: a pack refused after an open or a search failed is opened again [SearchHub.OPEN_RETRY_MS] later (a
 * fake clock), a fingerprint refusal stays for the generation, and [SearchHub.release] closes every handle.
 * Made-up packs ([MiniPack]).
 */
class HubRetryTest {
    @TempDir
    lateinit var dir: File

    private val near = GeoPoint(MiniPack.LAT, MiniPack.LON)
    private var now = 0L

    private fun file(name: String) = MiniPack.search(File(dir, name).also { it.mkdirs() })

    @Test
    fun aPackThatCouldNotBeOpenedIsOpenedAgain30sLater() {
        var tries = 0
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, clock = { now }, opener = { p ->
            tries++
            if (tries == 1) throw java.io.IOException("busy")
            SearchService.open(p.searchFile!!, null)
        })
        val set = MiniPack.set(1, MiniPack.pack("us-pa", file("pa")))
        assertEquals(emptyList<PackResult>(), hub.search(set, "example", near).results)
        assertEquals(mapOf("us-pa" to SearchHub.CANNOT_OPEN), hub.problems)
        now = 29_000
        assertEquals(emptyList<PackResult>(), hub.search(set, "example", near).results)
        assertEquals(1, tries)
        now = 31_000   // today: refused for the whole generation
        assertTrue(hub.search(set, "example", near).results.isNotEmpty())
        assertEquals(2, tries)
        assertEquals(emptyMap<String, String>(), hub.problems)
        hub.close()
    }

    @Test
    fun aFailedSearchIsTriedAgainLaterAndAFingerprintRefusalIsNot() {
        var tries = 0
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, clock = { now }, opener = { p ->
            tries++
            SearchService.open(p.searchFile!!, null).also { if (tries == 1) it.engine.close() }
        })
        val set = MiniPack.set(1, MiniPack.pack("us-pa", file("pa")))
        assertThrows<IllegalStateException> { hub.search(set, "example", near) }
        assertEquals(mapOf("us-pa" to SearchHub.CANNOT_READ), hub.problems)
        now = 29_999   // still refused: not opened again, and a search still fails as the first did
        assertTrue(hub.hasSearchData(set))
        assertThrows<IllegalStateException> { hub.search(set, "example", near) }
        assertEquals(1, tries)
        now = 31_000
        assertTrue(hub.search(set, "example", near).results.isNotEmpty())
        assertEquals(2, tries)
        hub.close()
        // the mini pack has no addr_key_fingerprint: refused for the generation, never opened again
        var opens = 0
        val strict = SearchHub(expectedFingerprint = "0".repeat(64), warmUp = false, clock = { now }, opener = { p ->
            opens++
            SearchService.open(p.searchFile!!, null)
        })
        strict.search(set, "example", near)
        now = 100_000
        strict.search(set, "example", near)
        assertEquals(1, opens)
        assertEquals(mapOf("us-pa" to SearchHub.NO_FINGERPRINT), strict.problems)
        strict.close()
    }

    @Test
    fun releaseClosesEveryHandleAndTheyOpenAgain() {
        val opened = ArrayList<SearchService>()
        val hub = SearchHub(expectedFingerprint = null, warmUp = false, clock = { now }, opener = { p ->
            SearchService.open(p.searchFile!!, null).also { opened += it }
        })
        val set = MiniPack.set(3, MiniPack.pack("us-a", file("a")), MiniPack.pack("us-b", file("b")))
        hub.prepare(set)
        assertEquals(2, opened.size)
        hub.release()
        for (s in opened) assertThrows<IllegalStateException> { s.search("example") }   // closed
        assertEquals(3L, hub.openGeneration)
        assertTrue(hub.search(set, "example", near).results.isNotEmpty())
        assertEquals(4, opened.size)                                                     // opened again lazily
        hub.close()
    }
}
