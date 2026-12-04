package io.github.spysyweeb.beamline.app.ui

/**
 * Audit F51 (0.1.44, rule S11b): what "Search this area" needs to know about the user's moves while an area is
 * searched: whether the map was moved since the tap, and whether it rests now. Pure, main thread only; AppFlows
 * drives it and [TripGates.areaAfter] decides.
 */
internal class AreaMoves {
    private var moved = false
    private var atRest = true

    /** The tap on "Search this area": a move before it is forgotten (the search is for that window). */
    fun searchStarted() {
        moved = false
    }

    /** The user moved the map (MapGesture.CameraMovedByUser); it counts while the area is [searching]. */
    fun userMoved(searching: Boolean) {
        atRest = false
        if (searching) moved = true
    }

    /** The camera came to rest. */
    fun rested() {
        atRest = true
    }

    /** The answer is in: the chip, and whether the next rest offers the search again. */
    fun after(found: Int?, sameResults: Boolean): AreaAfter = TripGates.areaAfter(found, sameResults, moved, atRest)
}
