package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.ArchiveInfo
import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.InstalledData
import io.github.spysyweeb.beamline.api.data.PackFolder
import io.github.spysyweeb.beamline.download.net.BadResponse
import io.github.spysyweeb.beamline.download.net.ClockProblem
import io.github.spysyweeb.beamline.download.net.NetworkRuleRefused
import io.github.spysyweeb.beamline.download.net.PackHttp
import io.github.spysyweeb.beamline.download.net.PackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** Test seams of the engine (JVM tests only; null in the app). */
internal object EngineHooks {
    /** Called before every write into a job folder with the file and the bytes it holds; may throw IOException (an injected ENOSPC). */
    @Volatile
    var beforeWrite: ((File, Long) -> Unit)? = null

    /** Called after every buffer the engine has inflated (UNPACKING), with the part name and the bytes written so far. */
    @Volatile
    var afterInflate: ((String, Long) -> Unit)? = null
}

/** PAUSED for one of these reasons is continued by GetPacks.onAppVisible without a tap (docs/architecture-downloads.md 5.2). */
fun DownloadJob.continuesByItself(): Boolean =
    phase == JobPhase.PAUSED && pause in setOf(PauseReason.APP_ENDED, PauseReason.SYSTEM_STOPPED, PauseReason.SERVER_UNREACHABLE)

/**
 * The work behind [DownloadEngine] (state machine of docs/architecture-downloads.md 6.4).
 *
 * Threading: every change of the job happens under [lock]; the worker (one coroutine at a time,
 * inside [run]) does the file and network work outside it. A stop (pause, cancel, system stop)
 * changes the job at once and bumps [Active.generation]; the worker notices at its next buffer or
 * transition and leaves without touching the job again.
 *
 * A job holds one pack ([start]) or several that are installed together ([startAll]); one code path
 * serves both. The packs download one after another into their own folders; the job's one job.json
 * is in the first pack's folder.
 */
