package io.github.spysyweeb.beamline.nav

import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.nav.AnnounceStage
import io.github.spysyweeb.beamline.api.nav.END_UNDO_MS
import io.github.spysyweeb.beamline.api.nav.DriveEstimate
import io.github.spysyweeb.beamline.api.nav.BannerView
import io.github.spysyweeb.beamline.api.nav.LaneWarningView
import io.github.spysyweeb.beamline.api.nav.GpsState
import io.github.spysyweeb.beamline.api.nav.Guidance
import io.github.spysyweeb.beamline.api.nav.LiveBanner
import io.github.spysyweeb.beamline.api.nav.Motion
import io.github.spysyweeb.beamline.api.nav.NavIntent
import io.github.spysyweeb.beamline.api.nav.Origin
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.ReplaceReason
import io.github.spysyweeb.beamline.api.nav.RouteChoice
import io.github.spysyweeb.beamline.api.nav.RouteCursor
import io.github.spysyweeb.beamline.api.nav.RouteOptions
import io.github.spysyweeb.beamline.api.nav.RouteTypeInfo
import io.github.spysyweeb.beamline.api.nav.Simulation
import io.github.spysyweeb.beamline.api.nav.StopDetours
import io.github.spysyweeb.beamline.api.nav.StopPreview
import io.github.spysyweeb.beamline.api.nav.TripEvent
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.api.nav.Vehicle
import io.github.spysyweeb.beamline.location.Clock
import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.location.SharedPositionSource
import io.github.spysyweeb.beamline.routing.banner.BannerRules
import io.github.spysyweeb.beamline.routing.model.Geo
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.Route
import io.github.spysyweeb.beamline.routing.model.Stop
import io.github.spysyweeb.beamline.routing.model.StopEnd
import io.github.spysyweeb.beamline.routing.planner.PlanResult
import io.github.spysyweeb.beamline.routing.planner.RoutingProblem
import io.github.spysyweeb.beamline.routing.planner.SheetResult
import io.github.spysyweeb.beamline.routing.preset.Preset
import io.github.spysyweeb.beamline.routing.preset.PresetSet
import io.github.spysyweeb.beamline.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The navigation session's state machine: every rule of docs/architecture.md section 3 (rule ids in
 * the comments). Every method here runs on the session's dispatcher (one thread); engine calls go
 * to the routing dispatcher with withContext and their answers come back here, where an answer for
 * an older revision (or a dropped re-route) is ignored.
 *
 * Privacy (rule PV2): nothing here logs; no exception message is built from a place or a point.
 *
 * Robustness: an unexpected exception (a follower, the trip file, a bug) never leaves the session's
 * thread, where it would end the app in the middle of a drive. Each intent, fix and tick runs in a
 * guard that keeps the session going with the next one, every launched job in one that also puts the
 * session back where it can go on (launchGuarded, audit F37), and the scope's handler catches the rest;
 * all record only the exception's class name in [failures] (the tests require it empty). Expected
 * failures are handled where they happen: a trip.json that cannot be written is skipped (R1 is
 * best effort), a follower that cannot be made from a route is an ENGINE problem.
 */
