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
)

/**
 * Rules S3 and S4 of docs/architecture.md 3.8, as pure functions ([SearchHub] runs them on the
 * search thread over the open packs).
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
     * S4: [answers] in the order of [packsToAsk]. Rows that lead ([SearchResult.lead] 1 to 3) come first: each
     * pack's in its own order, the packs' merged by [AddressOrder.workingKm] of the row's distance (smaller first; of
     * two equal the address point, then pack order; rows without a distance last); the first
     * [AddressOrder.MAX_LEAD] keep `lead`, renumbered 1, 2, 3, and any further one becomes an ordinary row. Then the
     * ordinary rows: when every asked pack has the same non-null searchRankingSha256 (or only one was asked) merged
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
        // each pack's leading rows (indices into rows), in the order of their lead
        var from = 0
        val leadingByPack = answers.map { (_, r) ->
            val range = from until from + r.results.size
            from += r.results.size
            range.filter { leads(rows[it].result) }.sortedBy { rows[it].result.lead }
        }
        val leading = byWorkingKm(leadingByPack, rows)
        val head = leading.take(AddressOrder.MAX_LEAD)
        val demoted = leading.drop(AddressOrder.MAX_LEAD).toSet()
        val place = answers.firstNotNullOfOrNull { it.second.namedPlace }
        val lastAt = rows.indices.filter { rows[it].result.lead == SearchResult.LEAD_LAST }.minByOrNull { i ->
            val x = rows[i].result
            (if (place != null) Geo.haversineKm(place.lat, place.lon, x.lat, x.lon) else x.distanceKm) ?: Double.MAX_VALUE
        }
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
