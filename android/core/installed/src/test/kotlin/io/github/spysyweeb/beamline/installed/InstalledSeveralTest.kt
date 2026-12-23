package io.github.spysyweeb.beamline.installed

import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.InstallStep
import io.github.spysyweeb.beamline.api.data.PackFolder
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.packs.InstallRecord
import io.github.spysyweeb.beamline.packs.InstallRules
import io.github.spysyweeb.beamline.routing.packs.RoutingPackManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Several download folders installed in one change (docs/architecture-downloads.md 6.6) on small
 * synthetic packs: one routing merge and one generation, all or nothing, and what a kill or a fault
 * of the storage at each step leaves on the phone and in the download folders.
 */
class InstalledSeveralTest {

    @TempDir
    lateinit var tmp: File

    private val scopes = LinkedHashMap<Any, CoroutineScope>()
    private val packs get() = File(tmp, "packs")
    private val routing get() = File(tmp, "routing")
    private val work get() = File(tmp, "work")

    /**
     * A new library on the test's folders. As in the app (one process, one library), the one made
     * before is ended first: two libraries on the same folders would take each other's staging
     * folders for leftovers of a crash.
     */
    private fun library(free: (File) -> Long = { Long.MAX_VALUE / 4 }): InstalledLibrary {
        killAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return InstalledLibrary(packs, routing, MiniStates.READERS, InstallRules(freeSpaceMarginMb = 1), scope, Dispatchers.IO, free)
            .also { scopes[it] = scope }
    }

    /** Ends every library as a killed process ends: its coroutines are cancelled and waited for. */
    private fun killAll() = runBlocking { scopes.values.forEach { it.coroutineContext.job.cancelAndJoin() } }

    /** Nothing may still work in the temporary folder when JUnit deletes it (Windows keeps open files). */
    @AfterEach
    fun stop() = killAll()

