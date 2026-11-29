package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.app.online.AddPhase
import io.github.spysyweeb.beamline.app.online.EditPhase
import io.github.spysyweeb.beamline.app.online.OnlineTexts
import io.github.spysyweeb.beamline.app.online.OutboxItem
import io.github.spysyweeb.beamline.app.online.OutboxState
import io.github.spysyweeb.beamline.app.online.OutboxWriteFailed
import io.github.spysyweeb.beamline.app.online.SendResult
import io.github.spysyweeb.beamline.app.online.SpeedPhase
import io.github.spysyweeb.beamline.search.Geo
import io.github.spysyweeb.beamline.units.UnitFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 0.1.43's small rules of the app (plain Kotlin, tested on the JVM): the Directions confirmation (audit F32), "Search
 * this area" after an answer (F9), the location gates before Start and Resume (F12, F87), the place window's distance
 * key (S7) and when it asks for its drive time again (play test), the install on leaving (F18) and the words after
 * sending the outbox (F72).
 */
object TripGates {
    /** F32 (rule SP18): the question Directions asks while a trip runs or is offered, and its button. */
    data class Confirm(val text: String, val label: String)

    /** F32: null when Directions plans at once (IDLE, a route preview, ARRIVED). No Undo on this path (decision 7). */
    fun directionsConfirm(phase: Phase, destination: String, place: String): Confirm? = when (phase) {
        Phase.RESUME_OFFERED -> Confirm("Drop your trip to $destination and go to $place? $CANNOT_UNDO", "Drop trip")
        Phase.GUIDING, Phase.REROUTING -> Confirm("End this trip and go to $place? $CANNOT_UNDO", "End trip")
        else -> null
    }

    const val CANNOT_UNDO = "You cannot undo this."

    /**
     * F9 (S11b): "Search this area" after an answer: [found] rows inside the area (null: no answer), [sameResults]: the
     * results on the map are still the ones searched from. Null: the chip goes (an answer shown, or other results).
     */
    fun areaAfter(found: Int?, sameResults: Boolean): AppFlows.AreaSearch? = when {
        found == 0 -> AppFlows.AreaSearch.NONE_HERE
        found == null && sameResults -> AppFlows.AreaSearch.FAILED
        else -> null
    }

    /** F12, F87: whether Start or Resume may go now. */
    enum class DriveGate { GO, LOCATION_OFF, NEED_PRECISE }

    fun driveGate(precise: Boolean, locationOn: Boolean): DriveGate = when {
        !locationOn -> DriveGate.LOCATION_OFF
        !precise -> DriveGate.NEED_PRECISE
        else -> DriveGate.GO
    }

    /**
     * S7: the place window's distance as it shows ("0.4 mi"), from a fresh fix [fix] to [place]; null without one. The
     * window is made again when it changes, not on every fix.
     */
    fun sheetDistanceKey(fix: GeoPoint?, place: GeoPoint, units: UnitFormatter): String? =
        fix?.let { units.distance(Geo.haversineKm(it.lat, it.lon, place.lat, place.lon) * 1000.0) }

    /**
     * Play test (0.1.43): when the place window asks the session for its drive time ("Directions · 6 min"): once its
     * distance words [distance] ([sheetDistanceKey]) have stayed [settleMs] (audit F26: a run of taps asks once), so when
     * it opens and again each time the phone moved enough to change them; not while there is no distance (no fresh fix).
     * The session works the time out again only once the phone is 100 m from where it last did (ESTIMATE_MOVED_M).
     */
    fun estimateAsks(distance: Flow<String?>, settleMs: Long): Flow<Unit> = channelFlow {
        distance.distinctUntilChanged().collectLatest { words ->
            if (words == null) return@collectLatest
            delay(settleMs)
            send(Unit)
        }
    }

    /** F18: a downloaded update installs on leaving the app only while "Check for app updates" is on, at a quiet moment. */
    fun installOnLeave(allowed: Boolean, quiet: Boolean): Boolean = allowed && quiet

    /** F72: the words after sending what waits (the form's Send, "Send now"); [current] when there is nothing to say. */
    fun sendResultText(r: SendResult, current: String?): String? = when {
        r.review > 0 -> EDIT_REVIEW
        r.sent > 0 && r.left == 0 -> if (r.sent == 1) NOTE_SENT else "${r.sent} sent to OpenStreetMap"
        r.writeFailed -> OnlineTexts.OUTBOX_NOT_SAVED
        r.signInNeeded -> OnlineTexts.SIGNED_OUT_BY_OSM
        r.offline -> NOTE_WAITING
        r.busy > 0 -> OnlineTexts.NOTE_BUSY
        r.refused > 0 -> NOTE_REFUSED
        else -> current
    }
}

