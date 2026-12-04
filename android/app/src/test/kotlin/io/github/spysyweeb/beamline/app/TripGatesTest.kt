package io.github.spysyweeb.beamline.app

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.app.online.OnlineTexts
import io.github.spysyweeb.beamline.app.online.SendResult
import io.github.spysyweeb.beamline.app.ui.AppFlows
import io.github.spysyweeb.beamline.app.ui.AreaAfter
import io.github.spysyweeb.beamline.app.online.OutboxItem
import io.github.spysyweeb.beamline.app.online.OutboxState
import io.github.spysyweeb.beamline.app.online.OutboxStore
import io.github.spysyweeb.beamline.app.ui.LocationMessage
import io.github.spysyweeb.beamline.app.ui.PendingFollow
import io.github.spysyweeb.beamline.app.ui.PlanStep
import io.github.spysyweeb.beamline.app.ui.PreciseAnswer
import io.github.spysyweeb.beamline.app.ui.SendLines
import io.github.spysyweeb.beamline.app.ui.StoreWrites
import io.github.spysyweeb.beamline.app.ui.TripGates
import io.github.spysyweeb.beamline.settings.SettingsStore
import io.github.spysyweeb.beamline.units.UnitFormatter
import io.github.spysyweeb.beamline.units.UnitRules
import io.github.spysyweeb.beamline.units.UnitSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import io.github.spysyweeb.beamline.location.PuckLook
import io.github.spysyweeb.beamline.location.PuckState
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 0.1.43: the app's small rules (audits F32, F9, F12, F87, F82, F18, F72; S7). Made-up and public places only. */
class TripGatesTest {
    @Test
    fun directionsWhileATripRunsSaysWhatItEndsAndThatItCannotBeUndone() {
        val g = TripGates.directionsConfirm(Phase.GUIDING, "Presque Isle State Park", "Erie Zoo")!!
        assertEquals("End this trip and go to Erie Zoo? You cannot undo this.", g.text)
        assertEquals("End trip", g.label)
        assertEquals("End trip", TripGates.directionsConfirm(Phase.REROUTING, "A", "B")!!.label)
        val r = TripGates.directionsConfirm(Phase.RESUME_OFFERED, "Presque Isle State Park", "Erie Zoo")!!
        assertEquals("Drop your trip to Presque Isle State Park and go to Erie Zoo? You cannot undo this.", r.text)
        assertEquals("Drop trip", r.label)
        assertNull(TripGates.directionsConfirm(Phase.IDLE, "A", "B"))
        assertNull(TripGates.directionsConfirm(Phase.ARRIVED, "A", "B"))
    }

    /** Audit F19 (0.1.44): Directions plans at once, after a question, or after Done, by phase. */
    @Test
    fun directionsPlanStepByPhase() {
        for (p in listOf(Phase.IDLE, Phase.PLANNING, Phase.CHOOSING)) assertEquals(PlanStep.AT_ONCE, TripGates.planStep(p), "$p")
        assertEquals(PlanStep.ASK_DROP, TripGates.planStep(Phase.RESUME_OFFERED))
        assertEquals(PlanStep.ASK_END, TripGates.planStep(Phase.GUIDING))
        assertEquals(PlanStep.ASK_END, TripGates.planStep(Phase.REROUTING))
        assertEquals(PlanStep.AFTER_DONE, TripGates.planStep(Phase.ARRIVED))
    }

    /** Audit F96 (0.1.44): the destination's window closes when ARRIVED ends; another place's stays. */
    @Test
    fun theDestinationsWindowClosesWhenTheArrivalEnds() {
        val dest = Place("Perry Square", GeoPoint(42.1292, -80.0851), PlaceSource.SEARCH)
        val other = Place("Test Cafe", GeoPoint(42.1301, -80.0832), PlaceSource.MAP_POI)
        assertTrue(TripGates.closesWindowAfterArrival(Phase.ARRIVED, Phase.IDLE, sheet = dest, destination = dest))
        assertFalse(TripGates.closesWindowAfterArrival(Phase.ARRIVED, Phase.IDLE, sheet = other, destination = dest), "another place")
        assertFalse(TripGates.closesWindowAfterArrival(Phase.GUIDING, Phase.ARRIVED, sheet = dest, destination = dest))
    }

