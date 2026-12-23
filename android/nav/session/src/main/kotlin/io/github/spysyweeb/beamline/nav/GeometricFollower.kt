package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.routing.model.Geo
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.Route

/** Makes [GeometricFollower]s: the app's route follower, also in the JVM tests and the golden trace (android/routing/testdata/nav). */
class GeometricFollowerFactory : RouteFollowerFactory {
    override fun create(route: FollowerRoute, rules: GuidanceRules): RouteFollower = GeometricFollower(route.route, rules)
}

/**
 * [RouteFollower] on plain geometry, with the contract of docs/architecture.md 2.4: the only follower
 * since 2026-11-17 (Ferrostar, which the phone used behind the same port, was dropped):
 *
 * - The car's place is the point of the route line nearest to the fix. It is looked for from the start of the
 *   step being driven, but at most 300 m behind the last place, to 2 km plus 60 m per second since then ahead of it.
 *   A fix farther from the line than off_route.base_m (or accuracy_factor x its accuracy) does not move the last
 *   place, so a wild one does not drag the search ahead. Where the session has moved the step on before the car is at
 *   its stop (rule A4), the search starts at the last place.
 * - The search ends at the next stop, or, when that is farther on, arrival.reach_m plus 60 m per second since the
 *   last fix past the last place: the car is past a stop only if it can have driven there unseen. Else a stretch
 *   behind the stop can be the only line near: in a lot beside the road, when the car first goes the other way, turns
 *   round early or misses the turn to the stop. So a stop left out on purpose, or passed without a fix by a car that
 *   also turned round, stays open and the car is led back to it. The first fix is looked for on the first leg only,
 *   for the same reason: a trip started when the car is already on a later leg leads to the first stop.
 * - Where the route uses a road twice (out to a stop and back) or crosses itself, a fix can lie about equally near to
 *   two places. The car is at the one as far past the last place it got ahead to (at first the route's start) as the
 *   fix lies from there in a straight line: it drove at least about that far. That place stays while the car goes back
 *   along the line: a car that turned round where the route does is so found on the way back. Limit: one that turned
 *   round earlier, with no stop between, is taken to be there too once it has driven back about as far as the route's
 *   turn was still ahead.
 * - The car can also change to another pass by itself: it turns straight in to a place across a divided road, or turns
 *   round before the route does. Two signs together tell that from the error of a fix: its course has left the route's,
 *   and since then another place has been clearly nearer for [NEARER_FIXES] fixes in a row. Limits: a course counts
 *   only from 2 m/s (reroute.heading_min_speed_mps), for a car that waits at a light has not turned; and passes on the
 *   very same line cannot be told apart: a car that ends its trip where the route passes the destination first stays on
 *   the way out.
 * - Step advance (what Ferrostar called DistanceEntryAndSnappedExit): a deciding fix (accuracy at most
 *   fixes.decide_max_accuracy_m) within advance.entry_m of the upcoming maneuver's point, straight
 *   line, "enters" it; then a deciding fix snapped advance.exit_m or more past it along the route
 *   advances the step (the same fix may do both). [advance] moves one step at once.
 * - [FollowerProgress.toManeuverM] is negative once the snapped point is past the upcoming maneuver
 *   (the session's forced advance, rule B2, reads it); distances are along the shape; times scale the
 *   maneuvers' own time estimates by the part of their stretch still ahead.
 */
class GeometricFollower(route: Route, private val rules: GuidanceRules) : RouteFollower {
    val geometry = RouteGeometry(route)
    private var step = 0
    private var entered = false
    private var lastFixMs: Long? = null
    private var anchorAlong = 0.0
    private var anchorMs = 0L
    private var last: RouteGeometry.Projection = geometry.project(geometry.shape.first())
    private var ahead: RouteGeometry.Projection = last
    private var turnedOff = false
    private var nearerFixes = 0
    private var lastRaw: LatLon = geometry.shape.first()

    override fun update(fix: Fix): FollowerProgress {
        val p = LatLon(fix.lat, fix.lon)
        val near = maxOf(rules.offRouteBaseM, rules.offRouteAccuracyFactor * (fix.accuracyM ?: 0f))
        val expected = ahead.alongM + Geo.distanceM(ahead.point, p)
        val q = lastFixMs?.let { placeOf(fix, p, near, expected, it) } ?: geometry.project(p, toM = geometry.legEndAlong(0), expectedM = expected)
        // the search follows fixes near the line only: a wild fix far off the route must not drag it ahead
        if (lastFixMs == null || Geo.distanceM(p, q.point) <= near) {
            if (q.alongM >= anchorAlong) ahead = q
            anchorAlong = q.alongM
            anchorMs = fix.elapsedMs
        }
        val deciding = fix.accuracyM?.let { it <= rules.decideMaxAccuracyM } == true
        val u = step + 1
        if (deciding && u < geometry.maneuverCount) {
            val maneuverPoint = geometry.shape[geometry.maneuverShapeIndex[u]]
            if (!entered && Geo.distanceM(p, maneuverPoint) <= rules.advanceEntryM) entered = true
            if (entered && q.alongM - geometry.maneuverAlong[u] >= rules.advanceExitM) {
                step = u
                entered = false
            }
        }
        last = q
        lastRaw = p
        lastFixMs = fix.elapsedMs
        return progress()
    }

