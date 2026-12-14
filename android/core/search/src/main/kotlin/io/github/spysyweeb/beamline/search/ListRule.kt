package io.github.spysyweeb.beamline.search

/**
 * Which rows of an answer the search screen lists, in which order, and whether its line says "None in": pure
 * functions, so that whatever lists an answer lists it as the screen does.
 */
object ListRule {
    /** The kinds of match that answer "which of these is near me": a category word ("gas") or a brand ("sheetz"). */
    val CLASS_TIERS: Set<String> = setOf("category", "brand")

    /**
     * The rows shown for an answer, the same in the list and on the map (the owner, 2026-11-21). An answer
     * led by a category or a brand match: its own places first by S11's rule (the nearest first, up to
     * on_map.max_results within on_map.within_km, 25 miles, or the nearest on_map.nearest_when_none_within when
     * none is that close, [nearestOnMap]), then the rows that only matched by name, within 25 miles, nearest
     * first (P2, 0.1.40). Any other answer (a name, a street, an address): the engine's best merge.limit, its
     * best match first and the others nearest first (P6, 0.1.40, [bestThenNearest]); when address rows lead
     * ([SearchResult.lead]), [leadsFirst]. "Nearest" is measured from the place the words name when they name one
     * ("coffee in corry"), else from the ranking position.
     */
    fun shaped(r: MultiSearchResponse, rules: SearchAppRules): MultiSearchResponse {
        val first = r.results.firstOrNull()?.result ?: return r
        val km = distanceFor(r)
        if (first.tier !in CLASS_TIERS) return r.copy(results = leadsFirst(r.results, km, rules.mergeLimit))
        val (own, other) = r.results.partition { it.result.tier in CLASS_TIERS }
        val head = nearestOnMap(own, km, rules)
        return r.copy(results = (head + withinNearest(other, km, rules)).take(rules.mapMaxResults))
    }

    /**
     * An answer not led by a category or a brand: the leading address rows (lead 1, 2, 3) in their order; then the
     * engine's best of the other rows, as many as fill [limit] together with the leading rows and the row kept last,
     * nearest first (with a leading row all of them; with none [bestThenNearest]: the best kept first); then the row
     * kept last ([SearchResult.LEAD_LAST]). With neither, the engine's best [limit] by [bestThenNearest].
     */
    private fun leadsFirst(items: List<PackResult>, km: (PackResult) -> Double?, limit: Int): List<PackResult> {
        val leading = items.filter { (it.result.lead ?: 0) > 0 }.sortedBy { it.result.lead }
        val last = items.firstOrNull { it.result.lead == SearchResult.LEAD_LAST }
        if (leading.isEmpty() && last == null) return bestThenNearest(items.take(limit), km)
        val room = (limit - leading.size - (if (last != null) 1 else 0)).coerceAtLeast(0)
        val others = items.filter { (it.result.lead ?: 0) <= 0 && it !== last }.take(room)
        val rest = if (leading.isNotEmpty()) {
            others.withIndex().sortedWith(compareBy({ km(it.value) ?: Double.MAX_VALUE }, { it.index })).map { it.value }
        } else {
            bestThenNearest(others, km)
        }
        return leading + rest + listOfNotNull(last)
    }

    /** P6: how far a row is for the order and the 25 miles: from the place the words name, else the engine's distance from the ranking position. */
    fun distanceFor(r: MultiSearchResponse): (PackResult) -> Double? {
        val at = r.namedPlace ?: return { it.result.distanceKm }
        return { Geo.haversineKm(at.lat, at.lon, it.result.lat, it.result.lon) }
    }

    /** "None in <town>. Nearest shown.": the words name a place, there are rows, and every row is outside it. */
    fun noneIn(r: MultiSearchResponse): Boolean =
        r.namedPlace != null && r.results.isNotEmpty() && r.results.all { it.result.inPlace == false }

    /**
     * Rule S11: which of the engine's matches go on the map, nearest first (ties in the engine's order):
     * those within [SearchAppRules.mapWithinKm], at most [SearchAppRules.mapMaxResults]; when none is
     * that close, the nearest [SearchAppRules.mapNearestWhenNone] anyway. Matches without a distance
     * come after the others in the engine's order and count as not within; when none has one (no
     * ranking position), the engine's first [SearchAppRules.mapMaxResults].
     */
    fun <T> nearestOnMap(items: List<T>, km: (T) -> Double?, rules: SearchAppRules): List<T> {
        if (items.none { km(it) != null }) return items.take(rules.mapMaxResults)
        val sorted = items.withIndex().sortedWith(compareBy({ km(it.value) ?: Double.MAX_VALUE }, { it.index })).map { it.value }
        val within = sorted.filter { d -> km(d)?.let { it <= rules.mapWithinKm } == true }
        return if (within.isNotEmpty()) within.take(rules.mapMaxResults) else sorted.take(minOf(rules.mapNearestWhenNone, rules.mapMaxResults))
    }

    /**
     * P6 (0.1.40): an answer not led by a category or a brand: the engine's best match first, then the
     * others nearest first (ties, and rows without a distance at the end, in the engine's order); none with
     * a distance (no ranking position, no named place): the engine's order.
     */
    fun <T> bestThenNearest(items: List<T>, km: (T) -> Double?): List<T> {
        if (items.size < 3 || items.drop(1).none { km(it) != null }) return items
        val rest = items.drop(1).withIndex().sortedWith(compareBy({ km(it.value) ?: Double.MAX_VALUE }, { it.index })).map { it.value }
        return listOf(items[0]) + rest
    }

    /**
     * P2 (0.1.40): the rows of a category's or brand's answer that only matched by name ("Erie Animal
     * Hospital" for "hospital"): after the category's own, only those within on_map.within_km, nearest
     * first; none with a distance (no position): the engine's order.
     */
    fun <T> withinNearest(items: List<T>, km: (T) -> Double?, rules: SearchAppRules): List<T> {
        if (items.none { km(it) != null }) return items
        return items.withIndex().filter { (_, v) -> km(v)?.let { it <= rules.mapWithinKm } == true }
            .sortedWith(compareBy({ km(it.value)!! }, { it.index })).map { it.value }
    }
}