    /** Audit F63 part 1 (0.1.44, rule K1): following before the first fix says so, after 2 s, and more after 20 s. */
    @Test
    fun followingWithoutAFixSaysItIsLooking() {
        assertNull(TripGates.lookingText(following = true, hasFix = false, waitedMs = 1_999))
        assertEquals("Looking for your position", TripGates.lookingText(following = true, hasFix = false, waitedMs = 2_000))
        assertEquals(TripGates.LOOKING, TripGates.lookingText(following = true, hasFix = false, waitedMs = 19_999))
        assertEquals("Still looking for your position. This can take longer indoors.",
            TripGates.lookingText(following = true, hasFix = false, waitedMs = 20_000))
        assertNull(TripGates.lookingText(following = true, hasFix = true, waitedMs = 30_000), "a fix")
        assertNull(TripGates.lookingText(following = false, hasFix = false, waitedMs = 30_000), "not following")
    }

    /** Audit F63 part 2 (0.1.44, rule K1a): a compass tap that cannot turn the compass on says why. */
    @Test
    fun aCompassTapWithoutAHeadingSaysWhy() {
        fun note(following: Boolean = true, compass: Boolean = false, fix: Boolean = true, heading: Boolean = false, sensor: Boolean = true) =
            TripGates.compassNote(following, compass, fix, heading, sensor)
        assertEquals("No compass direction yet. Move the phone in a figure 8 to calibrate it.", note())
        assertEquals("This phone has no compass, so the map stays north up.", note(sensor = false))
        assertNull(note(heading = true), "a heading: the compass turns on")
        assertNull(note(following = false), "the first tap starts following")
        assertNull(note(compass = true), "the third tap goes north up")
        assertNull(note(fix = false), "no fix: the button says it is looking")
    }

    /**
     * Audit F63 (rule K1): the map's root reads of the puck only whether there is a fix and a heading; a new fix or a turn
     * of the cone (about 15 a second from the heading sensor) does not compose the whole screen again.
     */
    @Test
    fun theRootHearsOfThePuckOnlyWhenItsFixOrItsHeadingComesOrGoes() = runTest {
        val puck = MutableStateFlow<PuckState?>(null)
        val seen = mutableListOf<TripGates.PuckSigns>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { TripGates.puckSigns(puck).collect { seen += it } }
        fun at(step: Int, cone: Float?) = PuckState(42.1292 + step * 1e-5, -80.0851, PuckLook.LIVE, cone, 5f)
        puck.value = at(0, 10f)
        for (i in 1..10) puck.value = at(0, 10f + 1.5f * i)   // the cone turns
        for (i in 1..3) puck.value = at(i, 25f)               // new fixes a few metres apart
        puck.value = at(3, null)                               // the heading goes
        assertEquals(listOf(TripGates.PuckSigns(false, false), TripGates.PuckSigns(true, true), TripGates.PuckSigns(true, false)), seen)
        job.cancel()
    }

    /** Audit F94 (0.1.44, rule K1): a new process follows the position also when Android restores the activity. */
    @Test
    fun aNewProcessFollowsAlsoWhenTheActivityIsRestored() {
        assertTrue(TripGates.followsAtStart(newGraph = true, permission = true, locationOn = true, driving = false))
        assertFalse(TripGates.followsAtStart(newGraph = false, permission = true, locationOn = true, driving = false), "an activity made again in a living process")
        assertFalse(TripGates.followsAtStart(newGraph = true, permission = false, locationOn = true, driving = false))
        assertFalse(TripGates.followsAtStart(newGraph = true, permission = true, locationOn = false, driving = false))
        assertFalse(TripGates.followsAtStart(newGraph = true, permission = true, locationOn = true, driving = true))
    }

