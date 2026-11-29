package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.app.online.EditTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Audits F25 and F4 (0.1.43): what opens after a sign-in. Made-up places. */
class PendingSignInTest {
    private val cafeA = EditTarget("n101", "Test Cafe", 42.1000, -80.1000, null, null, null, null)
    private val pointA = GeoPoint(42.1000, -80.1000)
    private val pointB = GeoPoint(42.1100, -80.1100)

    @Test
    fun anAbandonedAddThenASignInFromSettingsOpensNothing() {
        val p = PendingSignIn()
        p.signIn(PendingSignIn.Then.Add(pointA), nowMs = 0)
        p.signIn(null, nowMs = 60_000)   // Settings' Sign in
        assertEquals(PendingSignIn.Act.Nothing, p.signedIn(nowMs = 90_000, sheetPoint = null, sheetOsm = null))
    }

    @Test
    fun anEditForAnotherPlacesWindowSaysTapEditAgain() {
        val p = PendingSignIn()
        p.signIn(PendingSignIn.Then.Edit(cafeA), nowMs = 0)
        assertEquals(PendingSignIn.Act.TapEditAgain, p.signedIn(nowMs = 30_000, sheetPoint = pointB, sheetOsm = "n202"))
        p.signIn(PendingSignIn.Then.Edit(cafeA), nowMs = 0)
        assertEquals(PendingSignIn.Act.TapEditAgain, p.signedIn(nowMs = 30_000, sheetPoint = null, sheetOsm = null), "no window open")
    }

    @Test
    fun anEditOverItsOwnWindowOpens() {
        val p = PendingSignIn()
        p.signIn(PendingSignIn.Then.Edit(cafeA), nowMs = 0)
        assertEquals(PendingSignIn.Act.Open(PendingSignIn.Then.Edit(cafeA)), p.signedIn(30_000, GeoPoint(42.10005, -80.1000), null), "5 m away")
        p.signIn(PendingSignIn.Then.Edit(cafeA), nowMs = 0)
        assertEquals(PendingSignIn.Act.Open(PendingSignIn.Then.Edit(cafeA)), p.signedIn(30_000, pointB, "n101"), "the same OSM object")
    }

    @Test
    fun aSignInOlderThanFifteenMinutesOpensNothingAndANewerOneReplacesIt() {
        val p = PendingSignIn()
        p.signIn(PendingSignIn.Then.Add(pointA), nowMs = 0)
        assertEquals(PendingSignIn.Act.Nothing, p.signedIn(nowMs = PendingSignIn.KEEP_MS + 1, sheetPoint = null, sheetOsm = null))
        val speed = PendingSignIn.Then.Speed(42.1, -80.1, "Test Road", null, null, 90, fromReport = true)
        p.signIn(PendingSignIn.Then.Add(pointA), nowMs = 0)
        p.signIn(speed, nowMs = 1_000)
        assertEquals(PendingSignIn.Act.Open(speed), p.signedIn(nowMs = 2_000, sheetPoint = null, sheetOsm = null))
        assertEquals(PendingSignIn.Act.Nothing, p.signedIn(nowMs = 3_000, sheetPoint = null, sheetOsm = null), "taken once")
    }
}
