package io.github.spysyweeb.beamline.installed

import io.github.spysyweeb.beamline.api.data.ArchiveInfo
import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.InstallStep
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackArchive
import io.github.spysyweeb.beamline.api.data.PackFolder
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.packs.InstallRecord
import io.github.spysyweeb.beamline.packs.InstallRules
import io.github.spysyweeb.beamline.packs.InstalledPack
import io.github.spysyweeb.beamline.packs.PackManifest
import io.github.spysyweeb.beamline.packs.PackScanner
import io.github.spysyweeb.beamline.packs.PartFile
import io.github.spysyweeb.beamline.packs.Readers
import io.github.spysyweeb.beamline.packs.TarFormatException
import io.github.spysyweeb.beamline.packs.TarReader
import io.github.spysyweeb.beamline.routing.packs.PackException
import io.github.spysyweeb.beamline.routing.packs.PackSource
import io.github.spysyweeb.beamline.routing.packs.RoutingPackManager
import io.github.spysyweeb.beamline.routing.packs.RoutingPackManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit

/** An install that failed with a message for the screen; the installed packs are as they were. */
internal class InstallFailure(message: String) : Exception(message)

/** Thrown by a test's fault hook to stop a change where a killed process would stop (tests only). */
internal class SimulatedCrash(val point: String) : Error("simulated crash at $point")

/**
 * The work behind [InstalledLibrary] (docs/architecture.md 2.2, 5.1 P; docs/architecture-downloads.md
 * 6.6): one install and removal flow for the four parts of a format-3 pack, the merged routing tile
 * set, the generations, the hold during guidance and the recovery of a change a killed process left
 * half done.
 *
 * Every file change runs on [io] under [files] (one at a time; [RoutingPackManager] is not
 * thread-safe), so a refresh waits for a running install. The hold and the busy flag are guarded by
 * [lock], so "refused while held" and "holdChanges is null while an install runs" are exact.
 *
 * Crash safety. An install of one pack or of several stages every part of each pack in a
 * `.staging-<id>-<n>` of its own and verifies it (SHA-256); a download folder's staging first gets
 * [MOVED_FROM], the folder's path. Then a preliminary install record (routing_merged false) in each
 * staging, ONE merge of all their routing tiles (the routing commit), and per staging: the staged
 * routing.tar and the marker deleted, the final record, the rename into place. Undoing a staging
 * ([undo]) gives its moved parts back to the download folder its marker names when that folder
 * still holds the same manifest, and deletes it. A failure before the merge call undoes every
 * staging; a failure from the merge call on undoes them too unless the routing manager says its
 * commit happened (the merge returned, or [RoutingPackManager.recover] applied a commit on disk);
 * then, and after a kill, the disk decides ([settle]): a staging whose routing commit happened (its
 * routing.json is the routing set's manifest of that state) is rolled forward; any other is
 * undone; while a change of the routing set is still pending nothing is touched.
 * [cleanUp] (every refresh and before every change) settles every staging that way; it restores a
 * pack moved aside for an update when nothing replaced it; it finishes a removal (`.removing-*`:
 * routing uninstalled, folder deleted); and it uninstalls the routing states no folder owns any
 * more, all in one rewrite of the set; last it brings the route engine's settings file up to date
 * ([renewEngineSettings]). A pack folder (or a staged install being rolled forward)
 * owns the state whose road list it holds ([ownedStates]), whatever else in it is damaged: roads
 * only come back with a new download. A roll forward that fails keeps its staging folder and is
 * tried again by the next [cleanUp]; what could not be repaired is listed in [InstalledSet.issues].
 *
 * Damage. A search or address file that fails its quick check switches off that part alone: the
 * state stays listed with its map and its roads, and an issue says to install it again. A pack
 * folder the scanner refuses is listed as an issue only; its roads stay in the set until states of
 * another road build arrive ([unlistedStates]).
 *
 * While changes are held (a trip, 2.2 rule 4) nothing changes under the trip: a [refresh] changes no
 * file and publishes no new generation (only the very first scan is published); a repair it found
 * waiting runs, with a rescan, as soon as the last hold is released. A repair takes the busy flag
 * like any change, so [holdChanges] is null while one runs.
 */