    /** Audit F69 part 5 (0.1.44): the States screen never opens under the first-run picker (it shows the download itself). */
    @Test
    fun statesDoesNotOpenUnderTheFirstRunPicker() {
        assertTrue(TripGates.opensStates(noticeAccepted = true, pickerShown = false))
        assertFalse(TripGates.opensStates(noticeAccepted = true, pickerShown = true), "the picker shows")
        assertFalse(TripGates.opensStates(noticeAccepted = false, pickerShown = false), "the driver notice first")
    }

    @Test
    fun anAreaSearchThatFailedSaysSoAndCanBeTriedAgain() {
        fun after(found: Int?, same: Boolean) = TripGates.areaAfter(found, same, moved = false, atRest = true)
        assertEquals(AreaAfter(AppFlows.AreaSearch.FAILED, false), after(found = null, same = true))
        assertEquals(AreaAfter(AppFlows.AreaSearch.NONE_HERE, false), after(found = 0, same = true))
        assertEquals(AreaAfter(null, false), after(found = 3, same = true), "rows found: they show")
        assertEquals(AreaAfter(null, false), after(found = null, same = false), "other results meanwhile: they show")
    }

    /** Audit F51 (0.1.44): "Nothing found in this area" and "Searching this area…" are notes, not buttons. */
    @Test
    fun onlyAnOfferAndAFailureAreButtons() {
        assertTrue(TripGates.areaChipActs(AppFlows.AreaSearch.OFFERED))
        assertTrue(TripGates.areaChipActs(AppFlows.AreaSearch.FAILED))
        assertFalse(TripGates.areaChipActs(AppFlows.AreaSearch.NONE_HERE))
        assertFalse(TripGates.areaChipActs(AppFlows.AreaSearch.SEARCHING))
    }

    /** Audit F51: the map moved while the area was searched: "Search this area" for where it is now, at once or at the next rest. */
    @Test
    fun aMapMovedWhileTheAreaWasSearchedIsOfferedAgain() {
        val offered = AppFlows.AreaSearch.OFFERED
        val failed = AppFlows.AreaSearch.FAILED
        // at rest when the answer is in: offered now (a failure stays a failure: its tap searches the new window)
        assertEquals(AreaAfter(offered, false), TripGates.areaAfter(found = 3, sameResults = false, moved = true, atRest = true))
        assertEquals(AreaAfter(offered, false), TripGates.areaAfter(found = 0, sameResults = true, moved = true, atRest = true))
        assertEquals(AreaAfter(failed, false), TripGates.areaAfter(found = null, sameResults = true, moved = true, atRest = true))
        // still moving: offered at the rest that follows
        assertEquals(AreaAfter(null, true), TripGates.areaAfter(found = 3, sameResults = false, moved = true, atRest = false))
        assertEquals(AreaAfter(null, true), TripGates.areaAfter(found = 0, sameResults = true, moved = true, atRest = false))
        assertEquals(AreaAfter(failed, true), TripGates.areaAfter(found = null, sameResults = true, moved = true, atRest = false))
    }

    @Test
    fun startAndResumeGoOnlyWithLocationOnAndPrecise() {
        assertEquals(TripGates.DriveGate.GO, TripGates.driveGate(precise = true, locationOn = true))
        assertEquals(TripGates.DriveGate.LOCATION_OFF, TripGates.driveGate(precise = true, locationOn = false))
        assertEquals(TripGates.DriveGate.LOCATION_OFF, TripGates.driveGate(precise = false, locationOn = false), "location off is said first")
        assertEquals(TripGates.DriveGate.NEED_PRECISE, TripGates.driveGate(precise = false, locationOn = true))
    }

