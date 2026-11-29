package io.github.spysyweeb.beamline.feature.drive

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.nav.GpsState
import io.github.spysyweeb.beamline.api.nav.Phase
import io.github.spysyweeb.beamline.api.nav.ProblemKind
import io.github.spysyweeb.beamline.api.nav.TripProblem
import io.github.spysyweeb.beamline.api.nav.TripState
import io.github.spysyweeb.beamline.api.nav.TripStop
import io.github.spysyweeb.beamline.feature.drive.Exit24.downsDrive
import io.github.spysyweeb.beamline.feature.drive.Exit24.present
import io.github.spysyweeb.beamline.feature.drive.Exit24.sheetz
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Rule R3: the resume card ("Continue to …?"); play test P27: a simulated drive offered again says so. */
class ResumePresentTest {

    @Test
    fun `P27 a simulated drive offered after a restart says it is simulated`() {
        val offered = TripState(phase = Phase.RESUME_OFFERED, stops = listOf(TripStop(downsDrive)), resumeSimulated = true)
        assertEquals(ResumeUi("Downs Drive", 1, simulated = true), present(offered).resume)
        assertEquals(ResumeUi("Downs Drive", 1), present(offered.copy(resumeSimulated = false)).resume)
        val zoo = Place("Erie Zoo", GeoPoint(42.1489, -80.0869), PlaceSource.SEARCH)
        assertEquals(ResumeUi("Erie Zoo", 2, simulated = true), present(offered.copy(stops = listOf(TripStop(sheetz, reached = true), TripStop(downsDrive), TripStop(zoo)))).resume)
        // the card's words
        assertEquals("Continue the simulated drive to Erie Zoo?", DriveTexts.continueTo("Erie Zoo", true))
        assertEquals("Continue the simulated drive?", DriveTexts.continueTo(" ", true))
        assertEquals("Continue to Erie Zoo?", DriveTexts.continueTo("Erie Zoo"))
        assertEquals("Continue to Erie Zoo?", DriveTexts.continueTo("Erie Zoo", false))
        assertEquals("Continue your trip?", DriveTexts.continueTo(""))
    }

    /**
     * Audit F12 (0.1.43): while Continue works the card says what it waits for (the session's origin wait sets
     * gps WAITING, then plans), and after a Continue that did not start guidance it says why.
     */
    @Test
    fun `F12 the resume card says what Continue waits for, and why the last Continue failed`() {
        val offered = TripState(phase = Phase.RESUME_OFFERED, stops = listOf(TripStop(downsDrive)))
        // nothing running, nothing failed: neither line
        val idle = present(offered).resume!!
        assertNull(idle.busyText)
        assertNull(idle.problem)
        // Continue tapped, no fix yet: the session waits for one (replanning, gps WAITING)
        assertEquals("Waiting for GPS…", present(offered.copy(replanning = true, gps = GpsState.WAITING)).resume!!.busyText)
        // the fix came (gps back to OFF until guidance), or one was there: the route is being planned
        assertEquals("Planning the route…", present(offered.copy(replanning = true, gps = GpsState.OFF)).resume!!.busyText)
        assertEquals("Planning the route…", present(offered.copy(replanning = true, gps = GpsState.GOOD)).resume!!.busyText)
        // no position within the wait: the card says so, and that Continue tries again
        val noFix = offered.copy(problem = TripProblem(ProblemKind.NO_POSITION, "No GPS position yet. Choose a start point or try again.", true))
        assertEquals("No GPS position yet. Tap Continue to try again.", present(noFix).resume!!.problem)
        assertNull(present(noFix).resume!!.busyText)
        // any other problem: its own words
        val packsBusy = TripProblem(ProblemKind.PACKS_BUSY, "A state is being installed. Start again when it has finished.", true)
        assertEquals(packsBusy.text, present(offered.copy(problem = packsBusy)).resume!!.problem)
        // a Continue running again: the last one's problem is not shown under the busy line
        val again = present(noFix.copy(replanning = true, gps = GpsState.WAITING)).resume!!
        assertEquals("Waiting for GPS…", again.busyText)
        assertNull(again.problem)
        // the simulated drive keeps its words beside them
        assertEquals(ResumeUi("Downs Drive", 1, simulated = true, busyText = "Planning the route…"),
            present(offered.copy(replanning = true, resumeSimulated = true)).resume)
    }
}
