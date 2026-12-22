package io.github.spysyweeb.beamline.feature.drive

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.model.SavedKind
import io.github.spysyweeb.beamline.api.model.SavedPlace
import io.github.spysyweeb.beamline.api.nav.FarSnap
import io.github.spysyweeb.beamline.api.nav.Origin
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.RouteOptions
import io.github.spysyweeb.beamline.api.nav.RouteTypeInfo
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.feature.drive.Exit24.choice
import io.github.spysyweeb.beamline.feature.drive.Exit24.choosing
import io.github.spysyweeb.beamline.feature.drive.Exit24.downsDrive
import io.github.spysyweeb.beamline.feature.drive.Exit24.fastest
import io.github.spysyweeb.beamline.feature.drive.Exit24.fastestOnly
import io.github.spysyweeb.beamline.feature.drive.Exit24.present
import io.github.spysyweeb.beamline.feature.drive.Exit24.sheetz
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Rules D4, D5, C1, C6, the route sheet and the stops editor; the saved-Home test of docs/architecture-saved-places.md 5.7. */
class RouteSheetPresentTest {

    private val simpler = choice(2, listOf("simpler"), lengthM = 5200.0, timeS = 420.0, hasTolls = true, hasHighways = false, via = listOf("US 20"))

    private fun sheet(trip: TripState, locationAllowed: Boolean = true) = present(trip, locationAllowed = locationAllowed).planning!!

    @Test
    fun `route cards in choice order with merged labels and every text`() {
        val s = sheet(choosing(choices = listOf(fastestOnly, simpler), selected = 1))
        assertEquals(
            listOf(
                RouteCardUi(1, "Fastest", "6 min", "3.3 mi", "Arrive 3:36 PM", "via I 90, US 19", listOf("Highways"), selected = true),
                // P23: the cards read "6 min" and "7 min", so the slower one says "+1 min"
                RouteCardUi(2, "Simpler", "7 min", "3.2 mi", "Arrive 3:37 PM", "via US 20", listOf("Tolls"), selected = false, slowerText = "+1 min"),
            ),
            s.cards,
        )
        val both = sheet(choosing(choices = listOf(choice(3, listOf("fastest"), hasTolls = true, hasHighways = true, via = emptyList()))))
        assertEquals(listOf("Tolls", "Highways"), both.cards.single().notes)
        assertNull(both.cards.single().viaText)
        val none = sheet(choosing(choices = listOf(choice(4, listOf("fastest"), hasHighways = false))))
        assertEquals(emptyList<String>(), none.cards.single().notes)
    }

    /** Play test P23: "+N min" counts the minutes the cards show (rounded to the nearest minute), not raw seconds. */
    @Test
    fun `a card a minute slower by the times shown says +1 min`() {
        fun slower(fastS: Double, slowS: Double): Pair<String?, String?> {
            val s = sheet(choosing(choices = listOf(fastestOnly.copy(timeS = fastS), simpler.copy(timeS = slowS)), selected = 1))
            return s.cards.first { it.choiceId == 1L }.slowerText to s.cards.first { it.choiceId == 2L }.slowerText
        }
        // "6 min" and "7 min" (50 s apart)
        assertEquals(null to "+1 min", slower(370.0, 420.0))
        // "1 h 58 min" and "1 h 59 min" (32 s apart)
        assertEquals(null to "+1 min", slower(7079.0, 7111.0))
        // "1 h 58 min" and "2 h" (89 s apart): two minutes as read, not one
        assertEquals(null to "+2 min", slower(7100.0, 7189.0))
        // both "6 min": nothing
        assertEquals(null to null, slower(370.0, 380.0))
    }

    /** The cards come together when all routes are found: until then the sheet has none and says "Finding routes...". */
    @Test
    fun `with no card yet the sheet says Finding routes`() {
        fun findingRoutes(s: RouteSheetUi) = s.busy && s.cards.isEmpty() && s.problem == null   // RouteSheet's NoticePart
        val planning = sheet(choosing(phase = Phase.PLANNING, choices = emptyList(), selected = null))
        assertTrue(findingRoutes(planning))
        assertFalse(planning.canStart)
        val found = sheet(choosing(choices = listOf(fastestOnly, simpler), selected = 1))
        assertFalse(findingRoutes(found))
        assertFalse(found.busy)
        assertTrue(found.canStart)
    }