    @Test
    fun aLocationMessagesButtonComesFromItsKindNotItsWords() {
        assertEquals("Location settings", LocationMessage.myLocationOff().actionLabel)
        assertEquals("Location settings", LocationMessage.startOff().actionLabel)
        assertEquals("Location settings", LocationMessage.resumeOff().actionLabel)
        assertEquals("Location settings", LocationMessage.guidingOff().actionLabel)
        assertEquals("App settings", LocationMessage(LocationMessage.Kind.PERMISSION_SETTINGS, "Allow it in Android's settings.").actionLabel)
        assertNull(LocationMessage(LocationMessage.Kind.PERMISSION_REFUSED, "You can allow it in the app's settings.").actionLabel)
        assertEquals("Show my location", LocationMessage.ready("Pennsylvania").actionLabel)
        assertEquals("App settings", LocationMessage.notificationsOff().actionLabel)
        assertNull(LocationMessage.preciseAgain().actionLabel)
        assertTrue(LocationMessage.guidingOff().kind.goesWhenOn)
        assertTrue(LocationMessage.myLocationOff().kind.followWhenOn)
        assertFalse(LocationMessage.preciseOff().kind.goesWhenOn)
    }

    @Test
    fun thePlaceWindowIsMadeAgainWhenItsShownDistanceChanges() {
        val units = UnitFormatter(UnitRules.bundled(), UnitSystem.IMPERIAL)
        val zoo = GeoPoint(42.1495, -80.0870)   // a public place (the Erie Zoo)
        // about 2 km south of it, then 300 m and 5 m further
        val a = GeoPoint(42.1315, -80.0870)
        val far = GeoPoint(42.1288, -80.0870)
        val near = GeoPoint(42.13145, -80.0870)
        val ka = TripGates.sheetDistanceKey(a, zoo, units)
        assertNotNull(ka)
        assertNotEquals(ka, TripGates.sheetDistanceKey(far, zoo, units), "300 m further: the shown distance changed")
        assertEquals(ka, TripGates.sheetDistanceKey(near, zoo, units), "5 m: the same words, no rebuild")
        assertNull(TripGates.sheetDistanceKey(null, zoo, units), "no fresh fix: no distance shown")
    }

    /**
     * Play test (0.1.43): the drive time on Directions follows the phone as the distance does: asked when the window
     * opens (after the settle, audit F26), again when its distance words change, once for a quick run of changes.
     */
    @Test
    fun thePlaceWindowAsksForItsDriveTimeAgainWhenItsDistanceChanges() = runTest {
        val words = MutableStateFlow<String?>("0.2 mi")
        val asks = mutableListOf<Long>()
        val job = launch { TripGates.estimateAsks(words, settleMs = 350).collect { asks += currentTime } }
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(listOf(350L), asks, "once when the window opens, after the settle")
        words.value = "1.5 mi"   // the phone moved
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(listOf(350L, 1_350L), asks, "asked again from the new position")
        words.value = "1.4 mi"
        runCurrent()
        advanceTimeBy(100)
        words.value = "1.3 mi"
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(3, asks.size, "a quick run of changes asks once: $asks")
        words.value = null       // the fix went stale: the distance goes, nothing to ask from
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(3, asks.size, "no distance: not asked: $asks")
        job.cancel()
    }

    @Test
    fun aDownloadedUpdateInstallsOnLeavingOnlyWhileItsSwitchIsOn() {
        assertFalse(TripGates.installOnLeave(allowed = false, quiet = true))
        assertTrue(TripGates.installOnLeave(allowed = true, quiet = true))
        assertFalse(TripGates.installOnLeave(allowed = true, quiet = false))
    }

    @Test
    fun theOutboxSaysWhyItDidNotSend() {
        assertEquals(OnlineTexts.SIGNED_OUT_BY_OSM, TripGates.sendResultText(SendResult(0, 0, 1, false, signInNeeded = true), null))
        assertEquals(OnlineTexts.OUTBOX_NOT_SAVED, TripGates.sendResultText(SendResult(0, 0, 1, false, writeFailed = true), null))
        assertEquals(OnlineTexts.NOTE_BUSY, TripGates.sendResultText(SendResult(0, 0, 1, false, busy = 1), null))
        assertEquals(io.github.spysyweeb.beamline.app.ui.NOTE_WAITING, TripGates.sendResultText(SendResult(0, 0, 1, true), null))
        assertEquals(io.github.spysyweeb.beamline.app.ui.NOTE_SENT, TripGates.sendResultText(SendResult(1, 0, 0, false), null))
        assertEquals("2 sent to OpenStreetMap", TripGates.sendResultText(SendResult(2, 0, 0, false), null))
    }

