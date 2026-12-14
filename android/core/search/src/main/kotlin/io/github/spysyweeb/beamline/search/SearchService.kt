package io.github.spysyweeb.beamline.search

import io.github.spysyweeb.beamline.search.address.AddressHit
import io.github.spysyweeb.beamline.search.address.AddressIndex
import io.github.spysyweeb.beamline.search.address.AlongStreet
import io.github.spysyweeb.beamline.search.address.ParsedAddress

/**
 * What a screen calls: the search engine (the Python reference's answers, unchanged) plus the
 * address lookup for typed house numbers. NOT part of the Python reference; the rule is new and
 * kept small so it is easy to change:
 *
 *  - the engine answers first; it locates a house number only when the pack's address file has
 *    an exact point for it (address_rows) on one of its street results;
 *  - the step runs when the engine read a house number and the address parser (addrlib's port)
 *    reads a street; the reading is the parser's: its number ("12a", "5 1/2", "501-503" as typed;
 *    a letter typed apart, the engine reading the digits alone, is the street's when a street row
 *    the engine shows has the key of the letter and the parser's street among its own keys: "12 j
 *    example ln" is house 12 on "J Example Lane", "12 a example st" with no such street is 12a),
 *    and its town after the last word is weighed ([reading]): a town of the address file in full
 *    is the town; with no space or comma after it, a known town and the beginning of the pack's
 *    state ("exampleton p") is that town in that state, a known town and 1 to 4 digits ("exampleton
 *    pa 169") is that town, its rows whose ZIP begins with them first; words that only begin known
 *    towns ("exampl") are no town, and the step goes on as with none, its rows in towns that begin
 *    with them first; any other words are left out. Another state typed: with no town or ZIP, or
 *    when the engine located a house, the engine's answer as it is; else the lookup's first answer
 *    ([AddressIndex.resolve]) when it has the number (a point or an estimate; titled as a number
 *    row below), after the engine's rows with the lowest score and its note (stateMismatch,
 *    localityMatch false), no row leading. The result row that leads carries [SearchResult.lead]
 *    (rule S4 merges and the list rule keep it first, never cut);
 *  - a number row is a row with the typed number: an exact point with it, an estimate, or, when no
 *    row in the typed place has the number as typed, the point or estimate of its leading whole
 *    number ("12" for "12a", "501" for "501-503"), then titled with the number as typed and shown
 *    as estimated (never a title with a number that was not typed);
 *  - with no town or ZIP typed (or none read: words that are no town of the address file are left
 *    out), the lookup by name is not used (it would pick a street of that name anywhere in the
 *    state); the number rows are gathered around the ranking point (the place the engine named, else
 *    the position), in this order: (a) the houses the engine located on the typed street (one of its
 *    own keys is the typed key or a highway alternative of it, or has its core with no part
 *    contradicting); (c) the number as typed along the street the engine shows (docs/next-round.md
 *    item 55, 0.1.42), by place and not by name ([AddressIndex.alongStreet]: points and census or OSM
 *    ranges whose geometry lies along its line, in any spelling and any ZIP, "Example Flynn Rd" in the
 *    next town's ZIP for OSM's "Example Flinn Road"; points only of its own name or its join key's
 *    core with no part contradicting it, or of a near spelling proven by its range along the line),
 *    not when the engine located a house within [ALONG_SAME_HOUSE_M] of it or of its street's line,
 *    or on the answer's own row (that house is in the list already: a rural house 300 m back from the
 *    road). The street: of the street rows with the first one's name match (not any_word), the one
 *    nearest to the ranking point, else the first; when the engine located the house on it, nothing.
 *    Its own answers first (with those of the piece the user stands on when the engine's rows lack it
 *    and it joins the street), else those of the road's next pieces, followed from piece to piece
 *    (rows of the same name, or sharing a route key with the piece the walk began on: a road known by
 *    its number under several local names; their line joining a line reached; up to
 *    [ALONG_MAX_PIECES] looked along, a stub under [ALONG_STUB_M] only passed on; 0.1.44, audit
 *    F57); the first pieces with an answer end the walk. The closest name wins, then a point, then
 *    the nearest to the line, then the nearest to where the search is ranked. Its street match is the
 *    better of its own key's and its street row's. A road of the name elsewhere is never looked
 *    along, not even one the list shows; (d) the lookup by key within [NEAR_KM] of the ranking point
 *    ([AddressIndex.nearByKey]): the streets of the typed key or a highway alternative, and of a
 *    compatible core when the typed street has a street type, a direction or a highway form; without
 *    one of those, only when the engine read no category and no brand in the text, and then the
 *    typed key only ("11 hill" leads nothing); a street found only as a highway alternative of the
 *    typed key (another road class: "county road 998" for "state route 998") ranks as a street of a
 *    compatible core. One house once. The order, by [AddressOrder] from the ranking point: first the
 *    houses the engine located and the street's answer (the answer along the street shown, or the
 *    row kept for that house in its stead, with the better street match of the two); a house the
 *    engine located more than [NEAR_KM] away stays only as the first of them, and only when no number
 *    row lies within [NEAR_KM] or it is the row the engine's answer puts first (its best score, with
 *    no answer along the street shown); then each row of the lookup by key in its place among the
 *    rows after the last house the engine located exactly on the typed key, never before such a
 *    house; a far located house that a row of the lookup then passes is taken out too. A far located
 *    house taken out leads nothing and stays the engine's own row. With words that begin known towns,
 *    the rows in a town that begins with them first, each group in that order (the other towns' first
 *    row is the first only when there is none of those). Up to [AddressOrder.MAX_LEAD] lead, first in
 *    the answer; the street's answer always has a place when two or more lead (the last, in the stead
 *    of the row there); the engine's rows after them without the same house; titled with the number
 *    and the street row's name when it is under the street's own name, else the data's ("12 N Main
 *    St", "120 Example Flynn Rd"), their own town and ZIP below; inPlace and localityMatch not set (a
 *    link's words open it straight away only in a matched typed town: app HandoverRules). No number
 *    row: the engine's answer as it is;
 *  - with a town or ZIP of the pack's state typed, the number rows are gathered, none standing down
 *    for another: (a) the houses the engine located on the typed street (the typed key is one of the
 *    street's own keys or a highway alternative of it, or has its core with no part contradicting:
 *    [AddressIndex.streetMatch]; or the road under another spelling, when a range or point of the
 *    typed street with the number lies along its line, the census's "Example Flynn Rd" along OSM's
 *    "Example Flinn Road": that house is the typed street's), whatever their match tier; (b) the
 *    lookup by name in the typed town or ZIP ([AddressIndex.resolve], [RESOLVE_LIMIT] answers of its
 *    first tier that locates the number: every place of the name answers); (c) the answer along the
 *    street rows in that place: in a municipality it is or whose mail it takes (a borough's postal
 *    town serving the township around it), or within [ALONG_TOWN_KM] of the place the words name
 *    ([ALONG_POSTAL_KM] for a postal town or a ZIP), each looked along: the nearest row's answer,
 *    which only a row joined to it or in its municipality may beat. A row is in the typed place when
 *    it is filed under it or its municipality
 *    is one the place serves (a located house: its street's municipality); one house once (the same
 *    number within [AddressOrder.SAME_HOUSE_M], or a point and an estimate of one street family within
 *    [AddressOrder.SAME_FAMILY_M]: the point kept; of two of one kind the engine's row, else the
 *    lookup's); ordered by [AddressOrder] (the street match, then the distance from the position with
 *    the credit of a point). Up to [AddressOrder.MAX_LEAD] in the place lead (with the first digits of
 *    a ZIP typed, those whose ZIP begins with them first): inPlace and localityMatch true, the engine's
 *    rows after them without the same house (a house the engine located there is that row, as the
 *    engine gave it). None in the place: a "town" that is the end of the street's own name
 *    ("Carlisle Pike", "Lincoln Way West": the parser read "pike" or "west" as a place), with no ZIP
 *    typed and no place named by the engine, is looked along as with no town typed, along the street
 *    rows whose name ends with those words (0.1.44, audit F57), that answer leading; else, when (a),
 *    (b) and (c) found no number row at all, the lookup by key within [NEAR_KM] of the place named,
 *    else of the position (a row filed under the typed town or in a municipality it serves is in the
 *    place and leads); else the one number row outside the place (the answer along a street within
 *    reach, else the lookup's answer elsewhere nearest the place the words name, not a house the
 *    engine located) is kept last ([SearchResult.LEAD_LAST]), localityMatch false. No number row: the
 *    engine's answer as it is;
 *  - the score of a row this step adds or moves is on the engine's scale, so that rule S4's merge by
 *    score across packs keeps exact addresses first (next run, part 1: "247 Main Street, Conneaut",
 *    exact in Ohio, ranked below an estimated "247 Main St, Conneautville" from Pennsylvania because
 *    the lookup's own score, 4-9, was used): leading and exact (a point) = the best engine score kept +
 *    ranking.json weights.house_located (like an engine-located house); leading and estimated = that
 *    best score + 0.0001; last = the lowest engine score kept - 0.0001 (0 when the engine found
 *    nothing); no leading row scores above the one before it. With no town typed, a leading row that
 *    is the engine's own row, unchanged, and already stands above every row kept (a higher score, or
 *    the same score earlier in the answer) keeps its score.
 * Address results get a stable negative id (FNV-1a 64 of street key, number and ZIP).
 *
 * The input cap (rule S5) is the engine's own: it searches the first ranking.json
 * search.max_query_chars code points, and the address lookup parses that same cut text
 * ([SearchResponse.query]). [limit] as in [SearchEngine.resolveLimit]. Safe to share between
 * threads, like the engine and the index.
 */
