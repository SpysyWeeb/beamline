package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.GeoPoint

/** One row of a search over several packs: the engine's [result] and the pack it came from. */
data class PackResult(val packId: String, val result: SearchResult)

/** The answer of [SearchHub.search]. */
data class MultiSearchResponse(
    /** The text searched: the engine's cut (rule S5). */
    val query: String,
    val results: List<PackResult>,
    /** The packs asked (rule S3) that answered, in merge order: the one containing the position first (audit F9: one whose search failed is left out). */
    val packsAsked: List<String>,
    /** True when every asked pack has the same ranking_sha256, so the rows are merged by score (S4). */
    val mergedByScore: Boolean,
    /** The house number the engine read ("4319 peach st"), if any (from the first asked pack). */
    val houseNumber: String?,
    /** True when every asked pack said the position is outside it; null without a position or a pack. */
    val outOfCoverage: Boolean?,
    val ms: Double,
    /** 0.1.40 (P6): the place the words name, from the first asked pack whose answer names one ("coffee in corry"); null otherwise. */
    val namedPlace: NamedPlace? = null,
    /** An asked pack's own state is named ([SearchResponse.ownState]): the answer is made by [MultiPackSearch.ofNamedState]. */
    val ownState: Boolean = false,
    /** The text ends in the word of an asked pack's state, but it is a name in another asked pack ("Quokka MD"): no state is named. */
    val stateWordInName: Boolean = false,
)

/**
 * Rules S3 and S4 of docs/architecture.md 3.8, as pure functions ([SearchHub] runs S3 on the packs'
 * boxes, before it opens one, and S4 on the answers of those it asked).
 */
object MultiPackSearch {
    /**
     * S3: every pack whose bounds grown by [marginKm] contain [near]; with none, the pack nearest
     * to it. Order: a pack containing [near] (plain bounds) first, then by distance from [near] to
     * the pack's bounds, then pack id. Without a position every pack is asked, by pack id (a choice
     * of this track: S3 names no rule for that case).
     */
    fun packsToAsk(packs: List<PackInfo>, near: GeoPoint?, marginKm: Double): List<PackInfo> {
        if (packs.isEmpty()) return emptyList()
        if (near == null) return packs.sortedBy { it.packId }
        val order = compareBy<PackInfo>({ if (it.bounds.contains(near)) 0 else 1 }, { distanceToBoundsKm(near, it) }, { it.packId })
        val inside = packs.filter { it.bounds.grownByKm(marginKm).contains(near) }
        if (inside.isNotEmpty()) return inside.sortedWith(order)
        return listOf(packs.minWith(order))
    }

    /** Great-circle km from [p] to the nearest point of [pack]'s bounds (0 inside). */
    fun distanceToBoundsKm(p: GeoPoint, pack: PackInfo): Double {
        val b = pack.bounds
        val lat = p.lat.coerceIn(b.south, b.north)
        val lon = p.lon.coerceIn(b.west, b.east)
        return Geo.haversineKm(p.lat, p.lon, lat, lon)
    }