    /** Audit F24 part 1 (0.1.44, rule W4): a line said again stays its whole 4 s from then; the text key cleared it at 4 s. */
    @Test
    fun aLineSaidAgainStaysItsWholeTime() = runTest {
        val seq = MutableStateFlow(0)
        var line: String? = null
        val timer = launch { TripGates.barTimer(seq, 4_000) { line = null } }
        line = "Stop removed"
        seq.value = 1
        runCurrent()
        advanceTimeBy(3_000)
        seq.value = 2   // the same line said again at 3 s
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("Stop removed", line, "at 5 s")
        advanceTimeBy(2_000)
        runCurrent()
        assertNull(line, "at 7 s")
        timer.cancel()
    }

    private val ownNote = OutboxItem("n1", 42.1292, -80.0851, "The bench is gone", "Perry Square", 0L, state = OutboxState.SENT, noteId = 1L)

    /** Audit F24 part 2 (0.1.44): the note just written answers with its own outcome. */
    @Test
    fun aSentNoteSaysSoWhileAnotherItemWaitsForSignIn() {
        assertEquals(io.github.spysyweeb.beamline.app.ui.NOTE_SENT,
            TripGates.sendResultText(SendResult(sent = 1, refused = 0, left = 1, offline = false, signInNeeded = true), ownNote))
    }

    /** Audit F24 part 3: another pass (the app on its own) sent it a moment before. */
    @Test
    fun aNoteSentByAnotherPassStillSaysSent() {
        assertEquals(io.github.spysyweeb.beamline.app.ui.NOTE_SENT, TripGates.sendResultText(SendResult(0, 0, 0, false), ownNote))
    }

    /** Audit F24 part 2: OSM refused the note just written while an older item went in the same pass: it was not sent. */
    @Test
    fun aRefusedNoteSaysSoWhileAnotherItemWent() {
        assertEquals(io.github.spysyweeb.beamline.app.ui.NOTE_REFUSED,
            TripGates.sendResultText(SendResult(sent = 1, refused = 1, left = 0, offline = false), ownNote.copy(state = OutboxState.REFUSED, noteId = null)))
    }

    @Test
    fun nothingToSayIsNull() {
        assertNull(TripGates.sendResultText(SendResult(0, 0, 0, false), null))
    }

    @Test
    fun aSettingThatCannotBeWrittenIsSaidNotThrown(@TempDir dir: File) {
        // its path is a folder that is not empty: the rename fails and the fallback cannot delete it, so every write fails
        val folder = File(dir, "settings.json").apply { mkdirs() }
        File(folder, "keep").writeText("x")
        val store = SettingsStore(folder)
        var said: Exception? = null
        val ok = StoreWrites.guarded({ store.update { it.copy(units = io.github.spysyweeb.beamline.settings.Units.KILOMETRES) } }) { said = it }
        assertFalse(ok)
        assertNotNull(said, "the failure goes to the caller's message")
        assertEquals(io.github.spysyweeb.beamline.settings.Units.MILES, store.settings.value.units, "the setting keeps its old value")
    }
    /** The review of F87: a refusal asked from the Resume card names its Continue; a grant goes on with what asked. */
    @Test
    fun aPreciseRefusalFromResumeNamesContinueAndAGrantGoesOn() {
        val again = PreciseAnswer.of(fine = false, rationale = true, fromResume = true)
        assertEquals("Guidance needs precise location. Tap Continue to be asked again.", again.message!!.text)
        assertEquals(LocationMessage.Kind.PRECISE_AGAIN, again.message!!.kind)
        assertFalse(again.goOn)
        assertEquals("Guidance needs precise location. Tap Allow precise location to be asked again.",
            PreciseAnswer.of(fine = false, rationale = true, fromResume = false).message!!.text, "from the route sheet")
        assertEquals(LocationMessage.Kind.PERMISSION_SETTINGS, PreciseAnswer.of(fine = false, rationale = false, fromResume = true).message!!.kind)
        assertEquals(PreciseAnswer(null, goOn = true), PreciseAnswer.of(fine = true, rationale = false, fromResume = true))
    }