class SearchService(
    val engine: SearchEngine,
    val addresses: AddressIndex?,
) : AutoCloseable {

    fun search(text: String, lat: Double? = null, lon: Double? = null, limit: Int? = null): SearchResponse {
        val lim = engine.resolveLimit(limit)
        val r = engine.search(text, lat, lon, lim)
        // audit F53: the address step never throws the engine's answer away (a row the file lacks, a transient
        // SQLite error): on any failure the engine's answer is returned as it was (the exception is dropped, PV2)
        return try {
            withAddress(r, lat, lon, lim)
        } catch (_: Exception) {
            r
        }
    }

    /** The rule of the class comment applied to the engine's answer [r] for the same position and [lim] (tests hand it one). */
    internal fun withAddress(r: SearchResponse, lat: Double?, lon: Double?, lim: Int): SearchResponse {
        val idx = addresses ?: return r
        val engineHn = r.houseNumber ?: return r
        val t0 = System.nanoTime()
        val shapes = HashMap<Long, StreetShape?>()
        val shape: (SearchResult) -> StreetShape? = { row -> shapes.getOrPut(row.id) { engine.streetShape(row.id) } }
        val reading = reading(idx, r.query).let { rd ->   // the engine's cut text (rule S5)
            // a letter typed apart from the number, the engine reading the digits alone: the street's when a street row the
            // engine shows has the key of the letter and the parser's street ([letterOfTheStreet]), else the number's
            val apart = rd.parsed.houseNumber?.let { idx.normalizer.houseNumber(it)?.text }?.let { LETTER_NUMBER.matchEntire(it) }
            if (apart == null || idx.normalizer.houseNumber(engineHn)?.text != apart.groupValues[1]) return@let rd
            letterOfTheStreet(idx, rd.parsed, apart.groupValues[1], apart.groupValues[2], r, shape)?.let { Reading(it, rd.townPrefix, rd.zipPrefix) } ?: rd
        }
        val parsed = reading.parsed
        val typedKey = parsed.streetKey?.ifEmpty { null } ?: return r
        val hn = parsed.houseNumber?.let { idx.normalizer.houseNumber(it) } ?: return r
        val otherState = parsed.state?.lowercase()?.let { st -> idx.state != null && st != idx.state } == true
        // another state typed with no town or ZIP: the engine's answer
        if (otherState && parsed.zip == null && parsed.city.isNullOrEmpty()) return r
        val number = Number(hn.text, hn.int.toString(), typedForm(parsed.input, hn.text), idx.normalizer.houseNumber(engineHn)?.text)
        val user = SearchEngine.validPosition(lat, lon)
        // the houses the engine located: an answer near one of them or near its street's line (a rural house 300 m back
        // from the road; the next piece's house by the line between them), or on its own row, is that house, shown already
        val located = r.results.filter { it.address?.accuracy == AddressInfo.Accuracy.POINT }
        val shown: (AddressHit, SearchResult?) -> Boolean = { h, row ->
            located.any { l ->
                Geo.haversineKm(l.lat, l.lon, h.lat, h.lon) * 1000.0 <= ALONG_SAME_HOUSE_M ||
                    shape(l)?.let { lineM(it, h.lat, h.lon) <= ALONG_SAME_HOUSE_M } == true || l.id == row?.id
            }
        }
        if (otherState) {
            // another state typed with a town or ZIP: when the engine located no house, the lookup's first answer with the
            // number (a point or an estimate) after the engine's rows, the lowest score, with its note; no row leads
            if (located.isNotEmpty()) return r
            val h = idx.resolve(parsed, 1).firstOrNull()?.takeIf { it.houseNumber != null && it.accuracy != "street" } ?: return r
            val kept = r.results.take(lim - 1)
            val res = rowOf(found(h, null, matchOf(h.match)), number, user)
            return r.copy(results = kept + res.copy(score = scoreOf(res, false, kept)), ms = Py.round(r.ms + (System.nanoTime() - t0) / 1e6, 2))
        }
        if (parsed.zip == null && parsed.city.isNullOrEmpty()) {
            // no town or ZIP read: the number rows gathered in the order (a), (c), (d), from the ranking point (the place
            // the engine named, else the position)
            val point = r.namedPlace?.let { LatLon(it.lat, it.lon) } ?: user
            val rows = ArrayList<Found>()
            // (a) the houses the engine located on the typed street
            if (number.engine == number.text || number.engine == number.whole) {
                for (row in located) {
                    val m = keyMatch(idx, typedKey, row, shape) ?: continue
                    rows += Found(row, null, null, m, row.lat, row.lon, true, number.engine != number.text, number.engine, ownKeys(idx, row, shape)[0], null)
                }
            }
            // (c) the answer along the street shown, for the number as typed, unless it is a house the engine located; its
            // street match the better of its own key's and its street row's
            val gathered = alongStreet(idx, r, user, null, shape, number.text)?.let { (h, row, _) ->
                if (shown(h, row)) null
                else found(h, row, minOf(idx.streetMatch(typedKey, h.streetKey) ?: NEAR_SPELLING, keyMatch(idx, typedKey, row, shape) ?: NEAR_SPELLING))
            }
            if (gathered != null) rows += gathered
            // (d) the lookup by key within NEAR_KM of the ranking point, when the text may name a street; a street found only
            // as a highway alternative of the typed key (another road class) ranks as a street of a compatible core
            val core = when {
                idx.hasStreetForm(typedKey) -> true
                r.parse.none { it.role == "category" || it.role == "brand" } -> false
                else -> null
            }
            if (point != null && core != null) {
                for (h in idx.nearByKey(typedKey, number.text, point.lat, point.lon, NEAR_KM, core)) {
                    rows += found(h, null, if (h.match == "highway_alternative") 1 else matchOf(h.match))
                }
            }
            val all = oneHouseOnce(idx, rows)
            // the street's answer: the answer along the street shown, or the row kept for that house in its stead, with the
            // better street match of the two
            val along = gathered?.let { c -> if (c in all) c else all.firstOrNull { sameHouse(idx, it, c) } }
            val match: (Found) -> Int = { f -> if (f === along && gathered != null) minOf(f.match, gathered.match) else f.match }
            val km: (Found) -> Double? = { kmFrom(point, it.lat, it.lon) }
            fun sorted(l: List<Found>) = AddressOrder.sorted(l, match, { it.exact }, km)
            // a house the engine located more than NEAR_KM away stays only as the first row, and only when no number row
            // lies within NEAR_KM or it is the row the engine's answer puts first (its best score, no answer along the
            // street shown); any other is left to the engine's own row
            val far: (Found) -> Boolean = { f -> f.row != null && km(f)?.let { it > NEAR_KM } == true }
            val noneNear = all.none { f -> km(f)?.let { it <= NEAR_KM } == true }
            val enginesFirst = r.results.maxByOrNull { it.score }
            fun nearOrFirst(l: List<Found>, first: Boolean) =
                l.filterIndexed { i, f -> !far(f) || (first && i == 0 && (noneNear || (gathered == null && f.row === enginesFirst))) }
            // first the houses the engine located and the street's answer; then each row of the lookup by key in its place
            // among those after the last house the engine located exactly on the typed key, never before such a house
            fun ordered(l: List<Found>, first: Boolean): List<Found> {
                val released = nearOrFirst(sorted(l.filter { it.row != null || it === along }), first)
                val wall = released.indexOfLast { it.row != null && it.exact && match(it) == 0 } + 1
                return nearOrFirst(released.take(wall) + sorted(released.drop(wall) + l.filter { it.row == null && it !== along }), first)
            }
            // with an unfinished town, the rows in towns that begin with its words first, each group in that order (the
            // other towns' first row is the first only when there is none of those)
            val order = reading.townPrefix?.let { prefix ->
                val (inTown, others) = all.partition { f ->
                    val towns = if (f.hit != null) listOf(f.hit.city, f.hit.municipality) else listOf(shape(f.row!!)?.municipality)
                    towns.any { it != null && idx.normalizer.placeKey(it).startsWith(prefix) }
                }
                ordered(inTown, true).let { head -> head + ordered(others, head.isEmpty()) }
            } ?: ordered(all, true)
            // up to MAX_LEAD lead; the street's answer always has a place when two or more lead (the last, in the stead of
            // the row there)
            val leaders = order.take(minOf(AddressOrder.MAX_LEAD, lim)).let { top ->
                if (along != null && along in order && along !in top && top.size >= 2) top.dropLast(1) + along else top
            }
            if (leaders.isEmpty()) return r
            val kept = keptAfter(idx, r, leaders, number, lim, shape)
            // scores: the engine's own row, unchanged, that already stands above every row kept keeps its score; every
            // other leading row is scored anew; none higher than the one before it
            val lead = ArrayList<SearchResult>()
            for ((i, f) in leaders.withIndex()) {
                val res = rowOf(f, number, user)
                val own = f.row != null && !f.whole && kept.all { k ->
                    f.row.score > k.score || (f.row.score == k.score && r.results.indexOf(f.row) < r.results.indexOf(k))
                }
                val score = if (own) res.score else scoreOf(res, true, kept)
                lead += res.copy(lead = i + 1, score = lead.lastOrNull()?.let { minOf(it.score, score) } ?: score)
            }
            return r.copy(results = lead + kept, ms = Py.round(r.ms + (System.nanoTime() - t0) / 1e6, 2))
        }
        val key = idx.typedPlaceKey(parsed)
        val typed = Typed(parsed, idx.servedMunicipalities(key, parsed.zip), r.namedPlace?.let { LatLon(it.lat, it.lon) },
            if (key == null || idx.isPostalPlace(key)) ALONG_POSTAL_KM else ALONG_TOWN_KM)
        val inside = ArrayList<Found>()    // number rows in the typed place
        val outside = ArrayList<Found>()   // number rows outside it: the one kept last
        // (a) the houses the engine located on the typed street, whatever their match tier
        if (number.engine == number.text || number.engine == number.whole) {
            for (row in located) {
                if (idx.municipalityKey(shape(row)?.municipality) !in typed.served) continue
                val (m, key) = onTypedStreet(idx, typedKey, row, number.engine, shape) ?: continue
                inside += Found(row, null, null, m, row.lat, row.lon, true, number.engine != number.text, number.engine, key, null)
            }
        }
        // (b) the lookup by name in the typed town or ZIP: its answers with the number in the town, the others outside it
        for (h in idx.resolve(parsed, RESOLVE_LIMIT)) {
            if (h.houseNumber == null || h.accuracy == "street" || h.stateMismatch) continue
            val f = found(h, null, matchOf(h.match))
            if (h.localityMatch == true) inside += f else outside += f
        }
        // (c) the answer along the street rows in the typed place; outside it (within reach) the one kept last first
        alongStreet(idx, r, user, typed, shape, number.text)?.let { (h, row, m) ->
            val f = found(h, row, idx.streetMatch(typedKey, h.streetKey) ?: NEAR_SPELLING)
            if (m == true) inside += f else outside.add(0, f)
        }
        // up to MAX_LEAD rows in the place lead, in the order of AddressOrder (with a half-typed ZIP, the rows whose ZIP
        // begins with its digits first)
        fun leadersOf(l: List<Found>): List<Found> = AddressOrder.sorted(oneHouseOnce(idx, l), { it.match }, { it.exact }, { kmFrom(user, it.lat, it.lon) })
            .let { o -> reading.zipPrefix?.let { z -> o.partition { it.zip == null || it.zip.startsWith(z) }.toList().flatten() } ?: o }
            .take(minOf(AddressOrder.MAX_LEAD, lim))
        var leaders = leadersOf(inside)
        val ms = { Py.round(r.ms + (System.nanoTime() - t0) / 1e6, 2) }
        if (leaders.isEmpty()) {
            // audit F57 part 3, case A: the "town" may be the end of the street's own name ("4750 carlisle pike": "pike" is
            // a place too); the engine named no place and the town has no house: as with no town typed, along the street
            // rows whose name ends with those words (a real town after the street never ends a street row's name)
            if (parsed.zip == null && r.namedPlace == null && number.engine == number.text) {
                val words = parsed.city
                alongFirst(idx, r, user, lim, t0, shape, shown, engineHn) { row -> endsWithWords(row.title, words) }?.let { (out, _) ->
                    return out.copy(results = listOf(out.results[0].copy(lead = 1)) + out.results.drop(1))
                }
            }
            // (d) when (a), (b) and (c) gathered nothing: the lookup by key within NEAR_KM of the place named, else of the
            // position; a row filed under the typed town or in a municipality it serves is in the place, any other outside
            val at = typed.named ?: user
            if (outside.isEmpty() && at != null) {
                for (h in idx.nearByKey(typedKey, number.text, at.lat, at.lon, NEAR_KM, true)) {
                    val f = found(h, null, matchOf(h.match))
                    if (idx.filedIn(h, parsed) || idx.municipalityKey(h.municipality) in typed.served) inside += f else outside += f
                }
                leaders = leadersOf(inside)
            }
        }
        if (leaders.isNotEmpty()) {
            // the engine's rows follow, without the same house; each leading row no higher than the one before it
            val kept = keptAfter(idx, r, leaders, number, lim, shape)
            val lead = ArrayList<SearchResult>()
            for ((i, f) in leaders.withIndex()) {
                val res = rowOf(f, number, user).let { it.copy(lead = i + 1, inPlace = true, address = it.address?.copy(localityMatch = true)) }
                val score = scoreOf(res, true, kept)
                lead += res.copy(score = lead.lastOrNull()?.let { minOf(it.score, score) } ?: score)
            }
            return r.copy(results = lead + kept, ms = ms())
        }
        // none in the typed place: the one number row outside it, last (the answer along a street within reach, else the
        // lookup's answer nearest the place the words name), not a house the engine located
        val candidates = oneHouseOnce(idx, outside).filter { f ->
            located.none { l -> number.engine != null && sameHouse(idx, f, Found(l, null, null, 0, l.lat, l.lon, true, false, number.engine, ownKeys(idx, l, shape)[0], null)) }
        }
        val named = typed.named
        val last = candidates.firstOrNull { it.street != null }
            ?: (if (named == null) candidates.firstOrNull() else candidates.minByOrNull { Geo.haversineKm(named.lat, named.lon, it.lat, it.lon) })
            ?: return r
        val kept = r.results.take(lim - 1)
        val res = rowOf(last, number, user).let { it.copy(lead = SearchResult.LEAD_LAST, address = it.address?.copy(localityMatch = false)) }
        return r.copy(results = kept + res.copy(score = scoreOf(res, false, kept)), ms = ms())
    }

    /**
     * The reading of the typed text [parsed]: [townPrefix] the words of a town not yet typed out (rows in towns that begin
     * with them first), [zipPrefix] the first digits of a ZIP (rows whose ZIP begins with them first).
     */
    private class Reading(val parsed: ParsedAddress, val townPrefix: String? = null, val zipPrefix: String? = null)

    /**
     * The parser's reading of [q] after the words that follow the street (its town, [ParsedAddress.city]): a town of the
     * address file in full is the town; when the text does not end in a space or a comma, a known town and the beginning
     * of the pack's state name or code is that town in that state, a known town and 1 to 4 digits that town and the
     * beginning of its ZIP (also when the parser read them as a state and a ZIP too short), and words that only begin
     * known towns are no town ([Reading.townPrefix]); any other words are left out of the reading.
     */
    private fun reading(idx: AddressIndex, q: String): Reading {
        val p = idx.parse(q)
        val words = p.city?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        if (words.isEmpty()) return Reading(p)
        val open = !(q.endsWith(' ') || q.endsWith(','))
        val key = idx.normalizer.placeKey(p.city)
        if (idx.isKnownPlace(key)) return Reading(p, zipPrefix = p.zipInvalid?.takeIf { open && ZIP_PREFIX.matches(it) })
        if (open && words.size > 1) {
            val last = words.last()
            var head = words.dropLast(1)
            // "exampleton pa 16": the state before the digits
            if (ZIP_PREFIX.matches(last) && head.size > 1 && idx.normalizer.t.states[head.last()] == idx.state) head = head.dropLast(1)
            val town = head.joinToString(" ")
            val tk = idx.normalizer.placeKey(town)
            if (idx.isKnownPlace(tk)) {
                if (ZIP_PREFIX.matches(last)) return Reading(p.copy(city = town, cityKey = tk, state = p.state ?: idx.state), zipPrefix = last)
                if (p.state == null && idx.normalizer.t.states.any { (name, code) -> code == idx.state && name.startsWith(last) }) {
                    return Reading(p.copy(city = town, cityKey = tk, state = idx.state))
                }
            }
        }
        val noTown = p.copy(city = null, cityKey = null)
        return if (open && idx.placesBeginning(key).isNotEmpty()) Reading(noTown, townPrefix = key) else Reading(noTown)
    }

    /**
     * The parser's reading [p] of a number [digits] and a [letter] typed apart, the engine reading the digits alone: when a
     * street row of the engine's answer [r] whose name begins with the letter has the key of "<letter> <the parser's
     * street>" among its own keys ([ownKeys]), the number is the digits and the street that one ("12 j example ln": house
     * 12 on "J Example Lane"); else null, the letter is the number's ("12 a example st": 12a).
     */
    private fun letterOfTheStreet(
        idx: AddressIndex, p: ParsedAddress, digits: String, letter: String, r: SearchResponse, shape: (SearchResult) -> StreetShape?,
    ): ParsedAddress? {
        val street = "$letter ${p.street ?: return null}"
        val key = idx.normalizer.streetKey(street)
        val rows = r.results.filter { it.kind == SearchResult.Kind.STREET && foldText(it.address?.streetName ?: it.title).startsWith(letter) }
        return if (rows.any { key in ownKeys(idx, it, shape) }) p.copy(houseNumber = digits, street = street, streetKey = key) else null
    }

    /**
     * The typed number: [text] as the parser reads it ("12a", "5 1/2", "501-503"), [whole] its leading whole number, [typed]
     * as it was typed ("12A"), [engine] the engine's reading of the first word ("5" of "5 1/2"; the number of every
     * house the engine located).
     */
    private class Number(val text: String, val whole: String, val typed: String, val engine: String?)

    /** How [hn] was written in [input] (its case), else [hn]. */
    private fun typedForm(input: String, hn: String): String =
        Regex("(?<![A-Za-z0-9])" + Regex.escape(hn) + "(?![A-Za-z0-9])", RegexOption.IGNORE_CASE).find(input)?.value ?: hn

    /**
     * A number row: the house the engine located ([row]) or the lookup's answer ([hit]; [street] the street row it was
     * looked along), its street match ([AddressOrder]), where it is, whether it is an exact point of the number as typed,
     * whether it stands for the leading whole number ([whole]: then estimated), the number of the house it is ([house]),
     * its street key and ZIP.
     */
    private class Found(
        val row: SearchResult?, val hit: AddressHit?, val street: SearchResult?, val match: Int, val lat: Double, val lon: Double,
        val point: Boolean, val whole: Boolean, val house: String, val key: String, val zip: String?,
    ) {
        val exact: Boolean get() = point && !whole
    }

    private fun found(h: AddressHit, street: SearchResult?, match: Int) =
        Found(null, h, street, match, h.lat, h.lon, h.accuracy == "point", h.baseNumberOf != null, h.houseNumber!!, h.streetKey, h.zip)

    /** The lookup's street match ([AddressHit.match]) as [AddressOrder] ranks it. */
    private fun matchOf(match: String): Int = when (match) {
        "exact_key", "highway_alternative" -> 0
        "core_key" -> 1
        else -> NEAR_SPELLING
    }

    /** A street row's own keys: its join key and the keys of its other names (not the search pack's derived ones). */
    private fun ownKeys(idx: AddressIndex, row: SearchResult, shape: (SearchResult) -> StreetShape?): List<String> {
        val s = shape(row) ?: return listOf(idx.normalizer.streetKey(row.address?.streetName ?: row.title))
        return (listOf(s.addrKey ?: idx.normalizer.streetKey(s.name)) + s.altKeys.map { idx.normalizer.streetKey(it) }).filter { it.isNotEmpty() }
            .ifEmpty { listOf("") }
    }

    /** How a street row stands to the typed key ([AddressIndex.streetMatch], its closest own key), or null: another street. */
    private fun keyMatch(idx: AddressIndex, typedKey: String, row: SearchResult, shape: (SearchResult) -> StreetShape?): Int? =
        ownKeys(idx, row, shape).mapNotNull { idx.streetMatch(typedKey, it) }.minOrNull()

    /**
     * How the street of a house the engine located ([row]) stands to the typed key, with the key the house is known by: its
     * own keys ([keyMatch]; then its join key), else the typed street's key when a range or point of that street with the
     * house's number [hn] lies along the row's line ([AddressIndex.alongStreet]: one road under two spellings, the census's
     * "Example Flynn Rd" along OSM's "Example Flinn Road"); null: another street.
     */
    private fun onTypedStreet(idx: AddressIndex, typedKey: String, row: SearchResult, hn: String, shape: (SearchResult) -> StreetShape?): Pair<Int, String>? {
        keyMatch(idx, typedKey, row, shape)?.let { return it to ownKeys(idx, row, shape)[0] }
        val s = shape(row) ?: return null
        return hitsAlong(idx, row.id, hn, s).mapNotNull { h -> idx.streetMatch(typedKey, h.streetKey)?.let { it to h.streetKey } }.minByOrNull { it.first }
    }

    /** One house once: the same number within [AddressOrder.SAME_HOUSE_M], or a point and an estimate of one street family within [AddressOrder.SAME_FAMILY_M]. */
    private fun sameHouse(idx: AddressIndex, a: Found, b: Found): Boolean {
        if (a.house != b.house) return false
        val m = Geo.haversineKm(a.lat, a.lon, b.lat, b.lon) * 1000.0
        return m <= AddressOrder.SAME_HOUSE_M || (a.exact != b.exact && m <= AddressOrder.SAME_FAMILY_M && idx.streetMatch(a.key, b.key) != null)
    }

    /**
     * [rows] with one row per house ([sameHouse]): a point before an estimate, of two of one kind the engine's row, else
     * the first gathered; the leading whole number's rows only when no row has the number as typed.
     */
    private fun oneHouseOnce(idx: AddressIndex, rows: List<Found>): List<Found> {
        val typed = rows.filter { !it.whole }
        val kept = ArrayList<Found>()
        for (f in typed.ifEmpty { rows }.sortedWith(compareBy({ if (it.exact) 0 else 1 }, { if (it.row != null) 0 else 1 }))) {
            if (kept.none { sameHouse(idx, it, f) }) kept += f
        }
        return kept
    }

    /** The row shown for [f]: the engine's row, else the lookup's answer; titled with the number as typed and estimated for the whole number. */
    private fun rowOf(f: Found, number: Number, user: LatLon?): SearchResult {
        f.row?.let { row ->
            if (!f.whole) return row
            val name = row.address?.streetName ?: row.title
            return row.copy(title = "${number.typed} $name", address = AddressInfo(number.typed, name, AddressInfo.Accuracy.INTERPOLATED, null, false))
        }
        val h = f.hit!!
        val name = if (f.street != null && h.alongName == AddressIndex.NAME_OWN) f.street.title else h.street
        return toResult(if (f.whole) h.copy(houseNumber = number.typed, accuracy = "interpolated") else h, user, name)
    }

    /**
     * The engine's rows that follow the [leaders]: without their rows and without a house the engine located that is the
     * same house as one of them, cut so that together they are [lim].
     */
    private fun keptAfter(
        idx: AddressIndex, r: SearchResponse, leaders: List<Found>, number: Number, lim: Int, shape: (SearchResult) -> StreetShape?,
    ): List<SearchResult> = r.results.filter { row ->
        leaders.none { it.row?.id == row.id } && !(row.address?.accuracy == AddressInfo.Accuracy.POINT && number.engine != null &&
            leaders.any { l -> sameHouse(idx, l, Found(row, null, null, 0, row.lat, row.lon, true, false, number.engine, ownKeys(idx, row, shape)[0], null)) })
    }.take(lim - leaders.size)

    private fun kmFrom(user: LatLon?, lat: Double, lon: Double): Double? = user?.let { Geo.haversineKm(it.lat, it.lon, lat, lon) }

    /**
     * Item 55: the town or ZIP typed ([parsed]): the municipalities it is or whose mail it takes ([served],
     * [AddressIndex.servedMunicipalities]), the place the words name ([named], the engine's), and how far from it a
     * street may be ([radiusKm]: [ALONG_POSTAL_KM] for a postal town or a ZIP, else [ALONG_TOWN_KM]).
     */
    private class Typed(val parsed: ParsedAddress, val served: Set<String>, val named: LatLon?, val radiusKm: Double)

    /** Item 55: whether a row is in the typed place: in a municipality it serves, or within its radius of the place named. */
    private fun inPlace(idx: AddressIndex, t: Typed, row: SearchResult, shape: (SearchResult) -> StreetShape?): Boolean {
        val s = shape(row)
        if (idx.municipalityKey(s?.municipality) in t.served) return true
        val n = t.named ?: return false
        // a located row's point is the house; a street's distance is to its line
        val km = if (row.address?.accuracy == AddressInfo.Accuracy.POINT || s == null) Geo.haversineKm(n.lat, n.lon, row.lat, row.lon)
            else lineM(s, n.lat, n.lon) / 1000.0
        return km <= t.radiusKm
    }

    private fun lineM(s: StreetShape, lat: Double, lon: Double): Double = AlongStreet.nearest(s.lines, lat, lon)?.get(0) ?: Double.MAX_VALUE

    /**
     * Item 55, no town typed: [r] with the answer along the street it shows for number [hn] ([alongStreet]) first, and that
     * answer; null without one, or when it is a house the engine located ([shown]). Titled with the street row's name when
     * the answer is under the street's own name, else with the data's (so that "12 N Main St" or "120 Example Flynn Rd"
     * says where the number was found); localityMatch null.
     */
    private fun alongFirst(
        idx: AddressIndex, r: SearchResponse, user: LatLon?, lim: Int, t0: Long,
        shape: (SearchResult) -> StreetShape?, shown: (AddressHit, SearchResult?) -> Boolean, hn: String,
        only: ((SearchResult) -> Boolean)? = null,
    ): Pair<SearchResponse, AddressHit>? {
        val (hit, row, _) = alongStreet(idx, r, user, null, shape, hn, only) ?: return null
        if (shown(hit, row)) return null
        val kept = r.results.take(lim - 1)
        val name = if (hit.alongName == AddressIndex.NAME_OWN) row.title else hit.street
        val res = toResult(hit, user, name).let { it.copy(address = it.address?.copy(localityMatch = null), score = scoreOf(it, true, kept)) }
        return r.copy(results = listOf(res) + kept, ms = Py.round(r.ms + (System.nanoTime() - t0) / 1e6, 2)) to hit
    }

    /** The address result's score on the engine's scale (see the class comment). */
    private fun scoreOf(res: SearchResult, first: Boolean, kept: List<SearchResult>): Double {
        if (!first) return Py.round((kept.minOfOrNull { it.score }?.minus(0.0001)) ?: 0.0, 4)
        val best = kept.maxOfOrNull { it.score } ?: 0.0
        val exact = res.address?.accuracy == AddressInfo.Accuracy.POINT
        return Py.round(best + if (exact) engine.rk.wHouseLocated else 0.0001, 4)
    }

    /**
     * Item 55: house number [hn] along the street [r] shows where the search is ranked: the answer, that street's row,
     * and whether it is in the typed town (null with no town typed; with one, true when the street's municipality is one
     * the typed place serves or the answer is filed under it, else false); or null.
     *
     * The street rows looked at: those (not an any_word match: a street that only shares a word with the query) with the
     * name match of the first of them. With no town typed, the one nearest to the place the words name (its line's
     * nearest point), else to the position, else the first; when the engine located the house on it, null (its row is
     * the answer); its own answers first, with those of the piece the user stands on when the engine's rows lack it
     * ([SearchEngine.nearStreet]: a row of the same name, another id, its line joining the street's); with none, those of
     * the road's next pieces, breadth first: rows of the same name (or of a route key of the street: [nextPieces]) within
     * [ALONG_PIECE_KM] whose line starts or ends within [ALONG_JOIN_M] of a line reached, a depth at a time, the first
     * depth with an answer ending the walk;
     * [ALONG_MAX_PIECES] looked along in all (the street included), a piece shorter than [ALONG_STUB_M] passed through
     * without being looked along or counted (audit F57). [only]: the street rows that may be looked along (case A of
     * [withAddress]). With a town or ZIP typed, the
     * rows in the typed place ([inPlace]), nearest the place named first (none: null; the nearest located: null), [ALONG_MAX_STREETS] at most, each looked along (a borough's own piece of the road need
     * not join the township's piece its postal town serves): the answer of the nearest row with one, which only a row
     * joined to that row's street or in its municipality may beat (a match of the typed town first), never a road of the
     * name in another of the town's municipalities for a closer name. Of a street's answers: the
     * closest name ([AddressHit.alongName]: the street's own range before a point of another direction), then points
     * first, then the nearest to the line (by [ALONG_LINE_STEP_M]), then the nearest to where the search is ranked (to
     * the street's point without it).
     */
    private fun alongStreet(
        idx: AddressIndex, r: SearchResponse, user: LatLon?, typed: Typed?, shape: (SearchResult) -> StreetShape?, hn: String,
        only: ((SearchResult) -> Boolean)? = null,
    ): Triple<AddressHit, SearchResult, Boolean?>? {
        val streets = r.results.filter { it.kind == SearchResult.Kind.STREET && it.address != null && it.tier != "any_word" }
        val tier = streets.firstOrNull()?.tier
        val same = streets.filter { it.tier == tier && (only == null || only(it)) }
        if (same.isEmpty()) return null
        val named = r.namedPlace?.let { LatLon(it.lat, it.lon) }
        fun lineKm(p: LatLon, row: SearchResult): Double = shape(row)?.let { lineM(it, p.lat, p.lon) / 1000.0 } ?: Double.MAX_VALUE
        fun userKm(row: SearchResult): Double = user?.let { Geo.haversineKm(it.lat, it.lon, row.lat, row.lon) } ?: 0.0   // the engine's point nearest the user
        val at = named ?: user
        if (typed != null) {
            val pool = same.filter { inPlace(idx, typed, it, shape) }.sortedBy { row -> named?.let { lineKm(it, row) } ?: userKm(row) }
            if (pool.firstOrNull()?.address?.accuracy != AddressInfo.Accuracy.STREET) return null
            var best: Triple<AddressHit, SearchResult, Boolean?>? = null
            var first: StreetShape? = null   // the street of the nearest row with an answer
            for (row in pool.filter { it.address?.accuracy == AddressInfo.Accuracy.STREET }.take(ALONG_MAX_STREETS)) {
                val s = shape(row) ?: continue
                val f = first
                if (f != null && !joins(f, s) && idx.municipalityKey(s.municipality) != idx.municipalityKey(f.municipality)) continue
                val from = at ?: LatLon(row.lat, row.lon)
                val h = hitsAlong(idx, row.id, hn, s).minWithOrNull(order(from)) ?: continue
                val m = idx.municipalityKey(s.municipality) in typed.served || idx.filedIn(h, typed.parsed)
                val b = best
                if (b == null || (m && b.third != true) || (m == b.third && order(from).compare(h, b.first) < 0)) best = Triple(h, row, m)
                if (f == null) first = s
            }
            return best
        }
        val street = when {
            named != null -> same.minBy { lineKm(named, it) }
            user != null -> same.minBy { userKm(it) }
            else -> same.first()
        }
        if (street.address?.accuracy != AddressInfo.Accuracy.STREET) return null
        val s = shape(street) ?: return null
        val order = order(at ?: LatLon(street.lat, street.lon))
        // audit F57 part 3: the street, with the piece the user stands on when the engine's rows lack it (case B3);
        // then the road's next pieces a depth at a time (B1, B2)
        var depth = listOfNotNull(street to s, user?.let { pieceUnder(it, street, s, same, shape) })
        val reached = depth.mapTo(HashSet()) { it.first.id }
        // a road known by a number: the route keys of the piece the walk begins on (highway-form keys among its own and
        // derived keys, with their highway alternatives)
        val route = keysOf(idx, s).flatMapTo(HashSet()) { k -> idx.normalizer.highwayAlternatives(k).let { alts -> if (alts.isEmpty()) alts else alts + k } }
        var looked = 0
        while (depth.isNotEmpty()) {
            var best: Pair<AddressHit, SearchResult>? = null
            for ((row, piece) in depth) {
                if (looked >= ALONG_MAX_PIECES) break
                looked++
                val h = hitsAlong(idx, row.id, hn, piece).minWithOrNull(order) ?: continue
                if (best == null || order.compare(h, best.first) < 0) best = h to row
            }
            best?.let { (h, row) -> return Triple(h, row, null) }
            if (looked >= ALONG_MAX_PIECES) return null
            depth = nextPieces(idx, depth.map { it.second }, street, route, same, reached, shape)
        }
        return null
    }

    /**
     * Audit F57 part 3, case B3: the street at [user] ([SearchEngine.nearStreet]) when it is a piece of [street]'s road the
     * engine's rows ([same]) lack: the same name, another id, its line joining [s]; as a copy of [street]'s row, or null.
     */
    private fun pieceUnder(user: LatLon, street: SearchResult, s: StreetShape, same: List<SearchResult>, shape: (SearchResult) -> StreetShape?):
        Pair<SearchResult, StreetShape>? {
        val ns = try {
            engine.nearStreet(user.lat, user.lon)
        } catch (_: Exception) {
            null   // the lookup goes on without it (the exception is dropped, PV2)
        } ?: return null
        if (ns.id == street.id || ns.name != street.title || same.any { it.id == ns.id }) return null
        val row = street.copy(id = ns.id, lat = ns.lat, lon = ns.lon, subtitle = ns.subtitle)
        val piece = shape(row) ?: return null
        return if (joins(s, piece)) row to piece else null
    }

    /**
     * Audit F57 part 3, cases B1 and B2: the rows of [same] not yet [reached] that are the next depth of [street]'s road
     * from the pieces [from]: the same name, or a key among [route] (the route keys of the piece the walk began on: a road
     * known by a number under several local names), STREET, within [ALONG_PIECE_KM] of the street, their line joining one
     * of [from]; a stub (lines under [ALONG_STUB_M] in all) is passed through: its joins are followed in the same depth,
     * itself not returned. Each row found is added to [reached].
     */
    private fun nextPieces(
        idx: AddressIndex, from: List<StreetShape>, street: SearchResult, route: Set<String>, same: List<SearchResult>, reached: MutableSet<Long>,
        shape: (SearchResult) -> StreetShape?,
    ): List<Pair<SearchResult, StreetShape>> {
        val next = ArrayList<Pair<SearchResult, StreetShape>>()
        val queue = ArrayDeque(from)
        while (queue.isNotEmpty()) {
            val a = queue.removeFirst()
            for (row in same) {
                val named = row.title == street.title
                if (row.id in reached || (!named && route.isEmpty()) || row.address?.accuracy != AddressInfo.Accuracy.STREET) continue
                if (Geo.haversineKm(street.lat, street.lon, row.lat, row.lon) > ALONG_PIECE_KM) continue   // before reading its line
                val piece = shape(row) ?: continue
                if (!named && keysOf(idx, piece).none { it in route }) continue
                if (!joins(a, piece)) continue
                reached.add(row.id)
                if (lengthM(piece) < ALONG_STUB_M) queue.add(piece) else next.add(row to piece)
            }
        }
        return next
    }

    /** A street's join key, the keys of its other names and its derived keys, as street keys. */
    private fun keysOf(idx: AddressIndex, s: StreetShape): List<String> =
        (listOfNotNull(s.addrKey) + s.altKeys + s.derivedKeys).map { idx.normalizer.streetKey(it) }.filter { it.isNotEmpty() }

    /** The length of a street's lines together, in metres. */
    private fun lengthM(s: StreetShape): Double = s.lines.sumOf { l ->
        (2 until l.size step 2).sumOf { i -> Geo.haversineKm(l[i - 2] / 1e5, l[i - 1] / 1e5, l[i] / 1e5, l[i + 1] / 1e5) } * 1000.0
    }

    /** Audit F57 part 3, case A: whether [title]'s folded words end with those of [words] (and are more of them). */
    private fun endsWithWords(title: String, words: String?): Boolean {
        val w = foldText(words).split(' ').filter { it.isNotEmpty() }
        if (w.isEmpty()) return false
        val t = foldText(title).split(' ').filter { it.isNotEmpty() }
        return t.size > w.size && t.takeLast(w.size) == w
    }

    /** Item 55: how a street's answers rank (see [alongStreet]), the last step by distance from [from]. */
    private fun order(from: LatLon) = compareBy<AddressHit>({ it.alongName ?: Int.MAX_VALUE }, { if (it.accuracy == "point") 0 else 1 },
        { Math.floor((it.alongLineM ?: 0.0) / ALONG_LINE_STEP_M) }, { Geo.haversineKm(from.lat, from.lon, it.lat, it.lon) })

    /** Item 55: [AddressIndex.alongStreet] for street entry [eid] and number [hn], kept for the next queries (typing on). */
    private fun hitsAlong(idx: AddressIndex, eid: Long, hn: String, shape: StreetShape): List<AddressHit> {
        val key = "$eid|$hn"
        synchronized(alongCache) { alongCache[key] }?.let { return it }
        val hits = idx.alongStreet(hn, shape)
        synchronized(alongCache) { alongCache[key] = hits }
        return hits
    }

    private val alongCache = object : LinkedHashMap<String, List<AddressHit>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<AddressHit>>?): Boolean = size > ALONG_CACHE
    }

    /** Item 55: whether one of the lines of [b] starts or ends within [ALONG_JOIN_M] of a line of [a], or the other way round. */
    private fun joins(a: StreetShape, b: StreetShape): Boolean {
        fun ends(s: StreetShape) = s.lines.flatMap { l -> listOf(l[0] to l[1], l[l.size - 2] to l[l.size - 1]) }
        fun touches(ends: List<Pair<Int, Int>>, lines: List<IntArray>) = ends.any { (la, lo) ->
            (AlongStreet.nearest(lines, la / 1e5, lo / 1e5)?.get(0) ?: Double.MAX_VALUE) <= ALONG_JOIN_M
        }
        return touches(ends(b), a.lines) || touches(ends(a), b.lines)
    }

    private fun toResult(h: AddressHit, user: LatLon?, streetName: String = h.street): SearchResult {
        val acc = when (h.accuracy) {
            "point" -> AddressInfo.Accuracy.POINT
            "interpolated" -> AddressInfo.Accuracy.INTERPOLATED
            else -> AddressInfo.Accuracy.STREET
        }
        val place = listOfNotNull(h.city ?: h.municipality, listOfNotNull(addresses?.state?.uppercase(), h.zip).joinToString(" ").ifEmpty { null })
        val d = user?.let { Py.round(Geo.haversineKm(it.lat, it.lon, h.lat, h.lon), 2) }
        return SearchResult(
            id = addressId(h), kind = SearchResult.Kind.ADDRESS,
            title = listOfNotNull(h.houseNumber, streetName).joinToString(" "),
            subtitle = place.joinToString(", "), categoryId = "address", categoryLabel = "Address",
            lat = h.lat, lon = h.lon, distanceKm = d, brandId = null,
            address = AddressInfo(h.houseNumber ?: "", streetName, acc, h.localityMatch, h.stateMismatch),
            score = h.score, how = "address", tier = h.match,
        )
    }

    /**
     * Decision 6.17: reads what the first queries need once, so the first typed letters do not
     * wait for SQLite to page in the hot tables (report 10: 0.4-1 s, 3 s for one prefix, on the
     * emulator after a cold start). Run on the search thread right after opening ([SearchHub]).
     */
    fun warmUp() {
        engine.warmUp()
    }

    /** Batch O3: [SearchEngine.poisNear]. */
    fun poisNear(lat: Double, lon: Double, withinM: Double): List<NearbyPoi> = engine.poisNear(lat, lon, withinM)

    /** Batch O3: [SearchEngine.categories]. */
    fun categories(): List<CategoryInfo> = engine.categories()

    /** [SearchEngine.poiDetails]; address results (negative ids) have none. */
    fun poiDetails(ids: Collection<Long>): Map<Long, PoiDetails> = engine.poiDetails(ids)

    /** Rule S10: the details of the POIs named [name] within [withinM] of the point when sure, or null ([SearchEngine.detailsNamedNear]). */
    fun detailsNamedNear(name: String, lat: Double, lon: Double, withinM: Double): Pair<Long, PoiDetails>? = engine.detailsNamedNear(name, lat, lon, withinM)

    /** Item 28: the front door of the POI named [name] near the point, as (lat, lon), or null ([SearchEngine.doorNamedNear]). */
    fun doorNamedNear(name: String, lat: Double, lon: Double, withinM: Double): Pair<Double, Double>? = engine.doorNamedNear(name, lat, lon, withinM)

    /** Item 36: the pack's traffic lights in the given cells, each as (lat, lon) ([SearchEngine.signals]). */
    fun signals(cells: Collection<Long>): List<Pair<Double, Double>> = engine.signals(cells)

    /** P6 (0.1.40): the town nearest a point within [withinKm], or null ([SearchEngine.placeNear]). */
    fun placeNear(lat: Double, lon: Double, withinKm: Double): String? = engine.placeNear(lat, lon, withinKm)

    /**
     * Item 31: the street at a point (a dropped pin), or null ([SearchEngine.nearStreet]). S3 (0.1.43): when no address
     * point is near enough to give its number, an estimate from the ranges along that street
     * ([AddressIndex.estimateHouse], [NearStreet.houseEstimated]); none when no range is near (or the estimate fails:
     * the street as the engine gives it).
     */
    fun nearStreet(lat: Double, lon: Double): NearStreet? {
        val s = engine.nearStreet(lat, lon) ?: return null
        if (s.house != null) return s
        val idx = addresses ?: return s
        val est = try {
            engine.addrKeyOf(s.id)?.let { idx.estimateHouse(it, lat, lon, engine.rk.nearStreetWithinM) }
        } catch (_: Exception) {
            null
        } ?: return s
        return s.copy(house = est, houseEstimated = true)
    }

    /** Batch G: whether entry [id] is still the place named [name] near the point ([SearchEngine.isNamedNear]). */
    fun isNamedNear(id: Long, name: String, lat: Double, lon: Double, withinM: Double): Boolean = engine.isNamedNear(id, name, lat, lon, withinM)

    override fun close() {
        engine.close()
        addresses?.close()
    }

    companion object {
        /**
         * Item 55: how many street rows (the street where the search is ranked and the next pieces of that road) a house
         * number is looked up along, each a few queries; how near a piece's line must start or end to the street's line
         * (and how far apart the two rows' points may be, so that far rows of the name are not read);
         * how far from the place the words name a street may be when a town (a postal town or a ZIP) is typed; how near
         * a house the engine located must be to an answer to be that house; the step of the distance to
         * the line by which answers of the same name are ranked; and how many (street, number) answers are kept.
         */
        const val ALONG_MAX_STREETS = 3
        /**
         * Audit F57 part 3: with no town typed, how many pieces of a road (the street included) a house number is
         * looked along, and how short a piece's lines may be in all to be only passed through (not looked along or counted).
         */
        const val ALONG_MAX_PIECES = 6
        const val ALONG_STUB_M = 100.0
        const val ALONG_JOIN_M = 40.0
        const val ALONG_PIECE_KM = 30.0
        const val ALONG_TOWN_KM = 5.0
        const val ALONG_POSTAL_KM = 12.0
        const val ALONG_SAME_HOUSE_M = 200.0
        const val ALONG_LINE_STEP_M = 25.0
        private const val ALONG_CACHE = 64

        /**
         * How far from the ranking point (the place the engine named, else the position) the lookup by key looks for the
         * typed street's house ([AddressIndex.nearByKey]: the street's stored position), 25 miles.
         */
        const val NEAR_KM = 40.0

        /** How many answers of the lookup by name are read in a typed town or ZIP (every place of the name answers). */
        const val RESOLVE_LIMIT = 20

        /** The street match of a near spelling or another name along the street ([AddressOrder]: after the key and the core). */
        private const val NEAR_SPELLING = 2

        /** The beginning of a ZIP typed after a town: 1 to 4 digits. */
        private val ZIP_PREFIX = Regex("[0-9]{1,4}")

        /** A house number of digits and one letter ("12a"): the digits and the letter. */
        private val LETTER_NUMBER = Regex("([0-9]+)([a-z])")

        fun open(searchDb: String, addressesDb: String?): SearchService {
            val eng = SearchEngine(searchDb, addressesDb)
            val idx = try {
                addressesDb?.let { AddressIndex(it) }
            } catch (e: Throwable) {
                eng.close()
                throw e
            }
            return SearchService(eng, idx)
        }

        /** Stable id of an address answer: -(FNV-1a 64 of "street_key|house number|zip") & Long.MAX_VALUE. */
        fun addressId(h: AddressHit): Long {
            var x = -0x340d631b7bdddcdbL   // 0xcbf29ce484222325
            for (b in "${h.streetKey}|${h.houseNumber}|${h.zip}".toByteArray(Charsets.UTF_8)) {
                x = x xor (b.toLong() and 0xFF)
                x *= 0x100000001b3L
            }
            return -((x and Long.MAX_VALUE).coerceAtLeast(1))
        }
    }
}
