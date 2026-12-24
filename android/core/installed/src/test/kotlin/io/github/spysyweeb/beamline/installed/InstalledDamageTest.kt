package io.github.spysyweeb.beamline.installed

import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.PackArchive
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.packs.InstallRules
import io.github.spysyweeb.beamline.routing.packs.RoutingPackManager
import io.github.spysyweeb.beamline.routing.packs.TileTar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile

/**
 * What a damaged file of an installed state costs, on small synthetic packs: the search and the
 * address file only the search, never the roads; roads stay as long as the state's folder holds
 * their road list; they make room when states of another road build come and no screen lists the
 * state any more.
 */
class InstalledDamageTest {

    @TempDir
    lateinit var tmp: File

    private val scopes = mutableListOf<CoroutineScope>()
    private val packs get() = File(tmp, "packs")
    private val routing get() = File(tmp, "routing")
    private val work get() = File(tmp, "work")

    /** A new library on the test's folders, as a new process: the one made before is ended first. */
    private fun library(free: (File) -> Long = { Long.MAX_VALUE / 4 }): InstalledLibrary {
        stop()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return InstalledLibrary(packs, routing, MiniStates.READERS, InstallRules(freeSpaceMarginMb = 1), scope, Dispatchers.IO, free)
            .also { runBlocking { it.refresh() } }
    }

    @AfterEach
    fun stop() = runBlocking { scopes.forEach { it.coroutineContext.job.cancelAndJoin() } }

    private fun InstalledLibrary.result(): InstallStatus {
        val r = runBlocking { withTimeout(60_000) { install.first { it !is InstallStatus.Running && it !is InstallStatus.Idle } } }
        dismissInstallResult()
        return r
    }

    private fun InstalledLibrary.add(archive: PackArchive): InstallStatus {
        assertTrue(startInstall(archive, true))
        return result()
    }

    private fun ok(r: InstallStatus) = assertTrue(r is InstallStatus.Done, r.toString())

    /** A phone with [states] installed, all of the road build [MiniStates.BUILD]. */
    private fun phone(vararg states: String, free: (File) -> Long = { Long.MAX_VALUE / 4 }): InstalledLibrary {
        val lib = library(free)
        for (s in states) ok(lib.add(MiniStates.pack(s, routingTmp = work).archiveSource()))
        return lib
    }

    /** A pack of [state] of the newer road build [B2]. */
    private fun new(state: String) = MiniStates.pack(state, V2, 9, routingTmp = work, build = B2)

    /** Installs the newer packs of [states] from download folders in one change. */
    private fun InstalledLibrary.several(vararg states: String): InstallStatus {
        assertTrue(startInstallFromFolders(states.map { FolderInstall(new(it).folder(File(tmp, "downloads/$it")), true) }))
        return result()
    }

    private fun InstalledLibrary.pack(id: String): PackInfo = installed.value.packs.single { it.packId == id }

    private fun InstalledLibrary.packIds() = installed.value.packs.map { it.packId }

    private fun routingStates() = File(routing, "packs").list().orEmpty().map { it.removeSuffix(".json") }.sorted()

    private fun tileSetFile() = File(routing, "routing.tar").let { it.length() to it.lastModified() }

    /**
     * All that the route engine gets for [state]: the set covers a point only that state's roads
     * reach, and the tile file its configuration opens holds every tile of [pack], byte for byte.
     */
    private fun assertRoutable(set: RoutingSet?, state: String, pack: MiniStates.Pack = MiniStates.pack(state, routingTmp = work)) {
        assertTrue(set!!.covers(OWN_POINT.getValue(state)), "the roads of $state are gone from the set")
        val config = Json.parseToJsonElement(File(set.engineConfigFile).readText()).jsonObject
        val tar = File(config.getValue("mjolnir").jsonObject.getValue("tile_extract").jsonPrimitive.content)
        fun tiles(f: File) = RandomAccessFile(f, "r").use { r ->
            TileTar.members(f).filter { it.name.endsWith(".gph") }.associate { m ->
                m.name to RoutingPackManager.sha256(ByteArray(m.size.toInt()).also { r.seek(m.offset); r.readFully(it) })
            }
        }
        val want = tiles(File(work, "$state.tar").apply { writeBytes(pack.files.getValue("routing.tar")) })
        assertEquals(want, tiles(tar).filterKeys { it in want })
    }