    /**
     * S4, before [merge]: the answers to use when the text names the state of an asked pack ("pizza akron ohio",
     * [SearchResponse.ownState]); [answers] as they are when it names none. The place is the named
     * state's: another pack may have a town of that name, or one called like the state. That state's answer is used alone
     * when a row of it lies in the place (or is the place, when nothing else was typed), not one that only shares a word
     * with the text: the town itself, for a brand that state does not have. Else the other packs' rows stay beside it, so
     * that a nearer branch across the state line shows: each is asked [again] for what the text looks for, around the
     * place (null, or nothing to ask for: its first answer), and none of its rows is in the place. Rows that only share a
     * word and guessed spellings are what a pack answers for a thing it does not know: when another pack has it as a brand
     * or a category they go, for they would come before it ("Weirton" and its city hall, or a name one letter off, before
     * the nearest branch) or say that the place has it. A guess with the name of such a row ("panra bread") is a branch its
     * pack knows only by name: it stays, with that row's tier, so that the list puts it among the branches, nearest first.
     * Beside rows of another pack that match by name they all stay: the text may be a name in the place, one word off.
     *
     * With no place in the text ("walmart ohio") the named state's answer is used alone when it has the thing: a row that
     * is no guess and more than a shared word, or a guess with the name of a brand or category row of another pack. But when
     * another pack has an entry whose name holds all the words, the state's among them, they are a name and name no state.
     * What a copied text has after the state's word ("Quokka MD, USA") is in no name: the other packs are asked [again] for
     * the words before it, with no place.
     */
    fun ofNamedState(
        answers: List<Pair<PackInfo, SearchResponse>>, again: (PackInfo, String, NamedPlace?) -> List<SearchResult>?,
    ): List<Pair<PackInfo, SearchResponse>> {
        val named = answers.firstOrNull { it.second.ownState } ?: return answers
        val (place, what) = named.second.let { it.namedPlace to it.what }
        val sharesAWord = { r: SearchResult -> r.tier == "any_word" }
        val aGuess = { r: SearchResult -> r.tier?.startsWith("fuzzy") == true }
        val matches = { r: SearchResult -> !sharesAWord(r) && !aGuess(r) }
        val name = { r: SearchResult -> r.kind to foldText(r.title) }
        val branchesIn = { of: List<Pair<PackInfo, SearchResponse>> ->
            of.flatMap { it.second.results }.filter { it.tier in ListRule.CLASS_TIERS }.associate { name(it) to it.tier }
        }
        val inPlace = { r: SearchResult -> !sharesAWord(r) && (r.inPlace == true || (place == null && r.kind == SearchResult.Kind.PLACE)) }
        if (named.second.results.any(inPlace)) return listOf(named)
        val known = branchesIn(answers)
        if (place == null && named.second.results.any { matches(it) || (aGuess(it) && name(it) in known) }) {
            val typed = named.second.upToState.joinToString(" ")
            val without = if (foldText(named.second.query) == typed) answers else answers.map { a ->
                if (a === named) a else a.first to a.second.copy(results = again(a.first, typed, null) ?: a.second.results)
            }
            // the state's word is looked for in the name: the other pack may have taken it off too ("pa")
            val word = typed.substringAfterLast(' ')
            val aName = without.any { (_, r) ->
                !r.ownState && r.results.any { matches(it) && it.tier !in ListRule.CLASS_TIERS && word in foldText(it.title).split(' ') }
            }
            return if (aName) without.map { (pack, r) -> pack to r.copy(ownState = false) } else listOf(named)
        }
        val used = answers.map { a ->
            if (a === named) return@map a
            val (pack, r) = a
            val rows = (if (place != null && what != null) again(pack, what, place) else null) ?: r.results
            pack to r.copy(results = rows.map { it.copy(inPlace = false) }, namedPlace = null)
        }
        val branches = branchesIn(used)
        if (what == null || branches.isEmpty()) return used
        return used.map { (pack, r) ->
            pack to r.copy(results = r.results.filterNot(sharesAWord).mapNotNull { row ->
                if (aGuess(row)) branches[name(row)]?.let { row.copy(tier = it) } else row
            })
        }
    }

