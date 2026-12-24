package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Search over the installed packs (docs/architecture.md 2.2 "how each consumer obtains its data",
 * rules S3-S5 of 3.8, decisions 6.11, 6.12 and 6.17). One handle ([SearchService]) per pack per
 * generation of [InstalledSet]: on a new generation the next call opens new handles and closes the
 * old ones first (no call is running on them: the hub's public calls are serialised), so a replaced
 * or removed pack's file is never held open after the next call (rule 3 of 2.2). A call opens only the
 * packs it needs, chosen by their boxes ([PackInfo.bounds], from the installed list, so no search file
 * is opened to choose): a search those rule S3 asks ([toAsk]), a lookup at a point those that cover it
 * ([covering]), the lights of a route those near it ([signalsIn]). A handle not used for [IDLE_CLOSE_MS]
 * is closed; the next call that needs it opens it again. Each handle is checked and warmed up at open:
 *
 *  - the fingerprint check at open (2.11): the search part's `addr_key_fingerprint` must equal
 *    [expectedFingerprint] (this app's port over the bundled spelling list), and an attached
 *    address file's `key_fingerprint`, when it has one, too; otherwise that pack's search is
 *    unusable ([problems], "built with another address normaliser") and map and routing are not
 *    touched. A search part without a fingerprint is refused the same way. [expectedFingerprint]
 *    null switches the check off (tests and tools only);
 *  - the warm-up read of decision 6.17 ([SearchService.warmUp]) when [warmUp] is true.
 *
 * A pack is searched when it has a search file and no [PackInfo.searchProblem]; any other is passed over.
 * Never logs (PV2); the problems are fixed texts (no exception message is kept).
 *
 * A pack whose file could not be opened, or whose search failed (audit F9: it is left out of that answer, its
 * handle closed), is refused until [OPEN_RETRY_MS] have passed on [clock] (audit F54: a transient BUSY or IO
 * error); then the next call opens it again. A pack refused after a failed search, or one that was open before and
 * cannot be opened again, still has search data ([hasSearchData]) and a search that asks it fails until the retry, so
 * the screen says the map data could not be read, not that there is none; when the retry cannot open it either, it is
 * left out like one that never could be opened. A fingerprint refusal stays for the generation. [release] closes
 * every open handle (they open again lazily on the next call).
 */
class SearchHub(
    private val rules: SearchAppRules = SearchAppRules.bundled(),
    private val expectedFingerprint: String? = AddrKeyFingerprint.app(),
    private val opener: (PackInfo) -> SearchService = { SearchService.open(it.searchFile!!, it.addressesFile) },
    private val warmUp: Boolean = true,
    /** Milliseconds of a monotonic clock (the retry of [OPEN_RETRY_MS]); tests hand a fake one. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Runs a block after so many milliseconds, on a background thread (the check of [IDLE_CLOSE_MS]); tests hand a fake one. */
    private val later: (Long, () -> Unit) -> Unit = { ms, run -> CoroutineScope(Dispatchers.IO).launch { delay(ms); run() } },
) : AutoCloseable {
    /** An open pack; [usedAt]: when a call last asked for it ([clock]). */
    private class Handle(val service: SearchService, var usedAt: Long)

    @Volatile private var generation: Long? = null
    private val open = LinkedHashMap<String, Handle>()
    /**
     * The packs opened in this generation that have not failed since: when one cannot be opened again, it still has search
     * data for now ([CANNOT_READ]); when its next opening fails too, it is one that cannot be opened ([CANNOT_OPEN]).
     */
    private val openedOnce = HashSet<String>()
    /** A check for unused handles is waiting ([closeUnused]). */
    private var checkWaits = false
    private val refused = LinkedHashMap<String, String>()
    /** When a refusal that is tried again ([CANNOT_OPEN], [CANNOT_READ]) was made, by pack id ([clock]). */
    private val refusedAt = HashMap<String, Long>()
    /** A copy of [refused], replaced whenever it changes: read from any thread without waiting for a running query. */
    @Volatile private var refusedSnapshot: Map<String, String> = emptyMap()
    private val maxQueryChars by lazy { Ranking.load().maxQueryChars }

    /** The generation whose handles are open (null before the first call). Never blocks. */
    val openGeneration: Long? get() = generation

    /**
     * Why a pack's search is not used in the current generation (this hub's checks), by pack id.
     * Never blocks (a snapshot), so the main thread may read it while a query runs.
     */
    val problems: Map<String, String> get() = refusedSnapshot

    /** The packs of [set] with a search part the hub may use (it may still refuse one at open). */
    fun candidates(set: InstalledSet): List<PackInfo> = set.packs.filter { it.searchFile != null && it.searchProblem == null }

    /**
     * Opens, checks and warms up the packs a search around [near] asks (call when the search screen opens); without a
     * position every candidate, as such a search asks them all.
     */
    @Synchronized
    fun prepare(set: InstalledSet, near: GeoPoint? = null) {
        switchTo(set)
        toAsk(set, near)
    }

    /**
     * True when at least one pack of [set] can be searched (opens the packs a search around [near] asks, no other); a
     * pack whose search failed counts until its retry ([CANNOT_READ]: it has search data, it cannot be read now).
     */
    @Synchronized
    fun hasSearchData(set: InstalledSet, near: GeoPoint? = null): Boolean {
        switchTo(set)
        return toAsk(set, near).isNotEmpty()
    }

    /**
     * Rules S3-S5: asks the packs of [MultiPackSearch.packsToAsk] around [near] with [text] (cut by
     * each engine to max_query_chars) and merges their answers ([MultiPackSearch.merge]); when the text names the state
     * of one of them, those [MultiPackSearch.ofNamedState] gives.
     */
    @Synchronized
    fun search(set: InstalledSet, text: String, near: GeoPoint?, limit: Int = rules.mergeLimit): MultiSearchResponse {
        val t0 = System.nanoTime()
        switchTo(set)
        val asked = toAsk(set, near)
        // audit F9: each pack on its own; one that throws is left out of this answer (its handle closed, refused
        // until the retry of F54, and failing as it did until then); the call throws only when every asked pack failed
        val answers = ArrayList<Pair<PackInfo, SearchResponse>>()
        var failure: Exception? = null
        fun ask(p: PackInfo, words: String, at: GeoPoint?): SearchResponse? {
            val s = service(p)
            if (s == null) {
                failure = failure ?: IllegalStateException(CANNOT_READ)
                return null
            }
            return try {
                s.search(words, at?.lat, at?.lon, limit)
            } catch (e: Exception) {
                failure = e
                open.remove(p.packId)
                runCatching { s.close() }
                openedOnce -= p.packId
                refuse(p.packId, CANNOT_READ, retry = true)
                null
            }
        }
        for (p in asked) ask(p, text, near)?.let { answers += p to it }
        failure?.let { if (answers.isEmpty()) throw it }
        val used = MultiPackSearch.ofNamedState(answers) { p, what, place ->
            // the space: these words are finished, a town or the country stood after them; a row's distance stays the one from the position
            ask(p, "$what ", place?.let { GeoPoint(it.lat, it.lon) } ?: near)?.results?.map { r ->
                r.copy(distanceKm = near?.let { Py.round(Geo.haversineKm(it.lat, it.lon, r.lat, r.lon), 2) })
            }
        }
        val (rows, byScore) = MultiPackSearch.merge(used, rules.dedupeM, limit)
        val cover = answers.map { it.second.outOfCoverage }
        return MultiSearchResponse(
            query = answers.firstOrNull()?.second?.query ?: SearchEngine.capCodePoints(text, maxQueryChars),
            results = rows,
            packsAsked = answers.map { it.first.packId },
            mergedByScore = byScore,
            houseNumber = used.firstNotNullOfOrNull { it.second.houseNumber },
            outOfCoverage = when {
                cover.isEmpty() || cover.any { it == null } -> null
                else -> cover.all { it == true }
            },
            ms = Py.round((System.nanoTime() - t0) / 1e6, 2),
            namedPlace = used.firstNotNullOfOrNull { it.second.namedPlace },
            ownState = used.any { it.second.ownState },
            stateWordInName = answers.any { it.second.ownState } && used.none { it.second.ownState },
        )
    }

    /**
     * Rule S10 for a place without a search id: hours, phone and website of the POIs named [name]
     * within details.match_within_m of [point] in an installed pack that covers it, when they are
     * sure ([SearchEngine.detailsNamedNear]), with "packId:searchId" of the nearest; null otherwise.
     */
    @Synchronized
    fun detailsAt(set: InstalledSet, name: String, point: GeoPoint): Pair<String, PoiDetails>? {
        switchTo(set)
        for ((p, s) in covering(set, point)) {
            val (id, d) = s.detailsNamedNear(name, point.lat, point.lon, rules.detailsMatchM) ?: continue
            return "${p.packId}:$id" to d
        }
        return null
    }

    /**
     * Where customers go into the place named [name] at [point] (docs/next-round.md item 28): the front
     * door of the POI of that name within details.match_within_m of the point, in an installed pack that
     * covers it ([SearchEngine.doorNamedNear]); null when it has none. The trip planner ends a route to a
     * large store at the lane by this door.
     */
    @Synchronized
    fun doorAt(set: InstalledSet, name: String, point: GeoPoint): GeoPoint? {
        switchTo(set)
        for ((_, s) in covering(set, point)) {
            val (lat, lon) = s.doorNamedNear(name, point.lat, point.lon, rules.detailsMatchM) ?: continue
            return GeoPoint(lat, lon)
        }
        return null
    }

    /**
     * The traffic lights the installed packs have in the given cells (docs/next-round.md item 36;
     * [SearchEngine.signals]): every usable pack near them is asked (a cell on a state line has lights of both). Near
     * is rule S3's margin: a pack's lights are those of its map extract, which can reach a little over the state line.
     */
    @Synchronized
    fun signalsIn(set: InstalledSet, cells: Collection<Long>): List<GeoPoint> {
        switchTo(set)
        val out = LinkedHashSet<GeoPoint>()
        for (p in candidates(set)) {
            val box = p.bounds.grownByKm(rules.packMarginKm)
            if (cells.none { box.contains(cornerOf(it)) }) continue
            val s = service(p) ?: continue
            for ((lat, lon) in s.signals(cells)) out += GeoPoint(lat, lon)
        }
        return out.toList()
    }

    /**
     * The street at [point] (a dropped pin; docs/next-round.md item 31): the nearest street line of an
     * installed pack that covers the point ([SearchEngine.nearStreet]); null when no street is that near
     * or the pack was built before the streets' lines.
     */
    @Synchronized
    fun streetAt(set: InstalledSet, point: GeoPoint): NearStreet? {
        switchTo(set)
        for ((_, s) in covering(set, point)) {
            return s.nearStreet(point.lat, point.lon) ?: continue
        }
        return null
    }

    /**
     * 0.1.40 (play test P6): the town nearest [point] within [withinKm] ([SearchEngine.placeNear]) in an
     * installed pack that covers the point; null when none is that near or no pack there can be searched.
     */
    @Synchronized
    fun placeNear(set: InstalledSet, point: GeoPoint, withinKm: Double): String? {
        switchTo(set)
        for ((_, s) in covering(set, point)) {
            s.placeNear(point.lat, point.lon, withinKm)?.let { return it }
        }
        return null
    }

    /**
     * Rule S10 for one place with a search id (a result, a recent): the details of [id] in the pack
     * [packId] when that entry is still the place ([SearchEngine.isNamedNear]: its name and within
     * details.match_within_m of [point]); else, as for a place without one, by [name] and [point]
     * ([detailsAt]). A recent kept from an older pack build never shows another place's details (batch G).
     */
    @Synchronized
    fun detailsOf(set: InstalledSet, packId: String, id: Long, name: String, point: GeoPoint): PoiDetails? {
        switchTo(set)
        val pack = candidates(set).firstOrNull { it.packId == packId }
        val s = pack?.let { service(it) }
        if (s != null && s.isNamedNear(id, name, point.lat, point.lon, rules.detailsMatchM)) {
            s.poiDetails(listOf(id))[id]?.let { return it }
        }
        return detailsAt(set, name, point)?.second
    }

    /**
     * Opening hours, phone and website of [ids] in the pack [packId] of [set] ([SearchEngine.poiDetails]);
     * empty when that pack is not installed, has no usable search part or the ids are not POIs.
     */
    @Synchronized
    fun details(set: InstalledSet, packId: String, ids: Collection<Long>): Map<Long, PoiDetails> {
        switchTo(set)
        val pack = candidates(set).firstOrNull { it.packId == packId } ?: return emptyMap()
        return service(pack)?.poiDetails(ids) ?: emptyMap()
    }

    /**
     * Batch O3 (docs/online-design.md 4.3): the named POIs within [withinM] of [point] in the installed
     * packs that cover it ([SearchEngine.poisNear]), nearest first; empty without search data there.
     */
    @Synchronized
    fun poisNear(set: InstalledSet, point: GeoPoint, withinM: Double): List<NearbyPoi> {
        switchTo(set)
        return covering(set, point).flatMap { (_, s) -> s.poisNear(point.lat, point.lon, withinM) }.sortedBy { it.distanceM }.toList()
    }

    /**
     * Batch O3 ("View all"): the categories of an installed pack with search data ([SearchEngine.categories]): audit F57
     * part 4 (0.1.44), the packs whose bounds hold [near] (where the search is ranked) first, then the rest in order.
     */
    @Synchronized
    fun categories(set: InstalledSet, near: GeoPoint? = null): List<CategoryInfo> {
        switchTo(set)
        val all = candidates(set)
        val here = if (near == null) emptyList() else all.filter { it.bounds.contains(near) }
        for (p in here + (all - here.toSet())) {
            val s = service(p) ?: continue
            return s.categories()
        }
        return emptyList()
    }

    /**
     * Audit F54: closes every open handle (a replaced or removed pack's file is no longer held open); the packs
     * open again lazily on the next call. The generation and the refusals stay.
     */
    @Synchronized
    fun release() {
        for (h in open.values) runCatching { h.service.close() }
        open.clear()
    }

    @Synchronized
    override fun close() {
        closeAll()
        generation = null
    }

    private fun switchTo(set: InstalledSet) {
        if (generation == set.generation) return
        closeAll()
        generation = set.generation
    }

    private fun closeAll() {
        release()
        openedOnce.clear()
        refused.clear()
        refusedAt.clear()
        refusedSnapshot = emptyMap()
    }

    /**
     * Rule S3 ([MultiPackSearch.packsToAsk] around [near]) on the packs that can be used, opening only those it names: when
     * none of them can be, those it names among the rest, so the answer is the one with every pack opened beforehand.
     * A pack whose search failed is one of them until its retry (it is asked and fails, [CANNOT_READ]).
     */
    private fun toAsk(set: InstalledSet, near: GeoPoint?): List<PackInfo> {
        var left = candidates(set)
        while (left.isNotEmpty()) {
            val named = MultiPackSearch.packsToAsk(left, near, rules.packMarginKm)
            val usable = named.filter { service(it) != null || readFailed(it) }
            if (usable.isNotEmpty()) return usable
            left = left - named.toSet()
        }
        return emptyList()
    }

    /** The packs whose box holds [point] and that can be read, by pack id; each is opened when its turn comes. */
    private fun covering(set: InstalledSet, point: GeoPoint): Sequence<Pair<PackInfo, SearchService>> =
        candidates(set).filter { it.bounds.contains(point) }.sortedBy { it.packId }.asSequence()
            .mapNotNull { p -> service(p)?.let { p to it } }

    /** The south-west corner of a traffic light cell ([SearchEngine.signals]). */
    private fun cornerOf(cell: Long) = GeoPoint((cell / 40000 - 9000) / 100.0, (cell % 40000 - 18000) / 100.0)

    /** Audit F9: [pack]'s search failed and it is refused until the retry ([CANNOT_READ]). */
    private fun readFailed(pack: PackInfo): Boolean = refused[pack.packId] == CANNOT_READ

    /** [retry]: tried again [OPEN_RETRY_MS] later (F54); else refused for the generation (a fingerprint). */
    private fun refuse(packId: String, why: String, retry: Boolean = false) {
        refused[packId] = why
        if (retry) refusedAt[packId] = clock() else refusedAt.remove(packId)
        refusedSnapshot = LinkedHashMap(refused)
    }

    /** The open handle of [pack] in this generation, opening it now; null when refused. Counts as a use of it. */
    private fun service(pack: PackInfo): SearchService? {
        open[pack.packId]?.let { it.usedAt = clock(); return it.service }
        if (pack.packId in refused) {
            val at = refusedAt[pack.packId] ?: return null
            if (clock() - at < OPEN_RETRY_MS) return null
            refused.remove(pack.packId)   // F54: a while later, the file is opened again
            refusedAt.remove(pack.packId)
            refusedSnapshot = LinkedHashMap(refused)
        }
        val s = try {
            opener(pack)
        } catch (_: Exception) {
            // one that was open before has search data, only not now; that holds until the retry
            refuse(pack.packId, if (openedOnce.remove(pack.packId)) CANNOT_READ else CANNOT_OPEN, retry = true)
            return null
        }
        val why = fingerprintProblem(s)
        if (why != null) {
            runCatching { s.close() }
            refuse(pack.packId, why)
            return null
        }
        if (warmUp) runCatching { s.warmUp() }
        open[pack.packId] = Handle(s, clock())
        openedOnce += pack.packId
        if (!checkWaits) checkUnusedIn(IDLE_CLOSE_MS)
        return s
    }

    private fun checkUnusedIn(ms: Long) {
        checkWaits = true
        later(ms) { closeUnused() }
    }

    /** Closes the handles not used for [IDLE_CLOSE_MS]; while others are open the next check is when the first of them is due. */
    @Synchronized
    private fun closeUnused() {
        checkWaits = false
        val now = clock()
        val unused = open.filterValues { now - it.usedAt >= IDLE_CLOSE_MS }
        for (h in unused.values) runCatching { h.service.close() }
        open -= unused.keys
        open.values.minOfOrNull { it.usedAt }?.let { checkUnusedIn(it + IDLE_CLOSE_MS - now) }
    }

    private fun fingerprintProblem(s: SearchService): String? {
        val want = expectedFingerprint ?: return null
        val got = s.engine.meta[META_FINGERPRINT] ?: return NO_FINGERPRINT
        if (got != want) return OTHER_NORMALISER
        val addr = s.addresses?.keyFingerprint
        if (addr != null && addr != want) return OTHER_NORMALISER
        return null
    }

    companion object {
        const val META_FINGERPRINT = "addr_key_fingerprint"
        const val META_RANKING = "ranking_sha256"
        /** The words of PackInfo.searchProblem's own example (docs/architecture.md 2.2). */
        const val OTHER_NORMALISER = "built with another address normaliser"
        const val NO_FINGERPRINT = "built without the address normaliser's fingerprint; rebuild the pack"
        const val CANNOT_OPEN = "the search file could not be opened"
        /** Audit F9: a search of the pack failed; tried again like [CANNOT_OPEN]. */
        const val CANNOT_READ = "the search file could not be read"
        /** Audit F54: how long a pack that could not be opened or read is left out before it is opened again. */
        const val OPEN_RETRY_MS = 30_000L
        /**
         * How long a pack stays open after its last use. An open pack can hold tens of megabytes (page caches, town
         * lists), also while driving, when Android looks for memory; opening one again took 40 ms on an emulator with the
         * file still in memory, 365 ms without. Two minutes is longer than a look at a place on the map and back to the
         * list, so a search in use does not pay for it, and short against a drive.
         */
        const val IDLE_CLOSE_MS = 120_000L
    }
}
