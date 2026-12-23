package io.github.spysyweeb.beamline.routing

import io.github.spysyweeb.beamline.routing.engine.EngineException
import io.github.spysyweeb.beamline.routing.engine.RoutingEngine
import io.github.spysyweeb.beamline.routing.model.LatLon
import io.github.spysyweeb.beamline.routing.model.ManeuverType
import io.github.spysyweeb.beamline.routing.model.RoadFlag
import io.github.spysyweeb.beamline.routing.model.RouteRequest
import io.github.spysyweeb.beamline.routing.model.Stop
import io.github.spysyweeb.beamline.routing.model.StopEnd
import io.github.spysyweeb.beamline.routing.model.StopType
import io.github.spysyweeb.beamline.routing.planner.PlanResult
import io.github.spysyweeb.beamline.routing.planner.RoutePlanner
import io.github.spysyweeb.beamline.routing.planner.RouteWarning
import io.github.spysyweeb.beamline.routing.planner.RoutingProblem
import io.github.spysyweeb.beamline.routing.planner.SheetResult
import io.github.spysyweeb.beamline.routing.planner.ArrivalSideResult
import io.github.spysyweeb.beamline.routing.planner.TieCheckResult
import io.github.spysyweeb.beamline.routing.planner.TileCoverage
import io.github.spysyweeb.beamline.routing.preset.PresetSet
import io.github.spysyweeb.beamline.routing.preset.resourceText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException

/** Planner rules with a scripted fake engine (no recordings needed) and with recorded errors. */
class PlannerRulesTest {
    private val presets = PresetSet.bundled()

    /** Answers from a function of the parsed request; counts calls. */
    private class FakeEngine(val answer: (JsonObject) -> String) : RoutingEngine {
        val requests = mutableListOf<JsonObject>()
        override fun route(requestJson: String): String {
            val r = Json.parseToJsonElement(requestJson).jsonObject
            requests += r
            return answer(r)
        }
        override fun matrix(requestJson: String) = throw UnsupportedOperationException()
    }

    /** A minimal Valhalla answer: one leg, given maneuvers (type, km, s, highway). */
    private fun trip(vararg m: Triple<Int, Double, Boolean>, time: Double = 600.0, alternates: List<String> = emptyList(),
                     shape: String = SHAPE): String {
        val km = m.sumOf { it.second }
        val mans = m.joinToString(",") { (t, len, hw) ->
            """{"type":$t,"instruction":"x","length":$len,"time":10,"begin_shape_index":0,"end_shape_index":1${if (hw) ",\"highway\":true" else ""}}"""
        }
        val tripJson = """{"locations":[{"lat":40.0,"lon":-77.0},{"lat":40.01,"lon":-77.0}],"units":"kilometers",
            "legs":[{"maneuvers":[$mans],"summary":{"length":$km,"time":$time},"shape":"$shape"}],
            "summary":{"length":$km,"time":$time}}"""
        val alts = if (alternates.isEmpty()) "" else ",\"alternates\":[" + alternates.joinToString(",") { "{\"trip\":$it}" } + "]"
        return """{"trip":$tripJson$alts}"""
    }

    private val SHAPE = io.github.spysyweeb.beamline.routing.model.Geo.encodePolyline6(listOf(LatLon(40.0, -77.0), LatLon(40.01, -77.0)))
    /** Another way between the same two points (an alternate that is not the main route). */
    private val SHAPE2 = io.github.spysyweeb.beamline.routing.model.Geo.encodePolyline6(
        listOf(LatLon(40.0, -77.0), LatLon(40.005, -76.995), LatLon(40.01, -77.0)))

    private fun tripOnly(json: String) = Json.parseToJsonElement(json).jsonObject["trip"].toString()

    private val stops = listOf(Stop(LatLon(40.0, -77.0)), Stop(LatLon(40.01, -77.0)))

    @Test
    fun `avoid highways falls back when the excluded route still keeps motorway km`() {
        val engine = FakeEngine { req ->
            val opts = req["costing_options"]!!.jsonObject["auto"]!!.jsonObject
            if ("exclude_highways" in opts) trip(Triple(1, 0.1, false), Triple(10, 5.0, true), Triple(4, 0.0, false))
            else trip(Triple(1, 0.1, false), Triple(10, 0.4, true), Triple(15, 6.0, false), Triple(4, 0.0, false), time = 900.0)
        }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways")) as PlanResult.Ok
        assertTrue(r.usedFallback)
        assertEquals(4, engine.requests.size, "the nearest street and the place itself (batch H), each with its fallback")
        assertEquals("0.0", engine.requests[1]["costing_options"]!!.jsonObject["auto"]!!.jsonObject["use_highways"]!!.jsonPrimitive.content)
    }

    @Test
    fun `avoid highways keeps the excluded route when it has no motorway`() {
        val engine = FakeEngine { trip(Triple(1, 0.1, false), Triple(10, 0.3, true), Triple(4, 0.0, false)) }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways")) as PlanResult.Ok
        assertFalse(r.usedFallback)
        assertEquals(2, engine.requests.size, "the route to the nearest street and to the place itself (batch H): 0.3 motorway km is under the 0.5 km limit")
    }

    @Test
    fun `avoid highways falls back when the exclusion finds no route`() {
        val engine = FakeEngine { req ->
            if ("exclude_highways" in req["costing_options"]!!.jsonObject["auto"]!!.jsonObject) throw EngineException(442, "No path could be found for input")
            trip(Triple(1, 0.1, false), Triple(4, 0.0, false))
        }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways")) as PlanResult.Ok
        assertTrue(r.usedFallback)
    }

    @Test
    fun `avoid highways alternates after the fallback come from the fallback options and keep its motorway limit`() {
        // review finding (major): the alternates were asked with exclude_highways, the options the
        // fallback rule had just rejected
        val fallbackMain = trip(Triple(1, 0.1, false), Triple(10, 0.4, true), Triple(15, 6.0, false), Triple(4, 0.0, false), time = 900.0)
        val altFewMotorway = tripOnly(trip(Triple(1, 0.1, false), Triple(10, 0.3, true), Triple(15, 6.5, false), Triple(4, 0.0, false), time = 950.0))
        val altMotorway = tripOnly(trip(Triple(1, 0.1, false), Triple(10, 6.0, true), Triple(4, 0.0, false), time = 920.0))
        val engine = FakeEngine { req ->
            val opts = req["costing_options"]!!.jsonObject["auto"]!!.jsonObject
            when {
                "exclude_highways" in opts -> trip(Triple(1, 0.1, false), Triple(10, 5.0, true), Triple(4, 0.0, false),
                    alternates = listOf(altMotorway))
                "alternates" in req -> trip(Triple(1, 0.1, false), Triple(10, 0.4, true), Triple(15, 6.0, false), Triple(4, 0.0, false),
                    time = 900.0, alternates = listOf(altFewMotorway, altMotorway))
                else -> fallbackMain
            }
        }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways", withAlternates = true)) as PlanResult.Ok
        assertTrue(r.usedFallback)
        assertEquals(5, engine.requests.size, "the route and the fallback to the nearest street and to the place itself (batch H), the alternates")
        val altReq = engine.requests[4]["costing_options"]!!.jsonObject["auto"]!!.jsonObject
        assertEquals(setOf("use_highways"), altReq.keys - presets.everyRequest.costingOptions.keys, "alternates asked with the fallback options")
        assertEquals(2, engine.requests[4]["alternates"]!!.jsonPrimitive.content.toInt())
        // the copy of the chosen route is dropped, and so is the 6 km motorway alternate (> 0.5 km and > the chosen 0.4 km)
        assertEquals(listOf(950.0), r.alternates.map { it.timeS })
    }