    @Test
    fun `plus N min stands only on the slower card`() {
        val s = sheet(choosing(choices = listOf(fastestOnly, simpler), selected = 1))
        assertEquals(listOf("Fastest" to null, "Simpler" to "+1 min"), s.cards.map { it.labels to it.slowerText })
        // chosen or not, the slower card keeps it
        assertEquals(listOf(null, "+1 min"), sheet(choosing(choices = listOf(fastestOnly, simpler), selected = 2)).cards.map { it.slowerText })
    }

    /** Play tests P19, P20: below full height the sheet says where the preview starts and how many stops come before the destination. */
    @Test
    fun `a trip from a chosen start says so below full height`() {
        val swapped = Place("Your starting point", GeoPoint(42.0402, -80.0951), PlaceSource.MAP_PIN, subtitle = "Where you were when you swapped")
        val fromDowns = sheet(choosing(origin = Origin.FromPlace(downsDrive), stops = listOf(TripStop(sheetz), TripStop(swapped))))
        assertEquals("From Downs Drive · 1 stop", fromDowns.contextLine)
        // the note above Start stays as it was
        assertEquals("Guidance starts from where you are.", fromDowns.startNote)
        val plain = sheet(choosing())
        assertNull(plain.contextLine)
        assertNull(plain.startNote)
        val zoo = TripStop(Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH))
        assertEquals("2 stops", sheet(choosing(stops = listOf(TripStop(sheetz), zoo, TripStop(downsDrive)))).contextLine)
        // a reached stop is not counted; a chosen start alone says only where it is
        assertEquals("From Downs Drive", sheet(choosing(origin = Origin.FromPlace(downsDrive), stops = listOf(TripStop(sheetz, reached = true), TripStop(downsDrive)))).contextLine)
    }

    @Test
    fun `labels follow the offered types' order in the choice and their labels`() {
        val s = sheet(choosing(choices = listOf(choice(5, listOf("fastest", "simpler")))))
        assertEquals("Fastest · Simpler", s.cards.single().labels)
    }

    @Test
    fun `Eco is never shown (D5)`() {
        // presets.json offers Fastest and Simpler (Shortest left in batch D); Eco is offered = false and so not in offeredTypes
        val withEco = choice(6, listOf("fastest", "eco"))
        val onlyEco = choice(7, listOf("eco"))
        val s = sheet(choosing(choices = listOf(withEco, onlyEco, simpler), selected = 6))
        assertEquals(listOf("Fastest", "Simpler"), s.cards.map { it.labels })
        assertTrue(s.cards.none { it.labels.contains("Eco", ignoreCase = true) })
        // even if the session listed it among the offered types under another label, an id not offered never shows
        val offeredNoEco = listOf(RouteTypeInfo("fastest", "Fastest"))
        assertEquals(listOf("Fastest"), sheet(choosing(choices = listOf(withEco, onlyEco), offeredTypes = offeredNoEco)).cards.map { it.labels })
    }

    @Test
    fun `Start is blocked without precise location, with the reason, Simulate stays possible`() {
        val trip = choosing()
        val allowed = sheet(trip, locationAllowed = true)
        assertTrue(allowed.canStart)
        assertNull(allowed.startBlockedText)
        val blocked = sheet(trip, locationAllowed = false)
        assertFalse(blocked.canStart)
        assertEquals("Allow precise location to start guidance", blocked.startBlockedText)
        // a route is still chosen and nothing is busy: the overflow menu's "Simulate drive" can start it
        assertTrue(blocked.cards.single().selected)
        assertFalse(blocked.busy)
    }

    @Test
    fun `Start needs a chosen route, CHOOSING and nothing replanning (D4)`() {
        assertFalse(sheet(choosing(selected = null)).canStart)
        assertNull(sheet(choosing(selected = null), locationAllowed = false).startBlockedText) // no route chosen: not off for that
        assertFalse(sheet(choosing(phase = Phase.PLANNING)).canStart)
        assertFalse(sheet(choosing(replanning = true)).canStart)
        assertFalse(sheet(choosing(selected = 99)).canStart) // not one of the cards
    }

    @Test
    fun `busy while planning and while replanning (D7)`() {
        assertTrue(sheet(choosing(phase = Phase.PLANNING, choices = emptyList())).busy)
        assertTrue(sheet(choosing(replanning = true)).busy)
        assertFalse(sheet(choosing()).busy)
        assertTrue(present(choosing(replanning = true), stopsEditorOpen = true).stopsEditor!!.busy)
    }

    @Test
    fun `problem, retry and the chosen route's warnings`() {
        val failed = sheet(choosing(choices = emptyList(), problem = TripProblem(ProblemKind.NO_ROUTE, "No route found.", canRetry = true)))
        assertEquals("No route found.", failed.problem)
        assertTrue(failed.canRetry)
        assertTrue(failed.cards.isEmpty())
        assertFalse(failed.canStart)
        val warn = "The route reaches stop 2 0.9 mi from the point you chose."
        val s = sheet(choosing(choices = listOf(choice(1, listOf("fastest"), warnings = listOf(warn)), simpler), selected = 1))
        assertEquals(listOf(warn), s.warnings)
        assertEquals(emptyList<String>(), sheet(choosing(choices = listOf(choice(1, listOf("fastest"), warnings = listOf(warn)), simpler), selected = 2)).warnings)
        assertNull(s.problem)
        assertFalse(s.canRetry)
    }

    /**
     * Audit F89 part 1: a stop the engine tied to a road far from it comes as data (`RouteChoice.farSnaps`); the
     * sheet writes the sentence with the user's units and the stop's name, before the route's other warnings. The
     * expectations are built through the formatter, so no unit is spelled here.
     */
    @Test
    fun aFarSnapIsWrittenWithTheUnitsAndTheStopsName() {
        val w = "No route to this place avoids toll roads. This route uses them."
        val park = Place("Presque Isle State Park", GeoPoint(42.1580, -80.1150), PlaceSource.SEARCH)
        val butler = Place("Butler", GeoPoint(40.8612, -79.8953), PlaceSource.SEARCH)
        val both = fastest.copy(farSnaps = listOf(FarSnap(0, 14_200.0), FarSnap(1, 1_450.0)), warnings = listOf(w))
        val first = fastest.copy(farSnaps = listOf(FarSnap(1, 1_450.0)), warnings = listOf(w))
        for (u in listOf(Exit24.miles, Exit24.km)) {
            fun warnings(trip: TripState) = present(trip, units = u).planning!!.warnings
            val far = u.distance(14_200.0)
            val near = u.distance(1_450.0)
            // the start is the phone's position, one stop
            assertEquals(
                listOf("The route starts $far from your position.", "The route ends $near from Presque Isle State Park.", w),
                warnings(choosing(choices = listOf(both), stops = listOf(TripStop(park)))),
            )
            // a chosen start
            assertEquals(
                listOf("The route starts $far from Butler.", "The route ends $near from Presque Isle State Park.", w),
                warnings(choosing(choices = listOf(both), stops = listOf(TripStop(park)), origin = Origin.FromPlace(butler))),
            )
            // two stops left: the route passes the first
            assertEquals(
                listOf("The route passes $near from Sheetz.", w),
                warnings(choosing(choices = listOf(first), stops = listOf(TripStop(sheetz), TripStop(park)))),
            )
            // a reached stop is no leg of the route: its first stop is the one left
            assertEquals(
                listOf("The route ends $near from Presque Isle State Park.", w),
                warnings(choosing(choices = listOf(first), stops = listOf(TripStop(sheetz, reached = true), TripStop(park)))),
            )
            // a stop the trip no longer has (not expected): the end, unnamed
            assertEquals(
                listOf("The route ends $near from the place you chose."),
                warnings(choosing(choices = listOf(fastest.copy(farSnaps = listOf(FarSnap(2, 1_450.0)))), stops = listOf(TripStop(park)))),
            )
        }
    }

    /**
     * Audit F89 part 1: a far-snap sentence pairs the route's stop numbers with the trip's stops, so it is written only
     * for a route planned for them. While the trip plans again after a swap, a new start or an added stop (PLANNING),
     * the sheet still shows the route planned before, whose numbers belong to the old stops: no far-snap sentence then
     * (the route's other warnings name no place and stay as before). Once planned (CHOOSING), Start's wait keeps it.
     */
    @Test
    fun aFarSnapIsNotWrittenForTheRouteKeptWhilePlanningAgain() {
        val w = "No route to this place avoids toll roads. This route uses them."
        val park = Place("Presque Isle State Park", GeoPoint(42.1580, -80.1150), PlaceSource.SEARCH)
        val butler = Place("Butler", GeoPoint(40.8612, -79.8953), PlaceSource.SEARCH)
        val swapped = Place("Starting point", GeoPoint(42.1292, -80.0851), PlaceSource.MAP_PIN, subtitle = "Where you were when you swapped")
        val kept = fastest.copy(farSnaps = listOf(FarSnap(0, 14_200.0), FarSnap(1, 1_450.0)), warnings = listOf(w))
        fun warnings(trip: TripState) = sheet(trip).warnings
        // planned from the phone's position to the park: both sentences
        val before = choosing(choices = listOf(kept), stops = listOf(TripStop(park)))
        assertEquals(3, warnings(before).size)
        // swapped: from the park to where the phone was, the old route still on the sheet
        assertEquals(
            listOf(w),
            warnings(before.copy(phase = Phase.PLANNING, origin = Origin.FromPlace(park), stops = listOf(TripStop(swapped)))),
        )
        // a new start
        assertEquals(listOf(w), warnings(before.copy(phase = Phase.PLANNING, origin = Origin.FromPlace(butler))))
        // a stop added before the park
        assertEquals(listOf(w), warnings(before.copy(phase = Phase.PLANNING, stops = listOf(TripStop(sheetz), TripStop(park)))))
        // planned (CHOOSING): Start waiting for the route's guidance (replanning) keeps the sentences of the route shown
        assertEquals(warnings(before), warnings(before.copy(replanning = true)))
    }

    @Test
    fun `the two option toggles follow the trip`() {
        val s = sheet(choosing(options = RouteOptions(avoidHighways = true, avoidTolls = false)))
        assertTrue(s.avoidHighways)
        assertFalse(s.avoidTolls)
        assertTrue(sheet(choosing(options = RouteOptions(avoidTolls = true))).avoidTolls)
    }

    @Test
    fun `the start row - your position or the chosen start`() {
        assertEquals("Your position", sheet(choosing()).fromText)
        assertEquals("Downs Drive", sheet(choosing(origin = Origin.FromPlace(downsDrive, 90.0))).fromText)
    }

    @Test
    fun `stop rows - move, remove, reached (C1)`() {
        val stops = listOf(TripStop(sheetz), TripStop(Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH)), TripStop(downsDrive))
        val rows = sheet(choosing(stops = stops)).stops
        assertEquals(listOf("Sheetz", "Erie Zoo", "Downs Drive"), rows.map { it.title })
        assertEquals(listOf(0, 1, 2), rows.map { it.index })
        assertEquals(listOf(false, true, true), rows.map { it.canMoveUp })
        assertEquals(listOf(true, true, false), rows.map { it.canMoveDown })
        assertEquals(listOf(true, true, true), rows.map { it.canRemove })
        assertEquals("Peach Street, Erie", rows[0].subtitle)
        // the only stop: no move, no remove (End cancels the trip)
        val one = sheet(choosing()).stops.single()
        assertFalse(one.canRemove || one.canMoveUp || one.canMoveDown)
        // guided, first stop reached: it cannot change, the next cannot move above it
        val guided = present(Exit24.guiding(stops = stops.mapIndexed { i, s -> if (i == 0) s.copy(reached = true) else s }), stopsEditorOpen = true).stopsEditor!!
        assertEquals(listOf(true, false, false), guided.rows.map { it.reached })
        assertEquals(listOf(false, false, true), guided.rows.map { it.canMoveUp })
        assertEquals(listOf(false, true, false), guided.rows.map { it.canMoveDown })
        assertEquals(listOf(false, true, true), guided.rows.map { it.canRemove })
    }

    @Test
    fun `best order is offered with at least three stops not reached (C6)`() {
        val zoo = TripStop(Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH))
        val museum = TripStop(Place("Maritime Museum", GeoPoint(42.1365, -80.0912), PlaceSource.SEARCH))
        assertFalse(present(choosing(stops = listOf(zoo, TripStop(downsDrive))), stopsEditorOpen = true).stopsEditor!!.canOptimize)
        assertTrue(present(choosing(stops = listOf(zoo, museum, TripStop(downsDrive))), stopsEditorOpen = true).stopsEditor!!.canOptimize)
        val guided = Exit24.guiding(stops = listOf(TripStop(sheetz, reached = true), zoo, museum, TripStop(downsDrive)))
        assertTrue(present(guided, stopsEditorOpen = true).stopsEditor!!.canOptimize)
        val guidedTwoLeft = Exit24.guiding(stops = listOf(TripStop(sheetz, reached = true), zoo, TripStop(downsDrive)))
        assertFalse(present(guidedTwoLeft, stopsEditorOpen = true).stopsEditor!!.canOptimize)
    }

    /**
     * Play test P49: the stops editor takes the route sheet's (or the trip bar's) place, so its own note line says what
     * Best order did, or the trip's problem; while guided it shows the trip bar's arrival and remaining time (P5: "No route
     * from here" outside the installed maps). The Undo offer is the app's (canUndo stays false here).
     */
    @Test
    fun `P49 the stops editor says what Best order did, and while guided the arrival`() {
        val three = listOf(TripStop(sheetz), TripStop(Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH)), TripStop(downsDrive))
        fun editor(t: TripState, shown: io.github.spysyweeb.beamline.api.nav.TripEvent? = null) = present(t, stopsEditorOpen = true, shownEvent = shown).stopsEditor!!
        val reordered = io.github.spysyweeb.beamline.api.nav.TripEvent.StopsReordered
        assertEquals("Stops reordered.", editor(choosing(stops = three), reordered).note)
        val best = TripProblem(ProblemKind.NO_ROUTE, "These stops are already in the best order.", false)
        assertEquals("These stops are already in the best order.", editor(choosing(stops = three, problem = best)).note)
        assertEquals(best.text, editor(choosing(stops = three, problem = best), reordered).note, "the problem is read first")
        val plain = editor(choosing(stops = three))
        assertNull(plain.note)
        assertFalse(plain.canUndo)
        assertNull(plain.arriveText, "no arrival before guidance (the route sheet's cards have it)")
        // while guided
        val guided = present(Exit24.guiding(stops = three), stopsEditorOpen = true)
        val bar = guided.guidance!!.tripBar
        assertEquals(bar.arriveText + " · " + bar.remainingTimeText, guided.stopsEditor!!.arriveText)
        assertEquals("Arrive 3:33 PM · 3 min", guided.stopsEditor!!.arriveText)
        assertEquals("Stops reordered.", editor(Exit24.guiding(stops = three), reordered).note)
        val outside = TripProblem(ProblemKind.OUTSIDE_INSTALLED_MAPS, "You are outside the installed maps. Guidance goes on when you are back on them.", false)
        assertEquals("No route from here", editor(Exit24.guiding(stops = three, phase = Phase.REROUTING, problem = outside)).arriveText)
    }

    @Test
    fun `the sheet only in PLANNING and CHOOSING, nothing in IDLE, the resume card in RESUME_OFFERED`() {
        assertEquals(DriveUi(), present(TripState()))
        assertEquals(DriveUi(), present(TripState(), stopsEditorOpen = true))
        val planning = present(choosing(phase = Phase.PLANNING, choices = emptyList()))
        assertNotNull(planning.planning)
        assertNull(planning.guidance)
        assertNull(planning.stopsEditor)
        val resume = present(TripState(phase = Phase.RESUME_OFFERED, stops = listOf(TripStop(sheetz, reached = true), TripStop(Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH)), TripStop(downsDrive))))
        assertEquals(DriveUi(resume = ResumeUi("Downs Drive", 2)), resume)
        assertNull(present(Exit24.guiding()).planning)
    }

    @Test
    fun `a stop made from a saved Home reads Home with its description, and a Home start reads Home (saved places 5_7)`() {
        val home = SavedPlace(
            id = "s0123456789abcdef", kind = SavedKind.HOME, name = "Home", point = GeoPoint(42.1292, -80.0851),
            placeName = "Perry Square", subtitle = "Erie",
        )
        val stop = TripStop(home.toPlace())
        val rows = sheet(choosing(stops = listOf(TripStop(sheetz), stop))).stops
        assertEquals("Home", rows[1].title)
        assertEquals("Perry Square, Erie", rows[1].subtitle)
        assertEquals(home.description, rows[1].subtitle)
        assertEquals("Home", sheet(choosing(origin = Origin.FromPlace(home.toPlace()))).fromText)
        // the stops editor and the resume card use the same names
        assertEquals("Home", present(choosing(stops = listOf(stop)), stopsEditorOpen = true).stopsEditor!!.rows.single().title)
        assertEquals("Home", present(TripState(phase = Phase.RESUME_OFFERED, stops = listOf(stop))).resume!!.destinationName)
    }
}