    // ------------------------------------------------------------------ the search and the address file

    @Test
    fun `a damaged search file switches off the search of that state and nothing else`() {
        val damages = mapOf<String, (File) -> Unit>(
            "missing" to { assertTrue(it.delete()) },
            "not a SQLite file" to { it.writeBytes(ByteArray(8192) { 1 }) },
            "file has 100 bytes, the manifest says 8192 (copy not finished?)" to { f -> f.writeBytes(f.readBytes().copyOf(100)) },
        )
        for ((why, damage) in damages) {
            stop()
            tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val lib = phone("pa", "oh")
            val whole = lib.pack("us-oh")
            val tiles = tileSetFile()
            damage(File(packs, "us-oh/search.sqlite"))
            runBlocking { lib.refresh() }
            for (l in listOf(lib, library())) { // the running app, and its next start
                val oh = l.pack("us-oh")
                assertNull(oh.searchFile, why)
                assertEquals("search part search.sqlite: $why", oh.searchProblem)
                assertEquals(whole.copy(searchFile = null, searchProblem = oh.searchProblem, bytesOnDisk = oh.bytesOnDisk), oh, "only the search is off")
                assertNotNull(l.pack("us-pa").searchFile)
                assertEquals(listOf("OH", "PA"), l.installed.value.routing!!.states)
                assertRoutable(l.installed.value.routing, "oh")
                assertEquals(tiles, tileSetFile(), "the road file is not written again")
                // these exact words: the map's notice, the States screen and the search know the damaged part by them
                assertEquals(listOf(PackIssue("us-oh", "search part search.sqlite: install the state again")), l.installed.value.issues)
            }
        }
    }

    @Test
    fun `a damaged address file switches off the house numbers of that state and nothing else`() {
        val lib = phone("pa", "oh")
        val whole = lib.pack("us-oh")
        assertTrue(File(packs, "us-oh/addresses.sqlite").delete())
        runBlocking { lib.refresh() }
        val oh = lib.pack("us-oh")
        assertNull(oh.addressesFile)
        assertFalse(oh.addressesSkipped, "the driver did not leave them out")
        assertNull(oh.searchProblem, "the search without house numbers goes on")
        assertEquals(whole.copy(addressesFile = null, bytesOnDisk = oh.bytesOnDisk), oh)
        assertRoutable(lib.installed.value.routing, "oh")
        assertEquals(listOf(PackIssue("us-oh", "addresses part addresses.sqlite: install the state again")), lib.installed.value.issues)
        // by the issue's folder the States screen knows that an update must bring the house numbers back
        assertEquals("us-oh", File(oh.folder).name)
    }

    @Test
    fun `a state with a damaged search file can be removed, and downloaded again`() {
        val lib = phone("pa", "oh")
        assertTrue(File(packs, "us-oh/search.sqlite").delete())
        runBlocking { lib.refresh() }
        assertNull(runBlocking { lib.remove("us-oh") })
        assertEquals(listOf("us-pa"), lib.packIds())
        assertEquals(listOf("pa"), routingStates(), "a removed state's roads leave with it")
        assertFalse(lib.installed.value.routing!!.covers(OWN_POINT.getValue("oh")))
        assertEquals(emptyList<PackIssue>(), lib.installed.value.issues)
        ok(lib.add(MiniStates.pack("oh", routingTmp = work).archiveSource()))
        assertNotNull(lib.pack("us-oh").searchFile)
        assertRoutable(lib.installed.value.routing, "oh")
        assertEquals(emptyList<PackIssue>(), lib.installed.value.issues)
    }

