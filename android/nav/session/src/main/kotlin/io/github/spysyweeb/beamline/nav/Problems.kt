package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.routing.planner.RoutingProblem

/** A stop of a request as a problem's sentence names it; [name] null: the phone's or the car's own position. */
internal data class StopLabel(val point: GeoPoint, val name: String?) {
    /** PV2: no name and no point (a saved place's name is the user's own). */
    override fun toString(): String = "StopLabel(named=${name != null})"
}

/** Audit F89 part 4: when a failure offers Retry. */
internal enum class RetryWhen {
    /** Always (asked again from where the car is now: a re-route, a resume). */
    ALWAYS,
    /** Only for an engine failure: the same stops give the same answer for every other problem. */
    ENGINE_ONLY,
    /** Never (Retry would do nothing in this phase). */
    NEVER,
}

/**
 * Audit F89: a planner's answer in the driver's words. The planner knows the stops by number only; the
 * session hands their names ([StopLabel], the request's start first), so the sentence says which place,
 * never "Stop 2" (the screen says From and To). A text can hold a place's name: TripProblem's toString
 * leaves it out (PV2).
 */
internal object Problems {
    /**
     * [p] for the request whose stops are [stops]. Outside the installed maps: the sentence names the stops
     * the planner found outside; not known which, or a caller that cannot name its stops (an empty
     * [stops]): the planner's unnamed sentence. A stop in a [roadlessTile] of an installed state ([packs],
     * [tiles]) is not outside (part 6): with none left the problem is "no road near" (171) or "no road
     * connects" (170). Every other problem keeps the planner's sentence. Retry as [retry] says (part 4).
     */
    fun of(p: RoutingProblem, stops: List<StopLabel>, packs: List<PackInfo>, tiles: Set<Int>, retry: RetryWhen): TripProblem {
        val canRetry = retry == RetryWhen.ALWAYS || (retry == RetryWhen.ENGINE_ONLY && p is RoutingProblem.EngineFailure)
        val named = (p as? RoutingProblem.OutsideInstalledMaps)?.stopIndices
            ?.takeIf { i -> i.isNotEmpty() && i.all { it in stops.indices } }?.map { stops[it] }
            ?: return TripProblem(kindOf(p), p.userText, canRetry)
        val (roadless, away) = named.partition { roadlessTile(it.point, packs, tiles) }
        return when {
            away.isNotEmpty() -> TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, outside(away.map(StopLabel::name)), canRetry)
            p.engineCode == 170 -> TripProblem(ProblemKind.NO_ROUTE, RoutingProblem.NoRoute(p.engineCode).userText, canRetry)
            else -> TripProblem(ProblemKind.NO_ROAD_NEAR_STOP, noRoadNear(roadless.map(StopLabel::name)), canRetry)
        }
    }

    /**
     * Part 6: [point]'s own level-2 tile has no file in [tiles], an installed state's box holds it (the test of the map's
     * "No map for this area" chip) and one of the eight tiles around it has a file: a lake or empty land of that state, or
     * the first tiles across its line (a box cannot tell them apart, so the sentence fits both).
     */
    fun roadlessTile(point: GeoPoint, packs: List<PackInfo>, tiles: Set<Int>): Boolean =
        RoutingSet.level2TileId(point) !in tiles && packs.any { it.bounds.contains(point) } &&
            AROUND.any { (dLat, dLon) -> RoutingSet.level2TileId(GeoPoint(point.lat + dLat, point.lon + dLon)) in tiles }

    /** The steps to the eight level-2 tiles (0.25 degrees) around a point's own. */
    private val AROUND = listOf(-0.25, 0.0, 0.25).flatMap { a -> listOf(-0.25, 0.0, 0.25).map { a to it } } - (0.0 to 0.0)

    /** "West Side Market is outside ..."; several: "Your position and West Side Market are outside ..." (a null name: the user's position). */
    fun outside(names: List<String?>): String =
        if (names.size == 1) names[0]?.let { "${short(it, NAME_MAX)} is outside the installed maps. Install the map of the state it is in." }
            ?: "You are outside the installed maps. Install the map of the state you are in."
        else "${joined(names, "Your position")} are outside the installed maps. Install the maps of the states they are in."

    /** Part 6: "No road on the installed maps is near Dropped pin. ..."; a null name: the user's position ("near you"). */
    fun noRoadNear(names: List<String?>): String =
        if (names.size == 1) names[0]?.let { "No road on the installed maps is near ${short(it, NAME_MAX)}. If it is in another state, install that state's map." }
            ?: "No road on the installed maps is near you. If you are in another state, install that state's map."
        else "No road on the installed maps is near ${joined(names, "you")}. If they are in another state, install that state's map."

    /**
     * "a and b", "a, b and c" ([you] for a null name: the user's position). The names share [NAMES_MAX] characters, [you]
     * counted as written: the shorter stay whole and the longer are cut to one length, so however many there are they
     * leave the advice its room.
     */
    private fun joined(names: List<String?>, you: String): String {
        val limit = shareOf(names.mapNotNull { it?.length }, NAMES_MAX - names.count { it == null } * you.length)
        val words = names.map { it?.let { name -> short(name, limit) } ?: you }
        return words.dropLast(1).joinToString(", ") + " and " + words.last()
    }

    /** The length names of [lengths] may keep to fit [room] together: whole while they fit; else the longer share what the shorter leave. At most [NAME_MAX]. */
    private fun shareOf(lengths: List<Int>, room: Int): Int {
        var left = room
        var count = lengths.size
        for (length in lengths.sorted()) {
            if (length > left / count) return (left / count).coerceIn(1, NAME_MAX)
            left -= length
            count--
        }
        return NAME_MAX
    }

    /**
     * A place's name as a sentence holds it: over [limit] characters it is cut at its last word that fits (one long word
     * where the limit is) and ends in "…", so a long name never pushes the advice off a short note (the guidance chip).
     */
    private fun short(name: String, limit: Int): String {
        if (name.length <= limit) return name
        val atWord = name.take(limit).substringBeforeLast(' ', "").trimEnd()
        return (if (atWord.length >= limit / 2) atWord else name.take(limit - 1).trimEnd()) + "…"
    }

    private const val NAME_MAX = 30

    /** Several names share this many characters: three like "Your position, West Side Market and Cedar Point" stay whole. */
    private const val NAMES_MAX = 40

    private fun kindOf(p: RoutingProblem): ProblemKind = when (p) {
        is RoutingProblem.OutsideInstalledMaps -> ProblemKind.OUTSIDE_INSTALLED_MAPS
        is RoutingProblem.NoRoute -> ProblemKind.NO_ROUTE
        is RoutingProblem.NoRoadNearStop -> ProblemKind.NO_ROAD_NEAR_STOP
        is RoutingProblem.TooLong -> ProblemKind.TOO_LONG
        is RoutingProblem.TooManyStops -> ProblemKind.TOO_MANY_STOPS
        RoutingProblem.NeedTwoStops -> ProblemKind.NO_ROUTE
        is RoutingProblem.EngineFailure -> ProblemKind.ENGINE
    }
}