internal class EngineCore(
    private val root: File,
    private val http: PackHttp,
    private val catalogs: CatalogSource,
    private val handoff: PackHandoff,
    private val installed: InstalledData,
    private val network: StateFlow<NetworkState>,
    private val freeBytes: (File) -> Long,
    private val rules: DownloadRules,
    @Suppress("unused") private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
) {
    val job = MutableStateFlow<DownloadJob?>(null)
    val needsService = MutableStateFlow(false)

    private val source get() = catalogs.core
    private val lock = Any()
    private val runMutex = Mutex()
    private var current: Active? = null
    private var worker: kotlinx.coroutines.Job? = null
    private var recovered = false
    /** Bumped by allowMetered() so a NOT_UNMETERED wait looks again. */
    private val meteredTick = MutableStateFlow(0)

    /**
     * One pack of the job: its catalog entry, its choices and its folder. [index] 0 is the job's own pack
     * (the record's entry, the folder with job.json); the others are the record's `others` in order.
     */
    private class Member(val index: Int, val pack: CatalogPack, val kind: JobKind, val includeOptional: Boolean, val folder: File) {
        /** What inspect said in this run. */
        var info: ArchiveInfo? = null
    }

    /** The job in memory: its packs, the record as on disk, and what is not persisted. */
    private class Active(val members: List<Member>, var record: JobRecord) {
        /** The job's own pack: DownloadJob.packId, name and state. */
        val pack get() = members[0].pack
        /** The folder that holds job.json. */
        val folder get() = members[0].folder
        /** A job of several states (startAll). */
        val several get() = members.size > 1
        /** Bumped by every stop; a worker of an older generation must not touch the job. */
        var generation = 0
        var cancelled = false
        /** Every manifest.json fetched and checked, the builds, inspect and space done in this run. */
        var checked = false
        var attempts = 0
        var backoffIndex = 0
        var retryAtMs: Long? = null
        var currentPart: String? = null
        var received = 0L
        var installStep: io.github.spysyweeb.beamline.api.data.InstallStep? = null
        var installDone = 0L
        var installTotal = 0L
        var lastPublishNs = 0L
        val samples = ArrayDeque<Pair<Long, Long>>()
        /** The SHA-256 state of a transfer file's first bytes (by its path), kept between attempts so a resume need not read them again. */
        var partial: Triple<String, Long, MessageDigest>? = null
        val phase get() = record.phase
    }

    private class End : Exception()
    private class Stopped : CancellationException("stopped")
    private class Gone : IOException("gone")
    private class HashMismatch : Exception()
    private class LocalWriteFailed(cause: IOException) : Exception(cause)
    private class Retryable(why: String) : IOException(why)

    // ---------------------------------------------------------------- public operations

    suspend fun recover() {
        synchronized(lock) {
            if (recovered) return
            recovered = true
        }
        installed.installed.first { it.scanned }
        withContext(io) { recoverFolders() }
    }

    private fun recoverFolders() {
        // recover must have finished before any start or startAll (the caller ensures it): pass 2 deletes folders without a record.
        val dirs = root.listFiles() ?: return
        // Pass 1: every folder's record, when it has a usable one. Only plain files go now: the other
        // packs' folders of a job of several hold no job.json.
        val found = mutableListOf<Triple<File, JobRecord, CatalogPack>>()
        for (f in dirs) {
            if (!f.isDirectory) {
                f.delete()
                continue
            }
            val rec = JobRecord.read(f) ?: continue
            val pack = JobRecord.decodeEntry(rec.entry, source) ?: continue
            if (rec.catalogUrl != source.address.url || f.name != folderName(pack) || rec.phase == JobPhase.DONE) continue
            found += Triple(f, rec, pack)
        }
        // Only one job may exist (a crash while switching builds can leave two records): keep the newest.
        val keep = found.maxByOrNull { File(it.first, JobRecord.FILE).lastModified() }
        val members = keep?.let { membersOf(it.second, it.third) }
        // Pass 2: every folder the kept record does not name goes (all of them when it names an entry that cannot be read now).
        val named = members.orEmpty().map { it.folder.name }.toSet()
        for (f in dirs) if (f.isDirectory && f.name !in named) f.deleteRecursively()
        if (keep == null || members == null) return
        val rec = keep.second
        synchronized(lock) {
            if (current != null) return
            val a = Active(members, rec)
            current = a
            when {
                rec.phase == JobPhase.FAILED -> deleteFailedFiles(a)
                alreadyInstalled(a) -> {
                    deleteFolders(a)
                    a.record = rec.copy(phase = JobPhase.DONE, wait = null, pause = null, fail = null)
                }
                rec.phase == JobPhase.PAUSED -> Unit
                rec.phase == JobPhase.WAITING && (rec.wait == WaitReason.TRIP_IN_PROGRESS || rec.wait == WaitReason.INSTALLER_BUSY) ->
                    setRecord(a, rec.copy(phase = JobPhase.PAUSED, wait = null, pause = PauseReason.APP_ENDED))
                else -> {
                    // It was running when the process ended: one more death, unless it gained enough since the last one.
                    val onDisk = onDiskBytes(a)
                    val deaths = if (onDisk - rec.bytesAtLastDeath >= rules.syncEveryBytes) 1 else rec.deathsWithoutProgress + 1
                    val reason = if (deaths >= rules.maxDeathsWithoutProgress) PauseReason.KEEPS_STOPPING else PauseReason.APP_ENDED
                    DownloadLog.info("job ${a.pack.id} ended with the process; deaths $deaths, $reason") // log-ok: pack id, count, enum
                    setRecord(a, rec.copy(phase = JobPhase.PAUSED, wait = null, pause = reason, deathsWithoutProgress = deaths, bytesAtLastDeath = onDisk))
                }
            }
            publish(a, force = true)
        }
    }

    /** The job's packs from its record, in download order; null when the entry of another pack cannot be read now. */
    private fun membersOf(rec: JobRecord, pack: CatalogPack): List<Member>? {
        val first = Member(0, pack, rec.kind, rec.includeOptional, File(root, folderName(pack)))
        return listOf(first) + rec.others.mapIndexed { i, o ->
            val p = JobRecord.decodeEntry(o.entry, source) ?: return null
            Member(i + 1, p, o.kind, o.includeOptional, File(root, folderName(p))).takeIf { insideRoot(it.folder) } ?: return null
        }
    }

    fun start(pack: CatalogPack, kind: JobKind, includeOptional: Boolean, allowMetered: Boolean, firstRun: Boolean): StartResult {
        synchronized(lock) {
            anotherJob()?.let { return it }
            if (needsNewerApp(pack)) return StartResult.Refused(StartRefusal.NEEDS_NEWER_APP)
            if (kind == JobKind.ADD_OPTIONAL) {
                val p = installed.installed.value.packs.firstOrNull { it.packId == pack.id }
                // The archive stand-in cannot add a part (PackHandoff.kt): only P's folder install can.
                if (!installed.changesOptionalParts || handoff is ArchiveStreamHandoff || p == null ||
                    p.packVersion != pack.packVersion || pack.parts.none { it.optional }
                ) {
                    return StartResult.Refused(StartRefusal.NOT_SUPPORTED)
                }
            }
            val a = newActive(listOf(PackChoice(pack, kind, includeOptional)), allowMetered, firstRun) ?: return StartResult.Refused(StartRefusal.NOT_SUPPORTED)
            current = a
            publish(a, force = true)
            return StartResult.Started
        }
    }

    fun startAll(packs: List<PackChoice>, allowMetered: Boolean): StartResult {
        synchronized(lock) {
            anotherJob()?.let { return it }
            if (packs.any { needsNewerApp(it.pack) }) return StartResult.Refused(StartRefusal.NEEDS_NEWER_APP)
            if (packs.size < 2 || packs.map { it.pack.state }.toSet().size < packs.size || packs.map { it.pack.id }.toSet().size < packs.size ||
                packs.any { it.kind != JobKind.INSTALL && it.kind != JobKind.UPDATE } || !handoff.several
            ) {
                return StartResult.Refused(StartRefusal.NOT_SUPPORTED)
            }
            val a = newActive(packs, allowMetered, firstRun = false) ?: return StartResult.Refused(StartRefusal.NOT_SUPPORTED)
            current = a
            publish(a, force = true)
            return StartResult.Started
        }
    }

    /** ANOTHER_JOB while a job is unfinished; a finished one is forgotten (under [lock]). */
    private fun anotherJob(): StartResult? {
        val cur = current ?: return null
        if (cur.phase != JobPhase.DONE && cur.phase != JobPhase.FAILED) return StartResult.Refused(StartRefusal.ANOTHER_JOB)
        forget(cur)
        return null
    }

    private fun needsNewerApp(pack: CatalogPack): Boolean =
        pack.manifest.encoding != "identity" || pack.parts.any { it.transfer.encoding !in CatalogFormat.ENCODINGS } ||
            pack.manifestVersion !in source.minManifestVersion..source.maxManifestVersion

    /** Fresh folders and a record (CHECKING) for [choices], the first one's folder holding job.json; null when a folder cannot be made safely. */
    private fun newActive(choices: List<PackChoice>, allowMetered: Boolean, firstRun: Boolean): Active? {
        val members = choices.mapIndexed { i, c -> Member(i, c.pack, c.kind, c.includeOptional, File(root, folderName(c.pack))) }
        if (members.any { !insideRoot(it.folder) }) return null
        for (m in members) {
            if (m.folder.exists()) m.folder.deleteRecursively()
            m.folder.mkdirs()
        }
        fun parts(c: PackChoice) = Space.parts(c.pack, c.kind, c.includeOptional).associate { it.name to PartRecord() }
        val first = choices[0]
        val record = JobRecord(
            catalogUrl = source.address.url,
            catalogSerial = (catalogs.state.value as? CatalogState.Ready)?.view?.catalog?.serial ?: 0,
            entry = JobRecord.encodeEntry(first.pack),
            kind = first.kind,
            includeOptional = first.includeOptional,
            allowMetered = allowMetered,
            firstRun = firstRun,
            phase = JobPhase.CHECKING,
            parts = parts(first),
            others = choices.drop(1).map { MemberRecord(JobRecord.encodeEntry(it.pack), it.kind, it.includeOptional, parts(it)) },
        )
        val a = Active(members, record)
        persist(a)
        return a
    }

    suspend fun run() {
        runMutex.withLock {
            withContext(io) {
                coroutineScope {
                    // A cancelled caller (the service's end) must also break a read that is blocked in the network.
                    val scopeJob = coroutineContext.job
                    val watcher = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            if (scopeJob.isCancelled) http.cancelAll()
                        }
                    }
                    try {
                        while (isActive) {
                            val a = synchronized(lock) { current } ?: break
                            if (!workable(a)) break
                            val gen = synchronized(lock) { a.generation }
                            val w = launch(start = CoroutineStart.LAZY) { work(a, gen) }
                            synchronized(lock) { worker = w }
                            w.start()
                            w.join()
                            synchronized(lock) {
                                worker = null
                                // The job started since may use a folder of the same name (a state of the cancelled job).
                                if (a.cancelled) deleteFolders(a, spare = current?.members?.map { it.folder }.orEmpty())
                            }
                            if (synchronized(lock) { current } === a) break
                        }
                    } finally {
                        watcher.cancel()
                    }
                }
            }
        }
    }

    private fun workable(a: Active): Boolean = when (a.phase) {
        JobPhase.DONE, JobPhase.PAUSED, JobPhase.FAILED -> false
        else -> true
    }

    fun pause() = stop(PauseReason.USER)

    fun stopForSystem() = stop(PauseReason.SYSTEM_STOPPED)

    private fun stop(reason: PauseReason) {
        val hadWorker: Boolean
        synchronized(lock) {
            val a = current ?: return
            if (a.phase in setOf(JobPhase.INSTALLING, JobPhase.DONE, JobPhase.FAILED, JobPhase.PAUSED)) return
            a.generation++
            setRecord(a, a.record.copy(phase = JobPhase.PAUSED, wait = null, pause = reason, fail = null))
            a.retryAtMs = null
            a.checked = false
            publish(a, force = true)
            hadWorker = worker?.isActive == true
            worker?.cancel(Stopped())
        }
        if (hadWorker) http.cancelAll()
    }

    fun resume(allowMetered: Boolean?) {
        synchronized(lock) {
            val a = current ?: return
            if (a.phase != JobPhase.PAUSED) return
            a.generation++
            a.checked = false
            a.attempts = 0
            a.backoffIndex = 0
            // Every pack's parts get their tries again, not only the first pack's.
            fun fresh(parts: Map<String, PartRecord>) = parts.mapValues { it.value.copy(hashFailures = 0) }
            setRecord(a, a.record.copy(
                phase = JobPhase.CHECKING, pause = null, wait = null, fail = null, detail = null, needBytes = null, freeBytes = null,
                allowMetered = allowMetered ?: a.record.allowMetered, parts = fresh(a.record.parts),
                others = a.record.others.map { it.copy(parts = fresh(it.parts)) },
            ))
            publish(a, force = true)
        }
    }

    fun allowMetered() {
        synchronized(lock) {
            val a = current ?: return
            if (!a.record.allowMetered) {
                setRecord(a, a.record.copy(allowMetered = true))
                publish(a, force = true)
            }
        }
        meteredTick.value++
    }

    fun cancel() {
        val hadWorker: Boolean
        val a: Active
        synchronized(lock) {
            a = current ?: return
            // READY too: the hand-off has begun (audit F68 part 1), and the folder must not go under the installer
            if (a.phase == JobPhase.READY || a.phase == JobPhase.INSTALLING) return
            a.generation++
            a.cancelled = true
            current = null
            job.value = null
            needsService.value = false
            hadWorker = worker?.isActive == true
            worker?.cancel(Stopped())
        }
        if (hadWorker) http.cancelAll()
        deleteFolders(a) // what an open file still holds is deleted again when the worker has left (run)
        DownloadLog.info("job cancelled") // log-ok: plain text
    }

    fun dismiss() {
        synchronized(lock) {
            val a = current ?: return
            if (a.phase != JobPhase.DONE && a.phase != JobPhase.FAILED) return
            forget(a)
        }
    }

    private fun forget(a: Active) {
        if (a.phase == JobPhase.FAILED) deleteFolders(a)
        current = null
        job.value = null
        needsService.value = false
    }

    // ---------------------------------------------------------------- the worker

    private suspend fun work(a: Active, gen: Int) {
        try {
            when {
                a.phase == JobPhase.INSTALLING -> followInstall(a, gen)
                a.phase == JobPhase.WAITING && (a.record.wait == WaitReason.TRIP_IN_PROGRESS || a.record.wait == WaitReason.INSTALLER_BUSY) ->
                    install(a, gen)
                else -> {
                    if (!a.checked) check(a, gen)
                    download(a, gen)
                    install(a, gen)
                }
            }
        } catch (_: End) {
            // the job's state is set
        }
    }

    /** Throws [Stopped] when the job was stopped, cancelled or replaced since this worker began. */
    private fun checkpoint(a: Active, gen: Int) {
        synchronized(lock) {
            if (current !== a || a.generation != gen || worker?.isCancelled == true) throw Stopped()
        }
    }

    private inline fun <T> transition(a: Active, gen: Int, block: () -> T): T = synchronized(lock) {
        if (current !== a || a.generation != gen) throw Stopped()
        block()
    }

    private fun setPhase(a: Active, gen: Int, phase: JobPhase) = transition(a, gen) {
        if (a.record.phase != phase || a.record.wait != null) {
            setRecord(a, a.record.copy(phase = phase, wait = null))
            a.retryAtMs = null
        }
        publish(a, force = true)
    }

    private fun pauseNow(a: Active, gen: Int, reason: PauseReason, detail: String? = null, need: Long? = null, free: Long? = null): Nothing {
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.PAUSED, wait = null, pause = reason, detail = detail, needBytes = need, freeBytes = free))
            a.retryAtMs = null
            a.checked = false
            publish(a, force = true)
        }
        DownloadLog.info("job ${a.pack.id} paused: $reason") // log-ok: pack id and enum name
        throw End()
    }

    private fun failNow(a: Active, gen: Int, reason: FailReason, detail: String? = null, waitsFor: List<String> = emptyList()): Nothing {
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.FAILED, wait = null, pause = null, fail = reason, detail = detail, waitsFor = waitsFor))
            deleteFailedFiles(a)
            publish(a, force = true)
        }
        DownloadLog.info("job ${a.pack.id} failed: $reason") // log-ok: pack id and enum name
        throw End()
    }

    /** File.usableSpace is 0 for a folder that does not exist: the downloads folder is made first. */
    private fun freeHere(): Long {
        root.mkdirs()
        return freeBytes(root)
    }

    private fun parts(m: Member): List<CatalogPart> = Space.parts(m.pack, m.kind, m.includeOptional)

    private fun url(path: String): String = source.address.resolve(path)

    // ---------------------------------------------------------------- CHECKING

    /**
     * Every pack's manifest is fetched and checked, then the road builds, then inspect and one space
     * check for the whole job: nothing of a part is requested before all of this passed.
     */
    private suspend fun check(a: Active, gen: Int) {
        setPhase(a, gen, JobPhase.CHECKING)
        if (alreadyInstalled(a)) finishDone(a, gen)
        for (m in a.members) {
            val others = installed.installed.value.packs.filter { it.packId == m.pack.id && it.state != m.pack.state }
            if (others.isNotEmpty()) failNow(a, gen, FailReason.LIST_MISMATCH)

            val manifestFile = File(m.folder, "manifest.json")
            if (!fileMatches(manifestFile, m.pack.manifest.bytes, m.pack.manifest.sha256)) {
                val bytes = attempt(a, gen, m, JobPhase.CHECKING) { fetchManifest(a, gen, m) }
                if (bytes.size.toLong() != m.pack.manifest.bytes || sha256(bytes) != m.pack.manifest.sha256) failNow(a, gen, FailReason.LIST_MISMATCH)
                try {
                    writeAtomically(manifestFile, bytes)
                } catch (_: IOException) {
                    pauseNoSpace(a, gen)
                }
            }
            if (!manifestAgrees(m, manifestFile)) failNow(a, gen, FailReason.LIST_MISMATCH)
        }
        checkBuilds(a, gen)

        for (m in todo(a)) {
            val info = try {
                handoff.inspect(m.folder, m.pack.name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failNow(a, gen, FailReason.REJECTED, e.message ?: e.javaClass.simpleName)
            }
            checkpoint(a, gen)
            val held = installed.installed.value.changesHeldBy
            val problems = info.problems.filter { held == null || !it.contains(held) }
            if (problems.isNotEmpty()) {
                val newer = problems.any { it.contains("newer", ignoreCase = true) || it.contains("update the app", ignoreCase = true) }
                failNow(a, gen, if (newer) FailReason.NEEDS_NEWER_APP else FailReason.REJECTED, problems.joinToString("\n"))
            }
            m.info = info
        }
        val need = needBytes(a)
        val free = freeHere()
        if (need > free) pauseNow(a, gen, PauseReason.NO_SPACE, need = need, free = free)
        a.checked = true
    }

    /**
     * The road builds (UpdateRule.waitsFor), at CHECKING before any part is fetched and again just
     * before the hand-off: packs of a build that the states staying beside them are not on end the
     * job, FAILED(OTHER_ROAD_BUILD) with the names to wait for. House numbers alone add no roads.
     */
    private fun checkBuilds(a: Active, gen: Int) {
        if (a.record.kind == JobKind.ADD_OPTIONAL) return
        val set = installed.installed.value
        val ids = a.members.map { it.pack.id }.toSet()
        val rest = set.packs.filter { it.inRoutingSet && it.packId !in ids }.map { it.name }
        val waits = UpdateRule.waitsFor(a.members.map { MemberBuild(it.pack.name, it.pack.packVersion, buildOf(it)) }, set.routing?.graphBuild, rest)
        if (waits.isNotEmpty()) failNow(a, gen, FailReason.OTHER_ROAD_BUILD, waitsFor = waits)
    }

    /**
     * The job's need of free space (2.6). One pack: [Space.exact] with this run's inspect, else
     * [Space.estimate]. Several: [Space.exactAll] or [Space.estimateAll] over the packs not installed yet.
     */
    private fun needBytes(a: Active): Long {
        if (!a.several) {
            val m = a.members[0]
            val onDisk = verifiedBytes(a, m)
            val info = m.info
            return if (info != null) {
                Space.exact(m.pack, m.kind, m.includeOptional, handoff.moves, onDisk, rules.spaceMarginBytes, info)
            } else {
                Space.estimate(m.pack, m.kind, m.includeOptional, handoff.moves, 0, onDisk, rules.spaceMarginBytes)
            }
        }
        val todo = todo(a)
        val choices = todo.map { PackChoice(it.pack, it.kind, it.includeOptional) }
        val onDisk = todo.sumOf { verifiedBytes(a, it) }
        val infos = todo.mapNotNull { it.info }
        return if (infos.size == todo.size) {
            Space.exactAll(choices, onDisk, rules.spaceMarginBytes, infos)
        } else {
            Space.estimateAll(choices, 0, onDisk, rules.spaceMarginBytes)
        }
    }

    private fun pauseNoSpace(a: Active, gen: Int): Nothing =
        pauseNow(a, gen, PauseReason.NO_SPACE, need = needBytes(a), free = freeHere())

    private fun fetchManifest(a: Active, gen: Int, m: Member): ByteArray {
        val r = http.get(PackRequest(url(m.pack.manifest.path)))
        r.use {
            statusCheck(r.status, ok = setOf(200))
            val limit = m.pack.manifest.bytes
            if (r.contentLength != null && r.contentLength > limit) throw BadResponse("a body longer than the catalog says")
            val bytes = CatalogSourceCore.readAtMost(r.body, limit + 1)
            checkpoint(a, gen)
            if (bytes.size > limit) throw BadResponse("a body longer than the catalog says")
            if (bytes.size < limit) throw Retryable("cut short")
            return bytes
        }
    }

    private fun readManifest(file: File): JsonObject? = try {
        Json.parseToJsonElement(file.readText(Charsets.UTF_8).removePrefix("﻿")) as? JsonObject
    } catch (_: Exception) {
        null
    }

    /** The value of the manifest's parts.routing.graph_build key; null when there is no such key. */
    private fun routingBuildKey(manifest: JsonObject): JsonElement? =
        ((manifest["parts"] as? JsonObject)?.get("routing") as? JsonObject)?.get("graph_build")

    /**
     * The road build of [m]: its manifest's when the folder holds one that names it, else its entry's; null when neither
     * does. A manifest whose key holds no road build never gets here: [manifestAgrees] refused it.
     */
    private fun buildOf(m: Member): String? =
        readManifest(File(m.folder, "manifest.json"))?.let { routingBuildKey(it) }?.let { CatalogParser.graphBuild(it) } ?: m.pack.graphBuild

    /**
     * Rule 4 of 2.3: the manifest's pack_id, pack_version (when present), state, osm_snapshot and every chosen part's file,
     * bytes and sha256 equal the catalog's, and so does its road build when the entry and the manifest both name one. A
     * graph_build key that holds no road build (not a string, blank, too long) is a mismatch, never a build left unnamed.
     */
    private fun manifestAgrees(m: Member, file: File): Boolean {
        val o = readManifest(file) ?: return false
        fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (str(o, "pack_id") != m.pack.id || str(o, "state") != m.pack.state || str(o, "osm_snapshot") != m.pack.osmSnapshot) return false
        o["pack_version"]?.let { v -> if ((v as? JsonPrimitive)?.longOrNull != m.pack.packVersion) return false }
        val mp = o["parts"] as? JsonObject ?: return false
        for (part in parts(m)) {
            val p = mp[part.name] as? JsonObject ?: return false
            if (str(p, "file") != part.file) return false
            if ((p["bytes"] as? JsonPrimitive)?.longOrNull != part.bytes) return false
            if (str(p, "sha256")?.lowercase() != part.sha256) return false
        }
        val key = routingBuildKey(o) ?: return true
        val build = CatalogParser.graphBuild(key) ?: return false
        return m.pack.graphBuild == null || build == m.pack.graphBuild
    }

    // ---------------------------------------------------------------- DOWNLOADING and UNPACKING

    private suspend fun download(a: Active, gen: Int) {
        setPhase(a, gen, JobPhase.DOWNLOADING)
        for (m in todo(a)) for (part in parts(m)) ensurePart(a, gen, m, part)
    }

    private fun partsOf(r: JobRecord, m: Member): Map<String, PartRecord> = if (m.index == 0) r.parts else r.others[m.index - 1].parts

    private fun withParts(r: JobRecord, m: Member, parts: Map<String, PartRecord>): JobRecord =
        if (m.index == 0) r.copy(parts = parts) else r.copy(others = r.others.mapIndexed { i, o -> if (i == m.index - 1) o.copy(parts = parts) else o })

    private fun partRecord(a: Active, m: Member, name: String): PartRecord = partsOf(a.record, m)[name] ?: PartRecord()

    private fun updatePart(a: Active, gen: Int, m: Member, name: String, change: (PartRecord) -> PartRecord) = transition(a, gen) {
        val old = partRecord(a, m, name)
        val new = change(old)
        if (new != old) setRecord(a, withParts(a.record, m, partsOf(a.record, m) + (name to new)))
    }

    private suspend fun ensurePart(a: Active, gen: Int, m: Member, part: CatalogPart) {
        val final = File(m.folder, part.file)
        val transferFile = File(m.folder, ".transfer-${part.name}")
        if (!insideFolder(m.folder, final) || !insideFolder(m.folder, transferFile)) failNow(a, gen, FailReason.LIST_MISMATCH)
        val rec = partRecord(a, m, part.name)
        if (rec.verified && final.isFile && final.length() == part.bytes) return
        if (rec.verified) updatePart(a, gen, m, part.name) { it.copy(verified = false, transferVerified = false) }

        while (true) {
            val haveTransfer = partRecord(a, m, part.name).transferVerified && transferFile.isFile && transferFile.length() == part.transfer.bytes
            if (!haveTransfer) {
                if (partRecord(a, m, part.name).transferVerified) updatePart(a, gen, m, part.name) { it.copy(transferVerified = false) }
                val ok = attempt(a, gen, m, JobPhase.DOWNLOADING) { transfer(a, gen, m, part, transferFile) }
                if (!ok) {
                    damaged(a, gen, m, part, transferFile, final)
                    continue
                }
                updatePart(a, gen, m, part.name) { it.copy(transferVerified = true) }
            }
            if (part.transfer.encoding == "identity") {
                try {
                    if (final.exists()) final.delete()
                    if (!transferFile.renameTo(final)) throw IOException("rename failed")
                } catch (_: IOException) {
                    pauseNoSpace(a, gen)
                }
                partDone(a, gen, m, part)
                return
            }
            val ok = unpack(a, gen, part, transferFile, final)
            if (ok) {
                transferFile.delete()
                partDone(a, gen, m, part)
                setPhase(a, gen, JobPhase.DOWNLOADING)
                return
            }
            damaged(a, gen, m, part, transferFile, final)
        }
    }

    private fun partDone(a: Active, gen: Int, m: Member, part: CatalogPart) {
        transition(a, gen) {
            val p = partRecord(a, m, part.name).copy(verified = true, transferVerified = true)
            val r = withParts(a.record, m, partsOf(a.record, m) + (part.name to p))
            setRecord(a, r.copy(deathsWithoutProgress = 0, bytesAtLastDeath = onDiskBytes(a)))
            a.currentPart = null
            a.partial = null
            publish(a, force = true)
        }
    }

    /** A hash mismatch: once more from 0, then PAUSED(DAMAGED) with that part's files deleted. */
    private fun damaged(a: Active, gen: Int, m: Member, part: CatalogPart, transferFile: File, final: File) {
        transferFile.delete()
        final.delete()
        a.partial = null
        val failures = partRecord(a, m, part.name).hashFailures + 1
        updatePart(a, gen, m, part.name) { it.copy(hashFailures = failures, transferVerified = false, verified = false, etag = null) }
        DownloadLog.info("part ${part.name} of ${m.pack.id} arrived damaged ($failures)") // log-ok: part name, pack id, count
        if (failures > rules.hashRetries) pauseNow(a, gen, PauseReason.DAMAGED)
        transition(a, gen) { publish(a, force = true) }
    }

    /**
     * One network attempt with the retry rules of 1.4 and 6.4: waits for a usable network first;
     * network errors, timeouts, 5xx and 429 wait with back-off (reset after any byte gained) until
     * max_attempts_without_progress attempts gained nothing.
     */
    private suspend fun <T> attempt(a: Active, gen: Int, m: Member, phase: JobPhase, block: () -> T): T {
        while (true) {
            awaitNetwork(a, gen, phase)
            checkpoint(a, gen)
            val receivedBefore = a.received
            val failure: Exception = try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            checkpoint(a, gen) // a pause or cancel shows up here as the cancelled call's IOException
            when (failure) {
                is ClockProblem -> pauseNow(a, gen, PauseReason.CLOCK)
                is NetworkRuleRefused -> pauseNow(a, gen, PauseReason.BAD_RESPONSE, failure.message)
                is BadResponse -> pauseNow(a, gen, PauseReason.BAD_RESPONSE, failure.rule)
                is LocalWriteFailed -> pauseNoSpace(a, gen)
                is Gone -> gone(a, gen, m) // switches, fails, or returns when the list could not be fetched again or still names this build
                is IOException -> Unit
                else -> throw failure
            }
            if (a.received > receivedBefore) {
                // Bytes were gained: the count and the back-off start again, and this attempt does not count.
                a.attempts = 0
                a.backoffIndex = 0
            } else {
                a.attempts++
            }
            DownloadLog.info("attempt ${a.attempts} for ${m.pack.id} failed: ${failure.javaClass.simpleName}") // log-ok: count, pack id, exception class name
            if (a.attempts >= rules.maxAttemptsWithoutProgress) pauseNow(a, gen, PauseReason.SERVER_UNREACHABLE)
            if (!usable(network.value, a)) continue // the next round waits for the network
            val seconds = rules.retryBackoffS[minOf(a.backoffIndex, rules.retryBackoffS.size - 1)]
            a.backoffIndex++
            transition(a, gen) {
                setRecord(a, a.record.copy(phase = JobPhase.WAITING, wait = WaitReason.RETRYING))
                a.retryAtMs = clock() + seconds * 1000L
                publish(a, force = true)
            }
            delay(seconds * 1000L)
            setPhase(a, gen, phase)
        }
    }

    private fun usable(s: NetworkState, a: Active) = s.connected && (s.unmetered || a.record.allowMetered)

    private suspend fun awaitNetwork(a: Active, gen: Int, phase: JobPhase) {
        if (usable(network.value, a)) return
        fun reason(s: NetworkState) = if (!s.connected) WaitReason.NO_NETWORK else WaitReason.NOT_UNMETERED
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.WAITING, wait = reason(network.value)))
            a.retryAtMs = null
            publish(a, force = true)
        }
        val ok = withTimeoutOrNull(rules.waitForNetworkMaxMin * 60_000L) {
            combine(network, meteredTick) { s, _ -> s }.first { s ->
                val good = usable(s, a)
                if (!good) transition(a, gen) {
                    if (a.record.wait != reason(s)) {
                        setRecord(a, a.record.copy(wait = reason(s)))
                        publish(a, force = true)
                    }
                }
                good
            }
        }
        if (ok == null) pauseNow(a, gen, PauseReason.SYSTEM_STOPPED)
        a.attempts = 0
        a.backoffIndex = 0
        setPhase(a, gen, phase)
    }

    private fun statusCheck(status: Int, ok: Set<Int>) {
        when {
            status in ok -> Unit
            status == 404 || status == 410 -> throw Gone()
            status == 429 || status in 500..599 -> throw Retryable("HTTP $status")
            else -> throw BadResponse("HTTP $status")
        }
    }

    /**
     * One transfer attempt of [part] into [file] (2.4); true when the whole file is there with the
     * catalog's SHA-256, false on a mismatch. A transfer cut short keeps its bytes and throws.
     */
    private fun transfer(a: Active, gen: Int, m: Member, part: CatalogPart, file: File): Boolean {
        val size = part.transfer.bytes
        var restarts = 0
        transition(a, gen) {
            a.currentPart = part.name
            publish(a, force = true)
        }
        while (true) {
            var have = if (file.isFile) file.length() else 0L
            if (have > size) {
                file.delete()
                have = 0
            }
            val digest = prefixDigest(a, gen, file, have)
            val etag = partRecord(a, m, part.name).etag
            val r = http.get(PackRequest(url(part.transfer.path), rangeFrom = have, ifMatch = if (have > 0) etag else null))
            var startOver = false
            r.use {
                when (r.status) {
                    206 -> when {
                        have == 0L -> throw BadResponse("a 206 that was not asked for")
                        r.rangeStart != have -> throw BadResponse("a 206 that does not start where asked")
                        etag != null && r.etag != null && r.etag != etag -> startOver = true
                    }
                    200 -> if (have > 0) {
                        have = 0
                        digest.reset()
                    }
                    416 -> if (!(have == size && r.totalLength == size)) startOver = true
                    412 -> startOver = true
                    else -> statusCheck(r.status, ok = emptySet())
                }
                if (startOver) return@use
                if (r.status == 416) return@use
                if (r.etag != etag) updatePart(a, gen, m, part.name) { it.copy(etag = r.etag) }
                val remaining = size - have
                if (r.contentLength != null && r.contentLength > remaining) throw BadResponse("a body longer than the catalog says")
                have = stream(a, gen, r.body, file, have, remaining, digest)
            }
            if (startOver) {
                restarts++
                if (restarts > 3) throw BadResponse("the file keeps changing on the server")
                file.delete()
                a.partial = null
                updatePart(a, gen, m, part.name) { it.copy(etag = null) }
                continue
            }
            if (have < size) throw Retryable("cut short")
            a.partial = null
            val ok = digest.digest().toHex() == part.transfer.sha256
            return ok
        }
    }

    /** SHA-256 over the first [have] bytes of [file] (2.4: re-hash them), from memory when this run hashed them already. */
    private fun prefixDigest(a: Active, gen: Int, file: File, have: Long): MessageDigest {
        val kept = a.partial
        if (kept != null && kept.first == file.path && kept.second == have) return kept.third.clone() as MessageDigest
        val d = MessageDigest.getInstance("SHA-256")
        if (have > 0) {
            FileInputStream(file).use { input ->
                val buf = ByteArray(rules.bufferBytes)
                var left = have
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    d.update(buf, 0, n)
                    left -= n
                    checkpoint(a, gen)
                }
            }
        }
        return d
    }

    private fun stream(a: Active, gen: Int, body: java.io.InputStream, file: File, start: Long, remaining: Long, digest: MessageDigest): Long {
        var have = start
        var written = 0L
        var sinceSync = 0L
        val buf = ByteArray(rules.bufferBytes)
        val out = try {
            if (start == 0L) FileOutputStream(file, false) else FileOutputStream(file, true)
        } catch (e: IOException) {
            throw LocalWriteFailed(e)
        }
        out.use {
            try {
                while (true) {
                    if (!usable(network.value, a)) throw Retryable("network lost")
                    val n = body.read(buf)
                    if (n < 0) break
                    checkpoint(a, gen)
                    val take = minOf(n.toLong(), remaining - written).toInt()
                    if (take > 0) {
                        try {
                            EngineHooks.beforeWrite?.invoke(file, have)
                            out.write(buf, 0, take)
                        } catch (e: IOException) {
                            throw LocalWriteFailed(e)
                        }
                        digest.update(buf, 0, take)
                        have += take
                        written += take
                        sinceSync += take
                        a.received += take
                        a.partial = Triple(file.path, have, digest.clone() as MessageDigest)
                        if (sinceSync >= rules.syncEveryBytes) {
                            syncQuietly(out)
                            sinceSync = 0
                            progressSynced(a, gen)
                        }
                        progress(a, gen)
                    }
                    if (take < n) throw BadResponse("a body longer than the catalog says")
                }
            } finally {
                syncQuietly(out)
            }
        }
        return have
    }

    private fun syncQuietly(out: FileOutputStream) {
        try {
            out.flush()
            out.fd.sync()
        } catch (e: IOException) {
            throw LocalWriteFailed(e)
        }
    }

    /** The count of deaths goes back to 0 when the job has gained sync_every_bytes on disk (5.2). */
    private fun progressSynced(a: Active, gen: Int) = transition(a, gen) {
        if (a.record.deathsWithoutProgress > 0 && onDiskBytes(a) - a.record.bytesAtLastDeath >= rules.syncEveryBytes) {
            setRecord(a, a.record.copy(deathsWithoutProgress = 0, bytesAtLastDeath = onDiskBytes(a)))
        }
    }

    /** Inflates a gzip transfer file into the part file, hashing the output; false on a mismatch or a broken stream. */
    private fun unpack(a: Active, gen: Int, part: CatalogPart, transferFile: File, final: File): Boolean {
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.UNPACKING, wait = null))
            a.currentPart = part.name
            publish(a, force = true)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var complete = false
        try {
            GZIPInputStream(FileInputStream(transferFile), rules.bufferBytes).use { input ->
                val out = try {
                    FileOutputStream(final, false)
                } catch (e: IOException) {
                    throw LocalWriteFailed(e)
                }
                out.use {
                    val buf = ByteArray(rules.bufferBytes)
                    var sinceSync = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        checkpoint(a, gen)
                        total += n
                        if (total > part.bytes) return false
                        try {
                            EngineHooks.beforeWrite?.invoke(final, total - n)
                            out.write(buf, 0, n)
                        } catch (e: IOException) {
                            throw LocalWriteFailed(e)
                        }
                        digest.update(buf, 0, n)
                        sinceSync += n
                        if (sinceSync >= rules.syncEveryBytes) {
                            syncQuietly(out)
                            sinceSync = 0
                        }
                        EngineHooks.afterInflate?.invoke(part.name, total)
                    }
                    syncQuietly(out)
                }
            }
            complete = total == part.bytes && digest.digest().toHex() == part.sha256
            return complete
        } catch (_: ZipException) {
            return false
        } catch (_: java.io.EOFException) {
            return false
        } catch (e: LocalWriteFailed) {
            final.delete()
            throw e
        } catch (e: IOException) {
            // Reading our own verified transfer file failed: treat it as damaged.
            return false
        } finally {
            if (!complete) final.delete()
        }
    }

    // ---------------------------------------------------------------- 404 and 410

    /**
     * 404 or 410 for a file of [m]: fetch the list again; switch to a newer build of the same pack, or fail. Returns when
     * the list could not be fetched, and when it still names this very build (0.1.44, audit F68: a file missing for a
     * moment; the attempt counts as a server error, with its back-off). A job of several does not switch builds: it
     * fails, NO_LONGER_OFFERED.
     */
    private suspend fun gone(a: Active, gen: Int, m: Member) {
        catalogs.refresh(force = true)
        checkpoint(a, gen)
        val catalog = (catalogs.state.value as? CatalogState.Ready)?.takeIf { !it.view.fromCache }?.view?.catalog ?: return
        if (catalog.packs.any { it.id == m.pack.id && it.packVersion == m.pack.packVersion }) return
        val newer = catalog.packs.firstOrNull { it.id == m.pack.id && it.packVersion > m.pack.packVersion }
        if (newer == null || a.record.kind == JobKind.ADD_OPTIONAL || a.several) failNow(a, gen, FailReason.NO_LONGER_OFFERED)
        transition(a, gen) {
            val r = a.record
            a.generation++
            a.cancelled = true
            val next = newActive(listOf(PackChoice(newer, r.kind, r.includeOptional)), r.allowMetered, r.firstRun)
            if (next == null) {
                a.cancelled = false
                setRecord(a, r.copy(phase = JobPhase.FAILED, fail = FailReason.NO_LONGER_OFFERED, wait = null))
                deleteFailedFiles(a)
                publish(a, force = true)
            } else {
                current = next
                publish(next, force = true)
                DownloadLog.info("job ${a.pack.id} switched to build ${newer.packVersion}") // log-ok: pack id and a number
            }
        }
        deleteFolders(a)
        throw End()
    }

    // ---------------------------------------------------------------- READY and INSTALLING

    private suspend fun install(a: Active, gen: Int) {
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.READY, wait = null))
            a.currentPart = null
            publish(a, force = true)
        }
        checkBuilds(a, gen)
        if (installed.installed.value.changesHeldBy != null) waitFor(a, gen, WaitReason.TRIP_IN_PROGRESS)
        val todo = todo(a)
        if (todo.isEmpty()) finishDone(a, gen)
        val before = installed.install.value
        val started = when {
            a.record.kind == JobKind.ADD_OPTIONAL -> handoff.startAddOptional(a.folder, a.pack.name)
            !a.several -> handoff.start(a.folder, a.pack.name, a.record.includeOptional)
            else -> handoff.startAll(todo.map { FolderInstall(PackFolder(it.pack.name, it.folder.absolutePath), it.includeOptional) })
        }
        if (!started) {
            waitFor(a, gen, if (installed.installed.value.changesHeldBy != null) WaitReason.TRIP_IN_PROGRESS else WaitReason.INSTALLER_BUSY)
        }
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.INSTALLING))
            publish(a, force = true)
        }
        followInstall(a, gen, before)
    }

    private fun waitFor(a: Active, gen: Int, reason: WaitReason): Nothing {
        transition(a, gen) {
            setRecord(a, a.record.copy(phase = JobPhase.WAITING, wait = reason))
            publish(a, force = true)
        }
        throw End()
    }

    private suspend fun followInstall(a: Active, gen: Int, before: InstallStatus? = null) {
        var sawRunning = false
        val end = installed.install.first { s ->
            when (s) {
                is InstallStatus.Running -> {
                    sawRunning = true
                    transition(a, gen) {
                        a.installStep = s.step
                        a.installDone = s.doneBytes
                        a.installTotal = s.totalBytes
                        publish(a, force = false)
                    }
                    false
                }
                InstallStatus.Idle -> sawRunning
                else -> sawRunning || before == null || s != before
            }
        }
        withContext(NonCancellable) {
            when (end) {
                is InstallStatus.Done, InstallStatus.Idle -> {
                    if (end is InstallStatus.Done) installed.dismissInstallResult()
                    if (end is InstallStatus.Idle && !alreadyInstalled(a)) {
                        pauseNow(a, gen, PauseReason.USER)
                    }
                    finishDone(a, gen)
                }
                is InstallStatus.Failed -> {
                    installed.dismissInstallResult()
                    val need = needBytes(a)
                    val free = freeHere()
                    if (free < need) pauseNow(a, gen, PauseReason.NO_SPACE, end.message, need, free)
                    failNow(a, gen, FailReason.REJECTED, end.message)
                }
                is InstallStatus.Cancelled -> {
                    installed.dismissInstallResult()
                    pauseNow(a, gen, PauseReason.USER)
                }
                is InstallStatus.Running -> Unit
            }
        }
    }

    private fun finishDone(a: Active, gen: Int): Nothing {
        transition(a, gen) {
            deleteFolders(a)
            a.record = a.record.copy(phase = JobPhase.DONE, wait = null, pause = null, fail = null)
            a.installStep = null
            publish(a, force = true)
        }
        DownloadLog.info("job ${a.pack.id} done") // log-ok: pack id
        throw End()
    }

    // ---------------------------------------------------------------- helpers

    /** Every pack of the job is installed at its pack_version or newer, with every part it chose. */
    private fun alreadyInstalled(a: Active): Boolean = a.members.all { installedAt(it) }

    private fun installedAt(m: Member): Boolean {
        val p = installed.installed.value.packs.firstOrNull { it.packId == m.pack.id && it.state == m.pack.state } ?: return false
        if (m.kind == JobKind.ADD_OPTIONAL) return p.packVersion == m.pack.packVersion && p.addressesFile != null
        val versionOk = p.packVersion?.let { it >= m.pack.packVersion } ?: (p.osmSnapshot >= m.pack.osmSnapshot)
        val wantsOptional = m.includeOptional && m.pack.parts.any { it.optional }
        return versionOk && (!wantsOptional || p.addressesFile != null)
    }

    /** The packs still to download and hand over: a job of several skips a state already installed at its version. */
    private fun todo(a: Active): List<Member> = if (a.several) a.members.filter { !installedAt(it) } else a.members

    /** Bytes of the chosen transfer files on disk now (JobProgress.doneBytes), every pack's, the manifests included. */
    private fun onDiskBytes(a: Active): Long = a.members.sumOf { onDiskBytes(a, it) }

    private fun onDiskBytes(a: Active, m: Member): Long {
        var sum = if (File(m.folder, "manifest.json").isFile) m.pack.manifest.bytes else 0L
        for (part in parts(m)) {
            val rec = partRecord(a, m, part.name)
            val final = File(m.folder, part.file)
            val t = File(m.folder, ".transfer-${part.name}")
            sum += when {
                rec.verified && final.isFile -> part.transfer.bytes
                t.isFile -> minOf(t.length(), part.transfer.bytes)
                else -> 0L
            }
        }
        return sum
    }

    /** Unpacked bytes already in [m]'s folder and verified (D of 2.6). */
    private fun verifiedBytes(a: Active, m: Member): Long {
        var sum = if (File(m.folder, "manifest.json").isFile) m.pack.manifest.bytes else 0L
        for (part in parts(m)) {
            if (partRecord(a, m, part.name).verified && File(m.folder, part.file).isFile) sum += part.bytes
        }
        return sum
    }

    private fun setRecord(a: Active, r: JobRecord) {
        a.record = r
        persist(a)
    }

    private fun persist(a: Active) {
        if (a.record.phase == JobPhase.DONE || a.cancelled) return
        try {
            a.folder.mkdirs()
            JobRecord.write(a.folder, a.record)
        } catch (e: IOException) {
            DownloadLog.info("job.json not written: ${e.javaClass.simpleName}") // log-ok: exception class name
        }
    }

    private fun progress(a: Active, gen: Int) {
        val now = System.nanoTime()
        if (now - a.lastPublishNs < rules.progressEveryMs * 1_000_000L) return
        transition(a, gen) { publish(a, force = false) }
    }

    /** Builds the public job from [a] (under [lock]). */
    private fun publish(a: Active, force: Boolean) {
        if (current !== a) return
        val now = System.nanoTime()
        if (!force && now - a.lastPublishNs < rules.progressEveryMs * 1_000_000L) return
        a.lastPublishNs = now
        var total = 0L
        var done = 0L
        for (m in a.members) {
            val bytes = m.pack.manifest.bytes + parts(m).sumOf { it.transfer.bytes }
            total += bytes
            done += if (a.record.phase == JobPhase.DONE || (a.several && installedAt(m))) bytes else onDiskBytes(a, m)
        }
        val moving = a.record.phase == JobPhase.DOWNLOADING
        if (moving) {
            a.samples.addLast(now to done)
            while (a.samples.size > 2 && now - a.samples.first().first > rules.speedWindowS * 1_000_000_000L) a.samples.removeFirst()
        } else {
            a.samples.clear()
        }
        val speed = if (moving && a.samples.size >= 2) {
            val (t0, b0) = a.samples.first()
            val dt = now - t0
            if (dt >= 1_000_000_000L && done > b0) (done - b0) * 1_000_000_000L / dt else null
        } else null
        val r = a.record
        val j = DownloadJob(
            packId = a.pack.id,
            packVersion = a.pack.packVersion,
            name = a.pack.name,
            state = a.pack.state,
            osmSnapshot = a.pack.osmSnapshot,
            kind = r.kind,
            includeOptional = r.includeOptional,
            allowMetered = r.allowMetered,
            firstRun = r.firstRun,
            phase = r.phase,
            progress = JobProgress(done, total, a.currentPart, speed),
            wait = if (r.phase == JobPhase.WAITING) r.wait else null,
            retryAtMs = if (r.phase == JobPhase.WAITING && r.wait == WaitReason.RETRYING) a.retryAtMs else null,
            pause = if (r.phase == JobPhase.PAUSED) r.pause else null,
            fail = if (r.phase == JobPhase.FAILED) r.fail else null,
            detail = if (r.phase == JobPhase.PAUSED || r.phase == JobPhase.FAILED) r.detail else null,
            needBytes = if (r.pause == PauseReason.NO_SPACE && r.phase == JobPhase.PAUSED) r.needBytes else null,
            freeBytes = if (r.pause == PauseReason.NO_SPACE && r.phase == JobPhase.PAUSED) r.freeBytes else null,
            installStep = if (r.phase == JobPhase.INSTALLING) a.installStep else null,
            installDoneBytes = if (r.phase == JobPhase.INSTALLING) a.installDone else 0,
            installTotalBytes = if (r.phase == JobPhase.INSTALLING) a.installTotal else 0,
            packs = if (a.several) a.members.map { JobPack(it.pack.id, it.pack.name, it.pack.state, it.kind) } else emptyList(),
            waitsFor = if (r.phase == JobPhase.FAILED && r.fail == FailReason.OTHER_ROAD_BUILD) r.waitsFor else emptyList(),
        )
        job.value = j
        needsService.value = needsService(j)
    }

    private fun needsService(j: DownloadJob): Boolean = when (j.phase) {
        JobPhase.CHECKING, JobPhase.DOWNLOADING, JobPhase.UNPACKING, JobPhase.READY, JobPhase.INSTALLING -> true
        JobPhase.WAITING -> j.wait == WaitReason.NO_NETWORK || j.wait == WaitReason.NOT_UNMETERED || j.wait == WaitReason.RETRYING
        else -> false
    }

    private fun folderName(p: CatalogPack) = "${p.id}-${p.packVersion}"

    private fun insideRoot(f: File): Boolean = insideFolder(root, f)

    private fun insideFolder(folder: File, f: File): Boolean {
        val base = folder.canonicalFile.toPath()
        val target = f.canonicalFile.toPath()
        return target.startsWith(base) && target != base
    }

    private fun deleteAllBut(folder: File, keep: String) {
        folder.listFiles()?.forEach { if (it.name != keep) it.deleteRecursively() }
    }

    /**
     * Deletes the job's folders but [spare], the first pack's (it holds job.json) first: a kill in
     * between leaves folders without a record, which [recover] deletes, never a record that names
     * missing folders.
     */
    private fun deleteFolders(a: Active, spare: Collection<File> = emptyList()) {
        for (m in a.members) if (m.folder !in spare) m.folder.deleteRecursively()
    }

    /** FAILED: job.json stays in the first pack's folder until dismiss; every other file of the job goes. */
    private fun deleteFailedFiles(a: Active) {
        deleteAllBut(a.folder, JobRecord.FILE)
        for (m in a.members.drop(1)) m.folder.deleteRecursively()
    }

    private fun fileMatches(f: File, bytes: Long, sha: String): Boolean =
        f.isFile && f.length() == bytes && sha256(f.readBytes()) == sha

    private fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Suppress("unused")
    private suspend fun stillActive() = currentCoroutineContext().isActive
}
