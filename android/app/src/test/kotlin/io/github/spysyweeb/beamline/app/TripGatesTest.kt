package io.github.spysyweeb.beamline.app

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.app.online.OnlineTexts
import io.github.spysyweeb.beamline.app.online.SendResult
import io.github.spysyweeb.beamline.app.ui.AppFlows
import io.github.spysyweeb.beamline.app.online.OutboxItem
import io.github.spysyweeb.beamline.app.online.OutboxState
import io.github.spysyweeb.beamline.app.online.OutboxStore
import io.github.spysyweeb.beamline.app.ui.LocationMessage
import io.github.spysyweeb.beamline.app.ui.PendingFollow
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

    @Test
    fun anAreaSearchThatFailedSaysSoAndCanBeTriedAgain() {
        assertEquals(AppFlows.AreaSearch.FAILED, TripGates.areaAfter(found = null, sameResults = true))
        assertEquals(AppFlows.AreaSearch.NONE_HERE, TripGates.areaAfter(found = 0, sameResults = true))
        assertNull(TripGates.areaAfter(found = 3, sameResults = true), "rows found: they show")
        assertNull(TripGates.areaAfter(found = null, sameResults = false), "other results meanwhile: they show")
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