    @Test
    fun `installing a state again repairs its damaged search file`() {
        val lib = phone("pa", "oh")
        assertTrue(File(packs, "us-oh/search.sqlite").delete())
        runBlocking { lib.refresh() }
        ok(lib.add(MiniStates.pack("oh", routingTmp = work).archiveSource()))
        assertNotNull(lib.pack("us-oh").searchFile)
        assertNull(lib.pack("us-oh").searchProblem)
        assertRoutable(lib.installed.value.routing, "oh")
        assertEquals(emptyList<PackIssue>(), lib.installed.value.issues)
    }

    @Test
    fun `a pack whose search or address file is no database is never installed`() {
        val lib = phone("oh")
        val g = lib.installed.value.generation
        for ((part, file) in listOf("search" to "search.sqlite", "addresses" to "addresses.sqlite")) {
            val pa = MiniStates.pack("pa", routingTmp = work, replaced = mapOf(file to ByteArray(4096) { 1 }))
            assertEquals(InstallStatus.Failed("us-pa.tar", "Pennsylvania: $part part $file: not a SQLite file"), lib.add(pa.archiveSource()))
            assertEquals(g, lib.installed.value.generation)
            assertEquals(listOf("us-oh"), packs.list()!!.toList())
        }
    }

    // ------------------------------------------------------------------ the roads of any damaged state

    /** Damage that makes a whole pack folder unusable: the app lists such a state among its issues only. */
    private val refusals = mapOf<String, (File) -> Unit>(
        "a damaged map" to { dir -> File(dir, "map.pmtiles").writeBytes(ByteArray(129) { 1 }) },
        "a damaged install record" to { dir -> File(dir, "install-record.json").writeText("{\"installed_utc\"") },
        "a manifest that cannot be read" to { dir -> File(dir, "manifest.json").writeText("{\"manifest_version\": 3,") },
        "a manifest of another version" to { dir ->
            File(dir, "manifest.json").run { writeText(readText().replace("\"manifest_version\":3", "\"manifest_version\":4")) }
        },
    )

    @Test
    fun `a state the app cannot list keeps its roads`() {
        for ((what, damage) in refusals) {
            stop()
            tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val lib = phone("pa", "oh")
            val tiles = tileSetFile()
            damage(File(packs, "us-oh"))
            runBlocking { lib.refresh() }
            val after = library() // and its next start
            for (l in listOf(lib, after)) {
                assertEquals(listOf("us-pa"), l.packIds(), what)
                assertRoutable(l.installed.value.routing, "oh")
                assertEquals(tiles, tileSetFile(), what)
                assertEquals(listOf("us-oh"), l.installed.value.issues.map { it.folder }, what)
            }
            // a state of the same road build is added beside it, and the state itself is downloaded again
            ok(after.add(MiniStates.pack("wv", routingTmp = work).archiveSource()))
            assertRoutable(after.installed.value.routing, "oh")
            ok(after.add(MiniStates.pack("oh", routingTmp = work).archiveSource()))
            assertEquals(listOf("us-oh", "us-pa", "us-wv"), after.packIds(), what)
            assertEquals(listOf("OH", "PA", "WV"), after.installed.value.routing!!.states, what)
            assertEquals(emptyList<PackIssue>(), after.installed.value.issues, what)
        }
    }

    /** The States screen offers Remove for such a state by its id; the damaged folder and its roads go together. */
    @Test
    fun `a state the app cannot list can be removed, and downloaded again`() {
        for ((what, damage) in refusals) {
            stop()
            tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val lib = phone("pa", "oh")
            damage(File(packs, "us-oh"))
            runBlocking { lib.refresh() }
            assertNull(runBlocking { lib.remove("us-oh") }, what)
            assertEquals(listOf("us-pa"), packs.list()!!.toList(), what)
            assertEquals(listOf("pa"), routingStates(), "$what: its roads leave with it")
            assertRoutable(lib.installed.value.routing, "pa")
            assertFalse(lib.installed.value.routing!!.covers(OWN_POINT.getValue("oh")), what)
            assertEquals(emptyList<PackIssue>(), lib.installed.value.issues, what)
            ok(lib.add(MiniStates.pack("oh", routingTmp = work).archiveSource()))
            assertEquals(listOf("us-oh", "us-pa"), lib.packIds(), what)
            assertRoutable(lib.installed.value.routing, "oh")
        }
    }

