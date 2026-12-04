package io.github.spysyweeb.beamline.app.map

import kotlin.math.hypot

/**
 * Audit F62 parts 1, 2 (0.1.44, rule K1): turns MapLibre's callbacks into "was it a drag".
 * A drag is one finger alone carrying the map: any distance in a touch that never had a pair, more than
 * [SOLO_AFTER_PAIR_DP] (net) in a touch that had one (the first finger of a pinch lands, and its last lifts, a moment
 * apart). What two fingers do together (a pinch, a turn, two fingers sliding the map) and a double tap are never a
 * drag. Pure, main thread only; PackMap's MapHost feeds it in the order MapLibre 13.7.1 reports a touch on a device
 * (MapLibreControllerDeviceTest.whatMapLibreReportsForEachGesture): onMove passes only a move of the middle point
 * between the fingers, so a pair is also read from onMoveBegin with two fingers, onScaleBegin and onRotateBegin.
 */
internal class GestureWatch {
    /** The end of one touch: [dragged], and the [zoom] the camera rests at. */
    data class End(val dragged: Boolean, val zoom: Double)

    private var open = false
    private var pair = false
    private var soloMoved = false
    private var soloDx = 0f
    private var soloDy = 0f

    /** OnMoveListener.onMove: [pointers] fingers carried the map by [dxDp], [dyDp]. */
    fun moved(pointers: Int, dxDp: Float, dyDp: Float) {
        if (pointers >= 2) {
            pair = true
        } else if (dxDp != 0f || dyDp != 0f) {
            soloMoved = true
            soloDx += dxDp
            soloDy += dyDp
        }
    }

    /** The touch had a pair (onMoveBegin with two or more fingers, onScaleBegin, onRotateBegin). */
    fun paired() {
        pair = true
    }

    /**
     * A first finger came down on the map: a new touch. The notes of a touch that ended without a camera move (two
     * fingers that moved nothing: no rest follows) are forgotten. With a record open (a fling still running) they stay:
     * the rest this touch causes ends that record.
     */
    fun touchDown() {
        if (!open) forget()
    }

    /** Camera-move-started with REASON_API_GESTURE: opens a record that keeps what came just before it. */
    fun userMoveStarted() {
        open = true
    }

    /**
     * Audit F62 part 3 (rule K4): a move of the map MapLibre announced goes on (its record is open), so the fingers still
     * on the map are repeated as the user's gesture. Fingers that moved nothing are not a gesture.
     */
    val userMoving: Boolean get() = open

    /**
     * The camera came to rest: the end of the open record, or null without one (the idle of a move the gesture
     * stopped, or of a move MapLibre never announced). Either way the notes are forgotten.
     */
    fun rested(zoom: Double): End? {
        val end = if (!open) null else End(if (pair) hypot(soloDx, soloDy) > SOLO_AFTER_PAIR_DP else soloMoved, zoom)
        open = false
        forget()
        return end
    }

    private fun forget() {
        pair = false
        soloMoved = false
        soloDx = 0f
        soloDy = 0f
    }

    companion object {
        /** A lone finger in a touch that had a pair carries the map more than this (net, dp) to be a drag. */
        const val SOLO_AFTER_PAIR_DP = 25f
    }
}