    /** A second case in one test: every library ended, the test's folders emptied. */
    private fun reset() {
        killAll()
        tmp.listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    /**
     * A library that dies at [point]. Its own first scan is over before [block] runs: one still
     * waiting for its turn would clean up what the simulated kill leaves behind.
     */
    private fun crashAt(point: String, block: (InstalledLibrary) -> Unit) {
        val lib = restart()
        lib.core.faultHook = { if (it == point) throw SimulatedCrash(it) }
        block(lib)
    }

    /** A new process: a new library on the same folders, then refresh. */
    private fun restart(): InstalledLibrary = library().also { runBlocking { it.refresh() } }

    private fun InstalledLibrary.result(): InstallStatus = runBlocking {
        withTimeout(60_000) { install.first { it !is InstallStatus.Running && it !is InstallStatus.Idle } }
    }

    /**
     * A phone with [states] installed from archives, all of the road build [MiniStates.BUILD]. The
     * library's own first scan is over: a late one would repair what a test then leaves half done.
     */
    private fun phone(vararg states: String): InstalledLibrary {
        val lib = restart()
        for (s in states) {
            assertTrue(lib.startInstall(MiniStates.pack(s, routingTmp = work).archiveSource(), true))
            val r = lib.result()
            assertTrue(r is InstallStatus.Done, r.toString())
            lib.dismissInstallResult()
        }
        return lib
    }

    /** A pack of [state] of the newer road build [B2]. */
    private fun new(state: String, version: Long = V2, packId: String = "us-$state", manifestVersion: Int = 3) =
        MiniStates.pack(state, version, 9, manifestVersion = manifestVersion, routingTmp = work, build = B2, packId = packId)

    /**
     * A download folder of [p] as the downloader hands it over, labelled with the state's name; its
     * files get distinct old last-modified times, which a move keeps and a copy does not.
     */
    private fun download(p: MiniStates.Pack, dirName: String = p.id): PackFolder {
        val dir = File(tmp, "downloads/$dirName")
        p.folder(dir)
        var t = 1_700_000_000_000L
        for (f in dir.listFiles()!!.sortedBy { it.name }) {
            f.setLastModified(t)
            t += 86_400_000L
        }
        val name = Json.parseToJsonElement(p.manifest).jsonObject.getValue("name").jsonPrimitive.content
        return PackFolder(name, dir.absolutePath)
    }

    private fun InstalledLibrary.several(vararg folders: PackFolder, addresses: Boolean = true): Boolean =
        startInstallFromFolders(folders.map { FolderInstall(it, addresses) })

    /** Each file of a folder with its size and last-modified time; null when the folder is gone. */
    private fun files(dir: File): Map<String, Pair<Long, Long>>? =
        dir.listFiles()?.associate { it.name to (it.length() to it.lastModified()) }

    private fun files(f: PackFolder) = files(File(f.dir))

    private fun hidden() = packs.listFiles { f -> f.name.startsWith(".") }.orEmpty().map { it.name }.sorted()

    private fun stagings() = packs.listFiles { f -> f.name.startsWith(".staging-") }.orEmpty().associate { it.name to files(it) }

    private fun record(id: String) = InstallRecord.parse(File(packs, "$id/install-record.json").readText())

    /** The installed set as a driver sees it, with its generation. */
    private fun InstalledLibrary.view() = installed.value.let { s ->
        listOf(s.generation, s.packs.map { it.packId to it.packVersion }, s.routing?.graphBuild, s.routing?.states)
    }

    /**
     * Each of the installer's stops (its fault hook) while [block] runs, with the install status
     * there, read on the installer's own thread. The flow keeps only the newest status: a collector
     * may miss steps.
     */
    private fun InstalledLibrary.statuses(block: () -> Unit): List<Pair<String, InstallStatus>> {
        val seen = Collections.synchronizedList(mutableListOf<Pair<String, InstallStatus>>())
        core.faultHook = { seen += it to install.value }
        block()
        core.faultHook = {}
        return seen.toList()
    }

    /** The installer stops before each part it moves, so a single moved part shows too. */
    private fun List<Pair<String, InstallStatus>>.moved() = any { (stop, _) -> stop == "before-move" }

    private fun unreadableRoutingChange(): File {
        File(routing, "pending").mkdirs()
        return File(routing, "pending/COMMIT").apply { writeText("not json") }
    }

    private fun routingIssue(lib: InstalledLibrary) = lib.installed.value.issues.any {
        it.folder == "routing" && it.reason.startsWith("a change of the route planner's files could not be finished")
    }

    // ------------------------------------------------------------------ one change of several

    @Test
    fun `two states of a new road build replace the installed ones in one change`() {
        val lib = phone("pa", "oh")
        assertTrue(lib.installsSeveralFolders)
        val g = lib.installed.value.generation
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        val before = mapOf("us-pa" to files(pa)!!, "us-oh" to files(oh)!!)
        assertTrue(lib.several(pa, oh))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        val s = lib.installed.value
        assertEquals(g + 1, s.generation, "one generation for the whole change")
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion })
        assertTrue(s.packs.all { it.inRoutingSet })
        assertEquals(B2, s.routing!!.graphBuild)
        assertEquals(listOf("OH", "PA"), s.routing!!.states)
        for (f in listOf(pa, oh)) assertEquals(listOf("manifest.json"), File(f.dir).list()!!.toList(), "${f.label}: no part file is left")
        for ((id, files) in before) {
            for ((name, sizeAndTime) in files - "manifest.json" - "routing.tar") {
                val installed = File(packs, "$id/$name")
                assertEquals(sizeAndTime, installed.length() to installed.lastModified(), "$id/$name was moved, not copied")
            }
            assertEquals("download", record(id).source)
            assertTrue(record(id).routingMerged)
            assertFalse(File(packs, "$id/.moved-from").exists())
        }
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a state is added in the same change as the update of the installed one`() {
        val lib = phone("pa")
        val g = lib.installed.value.generation
        assertTrue(lib.several(download(new("oh")), download(new("pa"))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        val s = lib.installed.value
        assertEquals(g + 1, s.generation)
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion })
        assertEquals(listOf("OH", "PA"), s.routing!!.states)
        assertEquals(B2, s.routing!!.graphBuild)
    }

    @Test
    fun `three folders go in one call`() {
        val lib = phone("pa", "oh")
        val g = lib.installed.value.generation
        assertTrue(lib.several(download(new("wv")), download(new("oh")), download(new("pa"))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        assertEquals("West Virginia, Ohio, Pennsylvania", (r as InstallStatus.Done).name)
        val s = lib.installed.value
        assertEquals(g + 1, s.generation)
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2, "us-wv" to V2), s.packs.map { it.packId to it.packVersion })
        assertEquals(listOf("OH", "PA", "WV"), s.routing!!.states)
        assertEquals(B2, s.routing!!.graphBuild)
        assertTrue(751998 in s.routing!!.level2Tiles, "West Virginia's own tile is in the set")
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `each folder keeps its own house-number choice`() {
        val lib = phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        assertTrue(lib.startInstallFromFolders(listOf(FolderInstall(pa, true), FolderInstall(oh, false))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        assertEquals(listOf("addresses"), (r as InstallStatus.Done).skippedParts)
        val s = lib.installed.value
        val p = s.packs.first { it.packId == "us-pa" }
        val o = s.packs.first { it.packId == "us-oh" }
        assertNotNull(p.addressesFile)
        assertFalse(p.addressesSkipped)
        assertNull(o.addressesFile)
        assertTrue(o.addressesSkipped)
        assertEquals(listOf("manifest.json"), File(pa.dir).list()!!.toList())
        assertEquals(setOf("manifest.json", "addresses.sqlite"), File(oh.dir).list()!!.toSet(), "Ohio's house numbers stay in its folder")
        assertEquals(emptyList<String>(), record("us-pa").skippedParts)
        assertEquals(listOf("addresses"), record("us-oh").skippedParts)
    }

    @Test
    fun `a damaged part in the second folder moves every file of both folders back`() {
        val lib = phone("pa", "oh")
        val before = lib.view()
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        File(oh.dir, "search.sqlite").writeBytes(MiniStates.sqlite(8192, 77))
        val folders = listOf(files(pa), files(oh))
        assertTrue(lib.several(pa, oh))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals("search.sqlite is damaged: its SHA-256 does not match the manifest", (r as InstallStatus.Failed).message)
        assertEquals(folders, listOf(files(pa), files(oh)), "every moved file of both folders is back")
        assertEquals(before, lib.view(), "installed set, generation and routing set unchanged")
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a refused merge gives every part back, also those of a pack whose routing tiles are installed already`() {
        val lib = phone("pa")
        val before = lib.view()
        val installedRecord = File(packs, "us-pa/install-record.json").readText()
        // Pennsylvania downloaded again (the routing tiles of the set) beside Ohio of the newer build
        val oh = download(new("oh"))
        val pa = download(MiniStates.pack("pa", routingTmp = work), "pa-again")
        val folders = listOf(files(oh), files(pa))
        assertTrue(lib.several(oh, pa))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        val words = (r as InstallStatus.Failed).message
        assertTrue(words.startsWith("Ohio and Pennsylvania were built from another version of the road data than "), words)
        assertEquals(folders, listOf(files(oh), files(pa)), "every moved file of both folders is back")
        assertEquals(before, lib.view(), "installed set, generation and routing set unchanged")
        assertEquals(installedRecord, File(packs, "us-pa/install-record.json").readText(), "the installed Pennsylvania is untouched")
        assertEquals(emptyList<String>(), hidden())
    }

