package io.github.spysyweeb.beamline.app.guidance

import io.github.spysyweeb.beamline.api.nav.END_UNDO_MS
import io.github.spysyweeb.beamline.api.nav.Phase

/**
 * Audit F84a (0.1.43, rule R4): the notification's "End trip" ends the trip only on a second tap within
 * [END_CONFIRM_MS] (the action reads "Tap again to end" meanwhile); one tap never ends it. Plain Kotlin.
 */
class EndConfirm(private val windowMs: Long = END_CONFIRM_MS) {
    private var armedAtMs: Long? = null

    /** A tap on the action at [nowMs] (monotonic): true when this tap ends the trip; else it arms the second tap. */
    @Synchronized
    fun tap(nowMs: Long): Boolean {
        if (armed(nowMs)) {
            armedAtMs = null
            return true
        }
        armedAtMs = nowMs
        return false
    }

    /** The action reads "Tap again to end" at [nowMs]. */
    @Synchronized
    fun armed(nowMs: Long): Boolean = armedAtMs?.let { nowMs - it in 0..windowMs } == true

    @Synchronized
    fun reset() {
        armedAtMs = null
    }

    companion object {
        const val END_CONFIRM_MS = 5_000L
        const val END_LABEL = "End trip"
        const val END_AGAIN_LABEL = "Tap again to end"

        /**
         * F84a: the rest of the "Trip ended" bar's time when the app comes to the front [nowMs] after an End from the
         * notification at [endedAtMs] (both monotonic), or null when Undo is no longer offered.
         */
        fun undoLeftMs(endedAtMs: Long?, nowMs: Long, undoMs: Long = END_UNDO_MS): Long? {
            val at = endedAtMs ?: return null
            val left = undoMs - (nowMs - at)
            return left.takeIf { nowMs >= at && it > 0 }
        }
    }
}

/**
 * Audit F84c (0.1.43): the heads-up turn alert of the "Turn alerts" channel: one per maneuver at the session's
 * Announce(NOW), only while no activity of the app is started and the trip is GUIDING. A new route starts the
 * maneuvers again ([newRoute]). Plain Kotlin.
 */
class TurnAlerts {
    private var lastManeuver: Int? = null

    /** Announce(NOW) for [maneuverIndex]: whether a heads-up goes now. */
    @Synchronized
    fun post(visible: Boolean, phase: Phase, maneuverIndex: Int): Boolean {
        if (visible || phase != Phase.GUIDING || lastManeuver == maneuverIndex) return false
        lastManeuver = maneuverIndex
        return true
    }

    /** The route was replaced (a re-route, a change of stops): its maneuvers count from 0 again. */
    @Synchronized
    fun newRoute() {
        lastManeuver = null
    }

    companion object {
        const val CHANNEL_ID = "turn_alerts"
        const val CHANNEL_NAME = "Turn alerts"
        const val NOTIFICATION_ID = 4311
        /** How long a heads-up stays (setTimeoutAfter). */
        const val SHOWN_MS = 8_000L
    }
}

/**
 * Audit F84d (0.1.43): the notification permission is asked at Start and at Resume while it is not granted and Android
 * still shows its question (never asked yet, or asked and refused once: the rationale is true); never more.
 */
object NotificationAsk {
    fun shouldAsk(granted: Boolean, askedBefore: Boolean, rationale: Boolean): Boolean = !granted && (!askedBefore || rationale)

    /** Settings' "Notifications" row. */
    const val ROW = "Notifications"
    fun detail(on: Boolean): String = if (on) "On" else "Off: guidance and turn alerts show only inside Beamline. Tap to allow them."

    /** What a refusal says (with "App settings"). */
    const val REFUSED = "Notifications are off for Beamline, so turn alerts cannot show while you use other apps. You can allow them in the app's settings."

    /** F84b: Android refused the guidance service (once per trip). */
    const val SERVICE_REFUSED = "Android did not let guidance run in the background. Keep Beamline open while you drive."
}
