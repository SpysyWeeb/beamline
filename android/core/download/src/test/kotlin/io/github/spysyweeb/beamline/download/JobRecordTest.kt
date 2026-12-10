package io.github.spysyweeb.beamline.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** job.json (docs/architecture-downloads.md 6.5): a record of 0.1.44, the keys of a job of several, the entry's road build. */
@OptIn(ExperimentalCoroutinesApi::class)
class JobRecordTest {
    @TempDir
    lateinit var dir: File
    private val server = TestPackServer()

    @AfterEach
    fun stop() = server.close()

    private fun TestScope.harness(): Harness {
        server.timeSource = { testScheduler.currentTime }
        return Harness(dir, server, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
    }

    private val pa = TestPack(
        listOf(
            TestPart("map", "map.pmtiles", randomBytes(300_000), gzip = false),
            TestPart("routing", "routing.tar", textBytes(400_000), gzip = true),
        ),
    )

    /** What 0.1.44 wrote for [pack] while its map part was verified and its routing part not yet fetched. */
    private fun record0144(catalogUrl: String, pack: TestPack, mapEtag: String) =
        "{\"format\":\"beamline-download-job/1\",\"catalog_url\":\"$catalogUrl\",\"catalog_serial\":20261115224107," +
            "\"entry\":${pack.entryJson()},\"kind\":\"UPDATE\",\"include_optional\":false,\"allow_metered\":false,\"first_run\":false," +
            "\"phase\":\"DOWNLOADING\",\"deaths_without_progress\":0,\"bytes_at_last_death\":0," +
            "\"parts\":{\"map\":{\"etag\":${JsonPrimitive(mapEtag)},\"transfer_verified\":true,\"verified\":true,\"hash_failures\":0}," +
            "\"routing\":{\"transfer_verified\":false,\"verified\":false,\"hash_failures\":0}}}"

    @Test
    fun aRecordOf0144ReadsAsAOnePackJob() = runTest {
        val h = harness()
        h.publish(pa)
        val folder = h.jobFolder(pa).apply { mkdirs() }
        File(folder, "manifest.json").writeBytes(pa.manifestBytes)
        File(folder, "map.pmtiles").writeBytes(pa.part("map").bytes)
        File(folder, "job.json").writeText(record0144(h.address.url, pa, server.etag(pa.path("map.pmtiles"))!!))

        // the app was updated while the download was under way
        val e = h.engine(backgroundScope)
        e.recover()
        val j = e.job.value!!
        assertEquals(PauseReason.APP_ENDED, j.pause)
        assertEquals(pa.id, j.packId)
        assertEquals(JobKind.UPDATE, j.kind)
        assertTrue(j.packs.isEmpty(), "a job of one state")
        assertTrue(j.waitsFor.isEmpty())
        assertEquals(listOf(JobPack(pa.id, pa.name, pa.state, JobKind.UPDATE)), j.members)

        e.resume()
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertEquals(listOf(pa.path("routing.tar.gz")), server.log.map { it.path }, "the verified part is not fetched again")
    }

    @Test
    fun aOnePackRecordWrittenNowCarriesTheTwoEmptyKeysAndReadsBackTheSame() = runTest {
        val h = harness()
        h.publish(pa)
        val e = h.engine(backgroundScope)
        e.recover()
        e.start(h.entry(pa), JobKind.INSTALL, includeOptional = false, allowMetered = false, firstRun = true)
        val text = File(h.jobFolder(pa), "job.json").readText()
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(JsonArray(emptyList()), json["others"])
        assertEquals(JsonArray(emptyList()), json["waits_for"])

        val again = File(dir, "again").apply { mkdirs() }
        JobRecord.write(again, JobRecord.read(h.jobFolder(pa))!!)
        assertEquals(text, File(again, "job.json").readText())
    }

    @Test
    fun theEntryKeepsItsRoadBuild() {
        val h = Harness(dir, server, Dispatchers.Unconfined, { 0L })
        val built = TestPack(pa.parts, graphBuild = "261127-us4-v3.9.1-a1b2c3")
        val entry = h.entry(built)
        assertEquals("261127-us4-v3.9.1-a1b2c3", entry.graphBuild)
        val json = JobRecord.encodeEntry(entry)
        assertEquals(JsonPrimitive("261127-us4-v3.9.1-a1b2c3"), json["graph_build"])
        assertEquals(entry, JobRecord.decodeEntry(json, h.catalogs.core))

        val plain = h.entry(pa)
        assertFalse(JobRecord.encodeEntry(plain).containsKey("graph_build"))
        assertEquals(plain, JobRecord.decodeEntry(JobRecord.encodeEntry(plain), h.catalogs.core))
    }
}