    /**
     * At "staged": the staged routing.tar of [id] is replaced by bytes of the same length that are
     * no tar (its time kept), so the merge stops on an exception that is no refusal, before its commit.
     */
    private fun noTarAtStaged(lib: InstalledLibrary, id: String) {
        lib.core.faultHook = { point ->
            if (point == "staged") {
                val tar = File(packs.listFiles { f -> f.name.startsWith(".staging-$id-") }!!.single(), "routing.tar")
                val time = tar.lastModified()
                tar.writeBytes(ByteArray(tar.length().toInt()) { 'x'.code.toByte() })
                tar.setLastModified(time)
            }
        }
    }

    @Test
    fun `a fault inside the merge before its commit gives every part back, also those of a pack whose routing tiles are installed already`() {
        val lib = phone("pa")
        val before = lib.view()
        val installedRecord = File(packs, "us-pa/install-record.json").readText()
        // Pennsylvania downloaded again (the routing tiles of the set) and Ohio, both of the installed build
        val oh = download(MiniStates.pack("oh", routingTmp = work))
        val pa = download(MiniStates.pack("pa", routingTmp = work), "pa-again")
        val folders = listOf(files(oh), files(pa))
        noTarAtStaged(lib, "us-pa")
        assertTrue(lib.several(oh, pa))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals("The install stopped because of an unexpected problem (NumberFormatException).", (r as InstallStatus.Failed).message)
        assertEquals(folders, listOf(files(oh), files(pa)), "every moved file of both folders is back")
        assertEquals(before, lib.view(), "installed set, generation and routing set unchanged")
        assertEquals(installedRecord, File(packs, "us-pa/install-record.json").readText(), "the installed Pennsylvania is untouched")
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `one folder whose routing tiles are installed already gets its parts back after a fault inside the merge`() {
        val lib = phone("pa")
        val before = lib.view()
        val installedRecord = File(packs, "us-pa/install-record.json").readText()
        val pa = download(MiniStates.pack("pa", routingTmp = work), "pa-again")
        val folder = files(pa)
        noTarAtStaged(lib, "us-pa")
        assertTrue(lib.startInstallFromFolder(pa, true))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals("The install stopped because of an unexpected problem (NumberFormatException).", (r as InstallStatus.Failed).message)
        assertEquals(folder, files(pa), "every moved file is back")
        assertEquals(before, lib.view(), "installed set, generation and routing set unchanged")
        assertEquals(installedRecord, File(packs, "us-pa/install-record.json").readText())
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `the space check counts every routing part and the margin once`() {
        phone("pa", "oh")
        val paPack = new("pa")
        val ohPack = new("oh")
        val pa = download(paPack)
        val oh = download(ohPack)
        val folders = listOf(files(pa), files(oh))
        fun routingPart(p: MiniStates.Pack) = p.files.getValue("routing.tar").size.toLong()
        fun mb(b: Long) = (b + 999_999) / 1_000_000
        val margin = RoutingPackManager.STAGING_RESERVE + 1_000_000L
        // both states get new roads: none of the old ones are in the new set
        val need = routingPart(ohPack) + routingPart(paPack) + margin

        val tight = library(free = { need - 1 })
        val seen = tight.statuses {
            assertTrue(tight.several(oh, pa))
            val r = tight.result()
            assertTrue(r is InstallStatus.Failed, r.toString())
            assertEquals("Ohio and Pennsylvania need ${mb(need)} MB of free space, the phone has ${mb(need - 1)} MB", (r as InstallStatus.Failed).message)
        }
        assertFalse(seen.moved(), "nothing was moved")
        assertEquals(folders, listOf(files(pa), files(oh)))
        assertEquals(emptyList<String>(), hidden())

        // one folder through the same front end keeps its sentence
        val needOne = MiniStates.pack("oh", routingTmp = work).files.getValue("routing.tar").size + routingPart(paPack) + margin // Ohio's roads stay
        val tightOne = library(free = { needOne - 1 })
        assertTrue(tightOne.startInstallFromFolder(pa, true))
        val one = tightOne.result()
        assertTrue(one is InstallStatus.Failed, one.toString())
        assertEquals("Pennsylvania needs ${mb(needOne)} MB of free space, the phone has ${mb(needOne - 1)} MB", (one as InstallStatus.Failed).message)

        val enough = library(free = { need })
        assertTrue(enough.several(oh, pa))
        val r = enough.result()
        assertTrue(r is InstallStatus.Done, r.toString())
    }

    // ------------------------------------------------------------------ a kill

    @Test
    fun `a kill before the routing commit gives every part back to both download folders`() {
        phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        val folders = listOf(files(pa), files(oh))
        crashAt("staged") { lib ->
            assertTrue(lib.several(pa, oh))
            assertTrue(lib.result() is InstallStatus.Failed)
        }
        assertEquals(2, stagings().size, "the kill left both stagings")
        val lib = restart()
        assertEquals(emptyList<String>(), hidden())
        assertEquals(listOf("us-oh" to V1, "us-pa" to V1), lib.installed.value.packs.map { it.packId to it.packVersion })
        assertEquals(MiniStates.BUILD, lib.installed.value.routing!!.graphBuild)
        assertEquals(folders, listOf(files(pa), files(oh)), "every part file is back in its download folder")
        // nothing has to be downloaded again: the same call ends Done
        assertTrue(lib.several(pa, oh))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), lib.installed.value.packs.map { it.packId to it.packVersion })
    }