internal class SessionCore(
    private val positions: SharedPositionSource,
    private val clock: Clock,
    private val wallClockMs: () -> Long,
    private val installed: kotlinx.coroutines.flow.StateFlow<InstalledSet>,
    private val holdPackChanges: (String) -> AutoCloseable?,
    engines: EngineOpener,
    private val followers: RouteFollowerFactory,
    private val settings: SettingsStore,
    private val store: TripStore,
    private val rules: GuidanceRules,
    private val presets: PresetSet,
    private val bannerRules: BannerRules,
    navDispatcher: CoroutineDispatcher,
    private val routingDispatcher: CoroutineDispatcher,
    private val doorOf: (Place, InstalledSet) -> GeoPoint? = { _, _ -> null },
    signalsIn: ((InstalledSet, Collection<Long>) -> List<GeoPoint>)? = null,
) {
    val state = MutableStateFlow(TripState(offeredTypes = presets.offered().map { RouteTypeInfo(it.id, it.label) }))
    val events = MutableSharedFlow<TripEvent>(extraBufferCapacity = 256)

    /** The guided route as a device beside the phone needs it: written with [guided]; null too in a simulated drive and in ARRIVED. */
    val guidedRoute = MutableStateFlow<GuidedRoute?>(null)

    /** Class names of unexpected exceptions the session caught and survived (never a message: PV2). */
    val failures: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    private val scope = CoroutineScope(SupervisorJob() + navDispatcher + CoroutineExceptionHandler { _, e -> failures += e.javaClass.name })
    val service = EngineRouteService(engines, presets, rules, bannerRules,
        signalsIn?.let { read -> { cells: Collection<Long> -> read(installed.value, cells).map { LatLon(it.lat, it.lon) } } })

    /**
     * 2.3 "Changes at most once per accepted fix or tick, plus once per intent": inside a batch the
     * state is written to [pending] and the events wait in [pendingEvents]; the batch's end publishes
     * the state once, then the events (a screen that reacts to an event finds the state holding it).
     * Every intent, fix and tick is one batch ([guarded]), and so is each engine answer or timer:
     * the code between two suspension points. A batch never spans a suspension (that would hold
     * other units' writes back), which is why the coroutines below open one after each withContext.
     * A write outside any batch goes straight to [state].
     */
    private var batchDepth = 0
    private var pending: TripState? = null
    private val pendingEvents = ArrayList<TripEvent>()

    private inline fun <T> batch(block: () -> T): T {
        batchDepth++
        try {
            return block()
        } finally {
            if (--batchDepth == 0) flush()
        }
    }

    private fun flush() {
        pending?.let {
            pending = null
            state.value = it
        }
        if (pendingEvents.isNotEmpty()) {
            val out = pendingEvents.toList()
            pendingEvents.clear()
            out.forEach { events.tryEmit(it) }
        }
    }

    /** Runs one intent, fix or tick as one batch; an unexpected exception is recorded and the session goes on with the next one. */
    private inline fun guarded(block: () -> Unit) {
        try {
            batch(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += e.javaClass.name
        }
    }

    /**
     * Audit F37: every job the session launches runs through here. An unexpected exception (never a
     * cancellation) is recorded in [failures] (its class name only, PV2), then [onFail] puts the session
     * back where it can go on, in a batch of its own (the job's own batches may have published half their
     * work): planning, Start and Resume end with a problem Retry clears, a re-route counts as a failed
     * attempt (O7), a change is undone (C3). [onFail] gets the job, to clear its field while it holds it.
     */
    private fun launchGuarded(onFail: (Job) -> Unit = {}, block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += e.javaClass.name
            val self = coroutineContext[Job]
            if (self != null) guarded { onFail(self) }
        }
    }

    /** The planning error of a job that failed unexpectedly (audit F37): Retry plans again. */
    private fun engineProblem() = TripProblem(ProblemKind.ENGINE, ENGINE_TEXT, true)

    /** While guided: a change, a re-route or a best order is running (TripState.replanning), after a job failed unexpectedly (audit F37). */
    private fun replanningNow() = changeJob != null || rerouteJob != null || orderJob != null

    @Volatile
    private var closed = false

    /** Test hook (the golden trace): called on the session thread after each fix the session handled while driving. */
    @Volatile
    var afterFix: ((Fix, TripState) -> Unit)? = null

    private var st: TripState
        get() = pending ?: state.value
        set(v) {
            if (batchDepth > 0) pending = v else state.value = v
        }

    // ------------------------------------------------------------------------------------ planning

    private class Planned(
        val choice: RouteChoice, val route: Route, val plan: PlanResult.Ok, val legStops: List<Int>,
        /** Audit F40: the route's traffic lights once asked ([askLights]); Start reuses them. Null: not asked yet. */
        val lights: RouteLights? = null,
    ) {
        /** The same card with its steps in the banner's words at the lights too (F40); its id stays. */
        fun withLights(l: RouteLights, legPlaces: List<Place>, rules: BannerRules) =
            Planned(choice.copy(steps = Views.steps(route, rules, choice.geometry, legPlaces, lotLegsOf(plan), l)), route, plan, legStops, l)
    }

    private var planned: List<Planned> = emptyList()
    private var choiceSeq = 0L
    private var planJob: Job? = null
    private var waitJob: Job? = null
    /** Audit F40: the traffic lights of the selected route, asked once the plan is final or a card is chosen; a newer revision or the trip's end cancels it, Start waits for it. */
    private var lightsJob: Job? = null
    private var lastGeneration: Long? = null

    // ------------------------------------------------------------------------------------ guidance

    private class Guided(
        val route: Route,
        val geo: RouteGeometry,
        val banners: List<BannerView>,
        val follower: RouteFollower,
        val choice: RouteChoice,
        /**
         * The stop each leg ends at. Stops are found in TripState.stops by place, not by index: a
         * change during guidance (C3) shows its new stops before its route arrives, and a stop can be
         * reached meanwhile.
         */
        val legPlaces: List<Place>,
        /** The posted limit of each stretch (batch A, rule D8): from the OSRM answer's annotation.maxspeed. */
        val limits: SpeedLimits = SpeedLimits.NONE,
        /** Lanes that end in a turn (rule B9, batch C1). */
        val lanes: LaneWarnings = LaneWarnings.NONE,
        /** The traffic lights on the route (docs/next-round.md item 22). */
        val lights: RouteLights = RouteLights.NONE,
    ) {
        /** Index of the lane warning shown now (B9: once shown it stays until passed), or -1. */
        var laneShown = -1
        /** Flattened indexes of the arrival maneuvers (one per leg, in order). */
        val arrivals: List<Int> = route.maneuvers.indices.filter { route.maneuvers[it].type.isDestination }

        /** Legs whose end was reached on this route (A1, A2): a stop is reached once. */
        val reachedLegs = HashSet<Int>()

        /** A4: the point each leg's route ends at (the stop's road, lot or door point the route was planned to, not its pin). */
        val legEnds: List<LatLon> = route.legs.indices.map { geo.pointAt(geo.legEndAlong(it)) }

        /** A4: the leg being driven, the first one not reached (stops are reached in order); null when all are. */
        fun legNow(): Int? = route.legs.indices.firstOrNull { it !in reachedLegs }

        /** A4 (review 2): the end of the intermediate leg reached last on this route; near it a fix is neither off nor on (O2). */
        var reachedEnd: LatLon? = null
    }

    private var guided: Guided? = null
    private var hold: AutoCloseable? = null
    private var simulation: Simulation? = null
    private var collectJob: Job? = null
    private var tickJob: Job? = null
    private var orderJob: Job? = null
    /** Start or Resume waiting for the engine; it holds the pack-change hold until guidance begins (cancelled: released). */
    private var startJob: Job? = null

    /** R4: the trip that End took out of guidance, while UndoEnd may still bring it back. */
    private class EndedTrip(
        val stops: List<TripStop>, val routeType: String, val options: RouteOptions, val sim: Simulation?, val atMs: Long,
        /** Audit F31: a route closed before guidance (its start kept), planned again by Undo; null: a guided trip. */
        val origin: Origin? = null,
    )
    private var ended: EndedTrip? = null

    // a change during guidance (C3, C4): what it asked, and the trip as the guided route had it (its undo)
    private var changeJob: Job? = null
    private var changeReason: ReplaceReason? = null
    private var changeOld: Triple<List<TripStop>, String, RouteOptions>? = null
    private var changeOldSettings: io.github.spysyweeb.beamline.settings.Settings? = null
    private var rerouteJob: Job? = null
    private var rerouteSeq = 0
    private var collectStartMs = 0L

    // fixes, speed and motion (G1, G2, M1, M2)
    private var lastUsable: Fix? = null
    private var prevUsable: Fix? = null
    private var usableCount = 0
    private var lastDeciding: Fix? = null
    private var speedMps: Double? = null
    private var motion = Motion.UNKNOWN
    private var slowSinceMs: Long? = null
    private var gps = GpsState.OFF

    // where the car is on the guided route
    private var hadProgress = false
    private var shownU = 1
    private var shownAlong = 0.0
    /** G8: how far the shown position is ahead of the car's own (0 without a lead). */
    private var leadNowM = 0.0
    private var shownPoint: LatLon? = null
    private var shownShape = 0
    private var shownStep = 0
    private var fixAlong = 0.0
    private var fixAlongMs = 0L
    private var lastFixOnRoute = false
    private var shownM: Double? = null
    private var lanesShown = false
    private val announced = HashSet<Double>()
    private var announcedNow = false
    private var vehicle: Vehicle? = null
    private var traveled: RouteCursor? = null

    // off route and re-route (O)
    private var offCount = 0
    private var offFirstMs = 0L
    private var onCount = 0
    private var startCheckPending = false
    private var lastRerouteAskMs: Long? = null
    private var rerouteAt: Long? = null
    private var outsideWaiting = false
    private var attempts = 0
    /** O5 applies to a re-route the session started (off route, O9), not to the driver's Reroute button. */
    private var rejoinAllowed = false
    /** A re-route was asked before any usable fix (Reroute right after Start): it is asked with the first one (O4). */
    private var fixWaiting = false

    // arrival, resume, problem hold
    private var destination: LatLon? = null
    /** A4 (a skipped stop): some fix since Start (or Resume) was more than arrival.leave_m from the destination's end. */
    private var awayFromEnd = false
    private var lastSaveMs = 0L
    private var problemClearAt: Long? = null
    /**
     * Audit F38 (C3): the notice [setProblem] shows for planning.problem_hold_s, and the problem it covered (a
     * re-route's own, OUTSIDE_INSTALLED_MAPS say), which comes back when the notice goes in REROUTING.
     */
    private var heldProblem: TripProblem? = null
    private var heldOver: TripProblem? = null
    /** Audit F89 part 4 (C3): a failed change's notice shown without Retry (in GUIDING); a re-route that starts while it shows gives it Retry. */
    private var changeNotice: TripProblem? = null
    /** Audit F83 (A3): when the destination was reached; ARRIVED ends by itself arrival.auto_end_s later (onTick). */
    private var arrivedAtMs: Long? = null
    private var estimateJob: Job? = null
    /** Item 47: the destination a swap made of the current position (a second swap starts from the position again). */
    private var swappedPosition: Place? = null
    /** Audit F31: [swappedPosition] of a route closed by End, for its Undo. */
    private var closedSwap: Place? = null
    private var estimateAtMs = 0L
    /** Play test (0.1.43): the fix the last estimate was worked out from ([ESTIMATE_MOVED_M]). */
    private var estimateFrom: LatLon? = null

    // item 51 (rule C8): the detours of a list of places and the route with one of them added
    private var detourJob: Job? = null
    /** The id of the Detours request running or published: an empty request with another id is ignored. */
    private var detourId = 0L
    private var previewJob: Job? = null

    init {
        launchGuarded {
            guarded { startUp() }
            installed.collect { guarded { onInstalled(it) } }
        }
    }

    fun send(intent: NavIntent) {
        if (closed) return
        launchGuarded { guarded { handle(intent) } }
    }

    /**
     * Ends the session on its own thread (the state is the session thread's only): position
     * collection, timers and engine work stop, the pack-change hold and the follower are released,
     * then the engine is closed on the routing thread (2.2 rule 3). trip.json is kept (R2).
     */
    fun close() {
        if (closed) return
        closed = true
        launchGuarded {
            guarded {
                // Start or Resume waiting for the engine gives its hold back when cancelled (or, when its
                // answer is already on its way, when it sees [closed])
                startJob?.cancel()
                stopDriving()
                planJob?.cancel()
                waitJob?.cancel()
                orderJob?.cancel()
                lightsJob?.cancel()
                detourJob?.cancel()
                previewJob?.cancel()
            }
            withContext(NonCancellable + routingDispatcher) {
                // on the routing thread: no batch here (batches belong to the session thread)
                try {
                    service.close()
                } catch (e: Exception) {
                    failures += e.javaClass.name
                }
            }
            scope.cancel()
        }
    }

    /** An event; inside a batch it follows the batch's state change. */
    private fun emit(e: TripEvent) {
        if (batchDepth > 0) pendingEvents += e else events.tryEmit(e)
    }

    // ================================================================================== start-up (R2)

    private fun startUp() {
        val snap = store.load() ?: return
        // R2: offered when wallClockMs() - savedEpochMs <= resume.max_age_s. A negative age (the wall
        // clock stepped back after the last write, say a network time correction) is within it.
        val age = wallClockMs() - snap.savedEpochMs
        if (age <= (rules.resumeMaxAgeS * 1000).roundToLong()) {
            // a type presets.json no longer has (Shortest left in batch D) is the default type (Fastest)
            val type = snap.routeType.takeIf { id -> presets.routeTypes.any { it.id == id } } ?: presets.default.routeType
            // play test P27: a simulated drive is offered as one, and Resume simulates it again
            st = st.copy(phase = Phase.RESUME_OFFERED, stops = snap.stops, routeType = type, options = snap.options,
                revision = st.revision + 1, resumeSimulated = snap.simulated)
        } else {
            clearTrip()
        }
    }

    // ================================================================================== intents

    private fun handle(intent: NavIntent) {
        // audit F1: the drive-time question changes no trip; it is never "the next intent" of R4
        // (a place window open at End asks it at once, and the Undo had already gone)
        if (intent is NavIntent.Estimate) {
            estimate(intent.place)
            return
        }
        // item 51 (rule C8): nor do the detours of a list and the look at a stop: they change no trip
        if (intent is NavIntent.Detours) {
            detours(intent)
            return
        }
        if (intent is NavIntent.PreviewStop) {
            previewStop(intent.place)
            return
        }
        // R4: End can be taken back only by the very next intent
        val endedBefore = ended
        ended = null
        when (intent) {
            is NavIntent.PlanTo -> planTo(intent)
            is NavIntent.Estimate -> Unit // answered above
            is NavIntent.Detours, is NavIntent.PreviewStop -> Unit // answered above
            is NavIntent.SetOrigin -> if (st.phase == Phase.PLANNING || st.phase == Phase.CHOOSING) {
                st = st.copy(origin = intent.origin)
                replanBeforeGuidance()
            }
            is NavIntent.AddStop -> addStop(intent)
            is NavIntent.RemoveStop -> changeStops { stops ->
                val i = intent.index
                if (i !in stops.indices || stops[i].reached) null else stops.toMutableList().apply { removeAt(i) }
            }
            is NavIntent.MoveStop -> changeStops { stops ->
                val (from, to) = intent.from to intent.to
                val reached = stops.count { it.reached }
                if (from !in stops.indices || to !in stops.indices || from < reached || to < reached || from == to) null
                else stops.toMutableList().apply { add(to, removeAt(from)) }
            }
            NavIntent.OptimizeStopOrder -> optimizeStopOrder()
            NavIntent.SwapEnds -> swapEnds()
            is NavIntent.SetRouteType -> setRouteType(intent.typeId)
            is NavIntent.SetOptions -> setOptions(intent.options)
            is NavIntent.Choose -> choose(intent.choiceId)
            is NavIntent.Start -> start(intent.simulation)
            NavIntent.Reroute -> if (st.phase == Phase.GUIDING || st.phase == Phase.REROUTING) {
                if (st.phase == Phase.GUIDING) rejoinAllowed = false
                attempts = 0
                rerouteAt = null
                requestReroute(user = true)
            }
            NavIntent.Retry -> retry()
            NavIntent.End -> end()
            NavIntent.UndoEnd -> endedBefore?.let(::undoEnd)
            NavIntent.Done -> if (st.phase == Phase.ARRIVED) finishGuidance()
            // audit F12: Continue tapped again while one works (waiting for a fix, planning) is not a new Resume
            NavIntent.Resume -> if (st.phase == Phase.RESUME_OFFERED && !st.replanning) resume(Phase.RESUME_OFFERED, resumeSimulation())
            NavIntent.DiscardResume -> if (st.phase == Phase.RESUME_OFFERED) {
                clearTrip()
                toIdle()
            }
        }
    }

    /**
     * Item 47: a drive time for the place window's Directions. IDLE only (a trip's own times are on
     * its cards), from an acceptable fix, inside the installed routing, with the default route type
     * and the user's options: the time of the card that would stand selected on the route sheet asked
     * from the same position ([cardOf]). The same place asked again within [ESTIMATE_FRESH_MS] is not
     * asked again while the phone is within [ESTIMATE_MOVED_M] of where it was worked out from (play
     * test, 0.1.43: the time follows the phone as the window's distance does). A trip that begins
     * meanwhile ends it: its plan asks the engine nothing more, and nothing of it is kept.
     */
    private fun estimate(place: Place) {
        if (st.phase != Phase.IDLE) return
        val at = GeoPoint(place.point.lat, place.point.lon)
        val now = clock.elapsedMs()
        val fix = acceptableOrigin(positions.latest.value)
        val stayed = fix == null || estimateFrom.let { it != null && Geo.distanceM(it, LatLon(fix.lat, fix.lon)) < ESTIMATE_MOVED_M }
        if (st.estimate?.point == at && now - estimateAtMs < ESTIMATE_FRESH_MS && stayed) return
        fix ?: return
        val s = settings.settings.value
        // audit F26: the type a trip would start with (the settings' type when offered)
        val type = s.routeType.takeIf { id -> presets.offered().any { it.id == id } } ?: presets.default.routeType
        val opts = optionIds(RouteOptions(s.avoidHighways, s.avoidTolls))
        val rev = st.revision
        estimateJob?.cancel()
        // audit F37: an estimate that fails unexpectedly gives no time (never an older place's)
        estimateJob = launchGuarded(onFail = { self ->
            if (estimateJob === self) estimateJob = null
            if (rev == st.revision && st.phase == Phase.IDLE && st.estimate != null) st = st.copy(estimate = null)
        }) {
            // as runPlanning: the door first, then the maps installed now
            learnDoors(listOf(place))
            if (rev != st.revision || st.phase != Phase.IDLE) return@launchGuarded
            val inst = installed.value
            val set = inst.routing ?: return@launchGuarded
            if (!set.covers(at) || !set.covers(GeoPoint(fix.lat, fix.lon))) return@launchGuarded
            val stops = listOf(stopFromFix(fix), placeStop(TripStop(place)))
            val r = withContext(routingDispatcher) { service.planSheet(inst.generation, set, stops, opts, goOn = { isActive }) }
            batch {
                if (rev != st.revision || st.phase != Phase.IDLE) return@batch
                estimateAtMs = clock.elapsedMs()
                estimateFrom = LatLon(fix.lat, fix.lon)
                st = st.copy(estimate = (r as? SheetResult.Ok)?.let { cardOf(it, type).route }?.let { DriveEstimate(at, it.timeS, it.lengthM) })
            }
        }
    }

    /**
     * Item 47: the trip the other way round before guidance ([NavIntent.SwapEnds]). A trip from the
     * current position ends at that position as it is now ([swappedPosition], so a second swap starts
     * from the current position again); the stops between are reversed; the route sheet is planned again (P2).
     */
    private fun swapEnds() {
        if (st.phase != Phase.PLANNING && st.phase != Phase.CHOOSING) return
        if (st.stops.isEmpty() || st.stops.any { it.reached }) return
        val last = st.stops.last().place
        val between = st.stops.dropLast(1).reversed()
        val newOrigin: Origin
        val newEnd: Place
        when (val o = st.origin) {
            Origin.CurrentPosition -> {
                val fix = acceptableOrigin(positions.latest.value)
                if (fix == null) {
                    setProblem(TripProblem(ProblemKind.NO_POSITION, NO_POSITION_TEXT, true), hold = true)
                    return
                }
                newOrigin = Origin.FromPlace(last)
                newEnd = Place(STARTING_POINT, GeoPoint(fix.lat, fix.lon), PlaceSource.MAP_PIN, subtitle = WHERE_YOU_SWAPPED)
            }
            is Origin.FromPlace -> {
                newOrigin = if (last == swappedPosition) Origin.CurrentPosition else Origin.FromPlace(last)
                newEnd = o.place
            }
        }
        swappedPosition = newEnd.takeIf { st.origin == Origin.CurrentPosition }
        st = st.copy(origin = newOrigin, stops = between + TripStop(newEnd))
        replanBeforeGuidance()
    }

    private fun planTo(intent: NavIntent.PlanTo) {
        when (st.phase) {
            Phase.GUIDING, Phase.REROUTING -> return // the screens send End first (rule S7)
            Phase.ARRIVED -> finishGuidance()
            Phase.RESUME_OFFERED -> {
                startJob?.cancel() // a Resume still waiting gives its hold back
                clearTrip()
            }
            else -> Unit
        }
        newTrip(listOf(TripStop(intent.place)))
    }

    /** A trip from the current position (P1) with the route type from settings (P4) and the options from settings. */
    private fun newTrip(stops: List<TripStop>) {
        dropStopWork()
        planJob?.cancel()
        estimateJob?.cancel() // audit F26: an estimate waiting or under way never runs ahead of the trip's own plan
        val s = settings.settings.value
        val type = s.routeType.takeIf { id -> presets.offered().any { it.id == id } } ?: presets.default.routeType
        // a stored type that is not offered (Eco, or Shortest, which left in batch D) is replaced in settings too
        if (type != s.routeType) writeSettings { it.copy(routeType = type) }
        planned = emptyList()
        st = st.copy(phase = Phase.PLANNING, revision = st.revision + 1, origin = Origin.CurrentPosition, stops = stops,
            routeType = type, options = RouteOptions(s.avoidHighways, s.avoidTolls), choices = emptyList(),
            selectedChoiceId = null, guidance = null, problem = null, replanning = false, resumeSimulated = false)
        schedulePlan()
    }

    private fun addStop(intent: NavIntent.AddStop) {
        if (st.phase == Phase.IDLE) {
            newTrip(listOf(TripStop(intent.place)))
            return
        }
        changeStops { stops ->
            val reached = stops.count { it.reached }
            // C1: a null index goes before the destination (item 51: StopLeg, where the detours and the preview put it too)
            val at = (intent.index ?: StopLeg.insertIndex(stops)).coerceIn(reached, stops.size)
            stops.toMutableList().apply { add(at, TripStop(intent.place)) }
        }
    }

    /**
     * A change of the stops (C1): refused for reached stops and above planning.max_stops stops not
     * reached (TOO_MANY_STOPS; audit F38: a reached stop is no longer planned, so it does not count);
     * before guidance a new plan of the route sheet (C2, P2), during guidance a re-plan from the car
     * with the trip's type (C3).
     */
    private fun changeStops(change: (List<TripStop>) -> List<TripStop>?) {
        val phase = st.phase
        if (phase != Phase.PLANNING && phase != Phase.CHOOSING && phase != Phase.GUIDING && phase != Phase.REROUTING) return
        val next = change(st.stops) ?: return
        if (next.count { !it.reached } > rules.maxStops) {
            setProblem(TripProblem(ProblemKind.TOO_MANY_STOPS, "A trip can have up to ${rules.maxStops} stops.", false), hold = true)
            return
        }
        if (next.none { !it.reached }) {
            // no destination left
            if (phase == Phase.PLANNING || phase == Phase.CHOOSING) end()
            return
        }
        if (phase == Phase.PLANNING || phase == Phase.CHOOSING) {
            st = st.copy(stops = next)
            replanBeforeGuidance()
        } else {
            changeDuringGuidance(next, st.routeType, st.options, ReplaceReason.STOPS_CHANGED)
        }
    }

    private fun setRouteType(typeId: String) {
        if (presets.offered().none { it.id == typeId }) return
        when (st.phase) {
            Phase.IDLE, Phase.RESUME_OFFERED -> writeSettings { it.copy(routeType = typeId) }
            Phase.PLANNING, Phase.CHOOSING -> {
                // item 51: the selected route (the line the detours are measured on) and the trip's type change
                dropStopWork()
                // the cards of the last plan (P2): select the one holding it (P4, C7)
                writeSettings { it.copy(routeType = typeId) }
                val holding = st.choices.firstOrNull { typeId in it.typeIds }
                st = when {
                    holding != null -> st.copy(routeType = typeId, selectedChoiceId = holding.id)
                    // the plan's cards are still to come and settle the type (publishChoices, C7)
                    st.phase == Phase.PLANNING -> st.copy(routeType = typeId)
                    // no card holds it: the trip's type stays the selected card's (P4, C7)
                    else -> st
                }
            }
            Phase.GUIDING, Phase.REROUTING -> if (typeId != st.routeType) {
                // the change first: it keeps the settings as they were, for its undo (C3)
                changeDuringGuidance(st.stops, typeId, st.options, ReplaceReason.OPTIONS_CHANGED)
                writeSettings { it.copy(routeType = typeId) }
            }
            Phase.ARRIVED -> Unit
        }
    }

    private fun setOptions(options: RouteOptions) {
        when (st.phase) {
            Phase.IDLE, Phase.RESUME_OFFERED -> writeSettings { it.copy(avoidHighways = options.avoidHighways, avoidTolls = options.avoidTolls) }
            Phase.PLANNING, Phase.CHOOSING -> if (options != st.options) {
                writeSettings { it.copy(avoidHighways = options.avoidHighways, avoidTolls = options.avoidTolls) }
                st = st.copy(options = options)
                replanBeforeGuidance()
            }
            Phase.GUIDING, Phase.REROUTING -> if (options != st.options) {
                // the change first: it keeps the settings as they were, for its undo (C3)
                changeDuringGuidance(st.stops, st.routeType, options, ReplaceReason.OPTIONS_CHANGED)
                writeSettings { it.copy(avoidHighways = options.avoidHighways, avoidTolls = options.avoidTolls) }
            }
            Phase.ARRIVED -> Unit
        }
    }

    /** C7: the card's type follows the choice (kept when it is one of the card's types), written to settings. */
    private fun choose(id: Long) {
        if (st.phase != Phase.CHOOSING && st.phase != Phase.PLANNING) return
        val c = st.choices.firstOrNull { it.id == id } ?: return
        // item 51: the chosen route is the line the detours and the preview's "now" are read from
        dropStopWork()
        val type = if (st.routeType in c.typeIds) st.routeType else c.typeIds.first()
        if (type != settings.settings.value.routeType) writeSettings { it.copy(routeType = type) }
        st = st.copy(selectedChoiceId = id, routeType = type)
        askLights()
    }

    private fun retry() {
        when (st.phase) {
            Phase.PLANNING, Phase.CHOOSING -> replanBeforeGuidance()
            Phase.REROUTING -> {
                attempts = 0
                rerouteAt = null
                requestReroute(user = true)
            }
            Phase.RESUME_OFFERED -> if (!st.replanning) resume(Phase.RESUME_OFFERED, resumeSimulation()) // audit F12
            else -> Unit
        }
    }

    /** Play test P27: Resume of a simulated drive plays "Simulate drive" again (D4); a real trip is guided as one. */
    private fun resumeSimulation(): Simulation? = if (st.resumeSimulated) Simulation() else null

    private fun end() {
        when (st.phase) {
            Phase.PLANNING, Phase.CHOOSING -> {
                // audit F31: the X or Back closes the route at once; the very next intent may take it back
                val closed = EndedTrip(st.stops, st.routeType, st.options, null, clock.elapsedMs(), origin = st.origin)
                val swapped = swappedPosition
                planJob?.cancel()
                toIdle()
                ended = closed
                closedSwap = swapped
            }
            Phase.GUIDING, Phase.REROUTING -> {
                val trip = EndedTrip(st.stops, st.routeType, st.options, simulation, clock.elapsedMs())
                finishGuidance()
                ended = trip
            }
            Phase.ARRIVED -> finishGuidance()
            else -> Unit
        }
    }

    /**
     * R4: UndoEnd within [END_UNDO_MS] of End (and before any other intent): the trip's stops not
     * reached, its route type and options re-planned from the current position, then guidance
     * (simulated again when it was). The session stays IDLE while it plans; when that plan fails the
     * trip is offered as after a restart (RESUME_OFFERED with the problem, so Retry and Discard work).
     */
    private fun undoEnd(e: EndedTrip) {
        if (st.phase != Phase.IDLE || clock.elapsedMs() - e.atMs > END_UNDO_MS) return
        estimateJob?.cancel() // as in newTrip
        val origin = e.origin
        if (origin != null) {
            // audit F31: a closed route comes back as it was (its start, stops, type and options), planned again
            swappedPosition = closedSwap
            st = st.copy(phase = Phase.PLANNING, revision = st.revision + 1, origin = origin, stops = e.stops, routeType = e.routeType,
                options = e.options, choices = emptyList(), selectedChoiceId = null, guidance = null, problem = null, replanning = false)
            schedulePlan()
            return
        }
        st = st.copy(stops = e.stops, routeType = e.routeType, options = e.options)
        resume(Phase.IDLE, e.sim)
    }

    private fun toIdle() {
        planJob?.cancel()
        waitJob?.cancel()
        lightsJob?.cancel()
        detourJob?.cancel() // item 51: the fresh state below has no detours or preview
        previewJob?.cancel()
        orderJob?.cancel()
        startJob?.cancel() // End or DiscardResume while Start or Resume waits: its hold is given back now
        planned = emptyList()
        swappedPosition = null
        st = TripState(revision = st.revision + 1, offeredTypes = st.offeredTypes, routeType = st.routeType, options = st.options)
    }

    /** End of a trip that was guided (End, Done, or the car leaving the destination, A3): IDLE, hold released, trip.json deleted (R1). */
    private fun finishGuidance() {
        stopDriving()
        clearTrip()
        toIdle()
        emit(TripEvent.GuidanceEnded)
    }

    // ================================================================================== add a stop on the map (C8)

    private fun tripPhase() = st.phase == Phase.PLANNING || st.phase == Phase.CHOOSING || st.phase == Phase.GUIDING || st.phase == Phase.REROUTING

    private fun guiding() = st.phase == Phase.GUIDING || st.phase == Phase.REROUTING

    /** Item 51 (C8): the detours and the stop preview no longer fit the trip: their jobs stop, their answers go. */
    private fun dropStopWork() {
        detourJob?.cancel()
        detourJob = null
        previewJob?.cancel()
        previewJob = null
        if (st.detours != null || st.stopPreview != null) st = st.copy(detours = null, stopPreview = null)
    }

    /** The car as a re-route's origin (O4: heading and radius), or the shown point on the guided route without a fix (as C3). */
    private fun carOrigin(): Stop? {
        val g = guided ?: return null
        return (lastDeciding ?: lastUsable)?.let(::carStop) ?: Stop(g.geo.pointAt(carAlong()), radiusM = rules.rerouteOriginRadiusM)
    }

    /** C8's J, where AddStop without an index joins the trip: the stop before the destination, else the car while guiding, else the trip's start. */
    private fun joinPoint(): Stop? {
        val unreached = st.stops.filter { !it.reached }
        if (unreached.size >= 2) return Stop(planStop(unreached[unreached.size - 2]).point)
        return if (guiding()) carOrigin() else originNow()
    }

    /** C8's R: the route's point 10 km past the farthest place, with its heading (its carriageway); the destination when that is nearer. */
    private fun rejoinPoint(places: List<Place>): Stop? {
        StopLeg.rejoin(StopLeg.lineAhead(st), places.map { it.point }, DETOUR_REJOIN_MARGIN_KM)?.let { (p, bearing) ->
            return stopFrom(LatLon(p.lat, p.lon), bearing)
        }
        val d = st.stops.lastOrNull { !it.reached } ?: return null
        return Stop(planStop(d).point)
    }

    /**
     * Item 51 (rule C8): what each place would add to the trip as a new stop: t(J,P) + t(P,R) - t(J,R), two
     * matrices per [DETOUR_CHUNK] places on the routing thread, published after each chunk. A newer request
     * replaces this one; an empty one with its id drops it; [dropStopWork] (and, as a belt, the fits() check
     * before each publish) drop it with a change of the trip. Nothing else changes (no revision, no replanning, no event, no trip.json).
     */
    private fun detours(intent: NavIntent.Detours) {
        val id = intent.requestId
        val places = intent.places
        if (places.isEmpty()) {
            // the app's "drop it": only for its own request (an older list's late one never drops a newer list)
            if (id == detourId) {
                detourJob?.cancel()
                detourJob = null
                if (st.detours != null) st = st.copy(detours = null)
            }
            return
        }
        detourJob?.cancel()
        detourJob = null
        detourId = id
        if (!tripPhase()) {
            if (st.detours != null) st = st.copy(detours = null)
            return
        }
        val n = places.size
        val inst = installed.value
        val set = inst.routing
        val j = joinPoint()
        val r = rejoinPoint(places)
        if (set == null || j == null || r == null) {
            // no routing or no position: nothing can be worked out (the rows list nearest first)
            st = st.copy(detours = StopDetours(id, List(n) { null }, null, done = true))
            return
        }
        st = st.copy(detours = StopDetours(id, List(n) { null }, null, done = false))
        val places0 = st.stops.map { it.place }
        val guiding0 = guiding()
        val type0 = st.routeType
        val options0 = st.options
        val origin0 = st.origin
        // a belt to dropStopWork: an answer is never published in ARRIVED or IDLE, or for another trip
        fun fits() = st.detours?.requestId == id && tripPhase() && guiding() == guiding0 && st.stops.map { it.place } == places0 &&
            st.routeType == type0 && st.options == options0 && st.origin == origin0
        val preset = presets.compose(st.routeType, optionIds(st.options))
        // a matrix is an estimate: each place's own point (no door, no ties); the preview and AddStop use the planner
        val targets = places.map { Stop(LatLon(RouteSimulator.round6(it.point.lat), RouteSimulator.round6(it.point.lon))) }
        // audit F37: detours that fail unexpectedly are done with what they had (the others not worked out: null)
        detourJob = launchGuarded(onFail = { self ->
            if (detourJob === self) detourJob = null
            val d = st.detours
            if (d != null && d.requestId == id && !d.done) st = st.copy(detours = d.copy(done = true))
        }) {
            val added = MutableList<Double?>(n) { null }
            var legS: Double? = null
            val chunks = (0 until n).chunked(DETOUR_CHUNK)
            for ((k, chunk) in chunks.withIndex()) {
                val ts = chunk.map { targets[it] }
                // two jobs on the routing thread, so a re-route or a plan queued meanwhile runs between them (risk R1)
                val toPlaces = withContext(routingDispatcher) { runCatching { service.times(inst.generation, set, listOf(j), ts + r, preset) }.getOrNull() }
                val back = withContext(routingDispatcher) { runCatching { service.times(inst.generation, set, ts, listOf(r), preset) }.getOrNull() }
                batch {
                    if (!fits()) {
                        // its own placeholder goes with it (never left not done with no job behind it)
                        if (st.detours?.requestId == id) st = st.copy(detours = null)
                        return@launchGuarded
                    }
                    val row = toPlaces?.firstOrNull()
                    // that leg's time now, from the same matrix (so a place on the route reads about 0)
                    val leg = row?.getOrNull(ts.size)
                    if (leg != null) legS = leg
                    for ((c, i) in chunk.withIndex()) {
                        val tj = row?.getOrNull(c)
                        val tr = back?.getOrNull(c)?.firstOrNull()
                        added[i] = if (tj != null && tr != null && leg != null) max(0.0, tj + tr - leg) else null
                    }
                    st = st.copy(detours = StopDetours(id, added.toList(), legS, done = k == chunks.lastIndex))
                }
            }
        }
    }

    /**
     * Item 51 (rule C8): the route the trip would have with [place] added where AddStop without an index puts
     * it: while guiding planned once with the trip's type, from the car to the trip's decided ends; before
     * guidance the card of the trip's type ([cardOf]) of the route sheet's plan with the stop (P2), so that the
     * time it adds is measured against the like card. Null ends the look. The trip itself does not change.
     */
    private fun previewStop(place: Place?) {
        previewJob?.cancel()
        previewJob = null
        if (place == null || !tripPhase()) {
            if (st.stopPreview != null) st = st.copy(stopPreview = null)
            return
        }
        val next = st.stops.toMutableList().apply { add(StopLeg.insertIndex(this), TripStop(place)) }
        if (next.count { !it.reached } > rules.maxStops) {
            // only this problem means AddStop would be refused (C1)
            st = st.copy(stopPreview = StopPreview(place, null, null, busy = false,
                problem = TripProblem(ProblemKind.TOO_MANY_STOPS, "A trip can have up to ${rules.maxStops} stops.", false)))
            return
        }
        val inst = installed.value
        val set = inst.routing
        if (set == null) {
            st = st.copy(stopPreview = StopPreview(place, null, null, busy = false, problem = noRoutingProblem()))
            return
        }
        st = st.copy(stopPreview = StopPreview(place, null, null, busy = true))
        val places0 = st.stops.map { it.place }
        val guiding0 = guiding()
        fun fits() = st.stopPreview?.place == place && st.stops.map { it.place } == places0 && tripPhase() && guiding() == guiding0
        // a look that no longer fits goes (never left busy with no job behind it)
        fun dropOwn() {
            if (st.stopPreview?.place == place) st = st.copy(stopPreview = null)
        }
        // audit F37: a look that fails unexpectedly is not left busy: it says the route could not be planned
        previewJob = launchGuarded(onFail = { self ->
            if (previewJob === self) previewJob = null
            val p = st.stopPreview
            if (p != null && p.place == place && p.busy) st = st.copy(stopPreview = StopPreview(place, null, null, busy = false, problem = engineProblem()))
        }) {
            // before guidance the stops are built as runPlanning builds them: a point of interest by its door
            if (!guiding0) learnDoors(next.map { it.place })
            val stops = batch {
                if (!fits()) {
                    dropOwn()
                    return@launchGuarded
                }
                val origin = if (guiding0) carOrigin() else originNow()
                if (origin == null) {
                    st = st.copy(stopPreview = StopPreview(place, null, null, busy = false, problem = TripProblem(ProblemKind.NO_POSITION, NO_POSITION_TEXT, true)))
                    return@launchGuarded
                }
                val unreached = next.filter { !it.reached }
                // while guiding as C3 will send them: the decided ends of the trip's stops, the new place as the planner decides it
                listOf(origin) + if (guiding0) unreached.map { if (it.place == place) placeStop(it) else planStop(it) } else unreached.map(::placeStop)
            }
            val type = st.routeType
            val opts = optionIds(st.options)
            val r = withContext(routingDispatcher) {
                if (guiding0) service.plan(inst.generation, set, stops, presets.compose(type, opts))
                else when (val sheet = service.planSheet(inst.generation, set, stops, opts)) {
                    is SheetResult.Ok -> cardOf(sheet, type)
                    is SheetResult.Failed -> sheet.result
                }
            }
            batch {
                if (!fits()) {
                    dropOwn()
                    return@launchGuarded
                }
                st = st.copy(stopPreview = when (r) {
                    is PlanResult.Ok -> {
                        val now = if (guiding()) guidanceNow()?.remainingS else planned.firstOrNull { it.choice.id == st.selectedChoiceId }?.route?.timeS
                        val card = Views.choice(++choiceSeq, listOf(st.routeType), r.route, r.warnings, bannerRules)
                        StopPreview(place, card, now?.let { max(0.0, r.route.timeS - it) }, busy = false)
                    }
                    is PlanResult.Failed -> StopPreview(place, null, null, busy = false,
                        problem = problemOf(r.problem, labels(stops, if (guiding0) null else startName(), next.filter { !it.reached }.map { it.place }), RetryWhen.ENGINE_ONLY))
                })
            }
        }
    }

    // ================================================================================== planning (P, C2, C5)

    private fun optionIds(o: RouteOptions): Set<String> = buildSet {
        if (o.avoidHighways) add("avoid_highways")
        if (o.avoidTolls) add("avoid_tolls")
    }.filterTo(HashSet()) { id -> presets.options.any { it.id == id } }

    private fun replanBeforeGuidance() {
        dropStopWork()
        st = st.copy(phase = Phase.PLANNING, revision = st.revision + 1, problem = null)
        schedulePlan()
    }

    /** C2: plans after planning.coalesce_ms without a further change; a newer revision cancels this one. */
    private fun schedulePlan() {
        planJob?.cancel()
        lightsJob?.cancel()
        // a plan that waited for a fix ends its wait here, in this change (gps back to OFF)
        if (waitJob != null) {
            waitJob?.cancel()
            waitJob = null
            endOriginWait()
        }
        val rev = st.revision
        // audit F37: a plan that fails unexpectedly ends CHOOSING with a problem Retry clears, never PLANNING for ever
        planJob = launchGuarded(onFail = { self ->
            if (planJob === self) planJob = null
            if (rev == st.revision && (st.phase == Phase.PLANNING || st.phase == Phase.CHOOSING)) {
                st = st.copy(phase = Phase.CHOOSING, replanning = false, gps = GpsState.OFF, problem = engineProblem())
            }
        }) {
            delay(rules.planCoalesceMs)
            if (rev == st.revision) runPlanning(rev)
        }
    }

    /** The origin of a plan now (P1): the chosen place, or an acceptable fix; null = wait for a fix ([waitForOriginFix]). */
    private fun originNow(): Stop? = when (val o = st.origin) {
        is Origin.FromPlace -> stopFrom(LatLon(o.place.point.lat, o.place.point.lon), o.headingDeg)
        Origin.CurrentPosition -> acceptableOrigin(positions.latest.value)?.let(::stopFromFix)
    }

    /**
     * P1: collects positions and waits up to planning.wait_for_fix_s for an acceptable origin fix
     * (gps WAITING meanwhile); null when none came. The caller ends the wait with [originAfterWait]
     * in its own batch; a newer revision ends it in [schedulePlan].
     */
    private suspend fun waitForOriginFix(): Fix? {
        waitJob?.cancel()
        val collecting = launchGuarded { positions.fixes().collect { } }
        waitJob = collecting
        batch { if (st.phase == Phase.PLANNING || st.phase == Phase.RESUME_OFFERED) st = st.copy(gps = GpsState.WAITING) }
        try {
            return withTimeoutOrNull((rules.waitForFixS * 1000).roundToLong()) {
                positions.latest.first { acceptableOrigin(it) != null }
            }
        } finally {
            collecting.cancel()
            if (waitJob === collecting) waitJob = null
        }
    }

    /** The wait for an origin fix is over: gps back to OFF before guidance. */
    private fun endOriginWait() {
        if (st.phase == Phase.PLANNING || st.phase == Phase.CHOOSING || st.phase == Phase.RESUME_OFFERED) st = st.copy(gps = GpsState.OFF)
    }

    /** After [waitForOriginFix], inside the caller's batch: the fix as the origin, or NO_POSITION (P1); null also for an older revision. */
    private fun originAfterWait(rev: Long, fix: Fix?): Stop? {
        // an older revision's wait leaves gps alone: what made the revision newer has set it (schedulePlan, toIdle, Start)
        if (rev != st.revision) return null
        endOriginWait()
        if (fix == null) {
            // R4: an undone End (IDLE) without a position is offered as after a restart
            st = st.copy(phase = if (st.phase == Phase.RESUME_OFFERED || st.phase == Phase.IDLE) Phase.RESUME_OFFERED else Phase.CHOOSING,
                problem = TripProblem(ProblemKind.NO_POSITION, NO_POSITION_TEXT, true), replanning = false)
            return null
        }
        return stopFromFix(fix)
    }

    private fun acceptableOrigin(f: Fix?): Fix? {
        f ?: return null
        val age = clock.elapsedMs() - f.elapsedMs
        val acc = f.accuracyM ?: return null
        return f.takeIf { age <= rules.originMaxAgeS * 1000 && acc <= rules.originMaxAccuracyM }
    }

    /** P1: the current position as the origin, with its course when moving at least heading_min_speed_mps. */
    private fun stopFromFix(f: Fix): Stop {
        val moving = (f.speedMps ?: 0f) >= rules.rerouteHeadingMinSpeedMps
        return stopFrom(LatLon(f.lat, f.lon), if (moving) f.bearingDeg?.toDouble() else null)
    }

    /**
     * A planning origin (P1, Origin.FromPlace). One with a heading also gets reroute.origin_radius_m,
     * as the recorded exit 24 request has it: the heading picks the carriageway, the radius lets loki
     * find it (report 09). Coordinates are rounded to 6 decimals (0.11 m), as a phone's fix.
     */
    private fun stopFrom(p: LatLon, headingDeg: Double?): Stop {
        val h = headingDeg?.let(::heading360)
        return Stop(LatLon(RouteSimulator.round6(p.lat), RouteSimulator.round6(p.lon)), headingDeg = h, radiusM = h?.let { rules.rerouteOriginRadiusM })
    }

    /**
     * O4 (and C3, C4 "from the car"): the car as the origin of a route asked during a trip, always
     * with radiusM = reroute.origin_radius_m, and headingDeg = its course when its speed (the fix's,
     * else M1's) is at least reroute.heading_min_speed_mps.
     */
    private fun carStop(f: Fix): Stop {
        val v = f.speedMps?.toDouble() ?: speedMps ?: 0.0
        val h = if (v >= rules.rerouteHeadingMinSpeedMps) f.bearingDeg?.toDouble()?.let(::heading360) else null
        return Stop(LatLon(RouteSimulator.round6(f.lat), RouteSimulator.round6(f.lon)), headingDeg = h, radiusM = rules.rerouteOriginRadiusM)
    }

    private fun heading360(deg: Double): Int = ((deg.roundToInt() % 360) + 360) % 360

    /**
     * Batch E2 (docs/next-round.md item 19): where each place's stop ends, as the trip's plan decided it
     * ([PlanResult.Ok.ends]: its lot, its address street, the nearest street, a map point as it is). Every
     * route type of the plan, every re-route and every change during the trip send these same stops, so the
     * route always ends at the same point; a new plan (P2) decides again. In memory only: a trip resumed
     * after the process died decides again from where the car is.
     */
    private var decidedEnds: Map<Place, Stop> = emptyMap()

    /** A trip's place as the plan decided it ([decidedEnds]), else as [placeStop] (the planner decides it). */
    private fun planStop(s: TripStop) = decidedEnds[s.place] ?: placeStop(s)

    /** Keeps the ends [r] decided for [places] (the stops after the origin, in order). */
    private fun keepEnds(places: List<Place>, r: PlanResult) {
        if (r is PlanResult.Ok && r.ends.size == places.size + 1) decidedEnds = decidedEnds + places.zip(r.ends.drop(1))
    }

    /**
     * Where customers go into the trip's points of interest (docs/next-round.md item 28; [doorOf]): the
     * door found for a place, the installed data it was read from and when ([Clock.elapsedMs]), a null
     * door when it has none. A door found is kept for the installed generation, "no door" for
     * [NO_DOOR_KEEP_MS] ([learnDoors]); a trip rarely has more than a few places.
     */
    private class DoorRead(val generation: Long, val door: GeoPoint?, val atMs: Long)
    private val doors = HashMap<Place, DoorRead>()

    /** True when [place]'s door is to be read (again) for [generation] at [nowMs] ([doors]). */
    private fun doorUnread(place: Place, generation: Long, nowMs: Long): Boolean {
        val d = doors[place] ?: return true
        return d.generation != generation || (d.door == null && nowMs - d.atMs >= NO_DOOR_KEEP_MS)
    }

    /**
     * Reads the doors of the trip's points of interest not asked yet ([doors]), on the routing thread
     * (a search-pack read of a few milliseconds each). Call before the stops of a plan are built
     * ([placeStop]); a failed read counts as no door for this plan. Audit F56: a failed read is not
     * kept (a pack busy or broken for a moment is not "no door" for the whole generation): the next
     * plan asks again. A read that found no door is kept as one for [NO_DOOR_KEEP_MS] only: the door
     * hub answers so, without failing, while it refuses a pack after a failed open (audit F54), and
     * tries the pack again after that while.
     */
    private suspend fun learnDoors(places: List<Place> = st.stops.map { it.place }) {
        val inst = installed.value
        val askedAtMs = clock.elapsedMs()
        val todo = places.distinct().filter { StopTies.isPointOfInterest(it) && doorUnread(it, inst.generation, askedAtMs) }
        if (todo.isEmpty()) return
        val found = withContext(routingDispatcher) {
            todo.map { p ->
                try {
                    Result.success(doorOf(p, inst))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        if (doors.size > 64) doors.clear()
        for ((p, d) in todo.zip(found)) {
            // a failed read leaves no door behind (not an older generation's either): asked again next time
            if (d.isSuccess) doors[p] = DoorRead(inst.generation, d.getOrNull(), askedAtMs) else doors.remove(p)
        }
    }

    /** A trip's place as a stop: tied to its address street when it names one, not tied when it is a map point, in its lot when it is a point of interest ([StopTies]), by its door when one was found ([learnDoors]). */
    private fun placeStop(s: TripStop) =
        Stop(LatLon(s.place.point.lat, s.place.point.lon), street = StopTies.street(s.place), tied = !StopTies.isMapPoint(s.place),
            pointOfInterest = StopTies.isPointOfInterest(s.place),
            door = doors[s.place]?.door?.takeIf { StopTies.isPointOfInterest(s.place) }?.let { LatLon(it.lat, it.lon) })

    /** Audit F89 part 4: no Retry; a state added plans again by itself (C5). */
    private fun noRoutingProblem() = TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, NO_ROUTING_TEXT, false)

    /** P2-P4: one plan for the route sheet with the current options ([EngineRouteService.planSheet]); the state once, when every card is known. */
    private suspend fun runPlanning(rev: Long) {
        val now = originNow()
        val fix = if (now == null) waitForOriginFix() else null
        learnDoors()
        val inst = installed.value
        val set = inst.routing
        val (unreached, stops) = batch {
            val origin = now ?: originAfterWait(rev, fix) ?: return
            if (rev != st.revision) return
            if (set == null) {
                st = st.copy(phase = Phase.CHOOSING, problem = noRoutingProblem(), replanning = false)
                return
            }
            val unreached = st.stops.indices.filter { !st.stops[it].reached }
            st = st.copy(replanning = true)
            decidedEnds = emptyMap()
            unreached to (listOf(origin) + unreached.map { placeStop(st.stops[it]) })
        }
        val opts = optionIds(st.options)
        val r = withContext(routingDispatcher) { service.planSheet(inst.generation, set!!, stops, opts) }
        batch {
            if (rev != st.revision) return
            val answers = when (r) {
                is SheetResult.Ok -> {
                    // batch E2: the plan decided where each stop ends, the same for both cards
                    keepEnds(unreached.map { st.stops[it].place }, r.fastest)
                    presets.offered().map { it.id to cardOf(r, it.id) }
                }
                is SheetResult.Failed -> emptyList()
            }
            publishChoices(answers, unreached)
            val failed = (r as? SheetResult.Failed)?.result
            st = st.copy(phase = Phase.CHOOSING, replanning = false, problem = when {
                planned.isNotEmpty() -> null
                // audit F89 part 4: Retry only where asking again can give another answer (a state added re-plans by itself, C5)
                failed is PlanResult.Failed -> problemOf(failed.problem, labels(stops, startName(), unreached.map { st.stops[it].place }), RetryWhen.ENGINE_ONLY)
                // audit F37: no route's card could be made
                else -> engineProblem()
            })
            askLights()
        }
    }

    /** The route on the card of route type [type] in the route sheet's plan [r]; when both types give the same route, one card (Fastest's) holds both (P3). */
    private fun cardOf(r: SheetResult.Ok, type: String): PlanResult.Ok =
        if (type == presets.sheet?.leastTime || sameRoute(r.simpler.route, r.fastest.route)) r.fastest else r.simpler

    /**
     * The cards of a plan's [answers] (route type, its route: [cardOf]): P3 (same route = one choice with every
     * type id) and P4 (the selection holds the trip's type; a type no choice holds gives way to the
     * selected card's first, C7).
     * Audit F37: a route whose card cannot be made (an unexpected failure, recorded in [failures]) counts
     * as a type that found no route; the others publish.
     */
    private fun publishChoices(answers: List<Pair<String, PlanResult.Ok>>, legStops: List<Int>) {
        val groups = ArrayList<Pair<MutableList<String>, PlanResult.Ok>>()
        for ((type, r) in answers) {
            val same = groups.firstOrNull { it.second === r }
            if (same != null) same.first += type else groups += mutableListOf(type) to r
        }
        planned = groups.mapNotNull { (types, r) ->
            try {
                // audit F40, P34: the steps preview names the stops and the lot turns at once (no engine needed)
                Planned(Views.choice(++choiceSeq, types.toList(), r.route, r.warnings, bannerRules,
                    legPlaces = legStops.map { st.stops[it].place }, lotLegs = lotLegsOf(r)), r.route, r, legStops)
            } catch (e: Exception) {
                failures += e.javaClass.name
                null
            }
        }
        val choices = planned.map { it.choice }
        var type = st.routeType
        val selected = choices.firstOrNull { type in it.typeIds } ?: choices.firstOrNull()
        if (selected != null && type !in selected.typeIds) {
            type = selected.typeIds.first()
            if (type != settings.settings.value.routeType) writeSettings { it.copy(routeType = type) }
        }
        st = st.copy(choices = choices, selectedChoiceId = selected?.id, routeType = type)
    }

    private fun sameRoute(a: Route, b: Route) = abs(a.lengthM - b.lengthM) < 1.0 && abs(a.timeS - b.timeS) < 0.5 && a.shape.size == b.shape.size

    /**
     * Audit F40: the steps preview says what the banner will ("At the light, turn left"): the traffic lights
     * of the selected route only (one engine walk per plan, not per card), once the plan is final (CHOOSING)
     * or a card is chosen. The card keeps its id; Start reuses the lights ([EngineRouteService.forGuidance]).
     */
    private fun askLights() {
        lightsJob?.cancel()
        if (st.phase != Phase.CHOOSING) return
        val p = planned.firstOrNull { it.choice.id == st.selectedChoiceId }?.takeIf { it.lights == null } ?: return
        val inst = installed.value
        val set = inst.routing ?: return
        val rev = st.revision
        // audit F37: lights that fail unexpectedly leave the steps as they are (Start walks the route again)
        lightsJob = launchGuarded(onFail = { self -> if (lightsJob === self) lightsJob = null }) {
            val lights = withContext(routingDispatcher) { service.lights(inst.generation, set, p.route) }
            batch {
                if (rev != st.revision || st.phase != Phase.CHOOSING) return@launchGuarded
                planned = planned.map { q -> if (q.plan === p.plan) q.withLights(lights, q.legStops.map { st.stops[it].place }, bannerRules) else q }
                st = st.copy(choices = planned.map { it.choice })
            }
        }
    }

    /**
     * Audit F89: the planner's answer in the driver's words, with the names of the request's [stops] ([labels]) and
     * the states installed now (a stop in a roadless tile of one is not "outside"); Retry as [retry] says.
     */
    private fun problemOf(p: RoutingProblem, stops: List<StopLabel>, retry: RetryWhen): TripProblem {
        val inst = installed.value
        return Problems.of(p, stops, inst.packs, inst.routing?.level2Tiles.orEmpty(), retry)
    }

    /**
     * Audit F89: a request's [stops] (the start first) with the names a problem's sentence gives them:
     * [startName] for the start (null: the phone's or the car's own position), then [places]' names.
     */
    private fun labels(stops: List<Stop>, startName: String?, places: List<Place>): List<StopLabel> =
        stops.zip(listOf(startName) + places.map { it.name }) { s, name -> StopLabel(GeoPoint(s.point.lat, s.point.lon), name) }

    /** The chosen start's name before guidance; null for the current position. */
    private fun startName(): String? = (st.origin as? Origin.FromPlace)?.place?.name

    /** C5 and 2.2 rule 3: a new generation re-plans before guidance; in IDLE the engine is closed. */
    private fun onInstalled(set: InstalledSet) {
        val prev = lastGeneration
        lastGeneration = set.generation
        if (prev == null || prev == set.generation) return
        when (st.phase) {
            Phase.IDLE, Phase.RESUME_OFFERED -> launchGuarded { withContext(routingDispatcher) { service.close() } }
            Phase.PLANNING, Phase.CHOOSING -> {
                planned = emptyList()
                st = st.copy(choices = emptyList(), selectedChoiceId = null)
                replanBeforeGuidance()
                st = st.copy(problem = TripProblem(ProblemKind.PACKS_CHANGED, PACKS_CHANGED_TEXT, false))
            }
            else -> Unit // changes are held during a trip (2.2 rule 4)
        }
        if (set.routing == null) launchGuarded { withContext(routingDispatcher) { service.close() } }
    }

    // ================================================================================== stop order (C6)

    private fun optimizeStopOrder() {
        val phase = st.phase
        if (phase != Phase.PLANNING && phase != Phase.CHOOSING && phase != Phase.GUIDING && phase != Phase.REROUTING) return
        val unreached = st.stops.indices.filter { !st.stops[it].reached }
        if (unreached.size < 3) return
        val inst = installed.value
        val set = inst.routing ?: return
        val rev = st.revision
        orderJob?.cancel()
        val guiding = phase == Phase.GUIDING || phase == Phase.REROUTING
        val carPoint = if (guiding) (lastDeciding ?: lastUsable)?.let { LatLon(it.lat, it.lon) } ?: return else null
        // audit F37: a best order that fails unexpectedly is refused as one that finds no order
        orderJob = launchGuarded(onFail = { self ->
            if (orderJob === self) orderJob = null
            if (rev == st.revision) {
                st = st.copy(replanning = if (guiding()) replanningNow() else false)
                setProblem(TripProblem(ProblemKind.NO_ROUTE, NO_ORDER_TEXT, false), hold = true)
            } else if (guiding()) {
                st = st.copy(replanning = replanningNow())
                publish()
            }
        }) {
            val now = if (guiding) null else originNow()
            val fix = if (!guiding && now == null) waitForOriginFix() else null
            val (preset, points) = batch {
                val originPoint: LatLon = carPoint ?: (now ?: originAfterWait(rev, fix))?.point ?: return@launchGuarded
                if (rev != st.revision) return@launchGuarded
                st = st.copy(replanning = true)
                presets.compose(st.routeType, optionIds(st.options)) to (listOf(originPoint) + unreached.map { placeStop(st.stops[it]).point })
            }
            val order = withContext(routingDispatcher) {
                try {
                    service.bestOrder(inst.generation, set, points, preset)
                } catch (e: Exception) {
                    null
                }
            }
            batch {
                orderJob = null
                if (rev != st.revision) {
                    // the trip changed meanwhile (its own work sets replanning); a trip being guided may have nothing else running
                    if (st.phase == Phase.GUIDING || st.phase == Phase.REROUTING) {
                        st = st.copy(replanning = changeJob != null || rerouteJob != null)
                        publish()
                    }
                    return@launchGuarded
                }
                st = st.copy(replanning = false)
                if (order == null) {
                    setProblem(TripProblem(ProblemKind.NO_ROUTE, NO_ORDER_TEXT, false), hold = true)
                    return@launchGuarded
                }
                // order[0] is the origin; the others are 1-based indexes into [unreached]
                val reordered = order.order.drop(1).map { st.stops[unreached[it - 1]] }
                val next = st.stops.filter { it.reached } + reordered
                if (next == st.stops) {
                    // audit F36: nothing to change; said, not silent
                    setProblem(TripProblem(ProblemKind.NO_ROUTE, ALREADY_BEST_TEXT, false), hold = true)
                    return@launchGuarded
                }
                changeStops { next }
                // play test P49: Best order says what it did (the stops editor's "Stops reordered."); changeStops
                // wrote the new order unless it refused it
                if (st.stops == next) emit(TripEvent.StopsReordered)
            }
        }
    }

    // ================================================================================== start (P5, R3)

    private fun start(sim: Simulation?) {
        if (st.phase != Phase.CHOOSING || st.replanning) return
        val p = planned.firstOrNull { it.choice.id == st.selectedChoiceId } ?: return
        // a simulated drive with a script name the session does not know (a test extra's typo) is refused here,
        // not half way into guidance
        if (sim?.scriptName != null && sim.scriptName !in SimScripts.NAMES) {
            st = st.copy(problem = TripProblem(ProblemKind.ENGINE, NO_SCRIPT_TEXT, false))
            return
        }
        val h = holdPackChanges(HOLD_REASON)
        if (h == null) {
            st = st.copy(problem = TripProblem(ProblemKind.PACKS_BUSY, PACKS_BUSY_TEXT, true))
            return
        }
        val inst = installed.value
        val set = inst.routing
        if (set == null) {
            h.close()
            st = st.copy(problem = noRoutingProblem())
            return
        }
        val rev = st.revision
        st = st.copy(replanning = true)
        // audit F40: a walk of this card's lights already on the routing thread cannot be stopped there; Start waits
        // for it and uses its answer instead of walking the route a second time (one walk queued or running)
        val walk = lightsJob
        startJob?.cancel()
        // audit F37: a Start that fails unexpectedly stays CHOOSING with a problem Retry clears (its finally gives the hold back)
        startJob = launchGuarded(onFail = { self ->
            if (startJob === self) startJob = null
            if (rev == st.revision && st.phase == Phase.CHOOSING) st = st.copy(replanning = false, problem = engineProblem())
        }) {
            // the hold until guidance holds it ([hold]); given back on every other way out: an older
            // revision, close(), a cancellation while the engine works, a failure (2.2 rule 4, P5)
            var held: AutoCloseable? = h
            try {
                walk?.join()
                val known = planned.firstOrNull { it.plan === p.plan }?.lights ?: p.lights
                val osrm = withContext(routingDispatcher) {
                    try {
                        service.forGuidance(inst.generation, set, p.plan, known = known)
                    } catch (e: Exception) {
                        null
                    }
                }
                batch {
                    if (closed || rev != st.revision || st.phase != Phase.CHOOSING) return@launchGuarded
                    val g = osrm?.let { prepare(p.route, it, p.plan, p.legStops.map { i -> st.stops[i].place }) }
                    if (g == null) {
                        st = st.copy(replanning = false, problem = TripProblem(ProblemKind.ENGINE, ENGINE_TEXT, true))
                        return@launchGuarded
                    }
                    hold = h
                    held = null
                    beginGuidance(g, sim, resumed = false)
                }
            } finally {
                held?.close()
            }
        }
    }

    /**
     * R3 (from RESUME_OFFERED) and R4 (from IDLE, after End): re-plan the trip's type and options from
     * the current position to the stops not reached, then guide; [sim] drives it when not null.
     */
    private fun resume(from: Phase, sim: Simulation?) {
        val rev = st.revision + 1
        // play test P27: every way back to RESUME_OFFERED copies this, so a failed resume is offered as simulated again
        st = st.copy(revision = rev, problem = null, origin = Origin.CurrentPosition, replanning = true, resumeSimulated = sim != null)
        startJob?.cancel()
        // audit F37 (and F12): a Resume that fails unexpectedly is offered again with a problem, so Continue works again
        startJob = launchGuarded(onFail = { self ->
            if (startJob === self) startJob = null
            if (rev == st.revision && st.phase == from) {
                st = st.copy(phase = Phase.RESUME_OFFERED, replanning = false, gps = GpsState.OFF, problem = engineProblem())
            }
        }) {
            val now = originNow()
            val fix = if (now == null) waitForOriginFix() else null
            learnDoors()
            var held: AutoCloseable? = null
            try {
                val inst = installed.value
                val set = inst.routing
                val (stops, unreached, preset, type) = batch {
                    val origin = now ?: originAfterWait(rev, fix) ?: return@launchGuarded
                    if (closed || rev != st.revision || st.phase != from) return@launchGuarded
                    if (set == null) {
                        st = st.copy(phase = Phase.RESUME_OFFERED, replanning = false, problem = noRoutingProblem())
                        return@launchGuarded
                    }
                    held = holdPackChanges(HOLD_REASON)
                    if (held == null) {
                        st = st.copy(phase = Phase.RESUME_OFFERED, replanning = false, problem = TripProblem(ProblemKind.PACKS_BUSY, PACKS_BUSY_TEXT, true))
                        return@launchGuarded
                    }
                    val unreached = st.stops.indices.filter { !st.stops[it].reached }
                    val type = st.routeType.takeIf { id -> presets.routeTypes.any { it.id == id } } ?: presets.default.routeType
                    ResumePlan(listOf(origin) + unreached.map { placeStop(st.stops[it]) }, unreached, presets.compose(type, optionIds(st.options)), type)
                }
                val (r, osrm) = withContext(routingDispatcher) { service.planForGuidance(inst.generation, set!!, stops, preset) }
                batch {
                    if (closed || rev != st.revision || st.phase != from) return@launchGuarded
                    st = st.copy(routeType = type)
                    keepEnds(unreached.map { st.stops[it].place }, r)
                    val g = if (r is PlanResult.Ok && osrm != null) prepare(r.route, osrm, r, unreached.map { st.stops[it].place }) else null
                    if (g == null) {
                        st = st.copy(phase = Phase.RESUME_OFFERED, replanning = false,
                            problem = (r as? PlanResult.Failed)?.problem?.let { problemOf(it, labels(stops, null, unreached.map { i -> st.stops[i].place }), RetryWhen.ALWAYS) }
                                ?: TripProblem(ProblemKind.ENGINE, ENGINE_TEXT, true))
                        return@launchGuarded
                    }
                    hold = held
                    held = null
                    beginGuidance(g, sim, resumed = from == Phase.RESUME_OFFERED)
                }
            } finally {
                held?.close()
            }
        }
    }

    private data class ResumePlan(val stops: List<Stop>, val unreached: List<Int>, val preset: Preset, val type: String)

    private fun beginGuidance(g: Guided, sim: Simulation?, resumed: Boolean) {
        // item 51: answers worked out from the trip's start no longer fit a trip driven from the car
        dropStopWork()
        planJob?.cancel()
        waitJob?.cancel()
        lightsJob?.cancel()
        orderJob?.cancel()
        simulation = sim
        resetDriving()
        installRoute(g)
        val now = clock.elapsedMs()
        lastSaveMs = now
        st = st.copy(phase = Phase.GUIDING, revision = st.revision + 1, choices = emptyList(), selectedChoiceId = null,
            problem = null, replanning = false, gps = GpsState.WAITING, guidance = guidanceNow(), resumeSimulated = false)
        saveTrip()
        emit(TripEvent.GuidanceStarted(g.choice.id, sim != null))
        if (resumed) emit(TripEvent.RouteReplaced(g.choice.id, ReplaceReason.RESUMED))
        startCheckPending = sim == null
        startCollecting(sim)
    }

    /**
     * A route ready to guide: its line, its banners (B1, B6, built once per route), its follower
     * and the stop each leg ends at. Null when the follower cannot be made from it (a follower that
     * refuses the OSRM answer), or (audit F37) its card or banners cannot: the caller treats that as
     * an engine failure, never a crash.
     */
    private fun prepare(route: Route, answer: GuideAnswer, plan: PlanResult.Ok, legPlaces: List<Place>): Guided? {
        val osrm = answer.osrm
        val geo: RouteGeometry
        val banners: List<BannerView>
        val choice: RouteChoice
        val follower: RouteFollower
        // the legs whose stop ends in its lot (the plan's ends, the origin first)
        val lotLegs = lotLegsOf(plan)
        try {
            geo = RouteGeometry(route)
            // item 22, play test P34: the lot turn, "At the light" and each arrival's stop name
            banners = Views.decorate(Views.banners(route, bannerRules), geo, legPlaces, lotLegs, answer.lights)
            // audit F40: the guided route's steps in the banner's words too (before the follower: nothing to close)
            choice = Views.choice(++choiceSeq, listOf(st.routeType), route, plan.warnings, bannerRules, legPlaces, lotLegs, answer.lights)
            follower = followers.create(FollowerRoute(route, osrm, plan.chosen.routeIndex), rules)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return Guided(route, geo, banners, follower, choice, legPlaces, SpeedLimits.from(route, osrm, plan.chosen.routeIndex), answer.lanes, answer.lights)
    }

    /** [g] becomes the guided route (the old follower is closed); U comes from its first progress (B6). */
    private fun installRoute(g: Guided) {
        guided?.follower?.close()
        guided = g
        guidedRoute.value = if (simulation == null) GuidedRoute.of(g.choice.id, g.geo, g.limits) else null
        destination = g.route.shape.last()
        hadProgress = false
        shownU = 1
        shownAlong = 0.0
        leadNowM = 0.0
        shownPoint = null
        shownShape = 0
        shownStep = 0
        fixAlong = 0.0
        shownM = null
        lanesShown = false
        announced.clear()
        announcedNow = false
        traveled = null
        offCount = 0
        onCount = 0
    }

    private fun resetDriving() {
        lastUsable = null
        prevUsable = null
        usableCount = 0
        lastDeciding = null
        speedMps = null
        motion = Motion.UNKNOWN
        slowSinceMs = null
        gps = GpsState.WAITING
        vehicle = null
        attempts = 0
        lastRerouteAskMs = null
        rerouteAt = null
        outsideWaiting = false
        fixWaiting = false
        problemClearAt = null
        heldProblem = null
        heldOver = null
        awayFromEnd = false
        arrivedAtMs = null
    }

    private fun startCollecting(sim: Simulation?) {
        collectJob?.cancel()
        tickJob?.cancel()
        collectStartMs = clock.elapsedMs()
        val source = if (sim == null) positions else {
            val g = guided!!
            RouteSimulator({ guided?.route ?: g.route }, sim.copy(lateralNoiseM = SimScripts.lateralNoiseM(sim)),
                SimScripts.events(sim, g.route), clock)
        }
        collectJob = launchGuarded { source.fixes().collect { guarded { onFix(it) } } }
        tickJob = launchGuarded {
            val tick = (rules.tickS * 1000).roundToLong()
            while (true) {
                delay(tick)
                guarded { onTick() }
            }
        }
    }

    private fun stopDriving() {
        collectJob?.cancel()
        tickJob?.cancel()
        rerouteJob?.cancel()
        changeJob?.cancel()
        orderJob?.cancel()
        collectJob = null
        tickJob = null
        rerouteJob = null
        changeJob = null
        orderJob = null
        changeReason = null
        changeOld = null
        changeOldSettings = null
        fixWaiting = false
        hold?.close()
        hold = null
        guided?.follower?.close()
        guided = null
        guidedRoute.value = null
        simulation = null
        destination = null
        arrivedAtMs = null
    }

    // ================================================================================== fixes (G, O, B, A, M)

    /** G1: provider, age, order and accuracy. */
    private fun usable(f: Fix, now: Long): Boolean {
        if (f.provider !in rules.guidingProviders) return false
        val acc = f.accuracyM ?: return false
        if (acc > rules.progressMaxAccuracyM) return false
        if (now - f.elapsedMs > (rules.fixMaxAgeS * 1000).roundToLong()) return false
        val last = lastUsable
        if (last != null && f.elapsedMs <= last.elapsedMs) return false
        return true
    }

    private fun isDeciding(f: Fix) = f.accuracyM?.let { it <= rules.decideMaxAccuracyM } == true

    /** M1: the fix's speed, else distance over time since the previous usable fix. */
    private fun updateSpeed(f: Fix) {
        val prev = prevUsable
        speedMps = f.speedMps?.toDouble() ?: if (prev != null && f.elapsedMs > prev.elapsedMs) {
            Geo.distanceM(LatLon(prev.lat, prev.lon), LatLon(f.lat, f.lon)) / ((f.elapsedMs - prev.elapsedMs) / 1000.0)
        } else null
    }

    /** M2: STOPPED after stopped_after_s below stopped_below_mps, MOVING above moving_above_mps, else unchanged. */
    private fun updateMotion(now: Long) {
        if (gps == GpsState.LOST || usableCount < 2) {
            motion = Motion.UNKNOWN
            slowSinceMs = null
            return
        }
        val v = speedMps ?: return
        if (v < rules.stoppedBelowMps) {
            val since = slowSinceMs ?: (lastUsable?.elapsedMs ?: now).also { slowSinceMs = it }
            if (now - since >= (rules.stoppedAfterS * 1000).roundToLong()) motion = Motion.STOPPED
        } else {
            slowSinceMs = null
            if (v > rules.movingAboveMps) motion = Motion.MOVING
        }
    }

    private fun onFix(fix: Fix) {
        val g = guided ?: return
        val phase = st.phase
        if (phase != Phase.GUIDING && phase != Phase.REROUTING && phase != Phase.ARRIVED) return
        val now = clock.elapsedMs()
        if (!usable(fix, now)) {
            afterFix?.invoke(fix, st)
            return
        }
        prevUsable = lastUsable
        lastUsable = fix
        usableCount++
        gps = GpsState.GOOD // G2: one usable fix returns it to GOOD
        updateSpeed(fix)
        updateMotion(fix.elapsedMs)
        val deciding = isDeciding(fix)
        if (deciding) lastDeciding = fix
        val raw = LatLon(fix.lat, fix.lon)

        if (phase == Phase.ARRIVED) {
            // A3: ARRIVED ends when a deciding fix is more than leave_m from the destination
            val dest = destination
            if (deciding && dest != null && Geo.distanceM(raw, dest) > rules.arriveLeaveM) {
                finishGuidance()
                afterFix?.invoke(fix, st)
                return
            }
            vehicle = Vehicle(GeoPoint(fix.lat, fix.lon), fix.bearingDeg?.toDouble(), false, motion, speedMps, fix.elapsedMs)
            publish()
            afterFix?.invoke(fix, st)
            return
        }

        var p = g.follower.update(fix)
        if (!hadProgress) hadProgress = true

        // O9: the first deciding fix after Start far from the route re-routes at once from the car
        if (startCheckPending && deciding) {
            startCheckPending = false
            if (p.lateralM > rules.startFarFromRouteM) {
                enterRerouting()
                requestReroute(user = true)
            }
        }

        // O1-O3, O5: off / on by deciding fixes only
        val threshold = max(rules.offRouteBaseM, rules.offRouteAccuracyFactor * (fix.accuracyM ?: 0f))
        val v = speedMps ?: 0.0
        val course = fix.bearingDeg?.toDouble()
        val wrongWay = v >= rules.wrongWayMinSpeedMps && course != null && p.routeBearingDeg != null &&
            RouteGeometry.angleDiff(course, p.routeBearingDeg!!) > rules.wrongWayDeg
        // A4 (review 2): within reach_m of the stop just reached the car is where the trip sent it (a stop reached short
        // of its point, whose next leg starts there): such a fix neither counts as off nor resets the count
        val reachedEnd = g.reachedEnd
        val atReachedEnd = reachedEnd != null && Geo.distanceM(raw, reachedEnd) <= rules.arriveReachM
        if (reachedEnd != null && !atReachedEnd) g.reachedEnd = null // once away from it, a later pass by it is judged as anywhere
        if (deciding && !atReachedEnd) {
            val off = p.lateralM > threshold || wrongWay
            if (off) {
                if (offCount == 0) offFirstMs = fix.elapsedMs
                offCount++
                onCount = 0
            } else {
                offCount = 0
                onCount++
            }
        }
        val suspected = offCount > 0
        if (st.phase == Phase.GUIDING && offCount >= rules.offRouteConfirmFixes &&
            fix.elapsedMs - offFirstMs >= (rules.offRouteConfirmS * 1000).roundToLong()) {
            enterRerouting()
            requestReroute(user = false)
        } else if (st.phase == Phase.REROUTING && rejoinAllowed && onCount >= rules.rejoinFixes && changeJob == null) {
            rejoin()
        }
        // O8: asked again as soon as a deciding fix is covered, within O4's min_interval_s: after an
        // engine 170/171 the car's point is covered, and every fix would otherwise ask the engine again
        if (st.phase == Phase.REROUTING && outsideWaiting && deciding && rerouteJob == null) {
            if (installed.value.routing?.covers(GeoPoint(fix.lat, fix.lon)) == true) {
                outsideWaiting = false
                requestReroute(user = false)
            }
        }
        // O4: a re-route asked before there was any usable fix (Reroute right after Start) is asked with this one
        if (st.phase == Phase.REROUTING && fixWaiting && rerouteJob == null && changeJob == null) {
            requestReroute(user = true)
        }

        // A4 (item 56): the end of the leg being driven reached in a straight line, by a usable fix, on the route or off it,
        // in GUIDING or REROUTING (a lot beside the end, a car parked short of it, poor GPS by buildings, a re-route the lot
        // started). A simulated drive keeps A1: its car drives the route's line to the end.
        if (simulation == null && rules.arriveReachM > 0.0) {
            val onRoute = st.phase == Phase.GUIDING && !suspected
            val slow = speedMps?.let { it <= rules.arriveReachOffRouteMaxMps } == true
            val carAlongNow = g.geo.alongOf(p.shapeIndex, p.snapped)
            val prev = prevUsable?.let { LatLon(it.lat, it.lon) }
            fun reaches(leg: Int): Boolean {
                val end = g.legEnds[leg]
                if (Geo.distanceM(raw, end) > rules.arriveReachM) return false
                // review 4: a fix poorer than a deciding one counts only after a usable fix within reach too (one multipath jump never arrives)
                if (!deciding && (prev == null || Geo.distanceM(prev, end) > rules.arriveReachM)) return false
                // review 1: on the route only within reach_route_m of the end along it (not from the other carriageway that
                // passes the end first); off it only when slow (not a pass on another road, a ramp beside the lot)
                return if (onRoute) g.geo.legEndAlong(leg) - carAlongNow <= rules.arriveReachRouteM else slow
            }
            val leg = g.legNow()
            val last = g.route.legs.lastIndex
            if (!awayFromEnd && Geo.distanceM(raw, g.legEnds[last]) > rules.arriveLeaveM) awayFromEnd = true
            val target = when {
                leg == null -> null
                reaches(leg) -> leg
                // review 7: a stop skipped: off the route and stopped at the destination's end, after having been away from it
                // (more than leave_m since Start: not a round trip's driveway at its start, not a pass by the destination on
                // the way to a stop beyond it), the trip ends there; the skipped stops stay unreached
                leg < last && !onRoute && awayFromEnd && motion == Motion.STOPPED && reaches(last) -> last
                else -> null
            }
            val a = target?.let { l -> g.arrivals.firstOrNull { g.geo.maneuverLeg[it] == l } }
            if (a != null) {
                val rerouting = st.phase == Phase.REROUTING
                p = arriveAt(g, a, p) ?: run { afterFix?.invoke(fix, st); return }
                if (rerouting && changeJob == null) {
                    // the re-route running or waiting was asked for the stop just reached: ask again without it
                    rerouteSeq++
                    rerouteJob?.cancel()
                    rerouteJob = null
                    rerouteAt = null
                    requestReroute(user = true)
                } else if (st.phase == Phase.GUIDING && suspected) {
                    // off the line the banner below holds still (B2): it shows the next leg now, as A1 does
                    shownStep = p.stepIndex
                    updateBanner(g, (p.stepIndex + 1).coerceAtMost(g.geo.maneuverCount - 1), max(0.0, p.toManeuverM), deciding)
                }
            }
        }

        val guiding = st.phase == Phase.GUIDING && !suspected
        if (guiding && deciding) {
            // A1, A2: an arrival the follower has passed by itself (a fix that entered and left a stop
            // at once, a few seconds without fixes, or a follower with its own waypoint advance) is
            // reached now, so a stop is never skipped and U never shows a leg's departure
            for (a in g.arrivals) {
                if (a > p.stepIndex) break
                if (g.geo.maneuverLeg[a] in g.reachedLegs) continue
                p = arriveAt(g, a, p) ?: run { afterFix?.invoke(fix, st); return }
            }
        }
        // B2: forced advance (and A1 arrivals passed in a gap), only on the route with a deciding fix
        if (guiding && deciding) {
            var guard = 0
            while (guard++ <= g.geo.maneuverCount) {
                val u = p.stepIndex + 1
                if (u >= g.geo.maneuverCount) break
                val beyond = -p.toManeuverM
                if (g.route.maneuvers[u].type.isDestination) {
                    if (beyond > rules.arrivePassedM) {
                        p = arriveAt(g, u, p) ?: run { afterFix?.invoke(fix, st); return }
                    } else break
                } else if (beyond > rules.advancePastM) {
                    p = g.follower.advance()
                } else break
            }
        }

        // where the car is shown (G8 lead, G6 backstep hold), U, the live distance (B3), lanes (B5), announcements (B8)
        val newAlong = g.geo.alongOf(p.shapeIndex, p.snapped)
        if (!suspected) {
            val ageS = ((now - fix.elapsedMs) / 1000.0).coerceIn(0.0, rules.fixMaxAgeS)
            val target = leadAlong(g, newAlong, speedMps, fix.accuracyM, ageS + glideS(fix.elapsedMs))
            // G6 judges the car's own position (the shown one without its lead); G8 waits, while
            // moving, for a car that the arrow is ahead of (a lead that shrank: braking, or one poor
            // fix), and lets the arrow go back to the car only when it is about to stop
            val realBack = carAlong() - newAlong
            val slow = (speedMps ?: 0.0) < rules.lead.minSpeedMps
            when {
                hadShown() && p.stepIndex == shownStep && realBack > 0.0 && realBack < rules.backstepHoldM -> Unit
                hadShown() && realBack <= 0.0 && target < shownAlong && !slow -> leadNowM = shownAlong - newAlong
                else -> {
                    shownAlong = target
                    leadNowM = target - newAlong
                    if (target > newAlong) {
                        shownPoint = g.geo.pointAt(target)
                        shownShape = g.geo.indexAt(target)
                    } else {
                        shownPoint = p.snapped
                        shownShape = p.shapeIndex
                    }
                }
            }
            shownStep = p.stepIndex
            fixAlong = newAlong
            fixAlongMs = fix.elapsedMs
            lastFixOnRoute = true
            traveled = RouteCursor(shownShape, GeoPoint(shownPoint!!.lat, shownPoint!!.lon))
        } else {
            lastFixOnRoute = false
        }
        if (guiding) {
            val u = (p.stepIndex + 1).coerceAtMost(g.geo.maneuverCount - 1)
            val d = if (u == p.stepIndex + 1) p.toManeuverM - (shownAlong - newAlong) else g.geo.maneuverAlong[u] - shownAlong
            updateBanner(g, u, max(0.0, d), deciding)
            // A1: arrived at the end of a leg when U is its arrival and s <= within_m, or the follower is complete on the last leg
            // (s from the fix itself: the lead of G8 is for the eye, an arrival waits for the car)
            if (deciding && g.route.maneuvers[shownU].type.isDestination) {
                val lastLeg = g.geo.maneuverLeg[shownU] == g.route.legs.lastIndex
                if ((shownM ?: Double.MAX_VALUE) + leadNowM <= rules.arriveWithinM || (p.complete && lastLeg)) {
                    p = arriveAt(g, shownU, p) ?: run { afterFix?.invoke(fix, st); return }
                    shownStep = p.stepIndex
                    if (st.phase == Phase.GUIDING) {
                        val nu = (p.stepIndex + 1).coerceAtMost(g.geo.maneuverCount - 1)
                        updateBanner(g, nu, max(0.0, p.toManeuverM), deciding)
                    }
                }
            }
        }
        vehicle = if (suspected) {
            Vehicle(GeoPoint(fix.lat, fix.lon), course, false, motion, speedMps, fix.elapsedMs) // O2: the raw fix and its course
        } else {
            val pt = shownPoint ?: p.snapped
            Vehicle(GeoPoint(pt.lat, pt.lon), g.geo.bearingAt(shownAlong) ?: p.routeBearingDeg, true, motion, speedMps, fix.elapsedMs)
        }
        publish()
        afterFix?.invoke(fix, st)
    }

    private fun hadShown() = shownPoint != null

    /** G8: where the car itself is along the route, as far as the session knows: the shown position without its lead. */
    private fun carAlong() = shownAlong - leadNowM

    /**
     * G8: how long the map will glide to a vehicle position of time [elapsedMs]: the time since the
     * last vehicle position (a fix's or a dead-reckoning tick's), as VehicleGlide measures it; 0 when
     * there is none or the gap is above lead.max_glide_s (the map jumps then).
     */
    private fun glideS(elapsedMs: Long): Double =
        vehicle?.let { (elapsedMs - it.elapsedMs) / 1000.0 }?.takeIf { it > 0.0 && it <= rules.lead.maxGlideS } ?: 0.0

    /**
     * G8: where the car is shown for the route position [along] (metres) that was true [aheadS]
     * seconds before the arrow, gliding, gets there (the fix's age plus its glide): ahead by the speed
     * [v] times aheadS plus lead.extra_s, at most lead.max_m, never past the next maneuver the car
     * slows for (lead.stop_at) nor the route's end, never behind [along]. No lead below
     * lead.min_speed_mps or from a fix poorer than lead.max_accuracy_m (or of unknown accuracy).
     */
    private fun leadAlong(g: Guided, along: Double, v: Double?, accuracyM: Float?, aheadS: Double): Double {
        val r = rules.lead
        if (v == null || v < r.minSpeedMps) return along
        if (accuracyM == null || accuracyM > r.maxAccuracyM) return along
        var cap = g.geo.lengthM
        val ms = g.geo.maneuverAlong
        for (i in ms.indices) {
            if (ms[i] > along && g.route.maneuvers[i].type in r.stopAt) {
                cap = ms[i]
                break
            }
        }
        return max(along, minOf(along + minOf(v * (aheadS + r.extraS), r.maxM), cap))
    }

    /** B3 (hold against jitter), B5 (lanes once shown stay), B8 (announce events) for upcoming maneuver [u] at live distance [d]. */
    private fun updateBanner(g: Guided, u: Int, d: Double, moving: Boolean) {
        if (u != shownU || shownM == null) {
            if (u != shownU) {
                lanesShown = false
                announced.clear()
                announcedNow = false
            }
            shownU = u
            shownM = d
        } else {
            val s = shownM!!
            if (d <= s || d > s + rules.distanceHoldM) shownM = d
        }
        val s = shownM!!
        val view = g.banners[u]
        if (!lanesShown && view.lanes != null) {
            lanesShown = s <= if (view.approachOnHighway) rules.lanesWithinHighwayM else rules.lanesWithinOtherM
        }
        // B8: PREPARE once per distance as s first drops below it (when U begins inside several, only the nearest)
        val list = if (view.approachOnHighway) rules.announceHighwayM else rules.announceOtherM
        val crossed = list.filter { s < it && it !in announced }
        if (crossed.isNotEmpty()) {
            announced += crossed
            val nearest = crossed.minOrNull()!!
            emit(TripEvent.Announce(u, AnnounceStage.PREPARE, nearest))
        }
        val v = speedMps
        if (!announcedNow && moving && v != null && v > rules.movingAboveMps && s / v < rules.announceNowS) {
            announcedNow = true
            emit(TripEvent.Announce(u, AnnounceStage.NOW, s))
        }
    }

    /**
     * A1-A4: the arrival maneuver [u] reached. An intermediate stop is marked reached, trip.json
     * saved, StopReached emitted and the follower moved past the arrival and the departure (A2);
     * the destination ends guidance in ARRIVED (A3: returns null).
     */
    private fun arriveAt(g: Guided, u: Int, p0: FollowerProgress): FollowerProgress? {
        val leg = g.geo.maneuverLeg[u]
        g.reachedLegs += leg
        // the leg's stop, by place (a pending change may have moved or removed it, C3)
        val place = g.legPlaces.getOrNull(leg)
        val stopIndex = st.stops.indexOfFirst { !it.reached && it.place == place }
        val stops = if (stopIndex < 0) st.stops else st.stops.mapIndexed { i, s -> if (i == stopIndex) s.copy(reached = true) else s }
        if (leg >= g.route.legs.lastIndex || stops.none { !it.reached }) {
            val name = (stops.getOrNull(stopIndex) ?: stops.lastOrNull())?.place?.name ?: ""
            clearTrip()
            // A4 (review 6): off the route no more: the arrival ends the count (offRouteSuspected false in ARRIVED)
            offCount = 0
            onCount = 0
            rerouteJob?.cancel()
            rerouteJob = null
            changeJob?.cancel()
            changeJob = null
            changeReason = null
            changeOld = null
            changeOldSettings = null
            orderJob?.cancel()
            orderJob = null
            dropStopWork() // item 51: no stop is added in ARRIVED
            shownU = u
            shownM = 0.0
            guidedRoute.value = null
            arrivedAtMs = clock.elapsedMs()
            st = st.copy(phase = Phase.ARRIVED, stops = stops, revision = st.revision + 1, replanning = false, problem = null)
            publish()
            emit(TripEvent.Arrived(name))
            return null
        }
        st = st.copy(stops = stops, revision = st.revision + 1)
        saveTrip()
        if (stopIndex >= 0) emit(TripEvent.StopReached(stopIndex, stops[stopIndex].place.name))
        g.reachedEnd = g.legEnds[leg]
        var p = p0
        var guard = 0
        // past the arrival and the departure; A4 can reach a stop with several maneuvers still ahead (into the lot, its aisles)
        while (p.stepIndex < u + 1 && guard++ <= g.geo.maneuverCount) p = g.follower.advance()
        // a change asked before this stop was reached would route back to it: ask it again from here (C3)
        if (changeJob != null) changeDuringGuidance(st.stops, st.routeType, st.options, changeReason ?: ReplaceReason.STOPS_CHANGED)
        return p
    }

    // ================================================================================== ticks (G2-G4, M2, O7, R1)

    private fun onTick() {
        val g = guided ?: return
        val phase = st.phase
        if (phase != Phase.GUIDING && phase != Phase.REROUTING && phase != Phase.ARRIVED) return
        val now = clock.elapsedMs()
        // A3 (audit F83): parked at the destination without Done, the trip ends by itself arrival.auto_end_s after the
        // arrival as Done ends it (IDLE, hold released, positions no longer collected, GuidanceEnded); 0: never
        val arrivedAt = arrivedAtMs
        if (phase == Phase.ARRIVED && arrivedAt != null && rules.arriveAutoEndS > 0.0 &&
            now - arrivedAt >= (rules.arriveAutoEndS * 1000).roundToLong()) {
            finishGuidance()
            return
        }
        val last = lastUsable
        gps = when {
            last == null -> GpsState.WAITING
            now - last.elapsedMs <= (rules.weakAfterS * 1000).roundToLong() -> GpsState.GOOD
            now - last.elapsedMs <= (rules.lostAfterS * 1000).roundToLong() -> GpsState.WEAK
            else -> GpsState.LOST
        }
        updateMotion(now)
        // G3: dead reckoning along the route in WEAK (never advances, never counts, never arrives)
        if (gps == GpsState.WEAK && phase == Phase.GUIDING && offCount == 0 && lastFixOnRoute && hadProgress) {
            val v = speedMps ?: 0.0
            if (v >= rules.deadReckonMinSpeedMps) {
                val limit = minOf(g.geo.maneuverAlong[shownU], g.geo.lengthM)
                // G8: the tick's position glides as a fix's would, so it leads the same way
                val car = fixAlong + v * (now - fixAlongMs) / 1000.0
                val along = minOf(leadAlong(g, car, v, last?.accuracyM, glideS(now)), limit)
                if (along > shownAlong) {
                    shownAlong = along
                    leadNowM = max(0.0, along - car)
                    val pt = g.geo.pointAt(along)
                    shownPoint = pt
                    shownShape = g.geo.indexAt(along)
                    traveled = RouteCursor(shownShape, GeoPoint(pt.lat, pt.lon))
                    vehicle = Vehicle(GeoPoint(pt.lat, pt.lon), g.geo.bearingAt(along), true, motion, speedMps, now)
                    val d = max(0.0, g.geo.maneuverAlong[shownU] - along)
                    if (shownM == null || d <= shownM!!) shownM = d
                }
            }
        }
        if (gps != GpsState.LOST) {
            // O4 (min_interval_s) and O7 (retry_s): a re-route that waits for its time; nothing re-routes in LOST (G4)
            val at = rerouteAt
            if (st.phase == Phase.REROUTING && at != null && now >= at && rerouteJob == null && changeJob == null) {
                rerouteAt = null
                requestReroute(user = false)
            }
        }
        // R1: trip.json every resume.refresh_s while a trip is guided
        if ((phase == Phase.GUIDING || phase == Phase.REROUTING) && now - lastSaveMs >= (rules.resumeRefreshS * 1000).roundToLong()) {
            saveTrip()
        }
        // C3: a change's problem shows for planning.problem_hold_s; audit F38: in REROUTING too, where the re-route's
        // own problem it covered shows again (null: "Finding a new route..."); a problem set meanwhile stays
        problemClearAt?.let { if (now >= it) {
            problemClearAt = null
            val held = heldProblem
            val over = heldOver
            heldProblem = null
            heldOver = null
            if (held != null && st.problem === held) {
                if (st.phase == Phase.GUIDING) st = st.copy(problem = null)
                else if (st.phase == Phase.REROUTING) st = st.copy(problem = over)
            }
        } }
        publish()
    }

    // ================================================================================== re-route (O4-O8)

    /** Off route confirmed (O3) or a start far from the route (O9): REROUTING, which the car ends by rejoining the route (O5). */
    private fun enterRerouting() {
        if (st.phase != Phase.GUIDING) return
        rejoinAllowed = true
        onCount = 0
        st = st.copy(phase = Phase.REROUTING)
    }

    /**
     * O4: a re-route from the car; [user] (Reroute, Retry, O9, the first fix after a Reroute without
     * one) skips min_interval_s. With no usable fix yet there is nothing to ask from: REROUTING waits
     * for the first one ([fixWaiting], onFix), so it never waits for an answer nobody asked.
     */
    private fun requestReroute(user: Boolean) {
        if (st.phase != Phase.REROUTING) st = st.copy(phase = Phase.REROUTING)
        // audit F89 part 4 (C3): a failed change's notice from GUIDING offers Retry now that Retry acts; without it the
        // screens would read it as O8's "No route from here" (OUTSIDE_INSTALLED_MAPS without Retry)
        changeNotice?.let { p ->
            changeNotice = null
            if (st.problem === p) {
                val q = p.copy(canRetry = true)
                if (heldProblem === p) heldProblem = q
                st = st.copy(problem = q)
            }
        }
        if (rerouteJob != null || changeJob != null) return
        val now = clock.elapsedMs()
        val lastAsk = lastRerouteAskMs
        val minMs = (rules.rerouteMinIntervalS * 1000).roundToLong()
        if (!user && lastAsk != null && now - lastAsk < minMs) {
            rerouteAt = maxOf(rerouteAt ?: 0L, lastAsk + minMs)
            publish()
            return
        }
        val originFix = lastDeciding ?: lastUsable
        if (originFix == null) {
            fixWaiting = true
            publish()
            return
        }
        fixWaiting = false
        val inst = installed.value
        val set = inst.routing
        // O8: outside the installed states no engine call, no attempt counted
        if (set == null || !set.covers(GeoPoint(originFix.lat, originFix.lon))) {
            outsideWaiting = true
            // play test P5: no Retry, it cannot help (the same fix gives the same answer): a covered fix asks again (O8)
            st = st.copy(problem = TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, OUTSIDE_GUIDED_TEXT, canRetry = false), replanning = false)
            publish()
            return
        }
        lastRerouteAskMs = now
        rerouteAt = null
        val unreached = st.stops.indices.filter { !st.stops[it].reached }
        val legPlaces = unreached.map { st.stops[it].place }
        val stops = listOf(carStop(originFix)) + unreached.map { planStop(st.stops[it]) }
        val preset = presets.compose(st.routeType, optionIds(st.options))
        val seq = ++rerouteSeq
        st = st.copy(replanning = true)
        publish()
        // audit F37: a re-route whose answer cannot be guided (an unexpected failure after the engine) counts as a
        // failed attempt (O7), so the next one is asked; never REROUTING with rerouteJob set for ever
        rerouteJob = launchGuarded(onFail = { self ->
            if (rerouteJob === self) rerouteJob = null
            if (seq == rerouteSeq && st.phase == Phase.REROUTING) {
                attempts++
                val tp = engineProblem()
                st = st.copy(replanning = replanningNow(), problem = tp)
                rerouteAt = if (attempts < rules.rerouteMaxAttempts) clock.elapsedMs() + (rules.rerouteRetryS * 1000).roundToLong() else null
                publish()
                emit(TripEvent.RerouteFailed(tp))
            } else if (guiding()) {
                st = st.copy(replanning = replanningNow())
                publish()
            }
        }) {
            val (r, osrm) = withContext(routingDispatcher) { service.planForGuidance(inst.generation, set, stops, preset) }
            batch {
                rerouteJob = null
                if (seq != rerouteSeq || st.phase != Phase.REROUTING) return@launchGuarded
                onRerouteAnswer(r, osrm, legPlaces, stops)
            }
        }
    }

    /** [stops]: the request's (the car first), for a problem's sentence (audit F89). */
    private fun onRerouteAnswer(r: PlanResult, osrm: GuideAnswer?, legPlaces: List<Place>, stops: List<Stop>) {
        val g = if (r is PlanResult.Ok && osrm != null) prepare(r.route, osrm, r, legPlaces) else null
        if (g != null) {
            keepEnds(legPlaces, r)
            // O6
            installRoute(g)
            attempts = 0
            outsideWaiting = false
            fixWaiting = false
            st = st.copy(phase = Phase.GUIDING, revision = st.revision + 1, replanning = false, problem = null)
            publish()
            emit(TripEvent.RouteReplaced(g.choice.id, ReplaceReason.REROUTE))
            return
        }
        val problem = (r as? PlanResult.Failed)?.problem
        // O8: 170/171 (no road reachable near the origin: the stops were reachable when the trip was planned)
        // is "outside the installed maps", no attempt counted
        if (problem != null && (problem.engineCode == 170 || problem.engineCode == 171) &&
            (problem !is RoutingProblem.OutsideInstalledMaps || problem.stopIndices.isEmpty() || 0 in problem.stopIndices)) {
            outsideWaiting = true
            st = st.copy(replanning = false, problem = TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, OUTSIDE_GUIDED_TEXT, canRetry = false))
            publish()
            return
        }
        // O7
        attempts++
        val tp = problem?.let { problemOf(it, labels(stops, null, legPlaces), RetryWhen.ALWAYS) } ?: TripProblem(ProblemKind.ENGINE, ENGINE_TEXT, true)
        st = st.copy(replanning = false, problem = tp)
        rerouteAt = if (attempts < rules.rerouteMaxAttempts) clock.elapsedMs() + (rules.rerouteRetryS * 1000).roundToLong() else null
        publish()
        emit(TripEvent.RerouteFailed(tp))
    }

    /** O5: back on the old route before the answer: the answer is dropped, GUIDING again (no event). */
    private fun rejoin() {
        rerouteSeq++
        rerouteJob?.cancel()
        rerouteJob = null
        rerouteAt = null
        attempts = 0
        outsideWaiting = false
        fixWaiting = false
        st = st.copy(phase = Phase.GUIDING, replanning = false, problem = null)
    }

    // ================================================================================== changes during guidance (C3, C4)

    /**
     * C3, C4: [stops], [type] and [options] are shown at once and planned from the car (O4 origin);
     * guidance goes on with the old route until the answer. A newer change replaces a running one;
     * a stop reached meanwhile asks again (arriveAt). OK: the route is swapped and trip.json saved.
     * Failed: the trip goes back to what the guided route was planned for (the reached flags kept),
     * settings too, and the problem shows for planning.problem_hold_s.
     */
    private fun changeDuringGuidance(stops: List<TripStop>, type: String, options: RouteOptions, reason: ReplaceReason) {
        val g = guided ?: return
        dropStopWork() // item 51: the stops, the type or the options change
        if (changeOld == null) {
            changeOld = Triple(st.stops, st.routeType, st.options)
            changeOldSettings = settings.settings.value
        }
        changeReason = reason
        changeJob?.cancel()
        rerouteSeq++ // a running re-route's answer is dropped: this request replaces it
        rerouteJob?.cancel()
        rerouteJob = null
        val rev = st.revision + 1
        st = st.copy(stops = stops, routeType = type, options = options, revision = rev, replanning = true)
        publish()
        val originFix = lastDeciding ?: lastUsable
        val inst = installed.value
        val set = inst.routing
        val unreached = stops.indices.filter { !stops[it].reached }
        val legPlaces = unreached.map { stops[it].place }
        val origin = originFix?.let(::carStop) ?: Stop(g.geo.pointAt(carAlong()), radiusM = rules.rerouteOriginRadiusM)
        val preset = presets.compose(type, optionIds(options))
        // audit F37: a change that fails unexpectedly is undone as a failed change (C3), never left replanning
        changeJob = launchGuarded(onFail = { self ->
            if (changeJob === self) changeJob = null
            if (rev == st.revision && guided != null && changeOld != null) {
                changeReason = null
                undoChange()
                // audit F89 part 4: Retry only while a re-route runs, as for a change the engine refused (below)
                val tp = engineProblem().copy(canRetry = st.phase == Phase.REROUTING)
                st = st.copy(replanning = replanningNow())
                showFailedChange(tp)
                if (st.phase == Phase.REROUTING) rerouteAt = clock.elapsedMs()
                emit(TripEvent.RerouteFailed(tp))
            } else if (guiding()) {
                st = st.copy(replanning = replanningNow())
                publish()
            }
        }) {
            val asked = listOf(origin) + unreached.map { planStop(stops[it]) }
            val (r, osrm) = if (set == null) PlanResult.Failed(RoutingProblem.OutsideInstalledMaps(emptyList(), 171), 0) to null
            else withContext(routingDispatcher) { service.planForGuidance(inst.generation, set, asked, preset) }
            batch {
                changeJob = null
                if (rev != st.revision || guided == null) return@launchGuarded
                val next = if (r is PlanResult.Ok && osrm != null) prepare(r.route, osrm, r, legPlaces) else null
                val why = changeReason ?: reason
                changeReason = null
                if (next != null) {
                    keepEnds(legPlaces, r)
                    // the route first: a route that cannot be installed leaves the change to undo (audit F37)
                    installRoute(next)
                    changeOld = null
                    changeOldSettings = null
                    fixWaiting = false
                    st = st.copy(phase = Phase.GUIDING, revision = st.revision + 1, replanning = false, problem = null)
                    saveTrip()
                    publish()
                    emit(TripEvent.RouteReplaced(next.choice.id, why))
                } else {
                    undoChange()
                    // audit F89 part 4: Retry acts only while a re-route runs (retry()); in GUIDING the button did nothing
                    val retry = if (st.phase == Phase.REROUTING) RetryWhen.ALWAYS else RetryWhen.NEVER
                    val tp = (r as? PlanResult.Failed)?.problem?.let { problemOf(it, labels(asked, null, legPlaces), retry) }
                        ?: TripProblem(ProblemKind.ENGINE, ENGINE_TEXT, retry == RetryWhen.ALWAYS)
                    st = st.copy(replanning = false)
                    showFailedChange(tp)
                    // a re-route that this change replaced asks again
                    if (st.phase == Phase.REROUTING) rerouteAt = clock.elapsedMs()
                    emit(TripEvent.RerouteFailed(tp))
                }
            }
        }
    }

    /**
     * C3: back to the stops, type and options the guided route was planned for; stops reached meanwhile stay reached.
     * Item 51: that is a change of the stops, type or options too: detours and a preview asked meanwhile go.
     */
    private fun undoChange() {
        val old = changeOld ?: return
        val oldSettings = changeOldSettings
        changeOld = null
        changeOldSettings = null
        dropStopWork()
        val reachedNow = st.stops.filter { it.reached }.map { it.place }
        val stops = old.first.map { s -> if (!s.reached && s.place in reachedNow) s.copy(reached = true) else s }
        val typeOrOptionsChanged = st.routeType != old.second || st.options != old.third
        st = st.copy(stops = stops, routeType = old.second, options = old.third, revision = st.revision + 1)
        if (typeOrOptionsChanged && oldSettings != null) {
            writeSettings { it.copy(routeType = oldSettings.routeType, avoidHighways = oldSettings.avoidHighways, avoidTolls = oldSettings.avoidTolls) }
        }
    }

    /** C3: a failed change's notice for planning.problem_hold_s; one without Retry gets it if a re-route starts meanwhile (requestReroute). */
    private fun showFailedChange(tp: TripProblem) {
        setProblem(tp, hold = true)
        changeNotice = tp.takeIf { !it.canRetry }
    }

    /**
     * [p] shown now; with [hold] it is a notice that goes after planning.problem_hold_s (C3). Audit F38: the
     * problem a notice covers is kept ([heldOver]; a second notice keeps the first one's), and the tick brings
     * it back when the notice goes in REROUTING (onTick). A problem set meanwhile by other work wins.
     */
    private fun setProblem(p: TripProblem, hold: Boolean) {
        val before = st.problem
        st = st.copy(problem = p)
        problemClearAt = if (hold) clock.elapsedMs() + (rules.problemHoldS * 1000).roundToLong() else null
        if (hold) {
            if (heldProblem == null || before !== heldProblem) heldOver = before
            heldProblem = p
        } else {
            heldProblem = null
            heldOver = null
        }
        if (hold && (st.phase == Phase.PLANNING || st.phase == Phase.CHOOSING)) {
            // before guidance there are no ticks: clear it with a timer
            val at = problemClearAt!!
            launchGuarded {
                delay((rules.problemHoldS * 1000).roundToLong())
                batch {
                    if (problemClearAt == at && st.problem == p) {
                        problemClearAt = null
                        heldProblem = null
                        heldOver = null
                        st = st.copy(problem = null)
                    }
                }
            }
        }
        publish()
    }

    // ================================================================================== state

    /**
     * Audit F82: every settings write of the session (the trip's type and options, C4, C7). A file that cannot be
     * written (a full disk, a storage error) is counted in [failures] (its class name only) and the trip goes on:
     * the setting keeps its old value (SettingsStore publishes a value only once it is written).
     */
    private fun writeSettings(change: (io.github.spysyweeb.beamline.settings.Settings) -> io.github.spysyweeb.beamline.settings.Settings) {
        try {
            settings.update(change)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += e.javaClass.name
        }
    }

    /** R1: trip.json now. A file that cannot be written (a full disk) is skipped: guidance matters more than the resume offer. */
    private fun saveTrip() {
        if (st.stops.isEmpty()) return
        lastSaveMs = clock.elapsedMs()
        try {
            store.save(TripSnapshot(wallClockMs(), st.stops, st.routeType, st.options, simulated = simulation != null))
        } catch (e: Exception) {
            tripWriteFailures++
        }
    }

    /** R1: trip.json deleted (End, Done, DiscardResume, arrival, a snapshot too old). */
    private fun clearTrip() {
        try {
            store.clear()
        } catch (e: Exception) {
            tripWriteFailures++
        }
    }

    /** trip.json writes or deletes that failed (tests). */
    var tripWriteFailures = 0
        private set

    private fun guidanceNow(): Guidance? {
        val g = guided ?: return null
        val u = shownU.coerceIn(0, g.banners.lastIndex)
        val legIndex = g.geo.maneuverLeg[shownStep.coerceIn(0, g.geo.maneuverCount - 1)]
        val legEnd = g.geo.legEndAlong(legIndex)
        val next = st.stops.indexOfFirst { !it.reached }.takeIf { it >= 0 }
        return Guidance(
            route = g.choice,
            banner = if (hadProgress && shownM != null) LiveBanner(g.banners[u], shownM!!, lanesShown) else null,
            vehicle = vehicle?.copy(motion = motion),
            traveled = traveled,
            legIndex = legIndex,
            nextStopIndex = next,
            toNextStopM = max(0.0, legEnd - shownAlong),
            toNextStopS = max(0.0, g.geo.timeAfter(shownAlong) - g.geo.timeAfter(legEnd)),
            remainingM = max(0.0, g.geo.lengthM - shownAlong),
            remainingS = g.geo.timeAfter(shownAlong),
            offRouteSuspected = offCount > 0,
            rerouteAttempts = attempts,
            simulated = simulation != null,
            speedLimitKmh = traveled?.let { g.limits.at(g.geo.indexAt(carAlong())) },  // the car's road, not the lead's (G8)
            laneWarning = laneWarningNow(g),
            lightsAhead = if (hadProgress) g.lights.ahead(shownAlong) else emptyList(),
            currentRoad = if (hadProgress) Views.currentRoad(g.route, u, bannerRules) else null,
        )
    }

    /**
     * Rule B9: the next lane warning, shown from max(min_m, lead_s x speed) (at most max_m) before
     * its intersection until after_m past it; once shown it stays until passed (a slower speed does
     * not hide it). None before the first progress, while off the route is suspected or rerouting.
     */
    private fun laneWarningNow(g: Guided): LaneWarningView? {
        if (!hadProgress || offCount > 0 || st.phase != Phase.GUIDING) return null
        val lw = rules.laneWarning
        val next = g.lanes.next(carAlong(), lw.afterM) ?: return null  // passed when the car is past it, not the arrow (G8)
        val toM = next.value.alongM - shownAlong
        val speed = vehicle?.speedMps?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val window = (speed * lw.leadS).coerceIn(lw.minM, lw.maxM)
        if (g.laneShown != next.index && toM > window) return null
        g.laneShown = next.index
        return LaneWarningView(next.value.lanes, next.value.text, max(0.0, toM))
    }

    private fun publish() {
        val phase = st.phase
        if (phase != Phase.GUIDING && phase != Phase.REROUTING && phase != Phase.ARRIVED) return
        st = st.copy(guidance = guidanceNow(), gps = gps)
    }

    companion object {
        /** Item 47: the same place asked again within this is not routed again. */
        const val ESTIMATE_FRESH_MS = 60_000L
        /** Play test (0.1.43): ...unless the phone is this far or more from the fix the last estimate was worked out from. */
        const val ESTIMATE_MOVED_M = 100.0
        /** Item 51 (rule C8): places per pair of matrix calls (each call its own job on the routing thread). */
        const val DETOUR_CHUNK = 10
        /** Item 51 (rule C8): the detour comes back to the trip's route this far past the farthest place (StopLeg.rejoin). */
        const val DETOUR_REJOIN_MARGIN_KM = 10.0
        /**
         * Audit F56: how long a "no door" answer is kept ([learnDoors]). The door hub answers so, without failing,
         * while a pack is refused after a failed open, and tries it again after 30 s (SearchHub.OPEN_RETRY_MS).
         */
        const val NO_DOOR_KEEP_MS = 30_000L
        const val HOLD_REASON = "Not while guiding"
        /**
         * Item 47, P19: the destination a swap makes of the current position, and its second line. A past
         * point, not "Your position" (the live position's name in the From row and in Change start's
         * picker, P22), so "Arrived at", "Continue to" (the resume card) and "Drop your trip to" read right
         * and the two never show as the same words.
         */
        const val STARTING_POINT = "Your starting point"
        const val WHERE_YOU_SWAPPED = "Where you were when you swapped"
        const val NO_POSITION_TEXT = "No GPS position yet. Choose a start point or try again."
        const val PACKS_BUSY_TEXT = "A state is being installed. Start again when it has finished."
        /** O8 while guided (play test P5): no Retry; the session asks again by itself on the first covered fix. */
        const val OUTSIDE_GUIDED_TEXT = "You are outside the installed maps. Guidance goes on when you are back on them."
        const val NO_ROUTING_TEXT = "No state with routes is installed. Add a state."
        const val PACKS_CHANGED_TEXT = "The installed states changed. Planning again."
        const val NO_ORDER_TEXT = "No order of these stops connects them all."
        /** Audit F36. */
        const val ALREADY_BEST_TEXT = "These stops are already in the best order."
        const val ENGINE_TEXT = "The route could not be planned."
        const val NO_SCRIPT_TEXT = "There is no simulated drive with that name."
    }
}

/** The legs whose stop ends in its lot (StopEnd.LOT; the plan's ends, the origin first): "into the parking lot" (item 22). */
private fun lotLegsOf(plan: PlanResult.Ok): Set<Int> = plan.ends.drop(1).mapIndexedNotNull { leg, s -> leg.takeIf { s.end == StopEnd.LOT } }.toSet()