    /** The review of F87: location on while the app is in the background starts no puck; my-location runs when it is back. */
    @Test
    fun myLocationWaitsForTheAppToComeToTheFront() {
        val p = PendingFollow()
        assertFalse(p.onLocationOn(follow = true, visible = false), "not while no activity is started")
        assertTrue(p.onVisible(), "when the app comes to the front")
        assertFalse(p.onVisible(), "once")
        assertTrue(p.onLocationOn(follow = true, visible = true), "at once while in front")
        assertFalse(p.onVisible())
        assertFalse(p.onLocationOn(follow = false, visible = false), "a line that does not follow")
        assertFalse(p.onVisible())
    }

    private val confirmation = OutboxItem("c1", 42.1, -80.1, "Hours still right", "Test Cafe", 1_000L)

    /** The review of F5/F72: an hours confirmation or an undo left waiting says why; its own state comes first. */
    @Test
    fun aConfirmationOrAnUndoThatWaitsSaysWhy() {
        fun r(signIn: Boolean = false, busy: Int = 0, write: Boolean = false, offline: Boolean = false) =
            SendResult(0, 0, 1, offline, busy = busy, signInNeeded = signIn, writeFailed = write)
        assertEquals(OnlineTexts.SIGNED_OUT_BY_OSM, SendLines.confirm(r(signIn = true), confirmation), "401: today CONFIRM_WAITING")
        assertEquals(OnlineTexts.NOTE_BUSY, SendLines.confirm(r(busy = 1), confirmation), "503: today 'No connection'")
        assertEquals(OnlineTexts.OUTBOX_NOT_SAVED, SendLines.confirm(r(write = true), confirmation))
        assertEquals(OnlineTexts.CONFIRM_WAITING, SendLines.confirm(r(offline = true), confirmation))
        assertEquals(OnlineTexts.CONFIRM_REVIEW, SendLines.confirm(r(busy = 1), confirmation.copy(state = OutboxState.REVIEW)), "its own state first")
        assertEquals(OnlineTexts.CONFIRM_REFUSED, SendLines.confirm(r(signIn = true), confirmation.copy(state = OutboxState.REFUSED)))
        assertEquals(OnlineTexts.SIGNED_OUT_BY_OSM, SendLines.undo(r(signIn = true), confirmation, signedIn = false))
        assertEquals(OnlineTexts.NOTE_BUSY, SendLines.undo(r(busy = 1), confirmation, signedIn = true))
        assertEquals(OnlineTexts.UNDO_WAITING, SendLines.undo(r(offline = true), confirmation, signedIn = true))
        assertEquals(OnlineTexts.UNDO_SIGN_IN, SendLines.undo(r(), confirmation, signedIn = false))
    }

    /** The review of F72b: a form's Delete that cannot be written is said, not thrown (a crash in a click before). */
    @Test
    fun aFormsDeleteThatCannotBeWrittenIsSaidNotThrown(@TempDir dir: File) {
        val store = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        store.put(confirmation)
        val tmp = File(dir, OutboxStore.FILE_NAME + ".tmp").apply { mkdirs() }   // the write's temporary name is taken
        assertEquals(OnlineTexts.OUTBOX_NOT_SAVED, SendLines.formDelete { store.delete(confirmation.id) })
        assertEquals(listOf("c1"), store.items.value.map { it.id }, "nothing changed")
        tmp.delete()
        assertNull(SendLines.formDelete { store.delete(confirmation.id) })
        assertTrue(store.items.value.isEmpty())
    }
}