    @Test
    fun `a kill after the routing commit finishes both states before the first view`() {
        phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        crashAt("routing-committed") { lib ->
            assertTrue(lib.several(pa, oh))
            assertTrue(lib.result() is InstallStatus.Failed)
        }
        val lib = library()
        val first = runBlocking { withTimeout(30_000) { lib.installed.first { it.scanned } } }
        assertEquals(1L, first.generation, "the first view the new process publishes")
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), first.packs.map { it.packId to it.packVersion })
        assertTrue(first.packs.all { it.inRoutingSet })
        assertEquals(B2, first.routing!!.graphBuild)
        assertEquals(listOf("OH", "PA"), first.routing!!.states)
        assertEquals(emptyList<PackIssue>(), first.issues)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a kill between the renames or before a rename finishes every state`() {
        for (point in listOf("between-renames", "before-rename")) {
            reset()
            phone("pa", "oh")
            val pa = download(new("pa"))
            val oh = download(new("oh"))
            crashAt(point) { lib ->
                assertTrue(lib.several(pa, oh))
                assertTrue(lib.result() is InstallStatus.Failed)
            }
            assertTrue(stagings().isNotEmpty(), point)
            val lib = restart()
            val s = lib.installed.value
            assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion }, point)
            assertTrue(s.packs.all { it.inRoutingSet }, point)
            assertEquals(B2, s.routing!!.graphBuild, point)
            assertTrue(record("us-oh").routingMerged && record("us-pa").routingMerged, point)
            assertEquals(emptyList<String>(), hidden(), point)
        }
    }

    /** As [crashAt], at the [n]th "before-move" (the first comes after the way back is written, before any part moves). */
    private fun killedAtMove(n: Int, block: (InstalledLibrary) -> Unit) {
        val lib = restart()
        var seen = 0
        lib.core.faultHook = { if (it == "before-move" && ++seen == n) throw SimulatedCrash(it) }
        block(lib)
    }

    @Test
    fun `a kill after the way back is written or between two moves gives every part back`() {
        val paParts = download(new("pa")).let { File(it.dir).list()!!.size - 1 }
        // before Pennsylvania's first move, after its first, before Ohio's first (Pennsylvania all moved)
        for (n in listOf(1, 2, paParts + 1)) {
            reset()
            phone("pa", "oh")
            val pa = download(new("pa"))
            val oh = download(new("oh"))
            val folders = listOf(files(pa), files(oh))
            killedAtMove(n) { lib ->
                assertTrue(lib.several(pa, oh))
                assertTrue(lib.result() is InstallStatus.Failed, "kill before move $n")
            }
            assertTrue(stagings().isNotEmpty(), "kill before move $n")
            val lib = restart()
            assertEquals(emptyList<String>(), hidden(), "kill before move $n")
            assertEquals(folders, listOf(files(pa), files(oh)), "kill before move $n: every part is back")
            assertEquals(listOf("us-oh" to V1, "us-pa" to V1), lib.installed.value.packs.map { it.packId to it.packVersion })
        }
    }

    @Test
    fun `a part that is in its download folder again is not replaced by the undo`() {
        phone("pa")
        val pa = download(new("pa"))
        killedAtMove(3) { lib ->
            assertTrue(lib.startInstallFromFolder(pa, true))
            assertTrue(lib.result() is InstallStatus.Failed)
        }
        val staging = File(packs, stagings().keys.single())
        val moved = staging.list()!!.filter { it != "manifest.json" && it != ".moved-from" }.sorted()
        assertEquals(2, moved.size, moved.toString())
        val again = File(pa.dir, moved[0]).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val other = files(staging)!!.getValue(moved[1])
        restart()
        assertEquals(emptyList<String>(), hidden())
        assertEquals(listOf<Byte>(1, 2, 3), again.readBytes().toList(), "the file in the download folder is kept")
        assertEquals(other, files(pa)!!.getValue(moved[1]), "the other moved part is back")
    }

    // ------------------------------------------------------------------ a fault of the storage from the merge on

    @Test
    fun `a fault right after the routing commit still ends Done with both states new`() {
        val lib = phone("pa", "oh")
        val g = lib.installed.value.generation
        lib.core.faultHook = { if (it == "routing-committed") throw IOException("no space left") }
        assertTrue(lib.several(download(new("pa")), download(new("oh"))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        val s = lib.installed.value
        assertEquals(g + 1, s.generation)
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion })
        assertTrue(s.packs.all { it.inRoutingSet }, "never the routing set new beside the packs old")
        assertEquals(B2, s.routing!!.graphBuild)
        assertEquals(listOf("OH", "PA"), s.routing!!.states)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a rename that fails after the commit ends Done, keeps that staging as an issue and finishes it later`() {
        val lib = phone("pa", "oh")
        val g = lib.installed.value.generation
        lib.core.faultHook = { if (it == "between-renames" || it == "roll-forward") throw IOException("no space left") }
        assertTrue(lib.several(download(new("pa")), download(new("oh"))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        // the view right after the result, before any refresh
        val s = lib.installed.value
        assertEquals(g + 1, s.generation)
        assertEquals(B2, s.routing!!.graphBuild)
        val p = s.packs.first { it.packId == "us-pa" }
        assertEquals(V2, p.packVersion)
        assertTrue(p.inRoutingSet)
        val kept = hidden().single()
        assertTrue(kept.startsWith(".staging-us-oh"), kept)
        val issue = PackIssue(kept, "the install of Ohio could not be finished (the app's storage could not be written); Beamline tries again later")
        assertTrue(issue in s.issues, s.issues.toString())
        // with the fault gone the next refresh finishes it
        lib.core.faultHook = {}
        runBlocking { lib.refresh() }
        val t = lib.installed.value
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), t.packs.map { it.packId to it.packVersion })
        assertTrue(t.packs.all { it.inRoutingSet })
        assertEquals(emptyList<PackIssue>(), t.issues)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `one folder whose last steps both fail after the commit is Done and shown at once`() {
        val lib = phone("pa")
        val g = lib.installed.value.generation
        lib.core.faultHook = { if (it == "before-rename" || it == "roll-forward") throw IOException("no space left") }
        assertTrue(lib.startInstallFromFolder(download(new("pa")), true))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        // the view right after the result: no staging was finished, the commit happened
        val s = lib.installed.value
        assertEquals(g + 1, s.generation)
        assertEquals(B2, s.routing!!.graphBuild)
        val kept = hidden().single()
        assertTrue(kept.startsWith(".staging-us-pa"), kept)
        val issue = PackIssue(kept, "the install of Pennsylvania could not be finished (the app's storage could not be written); Beamline tries again later")
        assertTrue(issue in s.issues, s.issues.toString())
        lib.core.faultHook = {}
        runBlocking { lib.refresh() }
        val t = lib.installed.value
        assertEquals(listOf("us-pa" to V2), t.packs.map { it.packId to it.packVersion })
        assertTrue(t.packs.single().inRoutingSet)
        assertEquals(emptyList<PackIssue>(), t.issues)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a staging kept from an earlier change stays untouched beside a new install and is finished later`() {
        val lib = phone("pa", "oh")
        lib.core.faultHook = { if (it == "between-renames" || it == "roll-forward") throw IOException("no space left") }
        assertTrue(lib.several(download(new("pa")), download(new("oh"))))
        assertTrue(lib.result() is InstallStatus.Done)
        lib.dismissInstallResult()
        val kept = stagings()
        assertTrue(kept.keys.single().startsWith(".staging-us-oh"), kept.toString())
        // its roll forward still fails while West Virginia is installed
        assertTrue(lib.startInstallFromFolder(download(new("wv")), true))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
        assertEquals(kept, stagings(), "the kept staging and its files are untouched")
        assertEquals(listOf("OH", "PA", "WV"), lib.core.routing.installed().keys.map { it.uppercase() }.sorted())
        assertEquals(B2, lib.installed.value.routing!!.graphBuild)
        assertTrue(lib.installed.value.issues.any { it.folder == kept.keys.single() }, lib.installed.value.issues.toString())
        lib.core.faultHook = {}
        runBlocking { lib.refresh() }
        val t = lib.installed.value
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2, "us-wv" to V2), t.packs.map { it.packId to it.packVersion })
        assertTrue(t.packs.all { it.inRoutingSet })
        assertEquals(emptyList<PackIssue>(), t.issues)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `a kill while the stagings of a change are finished leaves the rest to the next start`() {
        for (n in 1..2) {
            reset()
            val lib = phone("pa", "oh")
            var rolled = 0
            lib.core.faultHook = {
                if (it == "before-rename") throw IOException("no space left")
                if (it == "roll-forward" && ++rolled == n) throw SimulatedCrash(it)
            }
            assertTrue(lib.several(download(new("pa")), download(new("oh"))))
            assertTrue(lib.result() is InstallStatus.Failed, "kill at roll forward $n")
            assertEquals(3 - n, stagings().size, "kill at roll forward $n")
            val s = restart().installed.value
            assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion }, "kill at roll forward $n")
            assertTrue(s.packs.all { it.inRoutingSet }, "kill at roll forward $n")
            assertEquals(B2, s.routing!!.graphBuild)
            assertEquals(emptyList<PackIssue>(), s.issues)
            assertEquals(emptyList<String>(), hidden())
        }
    }

    // ------------------------------------------------------------------ a routing change left pending

    @Test
    fun `a pending routing change at a start keeps every staging until it can be finished`() {
        phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        val folders = listOf(files(pa), files(oh))
        crashAt("staged") { lib ->
            assertTrue(lib.several(pa, oh))
            assertTrue(lib.result() is InstallStatus.Failed)
        }
        val staged = stagings()
        assertEquals(2, staged.size)
        val marker = unreadableRoutingChange()
        val lib = restart()
        assertEquals(staged, stagings(), "both stagings and their files are untouched")
        assertTrue(routingIssue(lib), lib.installed.value.issues.toString())
        assertTrue(marker.delete())
        val next = restart()
        assertEquals(emptyList<String>(), hidden())
        assertEquals(folders, listOf(files(pa), files(oh)), "the parts are back in their download folders")
        assertEquals(listOf("us-oh" to V1, "us-pa" to V1), next.installed.value.packs.map { it.packId to it.packVersion })
    }

    @Test
    fun `a commit the storage cannot apply leaves every staging, and the next start finishes them`() {
        val lib = phone("pa", "oh")
        val staged = AtomicReference<Map<String, Map<String, Pair<Long, Long>>?>>()
        lib.core.faultHook = {
            if (it == "routing-committed") {
                staged.set(stagings())
                unreadableRoutingChange()
                throw IOException("the storage refused the write")
            }
        }
        assertTrue(lib.several(download(new("pa")), download(new("oh"))))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals("Reading Pennsylvania and Ohio or writing into the app's storage failed. Try again.", (r as InstallStatus.Failed).message)
        assertEquals(2, staged.get().size)
        assertEquals(staged.get(), stagings(), "both stagings and their files are untouched")
        assertTrue(routingIssue(lib), lib.installed.value.issues.toString())
        assertTrue(File(routing, "pending/COMMIT").delete())
        val next = restart()
        val s = next.installed.value
        assertEquals(listOf("us-oh" to V2, "us-pa" to V2), s.packs.map { it.packId to it.packVersion })
        assertTrue(s.packs.all { it.inRoutingSet })
        assertEquals(B2, s.routing!!.graphBuild)
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `no install starts on a pending routing change`() {
        val lib = phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        val folders = listOf(files(pa), files(oh))
        val marker = unreadableRoutingChange()
        val seen = lib.statuses {
            assertTrue(lib.several(oh, pa))
            val r = lib.result()
            assertTrue(r is InstallStatus.Failed, r.toString())
            assertEquals("Reading Ohio and Pennsylvania or writing into the app's storage failed. Try again.", (r as InstallStatus.Failed).message)
            lib.dismissInstallResult()
            assertTrue(lib.startInstallFromFolder(oh, true))
            val one = lib.result()
            assertTrue(one is InstallStatus.Failed, one.toString())
            assertEquals("Reading Ohio or writing into the app's storage failed. Try again.", (one as InstallStatus.Failed).message)
            lib.dismissInstallResult()
        }
        assertFalse(seen.moved(), "nothing was moved")
        assertEquals(folders, listOf(files(pa), files(oh)))
        assertEquals(emptyList<String>(), hidden(), "no staging folder was made")
        assertTrue(routingIssue(lib), lib.installed.value.issues.toString())
        assertTrue(marker.delete())
        assertTrue(lib.several(oh, pa))
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
    }

    @Test
    fun `an archive install on a pending routing change is refused and leaves nothing behind`() {
        val lib = phone("pa")
        val installed = lib.installed.value.packs.map { it.packId to it.packVersion }
        unreadableRoutingChange()
        assertTrue(lib.startInstall(MiniStates.pack("oh", routingTmp = work).archiveSource(), true))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals("Reading us-oh.tar or writing into the app's storage failed. Try again.", (r as InstallStatus.Failed).message)
        assertEquals(installed, lib.installed.value.packs.map { it.packId to it.packVersion })
        assertEquals(emptyList<String>(), hidden(), "no staging folder is left")
        assertTrue(routingIssue(lib), lib.installed.value.issues.toString())
    }

    // ------------------------------------------------------------------ undo without a way back

    @Test
    fun `a staging without a way back is deleted and nothing else changes`() {
        for (way in listOf("folder deleted", "another manifest")) {
            reset()
            phone("pa", "oh")
            val pa = download(new("pa"))
            val oh = download(new("oh"))
            val paFiles = files(pa)
            crashAt("staged") { lib ->
                assertTrue(lib.several(pa, oh))
                assertTrue(lib.result() is InstallStatus.Failed)
            }
            if (way == "folder deleted") {
                assertTrue(File(oh.dir).deleteRecursively())
            } else {
                File(oh.dir, "manifest.json").writeText(new("oh", version = 202612080400).manifest)
            }
            val ohFiles = files(oh)
            val lib = restart()
            assertEquals(emptyList<String>(), hidden(), way)
            assertEquals(ohFiles, files(oh), way)
            assertEquals(paFiles, files(pa), "$way: the other folder gets its parts back")
            assertEquals(listOf("us-oh" to V1, "us-pa" to V1), lib.installed.value.packs.map { it.packId to it.packVersion }, way)
        }
        // a staging without the marker, as 0.1.44 leaves one: deleted as before
        reset()
        phone("pa")
        val pa = download(new("pa"))
        crashAt("staged") { lib ->
            assertTrue(lib.startInstallFromFolder(pa, true))
            assertTrue(lib.result() is InstallStatus.Failed)
        }
        val staging = stagings().keys.single()
        assertTrue(File(packs, "$staging/.moved-from").delete())
        restart()
        assertEquals(emptyList<String>(), hidden())
        assertEquals(listOf("manifest.json"), File(pa.dir).list()!!.toList())
    }

    // ------------------------------------------------------------------ refusals

    @Test
    fun `false while changes are held, while an install runs, and for no folder`() {
        val lib = phone("pa", "oh")
        val pa = download(new("pa"))
        val oh = download(new("oh"))
        assertFalse(lib.startInstallFromFolders(emptyList()), "no folder")
        assertEquals(InstallStatus.Idle, lib.install.value)
        val hold = lib.holdChanges("Not while guiding")!!
        assertFalse(lib.several(pa, oh), "while held")
        hold.close()
        val staged = CountDownLatch(1)
        val go = CountDownLatch(1)
        lib.core.faultHook = {
            if (it == "staged") {
                staged.countDown()
                go.await(30, TimeUnit.SECONDS)
            }
        }
        assertTrue(lib.several(pa, oh))
        assertTrue(staged.await(30, TimeUnit.SECONDS))
        assertFalse(lib.several(pa, oh), "while an install runs")
        assertNull(lib.holdChanges("Not while guiding"))
        go.countDown()
        val r = lib.result()
        assertTrue(r is InstallStatus.Done, r.toString())
    }

    @Test
    fun `refused before any move - a state twice, a state installed under another id, a newer manifest`() {
        fun refused(lib: InstalledLibrary, why: String, vararg folders: PackFolder) {
            val before = folders.map { files(it) }
            val seen = lib.statuses {
                assertTrue(lib.several(*folders))
                val r = lib.result()
                assertTrue(r is InstallStatus.Failed, r.toString())
                assertEquals(why, (r as InstallStatus.Failed).message)
                lib.dismissInstallResult()
            }
            assertFalse(seen.moved(), "$why: nothing was moved")
            assertEquals(before, folders.map { files(it) }, why)
            assertEquals(emptyList<String>(), hidden(), "$why: no staging")
        }
        val pa = download(new("pa"))
        val west = download(new("pa", packId = "us-pa-west"))
        val oh = download(new("oh"))
        val newer = download(new("oh", manifestVersion = 4), "us-oh-newer")
        refused(library(), "Pennsylvania is in this install twice.", pa, west)
        val lib = phone("pa")
        refused(lib, "Pennsylvania is installed already (as us-pa). Remove it first.", west, oh)
        refused(lib, "Ohio: manifest_version 4 is newer than this app reads (3): update the app", pa, newer)
    }

    @Test
    fun `a cancel during the moves gives every file back`() {
        val lib = phone("pa", "oh")
        val before = lib.view()
        val paPack = new("pa")
        val pa = download(paPack)
        val oh = download(new("oh"))
        // Ohio's map part is large, so its move and hash last long enough to cancel in
        val map = File(oh.dir, "map.pmtiles")
        val size = 512L shl 20
        RandomAccessFile(map, "rw").use {
            it.setLength(0)
            it.write(MiniStates.pmtiles())
            it.setLength(size)
        }
        val md = MessageDigest.getInstance("SHA-256")
        map.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val manifest = File(oh.dir, "manifest.json")
        val m = Json.parseToJsonElement(manifest.readText()).jsonObject
        val parts = m.getValue("parts").jsonObject
        val part = JsonObject(parts.getValue("map").jsonObject + mapOf(
            "bytes" to JsonPrimitive(size),
            "sha256" to JsonPrimitive(md.digest().joinToString("") { "%02x".format(it) }),
        ))
        manifest.writeText(JsonObject(m + ("parts" to JsonObject(parts + ("map" to part)))).toString())
        val folders = listOf(files(pa), files(oh))
        val paBytes = paPack.files.values.sumOf { it.size.toLong() }

        assertTrue(lib.several(pa, oh))
        runBlocking { withTimeout(60_000) { lib.install.first { it is InstallStatus.Running && it.doneBytes > paBytes } } }
        lib.cancelInstall()
        val r = lib.result()
        assertTrue(r is InstallStatus.Cancelled, r.toString())
        assertEquals(folders, listOf(files(pa), files(oh)), "every moved file is back")
        assertEquals(emptyList<String>(), hidden())
        assertEquals(before, lib.view())
    }

    @Test
    fun `an installed state of the old build left out of the change is refused in words for several`() {
        val lib = phone("pa", "oh", "wv")
        val before = lib.view()
        val oh = download(new("oh"))
        val pa = download(new("pa"))
        val folders = listOf(files(oh), files(pa))
        assertTrue(lib.several(oh, pa))
        val r = lib.result()
        assertTrue(r is InstallStatus.Failed, r.toString())
        assertEquals(
            "Ohio and Pennsylvania were built from another version of the road data than West Virginia on this phone, and the two cannot be mixed. " +
                "Remove West Virginia first, then install Ohio and Pennsylvania and add West Virginia again.",
            (r as InstallStatus.Failed).message,
        )
        assertEquals(folders, listOf(files(oh), files(pa)), "every moved file is back")
        assertEquals(before, lib.view())
        assertEquals(emptyList<String>(), hidden())
    }

    @Test
    fun `progress names every folder and counts all their bytes, Done names every pack`() {
        val lib = phone("pa", "oh")
        val paPack = new("pa")
        val ohPack = new("oh")
        val total = listOf(paPack, ohPack).sumOf { p -> (p.files - "addresses.sqlite").values.sumOf { it.size.toLong() } }
        var result: InstallStatus? = null
        val seen = lib.statuses {
            assertTrue(lib.several(download(paPack), download(ohPack), addresses = false))
            result = lib.result()
        }
        assertEquals(InstallStatus.Done("Pennsylvania, Ohio", "2026-11-14", listOf("addresses")), result)
        val running = seen.map { it.second }.filterIsInstance<InstallStatus.Running>()
        assertEquals(setOf("Pennsylvania, Ohio"), running.map { it.label }.toSet())
        val counted = running.filter { it.step != InstallStep.CHECKING }
        assertTrue(counted.any { it.step == InstallStep.COPYING }, running.toString())
        assertEquals(setOf(total), counted.map { it.totalBytes }.toSet(), "the byte counts cover both folders")
        assertEquals(total, counted.maxOf { it.doneBytes })
    }

    private companion object {
        /** The newer road build of the tests; [MiniStates.BUILD] is the installed one. */
        const val B2 = "261201-pa-oh-v3.9.1-c00001"
        const val V1 = 202611160400L
        const val V2 = 202612010400L
    }
}