/**
 * Audit F87 (0.1.43): a line about location (or the phone's other permissions) in the map's message slot. Its button
 * comes from its [kind], never from its words.
 */
data class LocationMessage(val kind: Kind, val text: String) {
    enum class Action(val label: String?) {
        NONE(null),
        /** The app's page in Android's settings (a permission refused for good). */
        APP_SETTINGS("App settings"),
        /** The app's notification settings (F84d). */
        NOTIFICATION_SETTINGS("App settings"),
        /** Android's location page (Settings.ACTION_LOCATION_SOURCE_SETTINGS). */
        LOCATION_SETTINGS("Location settings"),
        /** First run: "<State> is ready." asks for location in context, then follows the puck. */
        SHOW_MY_LOCATION("Show my location"),
    }

    /** [goesWhenOn]: the line goes by itself when location comes on; [followWhenOn]: my-location runs then. */
    enum class Kind(val action: Action, val goesWhenOn: Boolean = false, val followWhenOn: Boolean = false) {
        START_OFF(Action.LOCATION_SETTINGS, goesWhenOn = true),
        RESUME_OFF(Action.LOCATION_SETTINGS, goesWhenOn = true),
        GUIDING_OFF(Action.LOCATION_SETTINGS, goesWhenOn = true),
        MY_LOCATION_OFF(Action.LOCATION_SETTINGS, goesWhenOn = true, followWhenOn = true),
        PERMISSION_SETTINGS(Action.APP_SETTINGS),
        PERMISSION_REFUSED(Action.NONE),
        PRECISE_AGAIN(Action.NONE),
        NOTIFICATIONS_OFF(Action.NOTIFICATION_SETTINGS),
        READY(Action.SHOW_MY_LOCATION),
    }

    /** The button's words, or null for OK only. */
    val actionLabel: String? get() = kind.action.label

    override fun toString(): String = "LocationMessage($kind)"

    companion object {
        fun startOff() = LocationMessage(Kind.START_OFF, "Location is turned off on this phone. Turn it on to start guidance.")
        fun resumeOff() = LocationMessage(Kind.RESUME_OFF, "Location is turned off on this phone. Turn it on to continue the trip.")
        fun guidingOff() = LocationMessage(Kind.GUIDING_OFF, "Location is turned off on this phone, so guidance has no GPS. Turn it on to go on.")
        fun myLocationOff() = LocationMessage(Kind.MY_LOCATION_OFF, "Location is turned off on this phone. Turn it on in the quick settings to see your position.")
        fun preciseOff() = LocationMessage(Kind.PERMISSION_SETTINGS, "Precise location is off for this app. You can allow it in the app's settings.")
        fun locationOff() = LocationMessage(Kind.PERMISSION_SETTINGS, "Location is turned off for this app. You can allow it in the app's settings.")
        fun notAllowed() = LocationMessage(Kind.PERMISSION_REFUSED, "Location is not allowed, so your position cannot be shown or used as the start.")
        /** The review of F87: asked from the Resume card ([fromResume]), the line names its Continue (the route sheet's button is not there). */
        fun preciseAgain(fromResume: Boolean = false) = LocationMessage(Kind.PRECISE_AGAIN,
            "Guidance needs precise location. Tap ${if (fromResume) "Continue" else "Allow precise location"} to be asked again.")
        fun notificationsOff() = LocationMessage(Kind.NOTIFICATIONS_OFF, io.github.spysyweeb.beamline.app.guidance.NotificationAsk.REFUSED)
        fun ready(stateName: String) = LocationMessage(Kind.READY, "$stateName is ready.")
    }
}

/**
 * The review of audit F87 (0.1.43): the answer to the precise-location question. [message] for the map's slot (null:
 * none); [goOn]: precise location is granted now, so what asked for it (a Resume) goes on.
 */
data class PreciseAnswer(val message: LocationMessage?, val goOn: Boolean) {
    companion object {
        /** [fine]: granted now; [rationale]: Android will still show its question; [fromResume]: asked by the Resume card's Continue. */
        fun of(fine: Boolean, rationale: Boolean, fromResume: Boolean): PreciseAnswer = when {
            fine -> PreciseAnswer(null, goOn = true)
            !rationale -> PreciseAnswer(LocationMessage.preciseOff(), goOn = false)
            else -> PreciseAnswer(LocationMessage.preciseAgain(fromResume), goOn = false)
        }
    }
}

/**
 * The review of audit F87 (0.1.43): my-location asked for while location was off runs when location comes on only while
 * an activity of the app is started (the puck is foreground only); else when the app comes to the front.
 */
