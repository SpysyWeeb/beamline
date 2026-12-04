// FILE: core/api/src/main/kotlin/io/github/spysyweeb/beamline/api/nav/Trip.kt
package io.github.spysyweeb.beamline.api.nav

import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** The one navigation session of the process; the phone screens and later Android Auto render it. */
interface NavigationSession {
    /** Current trip; read from any thread. Changes at most once per accepted fix or tick, plus once per intent. */
    val state: StateFlow<TripState>
    /** One-shot happenings (cards, the notification, later voice and chime). Not replayed. */
    val events: SharedFlow<TripEvent>
    /** Thread-safe; handled in order on the session's thread. */
    fun send(intent: NavIntent)
    /** Ends position collection and timers; the session cannot be used afterwards. */
    fun close()
}

enum class Phase {
    /** No trip. The session does not collect positions. */
    IDLE,
    /** Stops known; routes being computed (also after a change of type, options or stops before guidance). */
    PLANNING,
    /** Route choices ready; nothing guided yet. */
    CHOOSING,
    GUIDING,
    /** Off the route (confirmed): a new route is being asked for, or the last attempt failed ([TripState.problem]). */
    REROUTING,
    /** At the destination; ends on Done or when the car leaves (guidance.json arrival.leave_m). */
    ARRIVED,
    /** A trip saved before the process died can be resumed or discarded. */
    RESUME_OFFERED,
}

enum class GpsState {
    /** The session is not collecting positions. */
    OFF,
    /** Collecting, no usable fix yet. */
    WAITING,
    GOOD,
    /** No usable fix for a few seconds; the vehicle is dead-reckoned along the route. */
    WEAK,
    /** No usable fix for longer; the vehicle is shown stale and nothing advances. */
    LOST,
}

enum class Motion { MOVING, STOPPED, UNKNOWN }

sealed interface Origin {
    data object CurrentPosition : Origin
    /** A chosen start (preview, simulation). [headingDeg] picks the carriageway on a divided road. */
    data class FromPlace(val place: Place, val headingDeg: Double? = null) : Origin
}

data class RouteOptions(val avoidHighways: Boolean = false, val avoidTolls: Boolean = false)

/** A route type offered to the user (presets.json route_types with offered = true, in file order). */
data class RouteTypeInfo(val id: String, val label: String)

data class TripStop(val place: Place, val reached: Boolean = false)

/** One distinct route of the choice sheet; types that gave the same route share one choice. */
data class RouteChoice(
    val id: Long,
    /** Route type ids that produced this route, in presets order ("fastest", "simpler"). */
    val typeIds: List<String>,
    val lengthM: Double,
    val timeS: Double,
    val turnCount: Int,
    val hasTolls: Boolean,
    val hasHighways: Boolean,
    /** Names of the two longest stretches, for "via I 90, US 19". */
    val via: List<String>,
    /** The whole route as one line (all legs). */
    val geometry: List<GeoPoint>,
    /** Index into [geometry] where each leg ends (one per stop). */
    val legEnds: List<Int>,
    val bounds: Bounds,
    /** Plain-word warnings that carry no distance ("No route to this place avoids toll roads. This route uses them."); a stop tied to a road far from it is in [farSnaps]. */
    val warnings: List<String>,
    /** Item 47: the route's turns in order, in the banner's words, for the route sheet's steps preview. */
    val steps: List<RouteStep> = emptyList(),
    /** 0.1.44 (audit F89): the stops the engine tied to a road far from where they were asked for; the route sheet writes the sentence with the user's units and the stop's name. */
    val farSnaps: List<FarSnap> = emptyList(),
)

/** 0.1.44 (audit F89): the route starts ([stop] 0) or reaches its [stop]-th stop (1 = the first stop of this route, in the order of [RouteChoice.legEnds]) [gapM] metres from the point asked for. */
data class FarSnap(val stop: Int, val gapM: Double)

/** One turn of a route (item 47): its arrow and words as the banner says them, the roads after it, how far they go, and where it is. */
data class RouteStep(val kind: ManeuverKind, val primary: String, val roads: List<String>, val afterM: Double, val point: GeoPoint)

/** Where the driven part of the route line ends: after geometry[index], at [point]. */
data class RouteCursor(val index: Int, val point: GeoPoint)

/** The vehicle as the map draws it. */
data class Vehicle(
    val point: GeoPoint,
    /** Route bearing at the snapped point when snapped, else the GPS course; null when unknown. */
    val bearingDeg: Double?,
    val snapped: Boolean,
    val motion: Motion,
    val speedMps: Double?,
    /** Monotonic time of the position (fix or dead-reckoning tick). */
    val elapsedMs: Long,
)