    /** The manifest names the road list's file; every pack today calls it routing.json, but any plain name is a valid one. */
    @Test
    fun `a road list under another file name keeps the roads`() {
        val lib = phone("pa")
        val oh = MiniStates.pack("oh", routingTmp = work)
        val renamed = MiniStates.Pack(oh.id, oh.files.mapKeys { (f, _) -> if (f == "routing.json") "roads.idx" else f }, oh.manifest.replace("\"routing.json\"", "\"roads.idx\""))
        ok(lib.add(renamed.archiveSource()))
        assertTrue(File(packs, "us-oh/roads.idx").isFile)
        runBlocking { lib.refresh() }
        for (l in listOf(lib, library())) { // the running app, and its next start
            assertEquals(emptyList<PackIssue>(), l.installed.value.issues)
            assertTrue(l.pack("us-oh").inRoutingSet)
            assertEquals(listOf("OH", "PA"), l.installed.value.routing!!.states)
            assertRoutable(l.installed.value.routing, "oh")
        }
        // the same when the state is no longer listed
        val after = library()
        refusals.getValue("a manifest that cannot be read")(File(packs, "us-oh"))
        runBlocking { after.refresh() }
        assertEquals(listOf("us-pa"), after.packIds())
        assertRoutable(after.installed.value.routing, "oh")
    }

    @Test
    fun `roads without their road list leave the set`() {
        val lists = mapOf<String, (File) -> Unit>(
            "none" to { assertTrue(it.delete()) },
            "another one" to { f -> f.writeText(f.readText().replace(MiniStates.BUILD, B2)) },
        )
        for ((what, change) in lists) {
            stop()
            tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val lib = phone("pa", "oh")
            change(File(packs, "us-oh/routing.json"))
            runBlocking { lib.refresh() }
            assertEquals(listOf("pa"), routingStates(), what)
            assertFalse(lib.installed.value.routing!!.covers(OWN_POINT.getValue("oh")), what)
            assertTrue(lib.installed.value.issues.any { it.folder == "us-oh" }, what)
        }
    }

    @Test
    fun `several leftover states leave the road file in one rewrite`() {
        var rewrites = 0 // each one asks once for the room of the new road file
        val lib = phone("pa", "oh", "wv", free = { if (it == routing) rewrites++; Long.MAX_VALUE / 4 })
        rewrites = 0
        for (id in listOf("us-oh", "us-wv")) assertTrue(File(packs, id).deleteRecursively())
        runBlocking { lib.refresh() }
        assertEquals(listOf("pa"), routingStates())
        assertRoutable(lib.installed.value.routing, "pa")
        for (s in listOf("oh", "wv")) assertFalse(lib.installed.value.routing!!.covers(OWN_POINT.getValue(s)))
        assertEquals(1, rewrites, "one rewrite for both states")
        assertEquals(emptyList<PackIssue>(), lib.installed.value.issues)
    }

    @Test
    fun `several leftover states wait together for free space`() {
        var full = false
        val lib = phone("pa", "oh", "wv", free = { if (full) 0L else Long.MAX_VALUE / 4 })
        full = true
        for (id in listOf("us-oh", "us-wv")) assertTrue(File(packs, id).deleteRecursively())
        runBlocking { lib.refresh() }
        assertEquals(listOf("oh", "pa", "wv"), routingStates())
        assertEquals(
            listOf("oh", "wv").map { PackIssue("routing/$it", "the roads of ${it.uppercase()} stay in the route planner until there is enough free space to remove them") },
            lib.installed.value.issues,
        )
        full = false
        runBlocking { lib.refresh() }
        assertEquals(listOf("pa"), routingStates())
        assertEquals(emptyList<PackIssue>(), lib.installed.value.issues)
    }

    // ------------------------------------------------------------------ states of another road build