class PendingFollow {
    private var pending = false

    /** Location came on and the line asked to follow ([follow]); true: my-location runs now. */
    fun onLocationOn(follow: Boolean, visible: Boolean): Boolean {
        if (!follow) return false
        pending = !visible
        return visible
    }

    /** The app came to the front: true when a follow waits (once). */
    fun onVisible(): Boolean = pending.also { pending = false }
}

/**
 * The review of audit F80 (0.1.43): the line after an upload whose screen was closed while it went. It is decided when
 * the session has landed ([landed]: not uploading, and a look again at OSM done), from where it landed: what
 * [OnlineTexts.uploadOutcome] says (sent, waiting and why, refused), else back on the form or its checks because OSM
 * changed meanwhile ([REVIEW]), or the place deleted from OSM ([GONE]).
 */
object UploadOutcomes {
    const val REVIEW = "OpenStreetMap changed meanwhile, so your change waits: look at it again in My reports."
    const val GONE = "The place was deleted from OpenStreetMap meanwhile, so your edit cannot go. See My reports."

    /** An edit that came back reads the place again (LOADING) before it is back on the form, or gone. */
    fun landed(p: EditPhase): Boolean = p != EditPhase.UPLOADING && p != EditPhase.LOADING
    fun landed(p: AddPhase): Boolean = p != AddPhase.UPLOADING
    /** A speed limit fix that came back reads the road again (LOADING). */
    fun landed(p: SpeedPhase): Boolean = p != SpeedPhase.UPLOADING && p != SpeedPhase.LOADING

    fun closed(p: EditPhase): String? = OnlineTexts.uploadOutcome(p) ?: when (p) {
        EditPhase.GONE -> GONE
        EditPhase.FORM, EditPhase.SUMMARY -> REVIEW
        else -> null
    }

    fun closed(p: AddPhase): String? = OnlineTexts.uploadOutcome(p) ?: when (p) {
        AddPhase.FORM, AddPhase.CHECKING, AddPhase.DUPLICATES, AddPhase.SUMMARY -> REVIEW
        else -> null
    }

    fun closed(p: SpeedPhase): String? = OnlineTexts.uploadOutcome(p) ?: when (p) {
        SpeedPhase.PICK, SpeedPhase.NO_ROAD, SpeedPhase.OFFLINE, SpeedPhase.BUSY, SpeedPhase.SUMMARY -> REVIEW
        else -> null
    }
}

/**
 * The review of audits F5 and F72 (0.1.43): the line after an hours confirmation or an undo went (or not). Its own item's
 * state first (sent, to be looked at again, refused); an item still waiting says why the pass left it: signed out by OSM,
 * OSM busy, the outbox not written; else the words of [OnlineTexts.confirmResult] and [OnlineTexts.undoResult].
 */
object SendLines {
    fun confirm(r: SendResult, item: OutboxItem?): String = whyWaiting(r, item) ?: OnlineTexts.confirmResult(item)

    fun undo(r: SendResult, item: OutboxItem?, signedIn: Boolean): String = whyWaiting(r, item) ?: OnlineTexts.undoResult(item, signedIn)

    /** Why the pass left [item] waiting (null: it did not wait, or no cause but no connection or no account). */
    private fun whyWaiting(r: SendResult, item: OutboxItem?): String? = when {
        item != null && item.state != OutboxState.WAITING -> null
        r.writeFailed -> OnlineTexts.OUTBOX_NOT_SAVED
        r.signInNeeded -> OnlineTexts.SIGNED_OUT_BY_OSM
        r.busy > 0 -> OnlineTexts.NOTE_BUSY
        else -> null
    }

    /**
     * The review of F72b: a form's Delete (an edit, a speed limit fix or a new place looked at again). A file that cannot
     * be written is said ([OnlineTexts.OUTBOX_NOT_SAVED], returned), never thrown; null: deleted.
     */
    fun formDelete(delete: () -> Unit): String? = try {
        delete()
        null
    } catch (_: OutboxWriteFailed) {
        OnlineTexts.OUTBOX_NOT_SAVED
    }
}

/** Audit F82 (0.1.43): a settings or app-state write that fails (the phone out of space) is said, never thrown. */
object StoreWrites {
    const val SAVE_FAILED = "Could not save the setting. The phone may be out of space."

    /**
     * Runs [write]; when it throws (an IOException from the store, or any other failure but a cancellation) [onFail] gets
     * the exception (the caller logs its class name only) and the setting keeps its old value. True when written.
     */
    fun guarded(write: () -> Unit, onFail: (Exception) -> Unit): Boolean = try {
        write()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        onFail(e)
        false
    }
}