data class Guidance(
    val route: RouteChoice,
    /** Null only until the first progress after a start or a route change. */
    val banner: LiveBanner?,
    val vehicle: Vehicle?,
    val traveled: RouteCursor?,
    val legIndex: Int,
    /** Index into [TripState.stops] of the next stop not reached. */
    val nextStopIndex: Int?,
    val toNextStopM: Double,
    val toNextStopS: Double,
    val remainingM: Double,
    val remainingS: Double,
    /** Off-route fixes are being counted but not yet confirmed (the arrow is off the line). */
    val offRouteSuspected: Boolean,
    /** Failed re-route attempts in a row (0 normally). */
    val rerouteAttempts: Int,
    val simulated: Boolean,
    /**
     * The posted speed limit of the stretch being driven, km/h (the engine's `annotation.maxspeed`
     * at [traveled]; batch A, rule D8); null where it is unknown or there is none.
     */
    val speedLimitKmh: Double? = null,
    /** A lane ending in a turn ahead, shown now (rule B9, batch C1); null when there is none. */
    val laneWarning: LaneWarningView? = null,
    /**
     * The traffic lights on the route ahead of the vehicle, nearest first, one per junction, for the
     * rest of the route (docs/next-round.md items 22 and 39); empty where the routing data knows none.
     */
    val lightsAhead: List<GeoPoint> = emptyList(),
    /** The road being driven, display-ready ("Peach St", "I 90 East"); null where it has no name (item 22). */
    val currentRoad: String? = null,
)

enum class ProblemKind {
    NO_POSITION, OUTSIDE_INSTALLED_MAPS, NO_ROUTE, NO_ROAD_NEAR_STOP, TOO_LONG, TOO_MANY_STOPS,
    /** The installed packs changed under a plan (rule C5), or a stop's state was removed. */
    PACKS_CHANGED,
    /** An install or removal is running; guidance cannot start until it has finished (rule P5). */
    PACKS_BUSY,
    ENGINE,
}

/** A problem in plain words: the session writes the sentence from :routing:core's RoutingProblem, with the stops' names (0.1.44, audit F89). */
data class TripProblem(val kind: ProblemKind, val text: String, val canRetry: Boolean) {
    /** PV2: [text] can name a place, so it is not printed. */
    override fun toString(): String = "TripProblem(kind=$kind, canRetry=$canRetry)"
}

data class TripState(
    val phase: Phase = Phase.IDLE,
    /** +1 on every change of stops, type, options or route; answers for an older revision are dropped. */
    val revision: Long = 0,
    val origin: Origin = Origin.CurrentPosition,
    /** The stops in driving order; the last is the destination. */
    val stops: List<TripStop> = emptyList(),
    /** The trip's route type: re-routes, stop changes and trip.json use it (rule C7). */
    val routeType: String = "fastest",
    val options: RouteOptions = RouteOptions(),
    val offeredTypes: List<RouteTypeInfo> = emptyList(),
    /** Filled in CHOOSING (and kept while PLANNING a change); empty while guiding. */
    val choices: List<RouteChoice> = emptyList(),
    val selectedChoiceId: Long? = null,
    /** Non-null in GUIDING, REROUTING and ARRIVED. */
    val guidance: Guidance? = null,
    val gps: GpsState = GpsState.OFF,
    val problem: TripProblem? = null,
    /**
     * An engine request for the current revision is running: planning, a stop, type or option
     * change during guidance (rules C3, C4), or a re-route. Screens show "busy" from it.
     */
    val replanning: Boolean = false,
    /** Item 47: the last [NavIntent.Estimate]'s answer (dropped when a trip ends); null before one or when none was found. */
    val estimate: DriveEstimate? = null,
    /** Item 51: the answer to the last [NavIntent.Detours]; null before one, after an empty one for it, when the stops, the start, the route type or options or the chosen route changed, at arrival, or when the trip ended. */
    val detours: StopDetours? = null,
    /** Item 51: the route with the place of the last [NavIntent.PreviewStop] added; null when none is looked at. The trip itself does not change for it. */
    val stopPreview: StopPreview? = null,
    /**
     * Play test P27: the trip offered in RESUME_OFFERED (or being resumed, R3/R4) is a simulated drive;
     * Resume drives it simulated again (from the new route's start, as R4 does). Read in RESUME_OFFERED;
     * false once guidance starts and in a new trip.
     */
    val resumeSimulated: Boolean = false,
)

/** A drive time to [point] from where the phone was (item 47: "Directions · 6 min"). */
data class DriveEstimate(val point: GeoPoint, val timeS: Double, val lengthM: Double)

/**
 * Item 51 (rule C8): what each place of [NavIntent.Detours] [requestId] adds to the trip as a stop, in the
 * request's order: [addedS] = the time from where the stop joins the trip to the place, plus from the place back
 * to the trip (a point of its route 10 km past the farthest place, or the destination when that is nearer), less
 * [legS] (that part of the leg's time now), never below 0; null where no connection was found or it was not
 * worked out yet. [done]: every place has been worked out (until then the answer grows a few places at a time).
 */
data class StopDetours(val requestId: Long, val addedS: List<Double?>, val legS: Double?, val done: Boolean)

/**
 * Item 51 (rule C8): the route the trip would have with [place] added as [NavIntent.AddStop] without an index
 * adds it, from the car while guiding, from the trip's start before. [route] (line, legs, time and length as a
 * route card has them) and [addedS] (its time less the trip's remaining time now, never below 0) are null while
 * [busy], and when [problem] says why there is none (only TOO_MANY_STOPS means AddStop would be refused).
 */
data class StopPreview(val place: Place, val route: RouteChoice?, val addedS: Double?, val busy: Boolean, val problem: TripProblem? = null)