    /**
     * S4: [answers] in the order of [packsToAsk]. Rows that lead ([SearchResult.lead] 1 to 3) come first. When rows of
     * two or more packs are merged, three rules take `lead` from some of them, which then are ordinary rows; (1) and (2)
     * before the leading rows are put in order, (3) after. (1) A row the address step added (kind ADDRESS) that is not
     * in the typed place ([SearchResult.inPlace] not true) leads only within [SearchService.NEAR_KM] of where the search
     * is ranked: the place the words name (of the first answer that names one), else the position (the row's
     * distance); with neither it keeps its lead. (2) When a pack's answer leads nothing and holds a house its engine
     * located (a street row with an address point), a leading row of another pack that is not in the typed place and
     * that the order of the ordinary rows puts after that house (merged by score: a lower score, or an equal score in a
     * later pack; pack by pack: a later pack) does not lead. The leading rows left: those in the typed place first,
     * then the others, each group with each pack's in its own order and the packs' merged by [AddressOrder.workingKm]
     * of the row's distance (smaller first; of two equal the address point, then pack order; rows without a distance
     * last). (3) A house an engine located (a street row: its address point, or the row it has for the whole number of a
     * typed letter number) that is not in the typed place and lies more than [SearchService.NEAR_KM] from where the
     * search is ranked (measured as in rule 1; a row without a distance is not far) keeps `lead` only as the first of
     * these rows. Of the rows left the first
     * [AddressOrder.MAX_LEAD] keep `lead`, renumbered 1, 2, 3, and any further one becomes an ordinary row. Then
     * the ordinary rows: when every asked pack has the same non-null searchRankingSha256 (or only one was asked) merged
     * by score (ties: pack order, then each pack's own order); otherwise pack by pack in that order, each in its own
     * order. Of the rows marked [SearchResult.LEAD_LAST] only the nearest stays (measured from the place the words
     * name when they name one, else from the ranking position), as the last row, inside [limit].
     * Duplicates (same kind, same folded title — the exact title when the fold is empty — within [dedupeM] metres):
     * a leading row or the row kept last is never dropped as one, the ordinary row is; of two ordinary rows the
     * higher score is kept, in the place of the first seen. At most [limit].
     */
    fun merge(answers: List<Pair<PackInfo, SearchResponse>>, dedupeM: Double, limit: Int): Pair<List<PackResult>, Boolean> {
        val hashes = answers.map { it.first.searchRankingSha256 }
        val byScore = answers.size <= 1 || (hashes.all { it != null } && hashes.toSet().size == 1)
        val rows = answers.flatMap { (pack, r) -> r.results.map { PackResult(pack.packId, it) } }
        // each pack's rows (indices into rows), and its leading rows in the order of their lead
        var from = 0
        val byPack = answers.map { (_, r) -> (from until from + r.results.size).also { from += r.results.size } }
        val leadingByPack = byPack.map { range -> range.filter { leads(rows[it].result) }.sortedBy { rows[it].result.lead } }
        val place = answers.firstNotNullOfOrNull { it.second.namedPlace }
        // the distance from the place the words name, else from the position
        val km = { x: SearchResult -> if (place != null) Geo.haversineKm(place.lat, place.lon, x.lat, x.lon) else x.distanceKm }
        val held = heldDown(rows, byPack, leadingByPack, byScore, km)
        val left = leadingByPack.map { l -> l.filter { it !in held } }
        val inOrder = byWorkingKm(left.map { l -> l.filter { rows[it].result.inPlace == true } }, rows) +
            byWorkingKm(left.map { l -> l.filter { rows[it].result.inPlace != true } }, rows)
        // a far house an engine located leads only as the first of them (rule 3)
        val farBehind = if (byPack.count { !it.isEmpty() } < 2) emptyList() else inOrder.drop(1).filter { i ->
            val x = rows[i].result
            x.kind == SearchResult.Kind.STREET && x.inPlace != true &&
                km(x)?.let { it > SearchService.NEAR_KM } == true
        }
        val leading = inOrder - farBehind.toSet()
        val head = leading.take(AddressOrder.MAX_LEAD)
        val demoted = held + farBehind + leading.drop(AddressOrder.MAX_LEAD)
        val lastAt = rows.indices.filter { rows[it].result.lead == SearchResult.LEAD_LAST }.minByOrNull { km(rows[it].result) ?: Double.MAX_VALUE }
        val first = head.mapIndexed { n, i -> rows[i].withLead(n + 1) }
        val last = listOfNotNull(lastAt?.let { rows[it] })
        val other = rows.indices.filter { i -> i in demoted || (!leads(rows[i].result) && rows[i].result.lead != SearchResult.LEAD_LAST) }
            .map { i -> if (i in demoted) rows[i].withLead(null) else rows[i] }
        val ordered = if (byScore) other.sortedByDescending { it.result.score } else other   // stable: ties keep pack order
        val special = first + last
        val kept = ArrayList<PackResult>()
        for (row in ordered) {
            if (special.any { same(it.result, row.result, dedupeM) }) continue
            val i = kept.indexOfFirst { same(it.result, row.result, dedupeM) }
            if (i < 0) kept.add(row) else if (row.result.score > kept[i].result.score) kept[i] = row
        }
        val top = first.take(limit)
        val end = last.take(limit - top.size)
        return (top + kept.take(limit - top.size - end.size) + end) to byScore
    }

