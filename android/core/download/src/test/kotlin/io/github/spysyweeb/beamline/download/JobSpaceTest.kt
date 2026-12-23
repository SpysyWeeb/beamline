package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile

/** What a job needs of free space: the shared cases, the road file as it is read, and an engine on a phone with a small disk. */
@OptIn(ExperimentalCoroutinesApi::class)
class JobSpaceTest {
    @TempDir
    lateinit var dir: File

    private val root = File(System.getProperty("beamline.repoRoot") ?: error("beamline.repoRoot not set"))

    @AfterEach
    fun stop() {
        EngineHooks.beforeWrite = null
    }

    /** A routing folder as the installer leaves it: the road file of [bytes] (it takes no room here) and a list for each state. */
    private fun phone(bytes: Long, parts: Map<String, Long>, folder: File = File(dir, "routing")): InstalledSet {
        folder.deleteRecursively()
        File(folder, "packs").mkdirs()
        if (bytes > 0) RandomAccessFile(File(folder, "routing.tar"), "rw").use { it.setLength(bytes) }
        for ((state, n) in parts) File(folder, "packs/${state.lowercase()}.json").writeText("""{"state":"${state.lowercase()}","tar_bytes":$n,"tiles":[]}""")
        return InstalledSet(scanned = true, routing = RoutingSet(File(folder, "valhalla.json").path, "b", "3.9.1", parts.keys.toList(), emptySet()))
    }

    private fun entry(state: String, manifest: Long, roads: Long, rest: Long): CatalogPack {
        fun file(bytes: Long) = TransferFile("../p/f", "identity", bytes, "a".repeat(64))
        fun part(name: String, bytes: Long) = CatalogPart(name, name, false, bytes, "a".repeat(64), file(bytes), "c")
        return CatalogPack("us-$state", state, state, 2, 3, "2026-12-01", "c", Bounds(-80.5, 39.7, -74.7, 42.5), file(manifest), listOf(part("map", rest), part("routing", roads)))
    }

    @Test
    fun theSharedCasesAtTheStartAndAtTheInstall() {
        val table = Json.parseToJsonElement(File(root, "android/core/download/src/test/resources/space-cases.json").readText()).jsonObject
        val manifest = table.getValue("manifest_bytes").jsonPrimitive.long
        val margin = table.getValue("margin_bytes").jsonPrimitive.long
        for (c in table.getValue("cases").jsonArray.map { it.jsonObject }) {
            val name = c.getValue("name").jsonPrimitive.content
            val onPhone = c.getValue("on_phone").jsonObject.mapValues { it.value.jsonPrimitive.long }
            val roads = RoadFile.of(phone(c.getValue("road_file").jsonPrimitive.long, onPhone))
            val job = c.getValue("job").jsonObject.map { (state, p) ->
                PackChoice(entry(state, manifest, (p as JsonObject).getValue("roads").jsonPrimitive.long, p.getValue("rest").jsonPrimitive.long),
                    if (state in onPhone) JobKind.UPDATE else JobKind.INSTALL, true)
            }
            val all = job.sumOf { it.pack.manifest.bytes + it.pack.parts.sumOf { p -> p.bytes } }
            assertEquals(c.getValue("needs").jsonPrimitive.long, spaceNeeded(job, true, roads, 0, margin), name)
            assertEquals(c.getValue("needs_at_install").jsonPrimitive.long, spaceNeeded(job, true, roads, all, margin), "$name, downloaded")
        }
    }

    /** The downloads and the installer read their margin from two rule files. */
    @Test
    fun theTwoRuleFilesHoldTheSameMargin() {
        fun number(file: String, key: String) = Json.parseToJsonElement(File(root, file).readText()).jsonObject.getValue(key).jsonPrimitive.long
        assertEquals(
            number("packbuilder/catalog/download_rules.json", "space_margin_bytes"),
            number("android/app/src/main/assets/rules/packs.json", "free_space_margin_mb") * 1_000_000,
        )
    }