internal class InstalledCore(
    private val packsDir: File,
    routingDir: File,
    private val readers: Readers,
    private val rules: InstallRules,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val freeBytes: (File) -> Long,
    private val now: () -> Instant = Instant::now,
    /** Tests: the [faultHook] in place before the first scan starts. */
    initialFaultHook: (String) -> Unit = {},
) {
    val routing = RoutingPackManager(routingDir, VALHALLA_VERSION, verifyTarHash = false, freeSpace = freeBytes)
    private val scanner = PackScanner(packsDir, readers)
    private val files = Mutex()
    private val lock = Any()
    private var busy = false
    private val holds = LinkedHashMap<Any, String>()
    private var job: Job? = null

    /** A rescan or repair found while changes were held waits for the last hold's release. Under [lock]. */
    private var afterHold = false

    /**
     * A change whose view could not be published ([publishCommitted]) or looks the same
     * ([renewEngineSettings]): the next scan publishes one. Under [lock].
     */
    private var unpublished = false

    /** What the last [cleanUp] could not repair: folder (or "routing/<state>") -> reason. Under [files]. */
    private val repairIssues = LinkedHashMap<String, String>()

    val installed = MutableStateFlow(InstalledSet())
    val install = MutableStateFlow<InstallStatus>(InstallStatus.Idle)

    /**
     * Tests: called at "before-move" (before each part of a download folder is moved, the way back
     * written), "staged", "routing-committed", "before-rename", "between-renames" (after the first
     * rename of several), "removal-aside" and "roll-forward" (when [settle] finishes a staged
     * install, before it is renamed into place).
     */
    @Volatile
    var faultHook: (String) -> Unit = initialFaultHook

    /**
     * The first scan (and the recovery of a change a killed process left half done) starts at
     * once, so `installed.scanned` turns true without the caller's first refresh. [refresh] waits
     * for it, so a refresh always ends with the newest view published.
     */
    private val firstScan: Job = scope.launch { runCatching { scanAndRecover() } }

    // ------------------------------------------------------------------ hold and busy

    fun holdChanges(reason: String): AutoCloseable? {
        val token = Any()
        synchronized(lock) {
            if (busy) return null
            holds[token] = reason
            publishHold()
        }
        return AutoCloseable {
            var rescan = false
            synchronized(lock) {
                if (holds.remove(token) != null) {
                    publishHold()
                    if (holds.isEmpty() && afterHold) {
                        afterHold = false
                        rescan = true
                    }
                }
            }
            // what a refresh found during the trip: repaired and published now
            if (rescan) scope.launch { runCatching { scanAndRecover() } }
        }
    }

    /** The hold is not a change of the installed data: the generation stays. Call under [lock]. */
    private fun publishHold() {
        val by = holds.values.firstOrNull()
        val cur = installed.value
        if (cur.changesHeldBy != by) installed.value = cur.copy(changesHeldBy = by)
    }

    private fun heldBy(): String? = synchronized(lock) { holds.values.firstOrNull() }

    /** Takes the busy flag unless changes are held or one runs; false when it could not. */
    private fun takeBusy(): Boolean = synchronized(lock) {
        if (busy || holds.isNotEmpty()) false else {
            busy = true
            true
        }
    }

    private fun dropBusy() = synchronized(lock) { busy = false }

    // ------------------------------------------------------------------ refresh and the view

    suspend fun refresh() {
        firstScan.join()
        scanAndRecover()
    }

    private suspend fun scanAndRecover() {
        files.withLock {
            withContext(io) {
                if (needsRepair() && takeBusyForRepair()) {
                    try {
                        cleanUp()
                    } finally {
                        dropBusy()
                    }
                }
                publishScan()
            }
        }
    }

    /**
     * The busy flag for a repair found by a rescan. Refused while changes are held (the repair
     * waits for the release, class comment) or while a change is about to run (it repairs first).
     */
    private fun takeBusyForRepair(): Boolean = synchronized(lock) {
        when {
            holds.isNotEmpty() -> {
                afterHold = true
                false
            }
            busy -> false
            else -> {
                busy = true
                true
            }
        }
    }

    /** Whether [cleanUp] has anything to do (read only). Call under [files]. */
    private fun needsRepair(): Boolean {
        if (routing.hasPendingChange()) return true
        val hidden = packsDir.listFiles { f -> f.isDirectory && (f.name.startsWith(STAGING) || f.name.startsWith(OLD) || f.name.startsWith(REMOVING)) }
        if (!hidden.isNullOrEmpty()) return true
        return runCatching { orphanStates().isNotEmpty() || routing.engineConfigOutdated() }.getOrDefault(false)
    }

    /**
     * Publishes the installed packs as found on disk: after a change ([changed]: an install,
     * update or removal, which replaced files even when the view looks the same) always a new
     * generation; after a rescan only when something differs (or for the first scan), and not
     * while changes are held (the view stays as the trip found it until the release). Call under
     * [files].
     */
    private fun publishScan(changed: Boolean = false) {
        val (packs, routingSet, issues) = view()
        synchronized(lock) {
            val cur = installed.value
            val differs = changed || unpublished || !cur.scanned || cur.packs != packs || cur.routing != routingSet || cur.issues != issues
            if (!differs) return
            if (!changed && cur.scanned && holds.isNotEmpty()) {
                afterHold = true
                return
            }
            installed.value = InstalledSet(cur.generation + 1, true, packs, routingSet, issues, holds.values.firstOrNull())
            unpublished = false
        }
    }

    private data class View(val packs: List<PackInfo>, val routing: RoutingSet?, val issues: List<PackIssue>)

    private fun view(): View {
        packsDir.mkdirs()
        val scan = scanner.scan()
        val issues = repairIssues.map { (folder, why) -> PackIssue(folder, why) }.toMutableList()
        // A routing folder that cannot be read at all must not stop the scan: the packs are listed
        // without a routing set, and the issue says why.
        val routingStates = try {
            routing.installed()
        } catch (e: Exception) {
            issues += PackIssue(ROUTING_ISSUE, "the route planner's files cannot be read (${e::class.simpleName})")
            emptyMap()
        }
        if (routing.engineConfigOutdated()) issues += PackIssue(ROUTING_ISSUE, "the route planner does not have the settings of this version of Beamline")
        for (p in scan.problems) {
            issues += PackIssue(p.folder, p.reason)
            val dir = File(packsDir, p.folder)
            if (readRecord(dir)?.routingMerged == true && ownedStates(listOf(dir), routingStates).isEmpty()) issues += PackIssue(p.folder, NOT_IN_SET)
        }
        val packs = mutableListOf<PackInfo>()
        val inSet = mutableListOf<Pair<InstalledPack, RoutingPackManifest>>()
        for (p in scan.packs) {
            val rm = routingIndexOf(p.dir, p.manifest)
            val merged = p.install?.routingMerged == true && rm != null && routingStates[rm.state]?.text == rm.text
            if (p.install?.routingMerged == true && !merged) {
                issues += PackIssue(p.dir.name, NOT_IN_SET)
            }
            // the screens tell these issues by their first words, "search part" and "addresses part"
            for (part in p.partProblems.keys) {
                issues += PackIssue(p.dir.name, "$part part ${p.manifest.allParts.getValue(part).file}: $INSTALL_AGAIN")
            }
            if (merged && rm != null) inSet += p to rm
            packs += info(p, merged)
        }
        val routingSet = if (routingStates.isEmpty()) null else RoutingSet(
            engineConfigFile = routing.engineConfigFile.absolutePath,
            graphBuild = routingStates.values.first().graphBuild,
            valhallaVersion = routingStates.values.first().valhallaVersion ?: VALHALLA_VERSION,
            states = inSet.map { it.first.manifest.state }.sorted(),
            level2Tiles = routingStates.values.flatMap { m -> m.tiles.mapNotNull { level2Id(it.path) } }.toSet(),
        )
        return View(packs.sortedBy { it.packId }, routingSet, issues.sortedBy { it.folder })
    }

    private fun info(p: InstalledPack, merged: Boolean): PackInfo {
        val m = p.manifest
        val absent = p.install?.absentParts(m).orEmpty()
        val skipped = p.install?.skippedParts.orEmpty().filter { it in PackManifest.OPTIONAL_PARTS }
        val search = m.search
        val searchProblem = when {
            search == null -> null
            else -> p.partProblems[PackManifest.SEARCH] ?: readers.partProblem(m, PackManifest.SEARCH)?.let { "search part is $it" } ?: searchKeyProblem(m)
        }
        val addresses = m.addresses?.takeIf {
            PackManifest.ADDRESSES !in absent && PackManifest.ADDRESSES !in p.partProblems && readers.partProblem(m, PackManifest.ADDRESSES) == null
        }
        return PackInfo(
            packId = m.packId,
            name = m.name,
            state = m.state,
            osmSnapshot = m.osmSnapshot,
            bounds = Bounds.of(m.bounds),
            attribution = m.creditFor(skipped),
            folder = p.dir.absolutePath,
            mapFile = p.mapFile.absolutePath,
            mapMinZoom = m.map.minZoom ?: 0,
            mapMaxZoom = m.map.maxZoom ?: 14,
            searchFile = if (search != null && searchProblem == null) p.file(search.file).absolutePath else null,
            addressesFile = addresses?.let { p.file(it.file).absolutePath },
            addressesSkipped = PackManifest.ADDRESSES in skipped,
            searchProblem = searchProblem,
            searchRankingSha256 = search?.rankingSha256,
            inRoutingSet = merged,
            verified = p.install?.verified == "sha256",
            bytesOnDisk = onPhoneBytes(p, merged, skipped),
            packVersion = m.packVersion,
        )
    }

    /**
     * The state's whole size on the phone, the one number the States row, its sheet and About show
     * (docs/architecture-downloads.md 1.1 and 1.2: "On this phone · ... · 1.1 GB" in both): the pack
     * folder, plus its routing part, whose tiles live in the merged set once merged (the folder
     * alone left out about half: 688 MB of Pennsylvania's 1.3 GB); a house-number part being removed
     * no longer counts (removeOptionalParts publishes the change before it deletes the file).
     */
    private fun onPhoneBytes(p: InstalledPack, merged: Boolean, skipped: Collection<String>): Long {
        val m = p.manifest
        var bytes = p.bytesOnDisk
        val routing = m.routing
        if (merged && routing != null && !p.file(routing.file).isFile) bytes += routing.bytes
        val addresses = m.addresses
        if (addresses != null && PackManifest.ADDRESSES in skipped) {
            val f = p.file(addresses.file)
            if (f.isFile) bytes -= f.length()
        }
        return bytes.coerceAtLeast(0)
    }

    /**
     * The app's street-key fingerprint ([Readers.addrKeyFingerprint], computed by the search port)
     * against the one the search part was built with (docs/architecture.md 2.11, decision 6.11).
     */
    private fun searchKeyProblem(m: PackManifest): String? {
        val want = readers.addrKeyFingerprint ?: return null
        val have = m.search?.addrKeyFingerprint
        return if (have == want) null else "built with another address normaliser"
    }

    private fun routingIndexOf(dir: File, m: PackManifest): RoutingPackManifest? {
        val part = m.routingIndex ?: return null
        val f = File(dir, part.file)
        return if (f.isFile) runCatching { RoutingPackManifest.parse(f.readText(Charsets.UTF_8)) }.getOrNull() else null
    }

    // ------------------------------------------------------------------ recovery

    /**
     * Finishes or undoes what a killed process left half done (class comment). Call under [files]
     * (a running change holds it, so its own folders are never taken for leftovers).
     */
    private fun cleanUp() {
        packsDir.mkdirs()
        repairIssues.clear()
        settle(stagings())
        for (f in packsDir.listFiles { x -> x.isDirectory && x.name.startsWith(OLD) }.orEmpty()) {
            val folder = f.name.removePrefix(OLD).substringBeforeLast('-')
            val target = File(packsDir, folder)
            if (!target.exists() && PackScanner.isPlainFileName(folder)) f.renameTo(target) else f.deleteRecursively()
        }
        for (f in packsDir.listFiles { x -> x.isDirectory && x.name.startsWith(REMOVING) }.orEmpty()) f.deleteRecursively()
        uninstallOrphans()
        renewEngineSettings()
    }

    /**
     * After an app update the route engine's settings file is still the one the old app wrote at its
     * last install or removal: replaced by this app's own (and so is one that is damaged or gone),
     * unless a change of the routing set is still pending. Consumers open the engine anew only for a
     * new generation, so one is published. Never throws: when the file cannot be written what is there
     * stays, [view] lists it as an issue and the next [cleanUp] tries again.
     */
    private fun renewEngineSettings() {
        val renewed = runCatching { routing.renewEngineConfig() }.getOrDefault(false)
        if (renewed) synchronized(lock) { unpublished = true }
    }

    /**
     * The manifest and record of a staging folder whose routing commit happened (its routing.json
     * is the merged set's manifest of its state), or null when it is not complete or not committed.
     */
    private fun committedStage(f: File): Pair<PackManifest, InstallRecord>? {
        val m = runCatching { PackManifest.parse(File(f, PackManifest.FILE_NAME).readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val record = readRecord(f) ?: return null
        val rm = routingIndexOf(f, m) ?: return null
        val inSet = runCatching { routing.installed()[rm.state] }.getOrNull() ?: return null
        return if (inSet.text == rm.text) m to record else null
    }

    /**
     * Settles staging folders whose change may have reached its routing commit: the stagings of the
     * running install after a failure once its commit happened, and every staging at the next start
     * ([cleanUp]). First the routing set's own repair ([RoutingPackManager.recover]: a commit on disk
     * is applied, any other change dropped). While a change of the routing set is still pending
     * after it, nothing is touched (a staging undone now could be one whose tiles become the set at
     * the next try) and the issues say so. Else a staging whose routing commit happened is rolled
     * forward, or kept and listed when that fails; any other is undone ([undo]). Returns how many of
     * [stagings] count as committed, or null while a routing change is pending. Never throws an
     * exception. Call under [files].
     */
    private fun settle(stagings: List<File>): Int? {
        try {
            routing.recover()
            // a change the storage could neither apply nor drop is still on disk
            if (routing.hasPendingChange()) throw IOException("a change of the route planner's files is still pending")
        } catch (e: Exception) {
            repairIssues[ROUTING_ISSUE] = "a change of the route planner's files could not be finished (${e::class.simpleName})"
            return null
        }
        var committed = 0
        for (f in stagings) {
            val staged = committedStage(f)
            if (staged == null) {
                undo(f)
                continue
            }
            committed++
            try {
                rollForward(f, staged.first, staged.second)
            } catch (e: Exception) {
                // Kept: its tiles are in the merged set and it owns that state; tried again next time.
                repairIssues[f.name] = "the install of ${staged.first.name} could not be finished (${failureWords(e)}); Beamline tries again later"
            }
        }
        return committed
    }

    /**
     * Undoes a staging whose routing commit did not happen, in the running install (a failure or a
     * cancel) as after a kill. A download folder's staging gives the download back: when the folder
     * its [MOVED_FROM] names still holds the same manifest.json, every part file of that manifest
     * that is in the staging and not in the folder is moved back. Then the staging is deleted (one
     * without the marker, as an archive's, or without a way back, as it is).
     */
    private fun undo(staging: File) {
        runCatching {
            val from = File(File(staging, MOVED_FROM).readText(Charsets.UTF_8))
            val text = File(staging, PackManifest.FILE_NAME).readText(Charsets.UTF_8)
            if (File(from, PackManifest.FILE_NAME).readText(Charsets.UTF_8) == text) {
                for (part in PackManifest.parse(text).allParts.values) {
                    val f = File(staging, part.file)
                    val back = File(from, part.file)
                    if (f.isFile && !back.exists()) runCatching { Files.move(f.toPath(), back.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                }
            }
        }
        staging.deleteRecursively()
    }

    private fun stagings(): List<File> = packsDir.listFiles { f -> f.isDirectory && f.name.startsWith(STAGING) }.orEmpty().sortedBy { it.name }

    /**
     * The states of [inSet] (the routing set) that one of [folders] owns: a file of the folder is, to
     * the letter, the set's road list of that state (the pack's routing index). Neither the manifest
     * nor the record is asked, so damage to any other file never costs a state its roads. Only the
     * manifest says how that file is called, so every file as long as the list is compared.
     */
    private fun ownedStates(folders: List<File>, inSet: Map<String, RoutingPackManifest>): Set<String> {
        val files = folders.flatMap { dir -> dir.listFiles { f -> f.isFile }.orEmpty().toList() }.groupBy { it.length() }
        return inSet.filterValues { m ->
            val list = m.text.toByteArray(Charsets.UTF_8)
            files[list.size.toLong()].orEmpty().any { f -> runCatching { f.readBytes().contentEquals(list) }.getOrDefault(false) }
        }.keys
    }

    /**
     * The routing states no folder owns: neither a pack folder, usable or not, nor a staged install
     * kept for its roll forward; and every state whose manifest in the set cannot be read. Call under
     * [files].
     */
    private fun orphanStates(): Set<String> {
        val inSet = routing.installed()
        val packFolders = packsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
        return inSet.keys - ownedStates(stagings() + packFolders, inSet) + routing.unreadable()
    }

    /**
     * The routing states of no listed pack: a folder the scanner refuses owns them. Neither a screen
     * nor the downloads' road-build rule knows them, so they must not stop states of another road
     * build: a merge of such states gives them up. A staged install kept for its roll forward keeps
     * its roads. Call under [files].
     */
    private fun unlistedStates(): Set<String> {
        val inSet = routing.installed()
        val listed = scanner.scan().packs.filter { it.install?.routingMerged == true }.map { it.dir }
        return inSet.keys - ownedStates(stagings() + listed, inSet)
    }

    /**
     * Routing states no folder owns (a removal or a new install cut short, a pack folder that is
     * gone or lost its road list, a damaged state manifest) leave the merged set, all in one rewrite.
     * Never throws: when they cannot be uninstalled (not enough free space to rewrite the set) they
     * stay, are listed in [repairIssues] and are tried again by the next [cleanUp]. Returns the
     * states left. Call under [files].
     */
    private fun uninstallOrphans(): Set<String> {
        val orphans = try {
            orphanStates()
        } catch (e: Exception) {
            return emptySet()
        }
        if (orphans.isEmpty()) return orphans
        try {
            routing.uninstall(orphans)
        } catch (e: Exception) {
            for (state in orphans) {
                repairIssues["$ROUTING_ISSUE/$state"] = when ((e as? PackException)?.kind) {
                    PackException.Kind.NO_SPACE ->
                        "the roads of ${state.uppercase()} stay in the route planner until there is enough free space to remove them"
                    else -> "the roads of ${state.uppercase()} could not be removed from the route planner (${e::class.simpleName})"
                }
            }
            return orphans
        }
        for (state in orphans) repairIssues.remove("$ROUTING_ISSUE/$state")
        return emptySet()
    }

    /**
     * Completes an install whose routing commit happened: the marker and the staged tar gone, the
     * final record, renamed in. The running install passes its own [hook] point.
     */
    private fun rollForward(staging: File, m: PackManifest, record: InstallRecord, hook: String = "roll-forward") {
        File(staging, MOVED_FROM).delete()
        m.routing?.let { File(staging, it.file).delete() }
        if (!record.routingMerged) writeRecord(staging, record.copy(routingMerged = true))
        faultHook(hook)
        moveIntoPlace(staging, m)
    }

    // ------------------------------------------------------------------ inspect

    fun neededBytes(m: PackManifest, skipped: Collection<String>, notCopied: Collection<String> = emptyList()): Long {
        val copied = m.allParts.filterKeys { it !in skipped && it !in notCopied }.values.sumOf { it.bytes }
        val manifest = if (notCopied.isEmpty()) MANIFEST_RESERVE else 0L
        return copied + manifest + mergeBytes(listOf(m))
    }

    /** The routing merge's peak for [ms], the packs of one change ([RoutingPackManager.bytesForInstall]), plus the margin once. */
    private fun mergeBytes(ms: List<PackManifest>): Long =
        routing.bytesForInstall(ms.map { it.state.lowercase() }.toSet(), ms.sumOf { it.routing?.bytes ?: 0L }) + rules.freeSpaceMarginBytes

    suspend fun inspect(archive: PackArchive): ArchiveInfo = withContext(io) {
        val text = try {
            archive.open().use { readArchiveManifest(it, archive.label) }
        } catch (e: InstallFailure) {
            return@withContext refused(archive.label, e.message ?: "cannot read the pack")
        }
        inspectText(text, archive.label)
    }

    suspend fun inspectFolder(folder: PackFolder): ArchiveInfo = withContext(io) {
        val f = File(folder.dir, PackManifest.FILE_NAME)
        if (!f.isFile) return@withContext refused(folder.label, "${folder.label} has no ${PackManifest.FILE_NAME}")
        inspectText(f.readText(Charsets.UTF_8), folder.label, moved = true)
    }

    private fun inspectText(text: String, label: String, moved: Boolean = false): ArchiveInfo {
        val m = try {
            PackManifest.parse(text)
        } catch (e: Exception) {
            return refused(label, manifestMessage(e))
        }
        val problems = listOfNotNull(
            PackScanner.manifestProblem(m, readers),
            stateTaken(m, installed.value.packs.map { it.packId to it.state }),
            heldBy(),
        )
        val notCopied = if (moved) m.allParts.keys else emptyList()
        return ArchiveInfo(
            packId = m.packId, name = m.name, state = m.state, osmSnapshot = m.osmSnapshot,
            neededBytes = neededBytes(m, emptyList(), notCopied),
            addressesBytes = m.addresses?.bytes,
            replacesInstalled = installed.value.packs.any { it.packId == m.packId },
            freeBytes = freeBytes(packsDir.apply { mkdirs() }),
            problems = problems,
        )
    }

    private fun refused(label: String, why: String) = ArchiveInfo(
        packId = "", name = label, state = "", osmSnapshot = "", neededBytes = 0, addressesBytes = null,
        replacesInstalled = false, freeBytes = freeBytes(packsDir.apply { mkdirs() }), problems = listOf(why),
    )

    // ------------------------------------------------------------------ the install job

    /**
     * Runs [work] as the one change (busy until it ends); progress and the result in [install].
     * [label] is the status's own; [words] name what was read in the sentence of an unexpected
     * failure ("Ohio and Pennsylvania"). False when changes are held or one runs.
     */
    private fun start(label: String, words: String = label, work: (cancelled: () -> Boolean) -> InstallStatus): Boolean {
        if (!takeBusy()) return false
        install.value = InstallStatus.Running(label, InstallStep.CHECKING, 0, 0, null)
        job = scope.launch {
            val me = coroutineContext[Job]!!
            var finished: InstallStatus? = null
            val result = try {
                files.withLock {
                    withContext(io) {
                        work { !me.isActive }.also { finished = it }
                    }
                }
            } catch (e: InstallCancelled) {
                InstallStatus.Cancelled(label)
            } catch (e: InstallFailure) {
                InstallStatus.Failed(label, e.message ?: "install failed")
            } catch (e: CancellationException) {
                finished ?: InstallStatus.Cancelled(label)
            } catch (e: SimulatedCrash) {
                // a test's kill: the process "dies" here, nothing is cleaned up
                InstallStatus.Failed(label, e.message ?: "crash")
            } catch (e: Exception) {
                // Never the exception's own text (engineer wording, maybe a path): a fixed sentence.
                InstallStatus.Failed(label, unexpectedFailure(words, e))
            } catch (e: Error) {
                // an error of the runtime (out of memory, ...): the change is over, the flag must go
                dropBusy()
                install.value = InstallStatus.Failed(label, e::class.simpleName ?: "install failed")
                throw e
            }
            // A failed change may still have changed the routing set (a commit before the failure):
            // published while the change still holds the busy flag, so no hold can see it.
            if (result !is InstallStatus.Done) withContext(NonCancellable) { runCatching { files.withLock { withContext(io) { publishScan() } } } }
            dropBusy()
            install.value = result
        }
        return true
    }

    /** The words for an exception no step turned into an [InstallFailure]. */
    private fun unexpectedFailure(label: String, e: Exception): String = when (e) {
        is SecurityException -> "Beamline may no longer read $label. Choose the file again."
        is IOException -> "Reading $label or writing into the app's storage failed. Try again."
        else -> "The install stopped because of an unexpected problem (${e::class.simpleName})."
    }

    /** Plain words for why a repair failed (shown in [InstalledSet.issues]). */
    private fun failureWords(e: Exception): String = when (e) {
        is InstallFailure -> e.message ?: "it failed"
        is IOException -> "the app's storage could not be written"
        else -> e::class.simpleName ?: "it failed"
    }

    private class InstallCancelled : Exception("cancelled")

    fun cancelInstall() {
        job?.cancel()
    }

    fun dismissInstallResult() {
        if (install.value !is InstallStatus.Running) install.value = InstallStatus.Idle
    }

    fun startInstall(archive: PackArchive, includeAddresses: Boolean): Boolean = start(archive.label) { cancelled ->
        cleanUp()
        archive.open().use { raw ->
            val tar = TarReader(raw.buffered(BUFFER))
            val text = readFirstEntry(tar, archive.label)
            val m = checkManifest(text, archive.label)
            val skipped = skippedFor(m, includeAddresses)
            checkSpace(neededBytes(m, skipped), listOf(m.name))
            val staging = newStaging(m, text)
            val stage = Stage(staging, archive.label, m, skipped, Progress(archive.label, m.bytesWithout(skipped)))
            try {
                val byFile = m.allParts.entries.associate { (name, part) -> part.file to (name to part) }
                val done = mutableSetOf<String>()
                while (true) {
                    val e = try {
                        tar.next()
                    } catch (x: TarFormatException) {
                        throw InstallFailure("${archive.label} is not a pack file: it is not a tar archive")
                    } ?: break
                    val (name, part) = byFile[e.name] ?: continue
                    if (!e.isFile || e.name in done || name in skipped) continue
                    if (e.size != part.bytes) throw InstallFailure("${e.name} is ${e.size} bytes in the archive, the manifest says ${part.bytes}")
                    stage.copy(tar.entryStream, part, cancelled)
                    done += e.name
                }
                val missing = m.allParts.filterKeys { it !in skipped }.values.map { it.file } - done
                if (missing.isNotEmpty()) throw InstallFailure("${archive.label} lacks ${missing.sorted().joinToString()}")
            } catch (e: Exception) {
                undo(staging)
                throw e
            }
            finishStaged(listOf(stage), InstallRecord.SOURCE_ARCHIVE, cancelled)
        }
    }

    fun startInstallFromFolder(folder: PackFolder, includeAddresses: Boolean): Boolean =
        startInstallFromFolders(listOf(FolderInstall(folder, includeAddresses)))

    /**
     * Installs download folders in one change, one folder as several: each folder's parts moved
     * into a staging of its own and checked there, then one routing merge of all of them and one
     * generation. False for an empty list, while changes are held or while a change runs.
     */
    fun startInstallFromFolders(installs: List<FolderInstall>): Boolean {
        if (installs.isEmpty()) return false
        val labels = installs.map { it.folder.label }
        val label = labels.joinToString(", ")
        return start(label, joinNames(labels)) { cancelled -> installFolders(installs, label, cancelled) }
    }

    /** One download folder of a change, read and checked; nothing moved yet. */
    private class CheckedFolder(val label: String, val dir: File, val text: String, val m: PackManifest, val skipped: List<String>)

    private fun installFolders(installs: List<FolderInstall>, label: String, cancelled: () -> Boolean): InstallStatus {
        cleanUp()
        refuseOnPendingChange()
        val folders = installs.map { i ->
            val dir = File(i.folder.dir)
            val mf = File(dir, PackManifest.FILE_NAME)
            if (!mf.isFile) throw InstallFailure("${i.folder.label} has no ${PackManifest.FILE_NAME}")
            val text = mf.readText(Charsets.UTF_8)
            val m = checkManifest(text, i.folder.label)
            CheckedFolder(i.folder.label, dir, text, m, skippedFor(m, i.includeAddresses))
        }
        val ms = folders.map { it.m }
        ms.firstOrNull { m -> ms.count { it.packId == m.packId || it.state.equals(m.state, ignoreCase = true) } > 1 }
            ?.let { throw InstallFailure("${it.name} is in this install twice.") }
        // the parts are moved, not copied: the routing merge's peak and the margin, once
        checkSpace(mergeBytes(ms), ms.map { it.name })
        val progress = Progress(label, folders.sumOf { it.m.bytesWithout(it.skipped) })
        val stages = mutableListOf<Stage>()
        try {
            for (f in folders) {
                val stage = Stage(newStaging(f.m, f.text), f.label, f.m, f.skipped, progress, from = f.dir)
                stages += stage
                // the way back for an undo (now, or after a kill), before the first move
                writeAtomically(File(stage.dir, MOVED_FROM), f.dir.absolutePath)
                for ((name, part) in f.m.allParts) {
                    if (name in f.skipped) continue
                    faultHook("before-move")
                    stage.move(part, cancelled)
                }
            }
        } catch (e: Exception) {
            stages.asReversed().forEach { undo(it.dir) }
            throw e
        }
        return finishStaged(stages, InstallRecord.SOURCE_DOWNLOAD, cancelled)
    }

    /**
     * No install moves or merges anything while a change of the routing set is still pending (one
     * that [cleanUp] could not finish, listed in its issues): [settle] would keep the new stagings
     * too, and every part would wait in them. Ends the install as a fault of the storage.
     */
    private fun refuseOnPendingChange() {
        if (routing.hasPendingChange()) throw IOException("a change of the route planner's files is still pending")
    }

    private fun readFirstEntry(tar: TarReader, label: String): String {
        val first = try {
            tar.next()
        } catch (e: TarFormatException) {
            throw InstallFailure("$label is not a pack file: it is not a tar archive")
        } ?: throw InstallFailure("$label is an empty archive")
        if (!first.isFile || first.name != PackManifest.FILE_NAME) {
            throw InstallFailure("$label: the first entry must be ${PackManifest.FILE_NAME}, found '${first.name}'")
        }
        if (first.size > MAX_MANIFEST) throw InstallFailure("${PackManifest.FILE_NAME} is too large (${first.size} bytes)")
        return tar.entryStream.readBytes().toString(Charsets.UTF_8)
    }

    private fun readArchiveManifest(input: InputStream, label: String): String = try {
        readFirstEntry(TarReader(input.buffered(64 * 1024)), label)
    } catch (e: IOException) {
        throw InstallFailure("reading $label failed: ${e::class.simpleName}")
    }

    private fun manifestMessage(e: Exception): String {
        val msg = e.message?.lineSequence()?.firstOrNull().orEmpty()
        return if (msg.startsWith("manifest_version")) msg else "unreadable ${PackManifest.FILE_NAME}: $msg"
    }

    private fun checkManifest(text: String, label: String): PackManifest {
        val m = try {
            PackManifest.parse(text)
        } catch (e: Exception) {
            throw InstallFailure("$label: ${manifestMessage(e)}")
        }
        PackScanner.manifestProblem(m, readers)?.let { throw InstallFailure("${m.name}: $it") }
        stateTaken(m, scanner.scan().packs.map { it.id to it.manifest.state })?.let { throw InstallFailure(it) }
        return m
    }

    /**
     * One pack per state: the merged routing set holds one routing state per USPS state, so a pack
     * with another pack_id for an installed state would take over that pack's routing tiles.
     */
    private fun stateTaken(m: PackManifest, installedIdsAndStates: List<Pair<String, String>>): String? {
        val other = installedIdsAndStates.firstOrNull { (id, state) -> id != m.packId && state.equals(m.state, ignoreCase = true) } ?: return null
        return "${m.name} is installed already (as ${other.first}). Remove it first."
    }

    private fun skippedFor(m: PackManifest, includeAddresses: Boolean): List<String> =
        if (!includeAddresses && PackManifest.ADDRESSES in m.parts) listOf(PackManifest.ADDRESSES) else emptyList()

    /** Refuses the change when the free space is below [need]; [names] are the packs' names. */
    private fun checkSpace(need: Long, names: List<String>) {
        val free = freeBytes(packsDir.apply { mkdirs() })
        if (free < need) {
            val verb = if (names.size == 1) "needs" else "need"
            throw InstallFailure("${joinNames(names)} $verb ${mb(need)} MB of free space, the phone has ${mb(free)} MB")
        }
    }

    private fun newStaging(m: PackManifest, manifestText: String): File {
        val dir = File(packsDir, "$STAGING${m.packId}-${System.nanoTime()}")
        if (!dir.mkdirs()) throw InstallFailure("cannot create ${dir.name} in the packs folder")
        writing(PackManifest.FILE_NAME) { File(dir, PackManifest.FILE_NAME).writeText(manifestText, Charsets.UTF_8) }
        return dir
    }

    /** One staging folder being filled: copied (archive) or moved (folder) parts, each hashed once. */
    private inner class Stage(
        val dir: File,
        /** The archive's or the folder's label, for the sentences about its own files. */
        val label: String,
        val m: PackManifest,
        val skipped: List<String>,
        /** The whole change's progress, shared by its stages. */
        val progress: Progress,
        /** The download folder parts are moved from; null for an archive. */
        val from: File? = null,
    ) {
        fun copy(input: InputStream, part: PartFile, cancelled: () -> Boolean) {
            val dest = File(dir, part.file)
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(BUFFER)
            var n = 0L
            val out = writing(part.file) { FileOutputStream(dest) }
            try {
                while (true) {
                    if (cancelled()) throw InstallCancelled()
                    val r = try {
                        input.read(buf)
                    } catch (e: IOException) {
                        throw InstallFailure("reading $label failed: ${e::class.simpleName}")
                    }
                    if (r < 0) break
                    if (n + r > part.bytes) throw InstallFailure("${part.file} is longer than the manifest says (${part.bytes} bytes)")
                    writing(part.file) { out.write(buf, 0, r) }
                    digest.update(buf, 0, r)
                    n += r
                    progress.report(InstallStep.COPYING, n, part.file)
                }
                writing(part.file) { out.fd.sync() }
            } finally {
                runCatching { out.close() }
            }
            check(part, n, digest)
            progress.doneBytes += n
        }

        /** Moves (renames) the part file from the download folder into staging, then hashes it there. */
        fun move(part: PartFile, cancelled: () -> Boolean) {
            if (cancelled()) throw InstallCancelled()
            val src = File(from!!, part.file)
            if (!src.isFile) throw InstallFailure("$label lacks ${part.file}")
            if (src.length() != part.bytes) throw InstallFailure("${part.file} has ${src.length()} bytes, the manifest says ${part.bytes}")
            val dest = File(dir, part.file)
            try {
                Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                throw InstallFailure("cannot move ${part.file} into the packs folder (${e::class.simpleName}): the download folder must be on the same storage")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var n = 0L
            dest.inputStream().use { input ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    if (cancelled()) throw InstallCancelled()
                    val r = input.read(buf)
                    if (r < 0) break
                    digest.update(buf, 0, r)
                    n += r
                    progress.report(InstallStep.COPYING, n, part.file)
                }
            }
            check(part, n, digest)
            progress.doneBytes += n
        }

        private fun check(part: PartFile, n: Long, digest: MessageDigest) {
            if (n != part.bytes) throw InstallFailure("${part.file} ends after $n of ${part.bytes} bytes")
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!hex.equals(part.sha256, ignoreCase = true)) {
                throw InstallFailure("${part.file} is damaged: its SHA-256 does not match the manifest")
            }
        }
    }

    /** The progress of one change over all its stages, published as [InstallStatus.Running]. */
    private inner class Progress(val label: String, private val total: Long) {
        var doneBytes = 0L
        private var lastReport = 0L

        fun report(step: InstallStep, inFile: Long, file: String?) {
            val t = System.nanoTime()
            val done = doneBytes + inFile
            if (t - lastReport > 50_000_000 || done == total || step != InstallStep.COPYING) {
                lastReport = t
                install.value = InstallStatus.Running(label, step, done, total, file)
            }
        }
    }

    /**
     * The finishing half of every install, of one stage or several: per stage the preliminary
     * record, the cheap checks and the routing index checks; ONE routing merge of all of them (the
     * routing commit); per stage the final record and the rename into place; one generation. A
     * failure or a cancel before the merge call undoes every stage. A failure from the merge call on
     * asks the routing manager whether the commit happened: the merge returned, or its commit is on
     * disk ([RoutingPackManager.recover] applies it). Not committed: every stage is undone (a refusal
     * in its own words). Committed: the stages are settled from the disk ([settle]), Done when every
     * one counts as committed (one that cannot be finished now is kept, listed and finished later).
     */
    private fun finishStaged(stages: List<Stage>, source: String, cancelled: () -> Boolean): InstallStatus {
        val progress = stages.first().progress
        val time = now().truncatedTo(ChronoUnit.SECONDS).toString()
        val records = stages.map { InstallRecord(time, "sha256", source, it.skipped, routingMerged = false) }
        val sources = try {
            if (cancelled()) throw InstallCancelled()
            progress.report(InstallStep.FINISHING, 0, null)
            stages.mapIndexed { i, s -> checkStaged(s, records[i]) }.also {
                faultHook("staged")
                if (cancelled()) throw InstallCancelled()
                refuseOnPendingChange()
            }
        } catch (e: Exception) {
            stages.asReversed().forEach { undo(it.dir) }
            throw e
        }
        val done = InstallStatus.Done(stages.joinToString(", ") { it.m.name }, stages.first().m.osmSnapshot, stages.flatMap { it.skipped }.distinct())
        progress.report(InstallStep.MERGING_ROUTING, 0, sources.first().tar.name)
        var merged = false
        var finished = 0
        try {
            routing.install(sources, giveUp = unlistedStates())
            // a returned merge has applied its commit
            merged = true
            faultHook("routing-committed")
            progress.report(InstallStep.FINISHING, 0, null)
            for ((i, s) in stages.withIndex()) {
                rollForward(s.dir, s.m, records[i], "before-rename")
                finished++
                if (i == 0 && stages.size > 1) faultHook("between-renames")
            }
        } catch (e: Exception) {
            // The merge may write its commit and then throw. Whether it committed is the routing
            // manager's answer, never the stagings' routing.json: a pack whose routing tiles are in
            // the set already looks committed without a commit.
            val committed = merged || try {
                routing.recover() == RoutingPackManager.Recovery.COMPLETED
            } catch (x: Exception) {
                // a commit on disk that cannot be applied now: every staging waits for it
                repairIssues[ROUTING_ISSUE] = "a change of the route planner's files could not be finished (${x::class.simpleName})"
                throw e
            }
            if (!committed) {
                stages.asReversed().forEach { undo(it.dir) }
                throw if (e is PackException) InstallFailure(routingRefusal(stages.map { it.m }, e)) else e
            }
            val settled = settle(stages.drop(finished).map { it.dir })?.plus(finished)
            // the routing set on disk is new: the view needs its new generation, and a kept staging its issue
            if (settled != null && settled > 0) publishCommitted()
            if (settled == stages.size) return done
            throw e
        }
        publishCommitted()
        return done
    }

    /**
     * Publishes the view after a routing commit. The change is done whatever this does: a view that
     * cannot be made now is published, as a new generation, by the next scan (refresh or start).
     */
    private fun publishCommitted() {
        try {
            publishScan(changed = true)
        } catch (e: Exception) {
            synchronized(lock) { unpublished = true }
        }
    }

    /** One stage's preliminary record, cheap checks and routing index checks; its part of the merge. */
    private fun checkStaged(stage: Stage, record: InstallRecord): PackSource {
        val m = stage.m
        writeRecord(stage.dir, record)
        scanner.installProblem(stage.dir)?.let { throw InstallFailure("${m.name}: $it") }
        val routingPart = m.routing ?: throw InstallFailure("${m.name}: the pack has no routing part")
        val index = routingIndexOf(stage.dir, m) ?: throw InstallFailure("${m.name}: its routing index (routing.json) cannot be read")
        if (index.tarBytes != routingPart.bytes || !index.tarSha256.equals(routingPart.sha256, ignoreCase = true)) {
            throw InstallFailure("${m.name}: its routing index does not describe its routing tiles")
        }
        // The merged set is keyed by the routing state: tiles of another state would replace that
        // state's tiles under its installed pack (assemble.py refuses this; a hand-made file may not).
        if (!index.state.equals(m.state, ignoreCase = true)) {
            throw InstallFailure("${m.name}: its routing tiles are for another state (${index.state.uppercase()}), not ${m.state}. Get the pack again.")
        }
        return PackSource(index, File(stage.dir, routingPart.file))
    }

    /**
     * Plain words for a refused routing merge of [ms], the packs of one change (the routing
     * manager's own text is for engineers). Packs from another graph build cannot sit beside the
     * installed states that are not in the change, so moving to a new build without them is:
     * remove the others, install, add the others again (report 12, section 8).
     */
    private fun routingRefusal(ms: List<PackManifest>, e: PackException): String {
        val names = joinNames(ms.map { it.name })
        val one = ms.size == 1
        return when (e.kind) {
            PackException.Kind.GRAPH_BUILD -> {
                val ids = ms.map { it.packId }.toSet()
                val others = scanner.scan().packs.filter { it.id !in ids && it.install?.routingMerged == true }
                    .map { it.manifest.name }.distinct().sorted()
                val list = if (others.isEmpty()) "the other states" else joinNames(others)
                "$names ${if (one) "was" else "were"} built from another version of the road data than $list on this phone, and the two cannot be mixed. " +
                    "Remove $list first, then install $names and add $list again."
            }
            PackException.Kind.ENGINE_VERSION ->
                if (one) "$names was built for another version of Beamline's route planner. Get a pack made for this version of Beamline."
                else "$names were built for another version of Beamline's route planner. Get packs made for this version of Beamline."
            PackException.Kind.NO_SPACE -> "There is not enough free space to add the roads of $names to the route planner. Free some space and try again."
            PackException.Kind.DAMAGED ->
                if (one) "The roads of $names are damaged in this pack. Get the pack again."
                else "The roads of $names are damaged in these packs. Get the packs again."
            PackException.Kind.OTHER -> "The roads of $names could not be added to the route planner."
        }
    }

    /** Renames [staging] to packs/<id>; an older copy (and any other folder of that id) goes aside, then away. */
    private fun moveIntoPlace(staging: File, m: PackManifest) {
        val target = File(packsDir, m.packId)
        val others = scanner.scan().packs.filter { it.id == m.packId }.map { it.dir }
        val aside = mutableListOf<Pair<File, File>>()
        try {
            for (old in (others + target).distinct().filter { it.exists() }) {
                val to = File(packsDir, "$OLD${old.name}-${System.nanoTime()}")
                if (!old.renameTo(to)) throw InstallFailure("cannot move the installed ${old.name} aside")
                aside += old to to
            }
            if (!staging.renameTo(target)) throw InstallFailure("cannot move the new pack into place")
        } catch (e: Exception) {
            aside.forEach { (old, to) -> to.renameTo(old) }
            throw e
        }
        aside.forEach { (_, to) -> to.deleteRecursively() }
    }

    // ------------------------------------------------------------------ removal

    suspend fun remove(packId: String): String? = removal { removeLocked(packId) }

    /**
     * Runs a removal as the one change: refused with the hold's text while held, busy while it
     * runs, and its failure returned in plain words (never thrown at the caller).
     */
    private suspend fun removal(work: () -> String?): String? {
        if (!takeBusy()) return heldBy() ?: "Another change of the installed states is running."
        try {
            return files.withLock {
                withContext(io) {
                    try {
                        work()
                    } catch (e: InstallFailure) {
                        e.message ?: "The change failed."
                    } catch (e: IOException) {
                        "The change could not be finished (${e::class.simpleName}); it is finished the next time Beamline starts."
                    } catch (e: Exception) {
                        "The change stopped because of an unexpected problem (${e::class.simpleName})."
                    }
                }
            }
        } finally {
            dropBusy()
        }
    }

    private fun removeLocked(packId: String): String? {
        val pack = scanner.scan().packs.firstOrNull { it.id == packId }
        val dir = pack?.dir ?: File(packsDir, packId).takeIf { it.isDirectory && PackScanner.isPlainFileName(packId) }
            ?: return "No state with the id $packId is installed."
        val name = pack?.manifest?.name ?: packId
        val myState = pack?.let { routingIndexOf(it.dir, it.manifest)?.state }
        val aside = File(packsDir, "$REMOVING${dir.name}-${System.nanoTime()}")
        if (!dir.renameTo(aside)) return "The state could not be removed: its folder is in use."
        faultHook("removal-aside")
        // The removed pack's routing state (and any other no folder owns) leaves the merged set.
        // Rewriting the set needs the remaining set's size free beside it, which a full phone may
        // not have until the folder below is gone.
        val left = uninstallOrphans()
        publishScan(changed = true)
        // after the generation that no longer shows the pack (2.2 rule 5)
        aside.deleteRecursively()
        if (left.isEmpty()) return null
        // The removed folder's space may be enough now. When the set changed, a second generation
        // (rule 2: a generation only after the change is complete on disk).
        val stillLeft = uninstallOrphans()
        if (stillLeft.size < left.size) publishScan(changed = true)
        return if (myState != null && myState in stillLeft) {
            "$name is removed, but its roads stay in the route planner until the phone has more free space. Beamline removes them then."
        } else {
            null
        }
    }

    // ------------------------------------------------------------------ optional parts

    fun startAddOptionalParts(folder: PackFolder): Boolean {
        val dir = File(folder.dir)
        val m = runCatching { PackManifest.parse(File(dir, PackManifest.FILE_NAME).readText(Charsets.UTF_8)) }.getOrNull() ?: return false
        val target = installed.value.packs.firstOrNull { it.packId == m.packId && it.packVersion == m.packVersion } ?: return false
        return start(folder.label) { cancelled -> addOptional(dir, folder.label, m, File(target.folder), cancelled) }
    }

    private fun addOptional(dir: File, label: String, m: PackManifest, packDir: File, cancelled: () -> Boolean): InstallStatus {
        val installedManifest = PackManifest.parse(File(packDir, PackManifest.FILE_NAME).readText(Charsets.UTF_8))
        if (installedManifest.packVersion != m.packVersion || installedManifest.packId != m.packId) {
            throw InstallFailure("$label is another build of ${m.name} than the one installed")
        }
        val record = readRecord(packDir) ?: throw InstallFailure("${m.name} was not installed by Beamline; install it again")
        val adding = PackManifest.OPTIONAL_PARTS.filter {
            it in record.skippedParts && it in installedManifest.parts && it in m.parts && File(dir, m.allParts.getValue(it).file).isFile
        }
        if (adding.isEmpty()) throw InstallFailure("$label holds no part that ${m.name} is missing")
        // the parts are moved, not copied: only the margin must stay free
        val need = rules.freeSpaceMarginBytes
        val free = freeBytes(packsDir)
        if (free < need) throw InstallFailure("${m.name} needs ${mb(need)} MB of free space, the phone has ${mb(free)} MB")
        val moved = mutableListOf<String>()
        try {
            for (name in adding) {
                val part = m.allParts.getValue(name)
                if (part.file != installedManifest.allParts.getValue(name).file) throw InstallFailure("$label names another file for $name")
                if (cancelled()) throw InstallCancelled()
                val src = File(dir, part.file)
                if (src.length() != part.bytes) throw InstallFailure("${part.file} has ${src.length()} bytes, the manifest says ${part.bytes}")
                val dest = File(packDir, part.file)
                try {
                    Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    throw InstallFailure("cannot move ${part.file} into the packs folder (${e::class.simpleName}): the download folder must be on the same storage")
                }
                moved += part.file
                install.value = InstallStatus.Running(label, InstallStep.COPYING, 0, part.bytes, part.file)
                val (n, hex) = sha256(dest, cancelled)
                if (n != part.bytes || !hex.equals(part.sha256, ignoreCase = true)) {
                    throw InstallFailure("${part.file} is damaged: its SHA-256 does not match the manifest")
                }
            }
            install.value = InstallStatus.Running(label, InstallStep.FINISHING, 0, 0, null)
            writeRecord(packDir, record.copy(skippedParts = record.skippedParts - adding.toSet()))
        } catch (e: Exception) {
            for (f in moved) runCatching { Files.move(File(packDir, f).toPath(), File(dir, f).toPath(), StandardCopyOption.ATOMIC_MOVE) }
            throw e
        }
        publishScan(changed = true)
        return InstallStatus.Done(m.name, m.osmSnapshot, emptyList())
    }

    suspend fun removeOptionalParts(packId: String): String? = removal { removeOptionalLocked(packId) }

    /** The record first, then a generation (search closes the old handle), then the files. */
    private fun removeOptionalLocked(packId: String): String? {
        val pack = scanner.scan().packs.firstOrNull { it.id == packId } ?: return "No state with the id $packId is installed."
        val record = pack.install ?: return "${pack.manifest.name} was not installed by Beamline."
        val present = PackManifest.OPTIONAL_PARTS.filter { it in pack.manifest.parts && it !in record.skippedParts }
        if (present.isEmpty()) return "${pack.manifest.name} has no house numbers to remove."
        writeRecord(pack.dir, record.copy(skippedParts = (record.skippedParts + present).distinct()))
        publishScan(changed = true)
        for (name in present) File(pack.dir, pack.manifest.allParts.getValue(name).file).delete()
        return null
    }

    // ------------------------------------------------------------------ files

    private fun readRecord(dir: File): InstallRecord? = File(dir, InstallRecord.FILE_NAME).takeIf { it.isFile }
        ?.let { runCatching { InstallRecord.parse(it.readText(Charsets.UTF_8)) }.getOrNull() }

    /** Replaces install-record.json atomically. */
    private fun writeRecord(dir: File, r: InstallRecord) = writeAtomically(File(dir, InstallRecord.FILE_NAME), InstallRecord.encode(r))

    /** Replaces [f] atomically (a temporary file, synced, then a rename). */
    private fun writeAtomically(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        writing(f.name) {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun <T> writing(file: String, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        val msg = e.message.orEmpty()
        throw InstallFailure(
            if ("ENOSPC" in msg || "No space left" in msg) "The phone ran out of storage space while writing $file. Free some space and try again."
            else "Writing $file into the app's storage failed (${e::class.simpleName}).",
        )
    }

    private fun sha256(f: File, cancelled: () -> Boolean): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        f.inputStream().use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                if (cancelled()) throw InstallCancelled()
                val r = input.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
                n += r
            }
        }
        return n to md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun mb(b: Long) = (b + 999_999) / 1_000_000

    companion object {
        /** The Valhalla version of the engine the app ships (valhalla-mobile 0.6.4). */
        const val VALHALLA_VERSION = "3.9.1"
        const val STAGING = ".staging-"
        const val OLD = ".old-"
        const val REMOVING = ".removing-"

        /**
         * In a download folder's staging: that folder's absolute path, written before the first
         * part is moved in, so that an undo after a kill gives the parts back ([undo]); deleted
         * before the rename into place. Never a part's name (part files are plain names without a
         * leading dot).
         */
        const val MOVED_FROM = ".moved-from"

        /** [PackIssue.folder] of an issue of the merged routing set ("routing", "routing/<state>"). */
        const val ROUTING_ISSUE = "routing"

        /** How an issue says that only a new download brings back what is missing. */
        const val INSTALL_AGAIN = "install the state again"
        const val NOT_IN_SET = "its routing tiles are not in the routing set: $INSTALL_AGAIN"
        const val BUFFER = 1 shl 20
        const val MAX_MANIFEST = 1L shl 20

        /** Room counted for manifest.json and install-record.json in a staging folder. */
        const val MANIFEST_RESERVE = 64L * 1024

        /** Names as a sentence lists them: "Ohio", "Ohio and Pennsylvania", "Ohio, Pennsylvania and New York". */
        private fun joinNames(names: List<String>): String =
            if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()

        /** Level-2 tile id of a tile path ("2/000/752/000.gph" -> 752000), as RoutingSet.level2TileId counts. */
        fun level2Id(path: String): Int? =
            if (path.startsWith("2/") && path.endsWith(".gph")) path.removePrefix("2/").removeSuffix(".gph").replace("/", "").toIntOrNull() else null
    }
}