    private fun leads(r: SearchResult) = (r.lead ?: 0) > 0

    /**
     * The leading rows (indices into [rows]; [byPack] each pack's rows, [leadingByPack] its leading ones) that do not
     * lead when rows of two or more packs are merged ([merge], rules 1 and 2): a row the address step added, not in the
     * typed place, more than [SearchService.NEAR_KM] away ([km]); and a row of another pack, not in the typed place, that the order
     * of the ordinary rows ([byScore]) puts after a house the engine of a pack that leads nothing located.
     */
    private fun heldDown(
        rows: List<PackResult>, byPack: List<IntRange>, leadingByPack: List<List<Int>>, byScore: Boolean, km: (SearchResult) -> Double?,
    ): Set<Int> {
        if (byPack.count { !it.isEmpty() } < 2) return emptySet()
        val leading = leadingByPack.flatten()
        val held = leading.filterTo(HashSet()) { i ->
            val x = rows[i].result
            x.kind == SearchResult.Kind.ADDRESS && x.inPlace != true && km(x)?.let { it > SearchService.NEAR_KM } == true
        }
        for ((p, range) in byPack.withIndex()) {
            if (leadingByPack[p].isNotEmpty()) continue
            for (house in range.map { rows[it].result }) {
                if (house.kind != SearchResult.Kind.STREET || house.address?.accuracy != AddressInfo.Accuracy.POINT) continue
                held += leading.filter { i ->
                    val x = rows[i].result
                    val later = byPack.indexOfFirst { i in it } > p
                    x.inPlace != true && (if (byScore) x.score < house.score || (x.score == house.score && later) else later)
                }
            }
        }
        return held
    }

    private fun PackResult.withLead(lead: Int?) = if (result.lead == lead) this else copy(result = result.copy(lead = lead))

    /**
     * The packs' leading rows ([byPack]: indices into [rows], each pack's in its own order) as one list: each step takes
     * the pack's next row with the smallest working distance (of two equal the address point, then the earlier pack).
     */
    private fun byWorkingKm(byPack: List<List<Int>>, rows: List<PackResult>): List<Int> {
        fun working(i: Int) = rows[i].result.let { AddressOrder.workingKm(it.address?.accuracy == AddressInfo.Accuracy.POINT, it.distanceKm) }
        val order = compareBy<Int>({ if (working(it) == null) 1 else 0 }, { working(it) ?: 0.0 },
            { if (rows[it].result.address?.accuracy == AddressInfo.Accuracy.POINT) 0 else 1 })
        val next = IntArray(byPack.size)
        val out = ArrayList<Int>()
        while (true) {
            var best = -1
            for (p in byPack.indices) {
                if (next[p] >= byPack[p].size) continue
                if (best < 0 || order.compare(byPack[p][next[p]], byPack[best][next[best]]) < 0) best = p
            }
            if (best < 0) return out
            out += byPack[best][next[best]++]
        }
    }

    private fun same(a: SearchResult, b: SearchResult, dedupeM: Double): Boolean {
        if (a.kind != b.kind) return false
        val fa = foldText(a.title)
        val fb = foldText(b.title)
        val equal = if (fa.isEmpty() && fb.isEmpty()) a.title == b.title else fa == fb
        return equal && Geo.haversineKm(a.lat, a.lon, b.lat, b.lon) * 1000.0 <= dedupeM
    }
}