    @Test
    fun theRoadFileIsReadFromTheRoutingFolder() {
        val set = phone(900, mapOf("PA" to 700L, "OH" to 400L))
        assertEquals(RoadFile(900, mapOf("PA" to 700L, "OH" to 400L)), RoadFile.of(set))
        assertEquals(900, RoadFile.of(set).bytesKept(emptySet()))
        assertEquals(400, RoadFile.of(set).bytesKept(setOf("PA")))
        assertEquals(0, RoadFile.of(set).bytesKept(setOf("PA", "OH")))
        // a list cut short: the installer leaves that state's roads out of the next file
        File(dir, "routing/packs/oh.json").writeText("""{"state":"oh","tar_by""")
        assertEquals(0, RoadFile.of(set).bytesKept(setOf("PA")))
        assertEquals(RoadFile(), RoadFile.of(InstalledSet(scanned = true)), "no state is installed")
        assertEquals(RoadFile(), RoadFile.of(InstalledSet(scanned = true, routing = RoutingSet(File(dir, "gone/valhalla.json").path, "b", "3.9.1", emptyList(), emptySet()))))
    }

    /**
     * Two of three states updated on a made-up disk. A byte less than the sheet's number waits before any part; exactly that
     * number is enough up to the installer, which finds the bytes it asks for.
     */
    @Test
    fun aJobStartedWithTheBytesItAskedForHasTheInstallersBytesAtTheEnd() = runTest {
        val server = TestPackServer().also { it.timeSource = { testScheduler.currentTime } }
        try {
            fun state(id: String, st: String, seed: Int) = TestPack(
                listOf(TestPart("map", "map.pmtiles", randomBytes(400_000, seed), gzip = false), TestPart("routing", "routing.tar", textBytes(900_000), gzip = true)),
                id = id, state = st, name = st, packVersion = 202611270900, graphBuild = "b",
            )
            val pa = state("us-pa", "PA", 1)
            val oh = state("us-oh", "OH", 2)
            for (short in listOf(1L, 0L)) {
                val h = Harness(File(dir, "short-$short"), server, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                h.installed.folders = true
                h.installed.several = true
                h.publish(pa, oh)
                h.installed.installed.value = phone(50_000_000, mapOf("PA" to 25_000_000L, "OH" to 20_000_000L, "WV" to 10_000_000L), File(h.root, "routing"))
                    .copy(packs = listOf("PA", "OH", "WV").map { FakeInstalled.packInfo("us-${it.lowercase()}", it, 202611130900, "2026-11-14", false, it) })
                val choices = listOf(pa, oh).map { PackChoice(h.entry(it), JobKind.UPDATE, false) }
                val asked = spaceNeeded(choices, true, RoadFile.of(h.installed.installed.value), 0, h.rules.spaceMarginBytes)
                val roads = 10_000_000L + 2 * 900_000 + (4 shl 20) // West Virginia's stay, two new parts, the lists
                assertEquals(pa.manifestBytes.size + oh.manifestBytes.size + 2 * 1_300_000 + roads + h.rules.spaceMarginBytes, asked)

                // the disk: what the packs' files take is gone from the free bytes (the job's own small record is the margin's)
                var least = Long.MAX_VALUE
                fun left() = (asked - short - h.downloads.walkTopDown().filter { it.isFile && it.name != "job.json" }.sumOf { it.length() }).also { least = minOf(least, it) }
                EngineHooks.beforeWrite = { _, _ -> left() }
                h.installed.failWith = "Refused."
                val e = DownloadEngine(h.downloads, h.http, h.catalogs, handoffFor(h.installed), h.installed, h.network, { left() }, h.rules, backgroundScope, h.io, h.clock)
                e.recover()
                e.startAll(choices, false)
                e.run()
                val j = e.job.value!!
                if (short > 0) {
                    assertEquals(PauseReason.NO_SPACE, j.pause)
                    assertEquals(asked - pa.manifestBytes.size - oh.manifestBytes.size, j.needBytes, "the manifests are there already")
                    assertTrue(h.installed.severalCalls.isEmpty())
                } else {
                    // the installer was reached, and its refusal is not taken for a lack of space
                    assertEquals(1, h.installed.severalCalls.size)
                    assertEquals(FailReason.REJECTED, j.fail)
                    assertEquals(roads + h.rules.spaceMarginBytes, least, "left when every part was there")
                }
            }
        } finally {
            server.close()
        }
    }
}