    @Test
    fun `avoid highways alternates without the fallback drop an alternate that stays on the motorway`() {
        val engine = FakeEngine { req ->
            if ("alternates" in req) trip(Triple(1, 0.1, false), Triple(10, 0.2, true), Triple(15, 6.0, false), Triple(4, 0.0, false),
                time = 900.0, alternates = listOf(
                    tripOnly(trip(Triple(1, 0.1, false), Triple(10, 3.0, true), Triple(4, 0.0, false), time = 905.0)),
                    tripOnly(trip(Triple(1, 0.1, false), Triple(10, 0.5, true), Triple(15, 6.0, false), Triple(4, 0.0, false), time = 990.0))))
            else trip(Triple(1, 0.1, false), Triple(10, 0.2, true), Triple(15, 6.0, false), Triple(4, 0.0, false), time = 900.0)
        }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways", withAlternates = true)) as PlanResult.Ok
        assertFalse(r.usedFallback)
        assertEquals(setOf("exclude_highways"), engine.requests[1]["costing_options"]!!.jsonObject["auto"]!!.jsonObject.keys - presets.everyRequest.costingOptions.keys)
        assertEquals(listOf(990.0), r.alternates.map { it.timeS }, "0.5 km is within the limit, 3 km is not")
    }

    @Test
    fun `an engine answer that cannot be read is a failed plan, not an exception`() {
        // review finding: parse errors escaped plan() as IllegalArgumentException / IllegalStateException
        for (body in listOf("not json", """{"trip":{"units":"furlongs","legs":[],"summary":{"length":1,"time":1},"locations":[]}}""", "{}")) {
            val r = RoutePlanner(FakeEngine { body }, presets).plan(RouteRequest(stops))
            r as PlanResult.Failed
            assertTrue(r.problem is RoutingProblem.EngineFailure, "$body -> ${r.problem}")
            assertEquals("The route could not be planned.", r.problem.userText)
        }
        // Avoid highways: an unreadable first answer is a failure, so the fallback is asked (as for 442)
        val engine = FakeEngine { req ->
            if ("exclude_highways" in req["costing_options"]!!.jsonObject["auto"]!!.jsonObject) "garbage"
            else trip(Triple(1, 0.1, false), Triple(4, 0.0, false))
        }
        assertTrue((RoutePlanner(engine, presets).plan(RouteRequest(stops, "avoid_highways")) as PlanResult.Ok).usedFallback)
    }

    @Test
    fun `simpler picks the fewest turns within 10 percent and 10 minutes, not beyond`() {
        fun turns(n: Int) = Array(n + 2) { i -> Triple(if (i == 0) 1 else if (i == n + 1) 4 else 10, 1.0, false) }
        fun plan(base: Double, alt: Double, mp60: Double, mp300: Double, major: Double): Pair<PlanResult.Ok, FakeEngine> {
            val engine = FakeEngine { req ->
                val auto = req["costing_options"]!!.jsonObject["auto"]!!.jsonObject
                val mp = auto["maneuver_penalty"]?.jsonPrimitive?.content
                when {
                    mp == null -> trip(*turns(10), time = base, alternates = listOf(tripOnly(trip(*turns(4), time = alt, shape = SHAPE2))))
                    "use_highways" in auto -> trip(*turns(8), time = major)
                    mp == "60" -> trip(*turns(6), time = mp60)
                    else -> trip(*turns(6), time = mp300)
                }
            }
            return (RoutePlanner(engine, presets).plan(RouteRequest(stops, "simpler")) as PlanResult.Ok) to engine
        }
        // 10 %: main 10 turns 1000 s, alternate 4 turns 1110 s (11 %: out); 6 turns 1090 s (9 %: in) picked,
        // the same count slower (1095 s) not; the major-road candidate 8 turns
        val (r, engine) = plan(1000.0, 1110.0, 1090.0, 1095.0, 1020.0)
        assertEquals(6, r.route.turnCount)
        assertEquals(1090.0, r.route.timeS)
        assertEquals(5, r.candidatesConsidered)
        assertEquals(2, engine.requests.first { "alternates" in it }["alternates"]!!.jsonPrimitive.content.toInt(), "after the decision's Fastest")
        assertEquals(0, r.chosen.routeIndex)
        assertEquals("60", r.chosen.request["costing_options"]!!.jsonObject["auto"]!!.jsonObject["maneuver_penalty"]!!.jsonPrimitive.content)
        // 10 minutes: from 8000 s, 10 % would be 800 s; the alternate 4 turns at 8650 s (+650 s) is out,
        // 6 turns at 8590 s (+590 s) in
        val (r2, _) = plan(8000.0, 8650.0, 8590.0, 8595.0, 8100.0)
        assertEquals(6, r2.route.turnCount)
        assertEquals(8590.0, r2.route.timeS)
        // within both: the alternate with 4 turns (+8 %, +480 s) is the pick
        val (r3, _) = plan(6000.0, 6480.0, 6100.0, 6100.0, 6100.0)
        assertEquals(4, r3.route.turnCount)
        assertEquals(1, r3.chosen.routeIndex)
        // batch E2: no tie check per type (the end is decided once, with Fastest); batch H: the nearest street kept
        // against the place itself
        assertEquals(TieCheckResult.KEPT, r3.tieCheck)
        assertEquals(6480.0, r3.route.timeS)
    }

    @Test
    fun `slight turns, ramps, exits, keeps, merges, continue and a new road name are not real turns`() {
        val real = setOf(10, 11, 12, 13, 14, 15, 26) // right, sharp right, U-turn right and left, sharp left, left, entering a roundabout
        for (type in ManeuverType.entries) {
            assertEquals(type.code in real, type.isRealTurn, "$type")
            val r = RoutePlanner(FakeEngine { trip(Triple(1, 0.1, false), Triple(type.code, 1.0, false), Triple(4, 0.0, false)) }, presets).plan(RouteRequest(stops))
            assertEquals(if (type.code in real) 1 else 0, (r as PlanResult.Ok).route.realTurnCount, "$type")
        }
    }