    override fun advance(): FollowerProgress {
        if (step < geometry.maneuverCount - 1) {
            step++
            entered = false
        }
        return progress()
    }

    override fun close() {}

    /** The place of a later fix than the first, seen at [p]: in the search window the pass at about [expectedM], or the one the car has changed to. */
    private fun placeOf(fix: Fix, p: LatLon, nearM: Double, expectedM: Double, lastFixMs: Long): RouteGeometry.Projection {
        fun drivenM(sinceMs: Long) = 60.0 * ((fix.elapsedMs - sinceMs) / 1000.0).coerceAtLeast(0.0) // at most, in that time
        val nextStop = geometry.legEndAlong(geometry.maneuverLeg[step])
        val unseen = anchorAlong + rules.arriveReachM + drivenM(lastFixMs)
        val from = maxOf(anchorAlong - 300.0, minOf(geometry.maneuverAlong[step], anchorAlong))
        val to = minOf(anchorAlong + 2000.0 + drivenM(anchorMs), maxOf(nextStop, unseen))
        val q = geometry.project(p, from, to, expectedM)
        val nearest = geometry.project(p, from, to, aboutAsNearM = 0.0)
        if (!hasChangedPass(fix, p, q, nearest, nearM)) return q
        ahead = nearest
        return nearest
    }

    /**
     * Whether the car, seen at [p] and kept at [q], has by itself changed to the pass at [nearest], the nearest place
     * (one at most [nearM] away: off the route there is no pass to change to).
     */
    private fun hasChangedPass(fix: Fix, p: LatLon, q: RouteGeometry.Projection, nearest: RouteGeometry.Projection, nearM: Double): Boolean {
        val clearlyNearer = nearest.distanceM <= nearM && q.distanceM - nearest.distanceM > CLEARLY_NEARER_M
        val off = offCourseDeg(fix, p, q.alongM)
        when {
            off == null -> {} // too slow to tell
            off > TURNED_OFF_DEG -> turnedOff = true
            !clearlyNearer -> turnedOff = false
        }
        nearerFixes = if (turnedOff && clearlyNearer) nearerFixes + 1 else 0
        if (nearerFixes < NEARER_FIXES) return false
        turnedOff = false
        nearerFixes = 0
        return true
    }

    /**
     * The angle between the car's course (the fix's own, else the way from the last fix to [p]) and the route [alongM] metres
     * along; null when the car is too slow to have a course.
     */
    private fun offCourseDeg(fix: Fix, p: LatLon, alongM: Double): Double? {
        if ((fix.speedMps ?: 0f) < rules.rerouteHeadingMinSpeedMps) return null
        val way = geometry.bearingAt(alongM) ?: return null
        return RouteGeometry.angleDiff(fix.bearingDeg?.toDouble() ?: RouteGeometry.bearing(lastRaw, p), way)
    }

    private fun progress(): FollowerProgress {
        val u = step + 1
        val q = last
        return FollowerProgress(
            stepIndex = step,
            legIndex = geometry.maneuverLeg[step],
            snapped = q.point,
            shapeIndex = q.index,
            routeBearingDeg = geometry.bearingAt(q.alongM),
            lateralM = Geo.distanceM(lastRaw, q.point),
            toManeuverM = if (u < geometry.maneuverCount) geometry.maneuverAlong[u] - q.alongM else 0.0,
            remainingM = (geometry.lengthM - q.alongM).coerceAtLeast(0.0),
            remainingS = geometry.timeAfter(q.alongM),
            complete = step >= geometry.maneuverCount - 1,
        )
    }

    private companion object {
        /** A course farther than this from the route's direction: the car has turned off it. */
        const val TURNED_OFF_DEG = 60.0

        /** How much nearer another pass must be: about a lane and a half, less than two carriageways lie apart. */
        const val CLEARLY_NEARER_M = 5.0

        /** For so many fixes: one fewer than confirm the wrong way at a fix a second (rule O3), or a needless new route came first. */
        const val NEARER_FIXES = 4
    }
}
