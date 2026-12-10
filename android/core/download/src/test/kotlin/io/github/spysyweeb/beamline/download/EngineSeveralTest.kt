package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.ArchiveInfo
import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.InstallStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * One job of several packs (DownloadEngine.startAll): the packs download one after another, the road
 * builds are compared before any part is fetched, nothing is handed over before every pack is down and
 * checked, then one call gives all of them to the installer; recovery, cancel and failures of such a job.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineSeveralTest {
    @TempDir
    lateinit var dir: File
    private val server = TestPackServer()

    @AfterEach
    fun stop() {
        server.close()
        EngineHooks.beforeWrite = null
        EngineHooks.afterInflate = null
    }

    /** An installer that takes folders, several at once. */
    private fun TestScope.harness(root: File = dir): Harness {
        server.timeSource = { testScheduler.currentTime }
        return Harness(root, server, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }).apply {
            installed.folders = true
            installed.several = true
        }
    }

    private val b1 = "261120-us4-v3.9.1-a1b2c3"
    private val b2 = "261127-us4-v3.9.1-d4e5f6"
    private val old = 202611130900L

    private fun state(
        id: String, st: String, name: String, version: Long, build: String?, listed: String? = build, map: Int = 600_000, seed: Int,
        routing: ByteArray = textBytes(900_000),
    ) = TestPack(
        listOf(
            TestPart("map", "map.pmtiles", randomBytes(map, seed), gzip = false),
            TestPart("routing", "routing.tar", routing, gzip = true),
            TestPart("addresses", "addresses.sqlite", textBytes(300_000).reversedArray(), gzip = true, optional = true),
        ),
        id = id, state = st, name = name, packVersion = version, graphBuild = build, listedBuild = listed,
    )

    private val pa = state("us-pa", "PA", "Pennsylvania", 202611270900, b2, seed = 1)
    private val oh = state("us-oh", "OH", "Ohio", 202611270800, b2, map = 700_000, seed = 2)
    private val ny = state("us-ny", "NY", "New York", 202611270700, b2, seed = 3)

    /** The phone holds [packs], each at its pack_version, in a routing set of road build [build] (none when null). */
    private fun Harness.phone(build: String?, vararg packs: Pair<TestPack, Long>) {
        installed.installed.value = installed.installed.value.copy(
            packs = packs.map { (p, v) -> FakeInstalled.packInfo(p.id, p.state, v, "2026-11-14", false, p.name) },
        )
        build?.let { installed.routingOn(it) }
    }

    private fun Harness.update(vararg packs: Pair<TestPack, Boolean>) = packs.map { (p, optional) -> PackChoice(entry(p), JobKind.UPDATE, optional) }

    /** The server paths of [p]'s chosen parts, in download order. */
    private fun Harness.partPaths(p: TestPack, optional: Boolean) = entry(p).chosenParts(optional).map { p.path(it.transfer.path.substringAfterLast('/')) }

    private fun manifests(vararg packs: TestPack) = packs.map { it.path("manifest.json") }

    private fun requested() = server.log.map { it.path }

    @Test
    fun twoPacksDownloadOneAfterTheOtherAndAreHandedOverInOneCall() = runTest {
        val h = harness()
        h.publish(pa, oh)
        h.phone(b1, pa to old, oh to old)
        val e = h.engine(backgroundScope)
        e.recover()
        val generation = h.installed.installed.value.generation
        val total = h.entry(pa).downloadBytes(true) + h.entry(oh).downloadBytes(false)
        assertEquals(StartResult.Started, e.startAll(h.update(pa to true, oh to false), allowMetered = false))
        val seen = mutableListOf<DownloadJob>()
        val watch = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { e.job.collect { j -> j?.let { seen += it } } }
        e.run()
        watch.cancel()

        val j = e.job.value!!
        assertEquals(JobPhase.DONE, j.phase)
        assertEquals(pa.id, j.packId)
        assertFalse(j.firstRun)
        assertEquals(listOf(JobPack(pa.id, pa.name, pa.state, JobKind.UPDATE), JobPack(oh.id, oh.name, oh.state, JobKind.UPDATE)), j.packs)
        assertEquals(j.packs, j.members)
        assertEquals(total, j.progress.totalBytes)
        assertEquals(total, j.progress.doneBytes)
        assertTrue(seen.all { it.progress.totalBytes == total }, "one total for the whole job")
        assertTrue(seen.any { it.phase == JobPhase.DOWNLOADING && it.progress.doneBytes > h.entry(pa).downloadBytes(true) }, "the second pack's bytes add to the first's")
        assertEquals(manifests(pa, oh) + h.partPaths(pa, true) + h.partPaths(oh, false), requested(), "both manifests first, then each pack's parts in turn")
        assertEquals(listOf(listOf(h.jobFolder(pa).absolutePath to true, h.jobFolder(oh).absolutePath to false)), h.installed.severalCalls.toList())
        assertFalse(h.installed.calls.contains("startInstallFromFolder"))
        assertEquals(generation + 1, h.installed.installed.value.generation, "one change")
        assertEquals(mapOf(pa.id to pa.packVersion, oh.id to oh.packVersion), h.installed.installed.value.packs.associate { it.packId to it.packVersion })
        assertTrue(h.downloads.list().orEmpty().isEmpty(), "no folder left")
    }

    @Test
    fun refusals() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val e = h.engine(backgroundScope)
        e.recover()
        val (p, o) = h.update(pa to false, oh to false)
        val notSupported = StartResult.Refused(StartRefusal.NOT_SUPPORTED)
        assertEquals(notSupported, e.startAll(listOf(p), false), "one pack")
        assertEquals(notSupported, e.startAll(emptyList(), false), "none")
        assertEquals(notSupported, e.startAll(listOf(p, o, p), false), "a state twice")
        assertEquals(notSupported, e.startAll(listOf(p, o.copy(kind = JobKind.ADD_OPTIONAL)), false), "house numbers alone")
        h.installed.several = false
        assertEquals(notSupported, e.startAll(listOf(p, o), false), "an installer that takes one folder at a time")
        h.installed.several = true
        assertEquals(StartResult.Refused(StartRefusal.NEEDS_NEWER_APP), e.startAll(listOf(p, o.copy(pack = o.pack.copy(manifestVersion = 9))), false))
        assertNull(e.job.value)
        assertTrue(h.downloads.list().orEmpty().isEmpty(), "nothing made")

        assertEquals(StartResult.Started, e.startAll(listOf(p, o), false))
        assertEquals(StartResult.Refused(StartRefusal.ANOTHER_JOB), e.startAll(listOf(p, o), false))
        assertEquals(StartResult.Refused(StartRefusal.ANOTHER_JOB), e.start(h.entry(ny), JobKind.INSTALL, false, false, false))
    }

    @Test
    fun aListWithoutBuildsIsCheckedFromTheManifestsBeforeAnyPart() = runTest {
        val h = harness()
        val paNew = state("us-pa", "PA", "Pennsylvania", 202611270900, b2, listed = null, seed = 1)
        val ohOld = state("us-oh", "OH", "Ohio", 202611200800, b1, listed = null, seed = 2)
        h.publish(paNew, ohOld)
        h.phone(b1, paNew to old, ohOld to old)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(paNew to false, ohOld to false), false)
        e.run()
        val j = e.job.value!!
        assertEquals(FailReason.OTHER_ROAD_BUILD, j.fail)
        assertEquals(listOf("Ohio"), j.waitsFor, "the state behind")
        assertEquals(manifests(paNew, ohOld), requested(), "only the manifests")
        assertEquals(listOf(paNew.release), h.downloads.list()!!.toList())
        assertEquals(listOf("job.json"), h.jobFolder(paNew).list()!!.toList())

        // The same list: a new state whose manifest names a newer build than the phone's. The job holds
        // that state alone and cannot move the others, so it ends the same way.
        val h2 = harness(File(dir, "ahead"))
        val nyNew = state("us-ny", "NY", "New York", 202611270700, b2, listed = null, seed = 3)
        h2.publish(paNew, nyNew)
        h2.phone(b1, paNew to old)
        server.log.clear()
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.start(h2.entry(nyNew), JobKind.INSTALL, includeOptional = false, allowMetered = false, firstRun = false)
        e2.run()
        assertEquals(FailReason.OTHER_ROAD_BUILD, e2.job.value!!.fail)
        assertEquals(listOf("Pennsylvania"), e2.job.value!!.waitsFor)
        assertTrue(e2.job.value!!.packs.isEmpty())
        assertEquals(manifests(nyNew), requested())
    }

    @Test
    fun theStatesThatStayOnThePhoneDecideTheBuild() = runTest {
        // the phone: Pennsylvania, Ohio and New York on b1; the job moves two of them to b2
        val h = harness()
        h.publish(pa, oh, ny)
        h.phone(b1, pa to old, oh to old, ny to old)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(FailReason.OTHER_ROAD_BUILD, e.job.value!!.fail)
        assertEquals(listOf("New York"), e.job.value!!.waitsFor)
        assertEquals(manifests(pa, oh), requested())

        // one new state of b2 beside a phone on b1
        val h2 = harness(File(dir, "add"))
        h2.phone(b1, pa to old)
        server.log.clear()
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.start(h2.entry(oh), JobKind.INSTALL, false, false, false)
        e2.run()
        assertEquals(FailReason.OTHER_ROAD_BUILD, e2.job.value!!.fail)
        assertEquals(listOf("Pennsylvania"), e2.job.value!!.waitsFor)
        assertEquals(manifests(oh), requested())

        // the only state of the phone moves to b2 alone
        val h3 = harness(File(dir, "alone"))
        h3.phone(b1, pa to old)
        val e3 = h3.engine(backgroundScope)
        e3.recover()
        e3.start(h3.entry(pa), JobKind.UPDATE, false, false, false)
        e3.run()
        assertEquals(JobPhase.DONE, e3.job.value!!.phase)

        // a newer pack on the phone's own build, beside another state
        val h4 = harness(File(dir, "same"))
        h4.phone(b2, pa to old, oh to old)
        val e4 = h4.engine(backgroundScope)
        e4.recover()
        e4.start(h4.entry(pa), JobKind.UPDATE, false, false, false)
        e4.run()
        assertEquals(JobPhase.DONE, e4.job.value!!.phase)
    }

    @Test
    fun anEntryWhoseBuildIsNotItsManifestsIsAListMismatch() = runTest {
        val h = harness()
        val ohWrong = state("us-oh", "OH", "Ohio", 202611270800, b2, listed = b1, seed = 2)
        h.publish(pa, ohWrong)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, ohWrong to false), false)
        e.run()
        assertEquals(FailReason.LIST_MISMATCH, e.job.value!!.fail)
        assertEquals(manifests(pa, ohWrong), requested())
        assertEquals(listOf(pa.release), h.downloads.list()!!.toList())
    }

    @Test
    fun tooLittleSpaceForEveryPackPausesBeforeAnyPart() = runTest {
        val h = harness()
        h.publish(pa, oh)
        h.installed.neededFor[pa.id] = 300_000_000
        h.installed.neededFor[oh.id] = 500_000_000
        val choices = h.update(pa to true, oh to false)
        fun info(p: TestPack, needed: Long) =
            ArchiveInfo(p.id, p.name, p.state, p.snapshot, needed, p.part("addresses").bytes.size.toLong(), false, 0, emptyList())
        val onDisk = pa.manifestBytes.size.toLong() + oh.manifestBytes.size
        val need = Space.exactAll(choices, onDisk, TEST_RULES.spaceMarginBytes, listOf(info(pa, 300_000_000), info(oh, 500_000_000)))
        assertNotEquals(need, Space.exactAll(choices, onDisk, TEST_RULES.spaceMarginBytes, listOf(info(pa, 500_000_000), info(oh, 300_000_000))))
        h.free = need - 1
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(choices, false)
        e.run()
        val j = e.job.value!!
        assertEquals(PauseReason.NO_SPACE, j.pause)
        assertEquals(need, j.needBytes)
        assertEquals(need - 1, j.freeBytes)
        assertEquals(manifests(pa, oh), requested())

        h.free = 1L shl 50
        e.resume()
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
    }

    @Test
    fun aKillInTheSecondPackCostsNoByte() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val ohMap = oh.path("map.pmtiles")
        server.cutOnce[ohMap] = 250_000
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e.job.value!!.wait, "cut in the second pack's last part")
        run.cancelAndJoin() // the process ends
        val kept = File(h.jobFolder(oh), ".transfer-map").length()
        assertEquals(250_000, kept)

        val h2 = harness()
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.APP_ENDED, e2.job.value!!.pause)
        assertEquals(2, e2.job.value!!.packs.size)
        assertTrue(File(h.jobFolder(pa), "job.json").isFile)
        assertFalse(File(h.jobFolder(oh), "job.json").exists(), "one record, in the first pack's folder")
        assertTrue(File(h.jobFolder(pa), "map.pmtiles").isFile, "the first pack's folder is kept")
        assertEquals(kept, File(h.jobFolder(oh), ".transfer-map").length(), "the second pack's folder is kept")

        server.log.clear()
        e2.resume()
        e2.run()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertEquals(listOf(ohMap), requested(), "nothing of the first pack again")
        assertEquals("bytes=$kept-", server.log.single().header("Range"))
    }

    @Test
    fun recoverDeletesEveryFolderTheRecordDoesNotName() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.pause()
        val stray = File(h.downloads, ny.release).apply { mkdirs() }
        File(stray, "map.pmtiles").writeBytes(ByteArray(10))
        File(h.downloads, "stray.tmp").writeBytes(ByteArray(1))

        val e2 = harness().engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.USER, e2.job.value!!.pause)
        assertEquals(listOf(pa.id, oh.id), e2.job.value!!.packs.map { it.packId })
        assertEquals(setOf(pa.release, oh.release), h.downloads.list()!!.toSet())

        // a record whose other pack cannot be read any more: no job, and every folder goes
        val f = File(h.jobFolder(pa), "job.json")
        val json = Json.parseToJsonElement(f.readText()).jsonObject
        val others = json["others"]!!.jsonArray.map { o ->
            JsonObject(o.jsonObject + ("entry" to JsonObject(o.jsonObject["entry"]!!.jsonObject + ("id" to JsonPrimitive("not an id")))))
        }
        f.writeText(JsonObject(json + ("others" to JsonArray(others))).toString())
        val e3 = harness().engine(backgroundScope)
        e3.recover()
        assertNull(e3.job.value)
        assertTrue(h.downloads.list()!!.isEmpty())
    }

    @Test
    fun cancelDeletesTheFolderOfEveryPack() = runTest {
        val h = harness()
        h.publish(pa, oh)
        server.cutOnce[oh.path("map.pmtiles")] = 250_000
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e.job.value!!.wait)
        e.cancel()
        assertNull(e.job.value)
        assertTrue(h.downloads.list().orEmpty().isEmpty())

        // Ohio alone, started while the cancelled worker is still leaving: its folder has the name the
        // cancelled job used, and the clean-up after that worker leaves it alone.
        var recordAtFirstRequest: Boolean? = null
        server.beforeServe = { r -> if (r.path == oh.path("manifest.json")) recordAtFirstRequest = File(h.jobFolder(oh), "job.json").isFile }
        assertEquals(StartResult.Started, e.start(h.entry(oh), JobKind.UPDATE, false, false, false))
        run.join()
        assertEquals(true, recordAtFirstRequest)
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertEquals(oh.id, e.job.value!!.packId)
        assertFalse(h.jobFolder(pa).exists())

        // a kill between the two deletes (the record's folder is gone, the other's not): no job, nothing left
        val h2 = harness(File(dir, "kill"))
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.startAll(h2.update(pa to false, oh to false), false)
        e2.pause()
        assertTrue(h2.jobFolder(oh).isDirectory)
        h2.jobFolder(pa).deleteRecursively()
        val e3 = harness(File(dir, "kill")).engine(backgroundScope)
        e3.recover()
        assertNull(e3.job.value)
        assertFalse(h2.jobFolder(oh).exists())
    }

    @Test
    fun cancelIsRefusedOnceTheHandOffHasBegun() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val folders = FolderHandoff(h.installed)
        lateinit var e: DownloadEngine
        var phaseAtCancel: JobPhase? = null
        val racing = object : PackHandoff by folders {
            override fun startAll(installs: List<FolderInstall>): Boolean {
                phaseAtCancel = e.job.value?.phase
                e.cancel() // "Stop and delete" confirmed as the last part was checked
                return installs.all { File(it.folder.dir).isDirectory } && folders.startAll(installs)
            }
        }
        e = h.engine(backgroundScope, racing)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(JobPhase.READY, phaseAtCancel)
        assertEquals(JobPhase.DONE, e.job.value?.phase)

        val h2 = harness(File(dir, "installing"))
        h2.installed.hang = true
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.startAll(h2.update(pa to false, oh to false), false)
        val run = launch { e2.run() }
        runCurrent()
        assertEquals(JobPhase.INSTALLING, e2.job.value!!.phase)
        e2.cancel()
        assertEquals(JobPhase.INSTALLING, e2.job.value!!.phase)
        assertTrue(h2.jobFolder(pa).isDirectory && h2.jobFolder(oh).isDirectory)
        run.cancelAndJoin()
    }

    @Test
    fun aTripHoldsTheHandOffAndABusyInstallerMakesItWait() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val hold = h.installed.holdChanges("Not while guiding")!!
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(WaitReason.TRIP_IN_PROGRESS, e.job.value!!.wait)
        assertFalse(h.installed.calls.any { it.startsWith("start") })
        hold.close()
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertEquals(1, h.installed.severalCalls.size)

        val h2 = harness(File(dir, "busy"))
        h2.installed.busy = true
        h2.installed.install.value = InstallStatus.Running("a file", InstallStep.COPYING, 1, 2, null)
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.startAll(h2.update(pa to false, oh to false), false)
        e2.run()
        assertEquals(WaitReason.INSTALLER_BUSY, e2.job.value!!.wait)
        h2.installed.busy = false
        h2.installed.install.value = InstallStatus.Idle
        e2.run()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertEquals(1, h2.installed.severalCalls.size)
    }

    @Test
    fun aGoneFileEndsTheJobWithoutASwitchUnlessTheListStillNamesIt() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        h.publish(pa, state("us-oh", "OH", "Ohio", oh.packVersion + 100, b2, seed = 2), serial = 20261127224107)
        server.status[oh.path("map.pmtiles")] = 404
        e.run()
        val j = e.job.value!!
        assertEquals(FailReason.NO_LONGER_OFFERED, j.fail)
        assertEquals(listOf(pa.id, oh.id), j.packs.map { it.packId })
        assertEquals(pa.packVersion, j.packVersion)
        assertEquals(listOf(pa.release), h.downloads.list()!!.toList(), "no switch: no folder of the newer Ohio")
        assertEquals(listOf("job.json"), h.jobFolder(pa).list()!!.toList())
        assertTrue(server.log.any { it.path == "/catalog/catalog.json" })

        // the list still names this build: a short server error, tried again
        server.status.clear()
        val h2 = harness(File(dir, "again"))
        h2.publish(pa, oh)
        val map = oh.path("map.pmtiles")
        server.status[map] = 404
        val asks = java.util.concurrent.atomic.AtomicInteger()
        server.beforeServe = { r -> if (r.path == map && asks.incrementAndGet() == 2) server.status.remove(map) }
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        e2.startAll(h2.update(pa to false, oh to false), false)
        val seen = mutableListOf<DownloadJob?>()
        val watch = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { e2.job.collect { seen += it } }
        e2.run()
        watch.cancel()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertTrue(seen.any { it?.wait == WaitReason.RETRYING })
    }

    @Test
    fun installerOutcomes() = runTest {
        // refused: FAILED(REJECTED) with the installer's words; only the record is left
        val h = harness()
        h.publish(pa, oh)
        h.installed.failWith = "The map part is not a PMTiles file."
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(FailReason.REJECTED, e.job.value!!.fail)
        assertEquals("The map part is not a PMTiles file.", e.job.value!!.detail)
        assertEquals(listOf(pa.release), h.downloads.list()!!.toList())
        assertEquals(listOf("job.json"), h.jobFolder(pa).list()!!.toList())

        // a kill while those files were deleted: only the first folder had been emptied
        File(h.jobFolder(oh), "map.pmtiles").apply { parentFile.mkdirs() }.writeBytes(ByteArray(10))
        val e2 = harness().engine(backgroundScope)
        e2.recover()
        assertEquals(FailReason.REJECTED, e2.job.value!!.fail)
        assertEquals(listOf(pa.release), h.downloads.list()!!.toList())
        assertEquals(listOf("job.json"), h.jobFolder(pa).list()!!.toList())

        // refused with too little free space: a pause, the files kept
        val h3 = harness(File(dir, "space"))
        h3.installed.failWith = "Not enough space."
        h3.installed.neededBytes = 10_000_000
        val e3 = h3.engine(backgroundScope)
        e3.recover()
        e3.startAll(h3.update(pa to false, oh to false), false)
        EngineHooks.afterInflate = { _, _ -> h3.free = 1_000 }
        e3.run()
        EngineHooks.afterInflate = null
        assertEquals(PauseReason.NO_SPACE, e3.job.value!!.pause)
        assertEquals(1_000, e3.job.value!!.freeBytes)
        assertTrue(File(h3.jobFolder(pa), "map.pmtiles").isFile && File(h3.jobFolder(oh), "map.pmtiles").isFile, "files kept")

        // cancelled by another caller: PAUSED(USER), the files kept
        val h4 = harness(File(dir, "cancel"))
        h4.installed.cancelResult = true
        val e4 = h4.engine(backgroundScope)
        e4.recover()
        e4.startAll(h4.update(pa to false, oh to false), false)
        e4.run()
        assertEquals(PauseReason.USER, e4.job.value!!.pause)
        assertTrue(File(h4.jobFolder(pa), "map.pmtiles").isFile && File(h4.jobFolder(oh), "map.pmtiles").isFile)
    }

    @Test
    fun statesAlreadyInstalledAreNotFetchedAgain() = runTest {
        // every state installed: DONE at recover ...
        val h = harness()
        h.publish(pa, oh)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val h2 = harness()
        h2.phone(null, pa to pa.packVersion, oh to oh.packVersion)
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertTrue(h.downloads.list().orEmpty().isEmpty())
        assertTrue(server.log.isEmpty())

        // ... and at CHECKING
        val h3 = harness(File(dir, "checking"))
        val e3 = h3.engine(backgroundScope)
        e3.recover()
        e3.startAll(h3.update(pa to false, oh to false), false)
        h3.phone(null, pa to pa.packVersion, oh to oh.packVersion)
        e3.run()
        assertEquals(JobPhase.DONE, e3.job.value!!.phase)
        assertTrue(server.log.isEmpty())

        // one of the two installed: only the other's parts are fetched, and the installer gets its folder alone
        val h4 = harness(File(dir, "one"))
        h4.phone(null, pa to pa.packVersion, oh to old)
        val e4 = h4.engine(backgroundScope)
        e4.recover()
        e4.startAll(h4.update(pa to false, oh to false), false)
        e4.run()
        assertEquals(JobPhase.DONE, e4.job.value!!.phase)
        assertEquals(h4.partPaths(oh, false), requested().filter { !it.endsWith("manifest.json") })
        assertEquals(listOf(listOf(h4.jobFolder(oh).absolutePath to false)), h4.installed.severalCalls.toList())
        assertEquals(e4.job.value!!.progress.totalBytes, e4.job.value!!.progress.doneBytes)
    }

    @Test
    fun mobileDataWaitsForConsentBeforeAnyRequest() = runTest {
        val h = harness()
        h.publish(pa, oh)
        h.network.value = NetworkState(connected = true, unmetered = false)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), allowMetered = false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.NOT_UNMETERED, e.job.value!!.wait)
        assertTrue(server.log.isEmpty())
        e.allowMetered()
        runCurrent()
        run.join()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertTrue(e.job.value!!.allowMetered)
    }

    @Test
    fun aNewerListWhileTheJobWaitsToBeInstalledChangesNothing() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val hold = h.installed.holdChanges("Not while guiding")!!
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(WaitReason.TRIP_IN_PROGRESS, e.job.value!!.wait)
        h.publish(
            state("us-pa", "PA", "Pennsylvania", pa.packVersion + 100, b2, seed = 1),
            state("us-oh", "OH", "Ohio", oh.packVersion + 100, b2, seed = 2),
            serial = 20261204224107,
        )
        server.log.clear()
        hold.close()
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertTrue(server.log.isEmpty())
        assertEquals(mapOf(pa.id to pa.packVersion, oh.id to oh.packVersion), h.installed.installed.value.packs.associate { it.packId to it.packVersion })
    }

    @Test
    fun aKillDuringTheInstallCostsNoDownloadAndIsCounted() = runTest {
        val h = harness()
        h.publish(pa, oh)
        h.installed.hang = true
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(JobPhase.INSTALLING, e.job.value!!.phase)
        assertFalse(File(h.jobFolder(oh), "map.pmtiles").exists(), "the installer has taken the parts")
        run.cancelAndJoin() // the process ends during the install
        h.installed.putBack() // the installer's first scan undoes the change and gives the parts back

        val h2 = harness()
        h2.installed.hang = true
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.APP_ENDED, e2.job.value!!.pause)
        assertEquals(1, JobRecord.read(h.jobFolder(pa))!!.deathsWithoutProgress)
        server.log.clear()
        e2.resume()
        val run2 = launch { e2.run() }
        runCurrent()
        assertEquals(JobPhase.INSTALLING, e2.job.value!!.phase)
        assertTrue(server.log.isEmpty(), "no request at all")
        assertEquals(1, h2.installed.severalCalls.size)
        run2.cancelAndJoin() // and again
        h2.installed.putBack()

        val e3 = harness().engine(backgroundScope)
        e3.recover()
        assertEquals(PauseReason.KEEPS_STOPPING, e3.job.value!!.pause)
        assertFalse(e3.job.value!!.continuesByItself())
    }

    @Test
    fun aProblemOfTheSecondPackEndsTheJobBeforeAnyPart() = runTest {
        for ((i, case) in listOf(
            "the bounds are not valid" to FailReason.REJECTED,
            "manifest_version 4 is newer than this app reads (3): update the app" to FailReason.NEEDS_NEWER_APP,
        ).withIndex()) {
            val h = harness(File(dir, "q$i"))
            h.publish(pa, oh)
            server.log.clear()
            h.installed.problemsFor[oh.id] = listOf(case.first)
            val e = h.engine(backgroundScope)
            e.recover()
            e.startAll(h.update(pa to false, oh to false), false)
            e.run()
            val j = e.job.value!!
            assertEquals(case.second, j.fail)
            assertEquals(case.first, j.detail)
            assertEquals(manifests(pa, oh), requested())
        }
    }

    @Test
    fun aDamagedPartOfTheSecondPackGetsItsFullTriesAgainAfterContinue() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val ohMap = oh.path("map.pmtiles")
        server.corrupt[ohMap] = TEST_RULES.hashRetries + 1
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(PauseReason.DAMAGED, e.job.value!!.pause)
        assertTrue(File(h.jobFolder(pa), "map.pmtiles").isFile && File(h.jobFolder(pa), "routing.tar").isFile, "the first pack's parts are kept")
        assertFalse(File(h.jobFolder(oh), "map.pmtiles").exists())

        server.corrupt[ohMap] = TEST_RULES.hashRetries
        server.log.clear()
        e.resume()
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertEquals(List(TEST_RULES.hashRetries + 1) { ohMap }, requested())
    }

    @Test
    fun theBuildsAreComparedAgainJustBeforeTheHandOff() = runTest {
        val h = harness()
        h.publish(pa, oh)
        val hold = h.installed.holdChanges("Not while guiding")!!
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(WaitReason.TRIP_IN_PROGRESS, e.job.value!!.wait)
        // while the job waits, New York is installed on another road build
        h.phone(b1, ny to old)
        hold.close()
        e.run()
        val j = e.job.value!!
        assertEquals(FailReason.OTHER_ROAD_BUILD, j.fail)
        assertEquals(listOf("New York"), j.waitsFor)
        assertTrue(h.installed.severalCalls.isEmpty(), "no hand-off")
        assertEquals(listOf(pa.release), h.downloads.list()!!.toList())
        assertEquals(listOf("job.json"), h.jobFolder(pa).list()!!.toList())
    }

    @Test
    fun bytesGainedInTheSecondPackResetTheCountOfDeaths() = runTest {
        val h = harness()
        val big = state("us-oh", "OH", "Ohio", 202611270800, b2, map = 3_000_000, seed = 2)
        h.publish(pa, big)
        val map = big.path("map.pmtiles")
        server.cutOnce[map] = 250_000
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, big to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e.job.value!!.wait)
        run.cancelAndJoin() // the process ends

        val e2 = harness().engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.APP_ENDED, e2.job.value!!.pause)
        assertEquals(1, JobRecord.read(h.jobFolder(pa))!!.deathsWithoutProgress)
        // more than sync_every_bytes of the second pack's file, then the process ends again
        server.cutOnce[map] = 1_500_000
        e2.resume()
        val run2 = launch { e2.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e2.job.value!!.wait)
        assertEquals(1_750_000, File(h.jobFolder(big), ".transfer-map").length())
        run2.cancelAndJoin()

        val e3 = harness().engine(backgroundScope)
        e3.recover()
        assertEquals(PauseReason.APP_ENDED, e3.job.value!!.pause, "the job gained bytes, so this is not a second death in a row")
        assertEquals(1, JobRecord.read(h.jobFolder(pa))!!.deathsWithoutProgress)
    }

    @Test
    fun aKillAfterTheFirstManifestCostsNoRequestAgain() = runTest {
        val h = harness()
        h.publish(pa, oh)
        server.status[oh.path("manifest.json")] = 503
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e.job.value!!.wait, "at CHECKING, the second manifest")
        run.cancelAndJoin() // the process ends
        server.status.clear()
        server.log.clear()

        val e2 = harness().engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.APP_ENDED, e2.job.value!!.pause)
        e2.resume()
        e2.run()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertEquals(manifests(oh) + h.partPaths(pa, false) + h.partPaths(oh, false), requested())
    }

    @Test
    fun aKillBetweenTheTwoPacksCostsNoRequestAgain() = runTest {
        val h = harness()
        h.publish(pa, oh)
        server.status[h.partPaths(oh, false).first()] = 503
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        val run = launch { e.run() }
        runCurrent()
        assertEquals(WaitReason.RETRYING, e.job.value!!.wait, "at the second pack's first part")
        assertTrue(File(h.jobFolder(pa), "map.pmtiles").isFile && File(h.jobFolder(pa), "routing.tar").isFile)
        run.cancelAndJoin() // the process ends
        server.status.clear()
        server.log.clear()

        val e2 = harness().engine(backgroundScope)
        e2.recover()
        e2.resume()
        e2.run()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertEquals(h.partPaths(oh, false), requested())
    }

    @Test
    fun aKillAfterTheLastPartAndBeforeTheHandOffCostsNoRequestAgain() = runTest {
        val h = harness()
        h.publish(pa, oh)
        h.installed.holdChanges("Not while guiding")
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(WaitReason.TRIP_IN_PROGRESS, e.job.value!!.wait)
        server.log.clear()

        // the process ends while the job waits; the next one has no trip
        val h2 = harness()
        val e2 = h2.engine(backgroundScope)
        e2.recover()
        assertEquals(PauseReason.APP_ENDED, e2.job.value!!.pause)
        e2.resume()
        e2.run()
        assertEquals(JobPhase.DONE, e2.job.value!!.phase)
        assertTrue(server.log.isEmpty())
        assertEquals(1, h2.installed.severalCalls.size)
    }

    @Test
    fun houseNumbersAloneAreNotStoppedByTheRoadBuilds() = runTest {
        val h = harness()
        h.installed.optionalParts = true
        h.publish(pa)
        // Pennsylvania's own pack is of b2; the phone's routing set is of b1 and holds New York too
        h.phone(b1, pa to pa.packVersion, ny to old)
        val e = h.engine(backgroundScope)
        e.recover()
        assertEquals(StartResult.Started, e.start(h.entry(pa), JobKind.ADD_OPTIONAL, true, false, false))
        e.run()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
        assertTrue(h.installed.calls.contains("startAddOptionalParts"))
        assertEquals(manifests(pa) + pa.path(pa.part("addresses").transferName), requested())
    }

    @Test
    fun aJobThatWaitsForAnotherBuildStillNamesTheStatesAfterRecover() = runTest {
        val h = harness()
        h.publish(pa, oh, ny)
        h.phone(b1, pa to old, oh to old, ny to old)
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(pa to false, oh to false), false)
        e.run()
        assertEquals(FailReason.OTHER_ROAD_BUILD, e.job.value!!.fail)

        val e2 = harness().engine(backgroundScope)
        e2.recover()
        val j = e2.job.value!!
        assertEquals(FailReason.OTHER_ROAD_BUILD, j.fail)
        assertEquals(listOf("New York"), j.waitsFor)
        assertEquals(listOf(pa.id, oh.id), j.packs.map { it.packId })
        assertEquals(listOf("job.json"), h.jobFolder(pa).list()!!.toList())
    }

    @Test
    fun wiFiOnlyStillHoldsWhenTheConnectionChangesBetweenThePacks() = runTest {
        val h = harness()
        // a routing part that gzip cannot shrink: the first pack's last part, unpacked at the end
        val first = state("us-pa", "PA", "Pennsylvania", 202611270900, b2, seed = 1, routing = randomBytes(800_000, 9))
        h.publish(first, oh)
        assertEquals("routing", h.entry(first).chosenParts(false).last().name)
        var switched = false
        EngineHooks.afterInflate = { name, total ->
            if (!switched && name == "routing" && total == 800_000L) {
                switched = true
                h.network.value = NetworkState(connected = true, unmetered = false)
            }
        }
        val e = h.engine(backgroundScope)
        e.recover()
        e.startAll(h.update(first to false, oh to false), allowMetered = false)
        val run = launch { e.run() }
        runCurrent()
        assertTrue(switched)
        assertEquals(WaitReason.NOT_UNMETERED, e.job.value!!.wait)
        assertTrue(File(h.jobFolder(first), "routing.tar").isFile, "the first pack is complete")
        assertEquals(manifests(first, oh) + h.partPaths(first, false), requested(), "no request for the second pack's parts")

        h.network.value = NetworkState(connected = true, unmetered = true)
        runCurrent()
        run.join()
        assertEquals(JobPhase.DONE, e.job.value!!.phase)
    }

    @Test
    fun aRoadBuildKeyThatHoldsNoBuildIsAListMismatch() = runTest {
        for ((i, value) in listOf("", "   ", "\u0085", "b".repeat(129)).withIndex()) {
            val h = harness(File(dir, "m$i"))
            // the list names no build, the manifest's routing part has the key with no usable value
            val bad = state("us-oh", "OH", "Ohio", 202611270800, value, listed = null, seed = 2)
            h.publish(pa, bad)
            server.log.clear()
            val e = h.engine(backgroundScope)
            e.recover()
            e.startAll(h.update(pa to false, bad to false), false)
            e.run()
            assertEquals(FailReason.LIST_MISMATCH, e.job.value!!.fail, "'$value'")
            assertEquals(manifests(pa, bad), requested(), "'$value'")
        }
    }
}