    @Test
    fun `simpler's pick is the fewest real turns, then the least time`() {
        val engine = SheetEngine { req -> when (value(auto(req), "maneuver_penalty")) { "60" -> steps(640, 2, 9); "300" -> steps(650, 2, 1); else -> steps(600, 4, 2) } }
        val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "simpler")) as PlanResult.Ok
        assertEquals(Triple(640.0, 2, 11), Triple(r.route.timeS, r.route.realTurnCount, r.route.turnCount))
    }

    @Test
    fun `the arrival side - tertiary and above only, one block at most`() {
        // batch D (next-round item 16): the side request carries street_side_cutoff tertiary (on a
        // residential street the engine ignores the side), and the side route is kept with at most
        // two more guidance instructions (and 60 s)
        val rule = presets.everyRequest.arrivalSide!!
        assertEquals("tertiary", rule.locationOptions["street_side_cutoff"]!!.jsonPrimitive.content)
        assertEquals(2, rule.maxExtraManeuvers)
        for ((extra, kept) in listOf(2 to ArrivalSideResult.SIDE, 3 to ArrivalSideResult.ASKED_KEPT)) {
            val engine = FakeEngine { req ->
                if ("preferred_side" in req["locations"]!!.jsonArray[1].jsonObject)
                    trip(Triple(1, 0.1, false), *Array(1 + extra) { Triple(10, 0.1, false) }, Triple(5, 0.0, false), time = 630.0)
                else trip(Triple(1, 0.1, false), Triple(10, 0.1, false), Triple(6, 0.0, false), time = 600.0)
            }
            val pin = listOf(stops[0], stops[1].copy(tied = false))
            val r = RoutePlanner(engine, presets).plan(RouteRequest(pin)) as PlanResult.Ok
            assertEquals(kept, r.arrivalSide, "$extra more")
            assertEquals("tertiary", engine.requests.last()["locations"]!!.jsonArray[1].jsonObject["street_side_cutoff"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `simpler does not ask for alternates with three stops`() {
        val engine = FakeEngine { trip(Triple(1, 1.0, false), Triple(4, 0.0, false)) }
        val three = stops + Stop(LatLon(40.02, -77.0), StopType.BREAK)
        RoutePlanner(engine, presets).plan(RouteRequest(three, "simpler"))
        assertTrue(engine.requests.none { "alternates" in it })
    }

    @Test
    fun `stop types and heading reach the request`() {
        val engine = FakeEngine { trip(Triple(1, 1.0, false), Triple(4, 0.0, false)) }
        val s = listOf(Stop(LatLon(40.0, -77.0), headingDeg = 57, radiusM = 60), Stop(LatLon(40.005, -77.0), StopType.THROUGH),
            Stop(LatLon(40.01, -77.0)))
        RoutePlanner(engine, presets).plan(RouteRequest(s))
        val locs = engine.requests[0]["locations"]!!.jsonArray.map { it.jsonObject }
        assertEquals("57", locs[0]["heading"]!!.jsonPrimitive.content)
        assertEquals("60", locs[0]["radius"]!!.jsonPrimitive.content)
        assertEquals("through", locs[1]["type"]!!.jsonPrimitive.content)
        assertFalse("type" in locs[2], "break is Valhalla's default and is left out, as in route_lib")
    }

    @Test
    fun `errors 170 and 171 name the stop outside the installed tiles`() {
        // tiles: only the 0.25 degree tile around the first stop
        val coverage = TileCoverage.fromTilePaths(listOf("2/000/749/212.gph"))
        for (code in listOf(170, 171)) {
            val engine = FakeEngine { throw EngineException(code, "x") }
            val first = LatLon(40.1, -76.9) // tile 749212
            val r = RoutePlanner(engine, presets, coverage).plan(RouteRequest(listOf(Stop(first), Stop(LatLon(41.2, -81.3)))))
            r as PlanResult.Failed
            val p = r.problem as RoutingProblem.OutsideInstalledMaps
            assertEquals(listOf(1), p.stopIndices, "code $code")
            // audit F89: no stop number; the session names the stop (nav Problems)
            assertEquals("A stop is outside the installed maps. Install the map of the state it is in.", p.userText)
        }
    }

    @Test
    fun `170 with every stop on installed tiles is no route, and 442 too`() {
        val coverage = TileCoverage.fromTilePaths(listOf("2/000/749/212.gph"))
        val inside = listOf(Stop(LatLon(40.1, -76.9)), Stop(LatLon(40.12, -76.92)))
        val r170 = RoutePlanner(FakeEngine { throw EngineException(170, "x") }, presets, coverage).plan(RouteRequest(inside))
        assertTrue((r170 as PlanResult.Failed).problem is RoutingProblem.NoRoute)
        // review finding: 171 with every stop on installed tiles said "outside the installed maps"
        val r171 = RoutePlanner(FakeEngine { throw EngineException(171, "No suitable edges near location") }, presets, coverage)
            .plan(RouteRequest(inside)) as PlanResult.Failed
        assertTrue(r171.problem is RoutingProblem.NoRoadNearStop, "${r171.problem}")
        assertEquals(171, r171.problem.engineCode)
        val r442 = RoutePlanner(FakeEngine { throw EngineException(442, "x") }, presets).plan(RouteRequest(inside))
        assertTrue((r442 as PlanResult.Failed).problem is RoutingProblem.NoRoute)
        val r154 = RoutePlanner(FakeEngine { throw EngineException(154, "x") }, presets).plan(RouteRequest(inside))
        assertTrue((r154 as PlanResult.Failed).problem is RoutingProblem.TooLong)
        val one = RoutePlanner(FakeEngine { error("not called") }, presets).plan(RouteRequest(inside.take(1)))
        assertEquals(RoutingProblem.NeedTwoStops, (one as PlanResult.Failed).problem)
    }

    /**
     * Batch H (docs/next-round.md, the owner's answers after batch G; route_lib test_presets
     * `test_the_place_itself_untied_is_the_last_end_and_never_wins_with_an_alley`): the nearest street is checked
     * against the place itself, untied; the place never wins with an alley or a drive-through lane in its last 300 m.
     */
    @Test
    fun `the place itself is the last end and never wins with an alley or a drive-through lane`() {
        val placeShape = io.github.spysyweeb.beamline.routing.model.Geo.encodePolyline6(listOf(LatLon(40.0, -77.0), LatLon(40.0102, -77.0)))
        data class Case(val nearTime: Double?, val nearUturn: Boolean, val placeTail: List<String>, val end: StopEnd)
        val cases = listOf(
            Case(586.6, true, listOf("road"), StopEnd.PLACE),
            Case(712.0, false, listOf("road"), StopEnd.PLACE),
            Case(711.0, false, listOf("road"), StopEnd.NEAR),
            Case(586.6, true, listOf("road", "alley"), StopEnd.NEAR),
            Case(586.6, true, listOf("drive_through", "parking_aisle"), StopEnd.NEAR),
            Case(null, false, listOf("road", "alley"), StopEnd.PLACE))
        for (c in cases) {
            var tails = 0
            val engine = object : RoutingEngine {
                override fun route(requestJson: String): String {
                    val dest = Json.parseToJsonElement(requestJson).jsonObject["locations"]!!.jsonArray[1].jsonObject
                    if ("search_filter" !in dest) return trip(Triple(1, 0.1, false), Triple(5, 0.0, false), time = 621.9, shape = placeShape)
                    val t = c.nearTime ?: throw EngineException(442, "No path could be found for input")
                    return if (c.nearUturn) trip(Triple(1, 0.1, false), Triple(13, 0.1, false), Triple(5, 0.0, false), time = t)
                    else trip(Triple(1, 0.1, false), Triple(5, 0.0, false), time = t)
                }
                override fun matrix(requestJson: String) = throw UnsupportedOperationException()
                override fun traceAttributes(requestJson: String): String {
                    tails++
                    val last = Json.parseToJsonElement(requestJson).jsonObject["shape"]!!.jsonArray.last().jsonObject
                    val atPlace = kotlin.math.abs(last["lat"]!!.jsonPrimitive.content.toDouble() - 40.0102) < 1e-6
                    val uses = if (atPlace) c.placeTail else listOf("road")
                    return """{"edges":[${uses.joinToString(",") { "{\"use\":\"$it\"}" }}]}"""
                }
            }
            val r = RoutePlanner(engine, presets).plan(RouteRequest(stops, "fastest")) as PlanResult.Ok
            assertEquals(c.end, r.ends.last().end, "$c")
            val dest = r.chosen.request["locations"]!!.jsonArray.last().jsonObject
            if (c.end == StopEnd.PLACE) {
                assertFalse("search_filter" in dest, "the place itself: no stop tie")
                assertEquals(TieCheckResult.UNTIED, r.tieCheck)
            } else {
                assertTrue("search_filter" in dest, "the nearest street, tied by rule 2")
                assertEquals(TieCheckResult.KEPT, r.tieCheck)
            }
            assertTrue(tails <= 2, "at most the place's tail and the kept end's tail: $tails")
        }
        // a map point has no list: no place end, nothing checked
        val pin = RoutePlanner(FakeEngine { trip(Triple(1, 0.1, false), Triple(5, 0.0, false)) }, presets)
            .plan(RouteRequest(listOf(stops[0], stops[1].copy(tied = false)), "fastest")) as PlanResult.Ok
        assertEquals(StopEnd.PIN, pin.ends.last().end)
        assertEquals(TieCheckResult.NOT_ASKED, pin.tieCheck)
    }

    @Test
    fun `recorded errors - Buffalo is outside, Lake Erie snaps 14 km away with a warning`() {
        val rec = Fixtures.json("reference/errors.json")["recordings"]!!.jsonArray.map { it.jsonObject }
        val engine = ReplayEngine(rec)
        val planner = RoutePlanner(engine, presets)
        fun stopsOf(id: String) = rec.first { it["id"]!!.jsonPrimitive.content == id }["request"]!!.jsonObject["locations"]!!.jsonArray
            .map { l -> Stop(LatLon(l.jsonObject["lat"]!!.jsonPrimitive.content.toDouble(), l.jsonObject["lon"]!!.jsonPrimitive.content.toDouble())) }

        val buffalo = planner.plan(RouteRequest(stopsOf("buffalo_ny"))) as PlanResult.Failed
        assertEquals(171, buffalo.problem.engineCode)
        assertTrue(buffalo.problem is RoutingProblem.OutsideInstalledMaps)

        val lake = planner.plan(RouteRequest(stopsOf("lake_erie"))) as PlanResult.Ok
        val w = lake.warnings.single() as RouteWarning.StopSnappedFar
        assertEquals(1, w.stopIndex)
        assertTrue(w.gapM in 14000.0..14200.0, "gap ${w.gapM}")
        // audit F89: no miles and no stop number here; the route sheet writes the driver's sentence (RouteChoice.farSnaps)
        assertEquals("The route reaches a stop away from the point asked for.", w.userText)
        assertEquals("The route starts away from the point asked for.", RouteWarning.StopSnappedFar(0, w.gapM).userText)

        val jamestown = planner.plan(RouteRequest(stopsOf("jamestown_ny"))) as PlanResult.Ok
        assertEquals(1, jamestown.warnings.size, "5.6 km is over the 1 km threshold of presets.json")
    }

    /**
     * Audit F90: a cut-off answer, a leg without maneuvers (or a trip without legs), is not a route: the plan fails
     * as for any answer that cannot be read (EngineFailure), never an exception out of plan().
     */
    @Test
    fun `an answer with a leg without maneuvers or without legs is a failed plan`() {
        val noManeuvers = RoutePlanner(FakeEngine { trip() }, presets).plan(RouteRequest(stops, "fastest"))
        assertTrue(noManeuvers is PlanResult.Failed, "$noManeuvers")
        assertTrue((noManeuvers as PlanResult.Failed).problem is RoutingProblem.EngineFailure, "${noManeuvers.problem}")
        val noLegs = """{"trip":{"locations":[{"lat":40.0,"lon":-77.0},{"lat":40.01,"lon":-77.0}],"units":"kilometers","legs":[],
            "summary":{"length":0.0,"time":0}}}"""
        val r = RoutePlanner(FakeEngine { noLegs }, presets).plan(RouteRequest(stops, "fastest"))
        assertTrue(r is PlanResult.Failed && r.problem is RoutingProblem.EngineFailure, "$r")
        val e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            io.github.spysyweeb.beamline.routing.valhalla.ValhallaResponses.parseRoute(trip())
        }
        assertEquals("leg 1 of the trip has no maneuvers", e.message)
    }

    // ---------------------------------------------------------------- the route sheet (planSheet; the same in Python: test_presets.py SheetRule)

    /** Answers route and trace_attributes from functions of the parsed request (no trace answer: the call fails); [asked] holds both in order. */
    private class SheetEngine(val trace: String? = null, val answer: (JsonObject) -> String) : RoutingEngine {
        val asked = mutableListOf<JsonObject>()
        override fun route(requestJson: String) = answer(Json.parseToJsonElement(requestJson).jsonObject.also { asked += it })
        override fun matrix(requestJson: String) = throw UnsupportedOperationException()
        override fun traceAttributes(requestJson: String): String {
            asked += Json.parseToJsonElement(requestJson).jsonObject
            return trace ?: throw EngineException(null, "no match")
        }
    }

    private fun auto(req: JsonObject) = req["costing_options"]!!.jsonObject["auto"]!!.jsonObject

    private fun value(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.content

    /** A route of [time] seconds with [n] instructions and, after them, one per (km, "highway" or "toll") of [flagged]; it arrives with type [last]. */
    private fun way(time: Int, n: Int, vararg flagged: Pair<Double, String>, last: Int = 4, cost: Int = time, shape: String = SHAPE): String {
        fun man(type: Int, km: Double, flag: String? = null) =
            """{"type":$type,"instruction":"x","length":$km,"time":10,"begin_shape_index":0,"end_shape_index":1${flag?.let { ",\"$it\":true" }.orEmpty()}}"""
        val mans = listOf(man(1, 0.1)) + List(n) { man(10, 1.0) } + flagged.map { (km, flag) -> man(10, km, flag) } + man(last, 0.0)
        return answer(time, 0.1 + n + flagged.sumOf { it.first }, mans, cost, shape)
    }

    /** A route of [time] seconds with [real] right turns and [other] instructions that are no real turn. */
    private fun steps(time: Int, real: Int, other: Int): String {
        val types = listOf(1) + List(real) { 10 } + List(other) { 8 } + 4
        return answer(time, types.size.toDouble(), types.map { """{"type":$it,"instruction":"x","length":1.0,"time":10,"begin_shape_index":0,"end_shape_index":1}""" }, time, SHAPE)
    }

    private fun answer(time: Int, km: Double, mans: List<String>, cost: Int, shape: String): String {
        return """{"trip":{"locations":[{"lat":40.0,"lon":-77.0},{"lat":40.01,"lon":-77.0}],"units":"kilometers",
            "legs":[{"maneuvers":[${mans.joinToString(",")}],"summary":{"length":$km,"time":$time},"shape":${JsonPrimitive(shape)}}],
            "summary":{"length":$km,"time":$time,"cost":$cost}}}"""
    }

    private fun noPath(): Nothing = throw EngineException(442, "No path could be found for input")

    /** Answers the plain request and the set's four requests (null: no path); the first of them also with [alternates]. */
    private fun pool(first: String, p60: String? = null, p300: String? = null, major: String? = null, alternates: List<String> = emptyList()): (JsonObject) -> String = { req ->
        val o = auto(req)
        val out = when {
            value(o, "use_highways") == "1.0" -> major
            value(o, "maneuver_penalty") == "60" -> p60
            "maneuver_penalty" in o -> p300
            "alternates" in req && alternates.isNotEmpty() -> first.dropLast(1) + alternates.joinToString(",", ",\"alternates\":[", "]}")
            else -> first
        }
        out ?: noPath()
    }

    private fun sheet(vararg options: String, answer: (JsonObject) -> String) =
        RoutePlanner(SheetEngine(answer = answer), presets).planSheet(RouteRequest(stops), options.toSet()) as SheetResult.Ok

    /** Time and instructions of the Fastest card, the same of the Simpler card, one card? */
    private fun read(s: SheetResult.Ok) = Triple(s.fastest.route.timeS to s.fastest.route.turnCount, s.simpler.route.timeS to s.simpler.route.turnCount, s.oneCard)

    @Test
    fun `the sheet's Fastest is the quickest member of the set`() {
        val s = sheet(answer = pool(way(600, 3), way(540, 7)))
        assertEquals(Triple(540.0 to 7, 540.0 to 7, true), read(s), "600 s is past 10 % of 540 s")
        assertSame(s.fastest, s.simpler)
        assertEquals(listOf(2, 2), listOf(s.setSize, s.fastest.candidatesConsidered))
    }

    @Test
    fun `a Simpler card needs a lower count`() {
        for ((other, simpler, one) in listOf(Triple(590 to 7, 540.0 to 7, true), Triple(580 to 4, 580.0 to 4, false), Triple(600 to 4, 540.0 to 7, true))) {
            assertEquals(Triple(540.0 to 7, simpler, one), read(sheet(answer = pool(way(540, 7), way(other.first, other.second)))), "$other")
        }
    }

    /** Time, real turns and instructions of the Fastest card, the same of the Simpler card, one card? */
    private fun turns(s: SheetResult.Ok) = listOf(s.fastest, s.simpler).map { Triple(it.route.timeS, it.route.realTurnCount, it.route.turnCount) } to s.oneCard

    @Test
    fun `Simpler never has more real turns than Fastest`() {
        val fast = Triple(600.0, 3, 9)
        assertEquals(listOf(fast, fast) to true, turns(sheet(answer = pool(steps(600, 3, 6), steps(620, 4, 2)))), "6 instructions against 9, but 4 real turns against 3")
        assertEquals(listOf(fast, Triple(620.0, 2, 11)) to false, turns(sheet(answer = pool(steps(600, 3, 6), steps(620, 2, 9)))), "one real turn fewer, whatever the instructions")
    }

    @Test
    fun `equal real turns is one card`() {
        val fast = Triple(600.0, 3, 9)
        assertEquals(listOf(fast, fast) to true, turns(sheet(answer = pool(steps(600, 3, 6), steps(620, 3, 2)))))
        assertEquals(listOf(fast, Triple(620.0, 2, 10)) to false, turns(sheet(answer = pool(steps(600, 3, 6), steps(630, 2, 1), steps(620, 2, 8)))), "equal real turns: the least time")
        val even = Triple(600.0, 2, 8)
        assertEquals(listOf(even, even) to true, turns(sheet(answer = pool(steps(600, 3, 1), steps(600, 2, 6)))), "Fastest, equal times: fewer real turns")
    }

    @Test
    fun `with min_maneuvers the sheet still counts every instruction`() {
        val older = PresetSet.parse(resourceText("presets.json").replace("\"select\": \"min_turns\"", "\"select\": \"min_maneuvers\""))
        fun sheet(answer: (JsonObject) -> String) = RoutePlanner(SheetEngine(answer = answer), older).planSheet(RouteRequest(stops), emptySet()) as SheetResult.Ok
        assertEquals(listOf(Triple(600.0, 3, 9), Triple(620.0, 4, 6)) to false, turns(sheet(pool(steps(600, 3, 6), steps(620, 4, 2)))))
        val even = Triple(600.0, 4, 6)
        assertEquals(listOf(even, even) to true, turns(sheet(pool(steps(600, 3, 6), steps(600, 4, 2)))), "Fastest, equal times: fewer instructions")
    }

    @Test
    fun `the limit is ten percent of Fastest and never more than 600 s`() {
        for ((time, one) in listOf(7650 to true, 7590 to false)) {
            assertEquals(one, sheet(answer = pool(way(7000, 7), way(time, 4))).oneCard, "$time s against 7000 s")
        }
    }

    @Test
    fun `equal times go to the lower count, then the earlier member`() {
        val quick = sheet(answer = pool(way(540, 7), way(540, 5), way(540, 5), way(580, 5)))
        assertEquals(Triple(540.0 to 5, 540.0 to 5, true), read(quick), "equal times: the lower count")
        assertEquals("60", value(auto(quick.fastest.chosen.request), "maneuver_penalty"), "equal both: the earlier member")
        // and for Simpler equal counts go to the least time, then the earlier member
        val few = sheet(answer = pool(way(540, 7), way(580, 4), way(570, 4), way(570, 4)))
        assertEquals(Triple(540.0 to 7, 570.0 to 4, false), read(few), "equal counts: the least time")
        assertEquals("300", value(auto(few.simpler.chosen.request), "maneuver_penalty"), "equal both: the earlier member")
    }

    @Test
    fun `the ends are decided once with the plain request`() {
        // the nearest street is too slow; the place itself is reached from its left, or by the side route
        val answer = { req: JsonObject ->
            val stop = req["locations"]!!.jsonArray[1].jsonObject
            if ("search_filter" in stop) way(712, 1, last = 5) else way(620, 1, last = if ("preferred_side" in stop) 5 else 6)
        }
        val request = RouteRequest(listOf(stops[0], stops[1].copy(pointOfInterest = true)))
        val (plain, engine) = List(2) { SheetEngine(answer = answer) }
        val fast = RoutePlanner(plain, presets).plan(request, presets.compose("fastest", emptySet())) as PlanResult.Ok
        val s = RoutePlanner(engine, presets).planSheet(request, emptySet()) as SheetResult.Ok
        for (card in listOf(s.fastest, s.simpler)) {
            assertEquals(TieCheckResult.UNTIED, card.tieCheck)
            assertEquals(ArrivalSideResult.SIDE, card.arrivalSide)
            assertEquals(fast.ends, card.ends)
            assertEquals(engine.asked.size, card.engineCalls)
        }
        val n = plain.asked.size
        assertEquals(plain.asked, engine.asked.take(n), "first what the Fastest type alone asks: the decision, Fastest's route in it")
        val end = fast.chosen.request["locations"]!!.jsonArray
        assertTrue("preferred_side" in end[1].jsonObject)
        assertEquals(List(4) { end }, engine.asked.drop(n).map { it["locations"] }, "the set: four requests to the decided end")
        assertEquals(engine.asked.size, engine.asked.toSet().size, "none is asked twice")
    }

    @Test
    fun `the way into a lot is decided for the whole set`() {
        val points = listOf(LatLon(40.0, -77.0), LatLon(40.0027, -77.0), LatLon(40.0027, -76.9993), LatLon(40.0027, -76.99883))
        val lotShape = io.github.spysyweeb.beamline.routing.model.Geo.encodePolyline6(points)
        val edges = listOf("road", "service_road", "parking_aisle").mapIndexed { i, use -> """{"use":"$use","begin_shape_index":$i,"end_shape_index":${i + 1}}""" }
        val trace = JsonObject(mapOf("edges" to Json.parseToJsonElement("$edges"), "shape" to JsonPrimitive(lotShape))).toString()
        // with the first way in closed another one is faster and costs hardly more
        val answer = { req: JsonObject -> if ("exclude_polygons" in req) way(193, 1, cost = 389, shape = lotShape) else way(211, 1, cost = 374, shape = lotShape) }
        val request = RouteRequest(listOf(stops[0], Stop(points.last(), tied = false, end = StopEnd.LOT, fixed = true)))
        val fast = RoutePlanner(SheetEngine(trace, answer), presets).plan(request, presets.compose("fastest", emptySet())) as PlanResult.Ok
        val engine = SheetEngine(trace, answer)
        val s = RoutePlanner(engine, presets).planSheet(request, emptySet()) as SheetResult.Ok
        assertEquals(1, s.fastest.ends[1].entry.size)
        assertEquals(fast.ends, s.fastest.ends)
        assertEquals(List(4) { fast.chosen.request["exclude_polygons"] }, engine.asked.takeLast(4).map { it["exclude_polygons"] }, "the set leaves the first way in out")
    }

    @Test
    fun `an avoided road moves the whole set`() {
        val main = pool(way(600, 3, 5.0 to "highway"), way(620, 1, 5.0 to "highway"))
        fun answer(km: Double): (JsonObject) -> String {
            val other = pool(way(700, 4, km to "highway"), way(720, 1, 0.2 to "highway"))
            return { req -> (if ("exclude_highways" in auto(req)) main else other)(req) }
        }
        val moved = sheet("avoid_highways", answer = answer(0.4))
        assertEquals(Triple(700.0 to 5, 720.0 to 2, false), read(moved))
        for (card in listOf(moved.fastest, moved.simpler)) {
            assertTrue(card.usedFallback)
            assertFalse(card.noRouteFallback)
            assertTrue(card.warnings.isEmpty(), "${card.warnings}")
        }
        val stays = sheet("avoid_highways", answer = answer(5.0))
        assertEquals(Triple(600.0 to 4, 620.0 to 2, false), read(stays), "no less motorway: the first set stays")
        assertFalse(stays.fastest.usedFallback || stays.simpler.usedFallback)
    }

    @Test
    fun `Simpler may not use more of the avoided road`() {
        for ((km, one) in listOf(3.0 to true, 0.4 to false)) {
            val s = sheet("avoid_highways", answer = pool(way(600, 5), way(610, 1, km to "highway")))
            assertEquals(one, s.oneCard, "$km km; the limit is 0.5 km")
            assertFalse(s.fastest.usedFallback)
        }
        assertFalse(sheet(answer = pool(way(600, 5), way(610, 1, 3.0 to "highway"))).oneCard, "without the option any road will do")
    }

    @Test
    fun `Simpler may use the avoided road up to the limit, or 250 m more than a Fastest beyond it`() {
        val fives = arrayOf(5.0 to "highway")
        for ((own, km, one) in listOf(Triple(emptyArray(), 0.5009, false), Triple(emptyArray(), 0.5011, true), Triple(fives, 5.25, false), Triple(fives, 5.251, true))) {
            val s = sheet("avoid_highways", answer = pool(way(600, 5, *own), way(610, 1, km to "highway")))
            assertEquals(one, s.oneCard, "$km km; the limit is 0.5 km, Fastest uses ${own.sumOf { it.first }} km")
            assertFalse(s.fastest.usedFallback, "the fallback pool has no less of that road")
        }
    }

    /** Answers with [first] while an option excludes its road, with [fallback] to the fallback requests; each a [pool]. */
    private fun sets(first: (JsonObject) -> String, fallback: (JsonObject) -> String): (JsonObject) -> String = { req ->
        (if (listOf("exclude_highways", "exclude_tolls").any { it in auto(req) }) first else fallback)(req)
    }

    /** Time, metres of [flag] and "from the fallback requests?" of the Fastest card, the same of the Simpler card. */
    private fun road(s: SheetResult.Ok, flag: RoadFlag) = listOf(s.fastest, s.simpler).map { Triple(it.route.timeS, it.route.flaggedM(flag), it.usedFallback) }

    @Test
    fun `from a start on an avoided road Fastest uses at most 250 m more of it than its own route`() {
        val own = way(900, 4, 0.7 to "highway")
        val quick = way(600, 4, 8.0 to "highway")
        val same = sheet("avoid_highways", answer = sets(pool(own, quick), pool(own, quick)))
        assertEquals(List(2) { Triple(900.0, 700.0, false) }, road(same, RoadFlag.HIGHWAY), "the quicker one with 8 km is on no card")
        assertEquals(true to 2, same.oneCard to same.setSize, "the same route from both kinds of request counts once")
        val other = sheet("avoid_highways", answer = sets(pool(way(900, 4, 5.0 to "highway"), quick),
            pool(way(1000, 4, 0.7 to "highway"), way(610, 4, 6.0 to "highway"))))
        assertEquals(List(2) { Triple(1000.0, 700.0, true) }, road(other, RoadFlag.HIGHWAY), "its own route is the fallback's, with less motorway")
        assertEquals(4, other.setSize)
        for ((km, time) in listOf(0.95 to 800.0, 0.951 to 900.0)) {
            val s = sheet("avoid_highways", answer = sets(pool(own, quick, way(800, 4, km to "highway")), pool(own)))
            assertEquals(time, s.fastest.route.timeS, "0.7 km and 250 m: $km km")
        }
    }

    @Test
    fun `only a road that cannot be avoided gives 250 m`() {
        fun check(flag: String, own: Double, quick: Double, allowed: Boolean) {
            val a = way(900, 4, own to flag)
            val s = sheet("avoid_${flag}s", answer = sets(pool(a, way(600, 4, quick to flag)), pool(a)))
            assertEquals((if (allowed) 600.0 else 900.0) to true, s.fastest.route.timeS to s.oneCard, "$flag: its own route uses $own km, the quicker one $quick km")
        }
        // as doubles 1.757 + 0.25 < 2.007
        for ((own, quick, allowed) in listOf(Triple(0.4, 0.5009, true), Triple(0.4, 0.5011, false), Triple(0.5, 0.6, false), Triple(1.757, 2.007, true), Triple(1.757, 2.008, false)))
            check("highway", own, quick, allowed)
        for ((own, quick, allowed) in listOf(Triple(0.0, 0.0009, true), Triple(0.0, 0.0011, false), Triple(0.0, 0.2, false), Triple(2.0, 2.25, true), Triple(2.0, 2.251, false)))
            check("toll", own, quick, allowed)
    }

    @Test
    fun `a route of the first requests can be Fastest beside the fallback`() {
        val first = pool(way(900, 4, 5.0 to "highway"), way(600, 4, 8.0 to "highway"), way(800, 4, 0.4 to "highway"))
        val other = pool(way(1000, 4, 0.7 to "highway"), way(850, 1, 0.3 to "highway"))
        val s = sheet("avoid_highways", answer = sets(first, other))
        assertEquals(listOf(Triple(800.0, 400.0, false), Triple(850.0, 300.0, true)), road(s, RoadFlag.HIGHWAY))
        assertEquals(false to 5, s.oneCard to s.setSize)
        assertFalse(s.simpler.noRouteFallback)
        assertTrue(s.simpler.warnings.isEmpty(), "${s.simpler.warnings}")
    }

    @Test
    fun `the same line told with fewer real turns is not lost`() {
        val over = pool(way(600, 5, 8.0 to "highway"))
        val (more, fewer) = steps(850, 4, 1) to steps(850, 3, 2) // one time, length and line
        val (quick, few) = Triple(800.0, 6, 6) to Triple(850.0, 3, 5)
        val simpler = sheet("avoid_highways", answer = sets(over, pool(steps(800, 6, 0), more, fewer)))
        assertEquals(listOf(quick, few) to false, turns(simpler), "Simpler: the copy with fewer real turns")
        assertEquals(3, simpler.setSize, "the line counts once")
        assertEquals(listOf(few, few) to true, turns(sheet("avoid_highways", answer = sets(over, pool(more, fewer)))), "Fastest, equal times: fewer real turns")
    }

    @Test
    fun `the same line told with less of the avoided road is not lost`() {
        val one = 1.0 to "highway" // one time, length and line
        val own = sheet("avoid_highways", answer = sets(pool(way(900, 0, one, one, one, one, one)), pool(way(900, 4, one))))
        assertEquals(List(2) { Triple(900.0, 1000.0, true) }, road(own, RoadFlag.HIGHWAY), "its own route is the copy with less motorway")
        assertEquals(1, own.setSize, "the line counts once")
    }

    @Test
    fun `Simpler is measured from that Fastest`() {
        val own = way(1000, 5, 5.0 to "highway")
        val quick = way(600, 5, 8.0 to "highway")
        for ((time, km, one) in listOf(Triple(980, 0.0, false), Triple(995, 0.0, true), Triple(950, 3.25, false), Triple(950, 3.251, true), Triple(950, 5.0, true))) {
            val s = sheet("avoid_highways", answer = sets(pool(own, quick, way(900, 5, 3.0 to "highway"), way(time, 1, km to "highway")), pool(own)))
            assertEquals(900.0 to one, s.fastest.route.timeS to s.oneCard, "$time s, $km km: at most 10 % over 900 s, not over 600 s, and 250 m more motorway than 3 km")
        }
    }

    @Test
    fun `a route quicker than Fastest is not Simpler either`() {
        val own = way(1000, 5, 5.0 to "highway")
        for ((time, one) in listOf(800 to true, 899 to true, 900 to false, 950 to false)) {
            val s = sheet("avoid_highways", answer = sets(pool(own, way(900, 5, 5.25 to "highway"), way(time, 1, 5.5 to "highway")), pool(own)))
            assertEquals(Triple(900.0, if (one) 900.0 else time.toDouble(), one), Triple(s.fastest.route.timeS, s.simpler.route.timeS, s.oneCard),
                "$time s with 5.5 km: 250 m more than Fastest, but 500 m more than its own route")
        }
    }

    @Test
    fun `the same holds for a toll road, which has no limit of its own`() {
        val turns = pool(way(900, 4, 2.0 to "toll"), way(600, 4, 30.0 to "toll"), way(950, 1, 2.0 to "toll"), way(940, 0, 2.5 to "toll"))
        val engine = SheetEngine(answer = turns)
        val start = RoutePlanner(engine, presets).planSheet(RouteRequest(stops), setOf("avoid_tolls")) as SheetResult.Ok
        assertEquals(listOf(Triple(900.0, 2000.0, false), Triple(950.0, 2000.0, false)), road(start, RoadFlag.TOLL), "a start on it")
        assertTrue(engine.asked.none { "costing_options" in it && "use_tolls" in auto(it) }, "a toll road asks no fallback")
        for (trip in listOf(stops, listOf(stops[0], stops[1].copy(tied = false), stops[0]))) { // an end on it, a stop on it
            val s = RoutePlanner(SheetEngine(answer = sets({ noPath() }, turns)), presets).planSheet(RouteRequest(trip), setOf("avoid_tolls")) as SheetResult.Ok
            assertEquals(listOf(Triple(900.0, 2000.0, true), Triple(950.0, 2000.0, true)), road(s, RoadFlag.TOLL))
            for (card in listOf(s.fastest, s.simpler)) {
                assertEquals("No route to this place avoids toll roads. This route uses them.", card.warnings.filterIsInstance<RouteWarning.OptionFallback>().single().userText)
            }
        }
    }

    @Test
    fun `with two options each road has its own bound`() {
        for ((road, over) in listOf((0.7 to "highway") to (0.2 to "toll"), (2.0 to "toll") to (0.6 to "highway"))) {
            val own = way(900, 4, road)
            val first = pool(own, way(600, 4, road, over), way(700, 4, 8.0 to road.second), way(920, 1, over))
            val s = sheet("avoid_highways", "avoid_tolls", answer = sets(first, pool(own)))
            assertEquals(listOf(900.0, 900.0), listOf(s.fastest, s.simpler).map { it.route.timeS }, "its own route uses $road alone: $over is over that road's limit")
        }
    }

    @Test
    fun `within the limit or without the option the quickest stays`() {
        val engine = SheetEngine(answer = pool(way(700, 4), way(600, 4, 0.4 to "highway"), way(650, 1, 0.5 to "highway")))
        val within = RoutePlanner(engine, presets).planSheet(RouteRequest(stops), setOf("avoid_highways")) as SheetResult.Ok
        assertEquals(listOf(Triple(600.0, 400.0, false), Triple(650.0, 500.0, false)), road(within, RoadFlag.HIGHWAY), "more than its own route's none, but within 0.5 km")
        assertTrue(engine.asked.none { "costing_options" in it && value(auto(it), "use_highways") in listOf("0", "0.0") }, "nothing more is asked")
        val roads = pool(way(900, 4, 0.7 to "highway"), way(600, 4, 8.0 to "highway", 3.0 to "toll"), way(650, 1, 20.0 to "highway"))
        assertEquals(listOf(Triple(600.0, 8000.0, false), Triple(650.0, 20000.0, false)), road(sheet(answer = roads), RoadFlag.HIGHWAY), "no option: any road will do")
    }

    @Test
    fun `every request failing is the no-route fallback with its warning`() {
        val other = pool(way(600, 5, 2.0 to "toll"), way(610, 1))
        val s = sheet("avoid_tolls", answer = { req -> if ("exclude_tolls" in auto(req)) noPath() else other(req) })
        assertEquals(Triple(600.0 to 6, 610.0 to 1, false), read(s))
        for ((card, used, uses) in listOf(Triple(s.fastest, setOf(RoadFlag.TOLL), " This route uses them."), Triple(s.simpler, emptySet(), ""))) {
            assertTrue(card.usedFallback && card.noRouteFallback)
            val w = card.warnings.single() as RouteWarning.OptionFallback
            assertEquals("No route to this place avoids toll roads.$uses", w.userText)
            assertEquals(used, w.used)
        }
        // no route at all: the failure the Simpler type's plan gives
        val coverage = TileCoverage.fromTilePaths(listOf("2/000/749/212.gph"))
        for (code in listOf(442, 171)) for (options in listOf(emptySet(), setOf("avoid_tolls"))) {
            fun planner() = RoutePlanner(SheetEngine { throw EngineException(code, "x") }, presets, coverage)
            val failed = planner().planSheet(RouteRequest(stops), options) as SheetResult.Failed
            assertEquals("${planner().plan(RouteRequest(stops), presets.compose("simpler", options))}", "${failed.result}", "$code $options")
        }
        assertEquals(PlanResult.Failed(RoutingProblem.NeedTwoStops, 0),
            (RoutePlanner(SheetEngine { error("not called") }, presets).planSheet(RouteRequest(stops.take(1)), emptySet()) as SheetResult.Failed).result)
    }

    @Test
    fun `a card that is the main route of its request guides with the request without alternates`() {
        val fast = RoutePlanner(SheetEngine(answer = pool(way(600, 5))), presets).plan(RouteRequest(stops)) as PlanResult.Ok
        val s = sheet(answer = pool(way(600, 5), alternates = listOf(way(650, 6), way(610, 2))))
        assertEquals(Triple(600.0 to 5, 610.0 to 2, false), read(s))
        assertEquals(fast.chosen, s.fastest.chosen, "Fastest's own plain request")
        assertEquals(2, s.simpler.chosen.routeIndex)
        assertEquals(JsonObject(fast.chosen.request + ("alternates" to JsonPrimitive(2))), s.simpler.chosen.request)
    }

    @Test
    fun `a sheet plan asks nothing the Simpler type does not ask today`() {
        val normal = pool(way(600, 5), way(610, 4), way(620, 3), way(630, 2), alternates = listOf(way(605, 4)))
        val motorway = pool(way(600, 3, 5.0 to "highway"), way(620, 1, 5.0 to "highway"))
        val cases = listOf<Triple<String, Set<String>, (JsonObject) -> String>>(
            Triple("no options", emptySet(), normal),
            Triple("the fallback set for its motorway", setOf("avoid_highways")) { req -> (if ("exclude_highways" in auto(req)) motorway else normal)(req) },
            Triple("the fallback set for no route", setOf("avoid_tolls")) { req -> if ("exclude_tolls" in auto(req)) noPath() else normal(req) },
            Triple("no route at all", setOf("avoid_highways", "avoid_tolls")) { noPath() })
        for ((name, options, answer) in cases) {
            val (simpler, engine) = List(2) { SheetEngine(answer = answer) }
            RoutePlanner(simpler, presets).plan(RouteRequest(stops), presets.compose("simpler", options))
            RoutePlanner(engine, presets).planSheet(RouteRequest(stops), options)
            assertEquals(simpler.asked, engine.asked, "$name: the same requests in the same order")
        }
    }

    @Test
    fun `a sheet plan stops between two requests once its caller no longer wants it`() {
        // a point of interest in no known lot: the ends' probes and tail walks are asked too
        val request = RouteRequest(listOf(stops[0], stops[1].copy(pointOfInterest = true)))
        val answer = { _: JsonObject -> way(600, 3) }
        val whole = SheetEngine(answer = answer).also { RoutePlanner(it, presets).planSheet(request, emptySet()) }.asked
        assertTrue(whole.any { "shape" in it } && whole.count { "locations" in it } > 4, "both kinds of request")
        for (n in whole.indices) {
            val engine = SheetEngine(answer = answer)
            assertThrows(CancellationException::class.java) { RoutePlanner(engine, presets).planSheet(request, emptySet()) { engine.asked.size < n } }
            assertEquals(whole.take(n), engine.asked, "nothing after request $n")
        }
    }
}
