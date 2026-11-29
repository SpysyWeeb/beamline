package io.github.spysyweeb.beamline.app.guidance

import io.github.spysyweeb.beamline.api.nav.END_UNDO_MS
import io.github.spysyweeb.beamline.api.nav.Phase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Audit F84 (0.1.43): the notification's End trip, the turn alerts and the notification question. */
class GuidanceAlertsTest {
    @Test
    fun oneTapOnEndTripDoesNotEndTheTripTwoWithinFiveSecondsDo() {
        val c = EndConfirm()
        assertFalse(c.tap(10_000), "the first tap only arms")
        assertTrue(c.armed(12_000), "the action reads Tap again to end")
        assertTrue(c.tap(14_000), "a second tap within 5 s ends the trip")
        assertFalse(c.armed(14_100), "ended: no longer armed")
        // after 5 s a tap arms again instead of ending
        assertFalse(c.tap(20_000))
        assertFalse(c.armed(25_001))
        assertFalse(c.tap(25_001), "5 s passed: this tap arms again")
        assertTrue(c.tap(26_000))
    }

    @Test
    fun theEndBarShowsForTheRestOfItsTimeWhenTheAppComesBack() {
        assertEquals(END_UNDO_MS - 3_000, EndConfirm.undoLeftMs(endedAtMs = 1_000, nowMs = 4_000))
        assertNull(EndConfirm.undoLeftMs(endedAtMs = 1_000, nowMs = 1_000 + END_UNDO_MS), "the Undo time is over")
        assertNull(EndConfirm.undoLeftMs(endedAtMs = null, nowMs = 4_000), "no End from the notification")
    }

    @Test
    fun aTurnAlertGoesOncePerManeuverOnlyWhileGuidingInTheBackground() {
        val t = TurnAlerts()
        assertFalse(t.post(visible = true, Phase.GUIDING, 3), "the app is in front: no alert")
        assertTrue(t.post(visible = false, Phase.GUIDING, 3))
        assertFalse(t.post(visible = false, Phase.GUIDING, 3), "the same maneuver: once")
        assertFalse(t.post(visible = false, Phase.REROUTING, 4), "re-routing: no alert")
        assertTrue(t.post(visible = false, Phase.GUIDING, 4))
        t.newRoute()
        assertTrue(t.post(visible = false, Phase.GUIDING, 4), "a new route counts its maneuvers again")
    }

    @Test
    fun notificationsAreAskedWhileAndroidStillShowsItsQuestion() {
        assertFalse(NotificationAsk.shouldAsk(granted = true, askedBefore = false, rationale = false), "granted")
        assertTrue(NotificationAsk.shouldAsk(granted = false, askedBefore = false, rationale = false), "never asked")
        assertTrue(NotificationAsk.shouldAsk(granted = false, askedBefore = true, rationale = true), "refused once: Android still asks")
        assertFalse(NotificationAsk.shouldAsk(granted = false, askedBefore = true, rationale = false), "refused for good: never more")
    }
}