    /**
     * The state stays in the list the States screen and the download's road-build rule read (a
     * pack with `inRoutingSet`), so a new state alone is stopped before its download as beside any
     * healthy state, and goes in together with the damaged state's own new pack.
     */
    @Test
    fun `after search damage in one state a state of a newer road build installs together with it`() {
        val lib = phone("oh")
        assertTrue(File(packs, "us-oh/search.sqlite").delete())
        runBlocking { lib.refresh() }
        assertTrue(lib.pack("us-oh").inRoutingSet, "the road-build rule of the downloads sees the state")
        val alone = lib.several("wv")
        assertEquals(
            "West Virginia was built from another version of the road data than Ohio on this phone, and the two cannot be mixed. " +
                "Remove Ohio first, then install West Virginia and add Ohio again.",
            (alone as InstallStatus.Failed).message,
        )
        assertRoutable(lib.installed.value.routing, "oh")
        ok(lib.several("wv", "oh"))
        val s = lib.installed.value
        assertEquals(listOf("us-oh" to V2, "us-wv" to V2), s.packs.map { it.packId to it.packVersion })
        assertEquals(B2, s.routing!!.graphBuild)
        assertNotNull(lib.pack("us-oh").searchFile, "its new pack brings its search back")
        assertRoutable(s.routing, "oh", new("oh"))
        assertRoutable(s.routing, "wv", new("wv"))
        assertEquals(emptyList<PackIssue>(), s.issues)
    }

    /** No screen lists the state, so nobody could be told to remove it first: its roads make room. */
    @Test
    fun `the roads of a state the app cannot list make room for a newer road build`() {
        for ((what, damage) in refusals) {
            stop()
            tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val lib = phone("oh", "pa")
            damage(File(packs, "us-oh"))
            runBlocking { lib.refresh() }
            val issue = lib.installed.value.issues.single()
            ok(lib.several("wv", "pa"))
            val s = lib.installed.value
            assertEquals(listOf("us-pa", "us-wv"), lib.packIds(), what)
            assertEquals(B2, s.routing!!.graphBuild, what)
            assertEquals(listOf("pa", "wv"), routingStates(), what)
            assertRoutable(s.routing, "wv", new("wv"))
            assertFalse(s.routing!!.covers(OWN_POINT.getValue("oh")), "$what: roads of two builds are never mixed")
            assertTrue(File(packs, "us-oh").isDirectory, "$what: the rest of its folder is untouched")
            // the loss is told, unless the record that says the roads were there is the damaged file
            val lost = if (what == "a damaged install record") emptyList()
            else listOf(PackIssue("us-oh", "its routing tiles are not in the routing set: install the state again"))
            assertEquals(listOf(issue) + lost, s.issues, what)
            ok(lib.several("oh"))
            assertRoutable(lib.installed.value.routing, "oh", new("oh"))
            assertEquals(emptyList<PackIssue>(), lib.installed.value.issues, what)
        }
    }

    @Test
    fun `a listed state never loses its roads to a newer road build`() {
        val lib = phone("pa", "oh", "wv")
        File(packs, "us-oh/map.pmtiles").writeBytes(ByteArray(129) { 1 }) // Ohio is no longer listed
        assertTrue(File(packs, "us-pa/search.sqlite").delete())            // Pennsylvania still is
        runBlocking { lib.refresh() }
        val before = lib.installed.value
        val r = lib.several("wv")
        assertTrue((r as InstallStatus.Failed).message.contains("Remove Pennsylvania first"), r.message)
        assertEquals(before, lib.installed.value)
        for (s in listOf("pa", "oh", "wv")) assertRoutable(lib.installed.value.routing, s)
    }

    private companion object {
        /** A newer road build than [MiniStates.BUILD], and its packs' version. */
        const val B2 = "261201-pa-oh-v3.9.1-c00001"
        const val V2 = 202612010400L

        /** A point on the level-2 tile that only this mini state holds (tiles of 0.25 degrees from 90 S, 180 W). */
        val OWN_POINT = mapOf("pa" to 752001, "oh" to 751999, "wv" to 751998)
            .mapValues { (_, tile) -> GeoPoint(tile / 1440 * 0.25 - 90 + 0.1, tile % 1440 * 0.25 - 180 + 0.1) }
    }
}
