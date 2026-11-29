package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.app.online.EditTarget
import io.github.spysyweeb.beamline.search.Geo

/**
 * Audits F25 and F4 (0.1.43): the one thing to open once a sign-in to OpenStreetMap comes back: an edit, a new place or
 * a speed limit fix, kept [KEEP_MS] from the tap. A newer sign-in replaces it; one from Settings asks for nothing, so an
 * older one is dropped. An edit opens only over the window of its own place (the same OSM object, or a point within
 * [SAME_PLACE_M]); otherwise the user is told to tap Edit again. Plain Kotlin; nothing here is logged or kept on disk.
 */
class PendingSignIn {
    sealed interface Then {
        data class Edit(val target: EditTarget) : Then {
            override fun toString(): String = "Edit"
        }
        data class Add(val point: GeoPoint) : Then {
            override fun toString(): String = "Add"
        }
        data class Speed(val lat: Double, val lon: Double, val roadName: String?, val picked: Int?, val itemId: String?,
                         val headingDeg: Int?, val fromReport: Boolean) : Then {
            override fun toString(): String = "Speed"
        }
    }

    /** What the app does when the sign-in came back. */
    sealed interface Act {
        data object Nothing : Act
        data class Open(val then: Then) : Act
        /** The edit's place is not the window open now (or none is): "Signed in. Tap Edit again to make your change." */
        data object TapEditAgain : Act
    }

    private var then: Then? = null
    private var atMs = 0L

    /** A sign-in starts at [nowMs] (wall clock) for [then]; null (Settings): nothing to open afterwards. */
    @Synchronized
    fun signIn(then: Then?, nowMs: Long) {
        this.then = then
        atMs = nowMs
    }

    /** The sign-in failed or was given up: nothing waits. */
    @Synchronized
    fun clear() {
        then = null
    }

    /**
     * Signed in at [nowMs]: what opens, taken once. [sheetPoint] and [sheetOsm]: the place window open now (its point and
     * the OSM object it edits), or null.
     */
    @Synchronized
    fun signedIn(nowMs: Long, sheetPoint: GeoPoint?, sheetOsm: String?): Act {
        val t = then ?: return Act.Nothing
        then = null
        if (nowMs - atMs !in 0..KEEP_MS) return Act.Nothing
        if (t is Then.Edit && !samePlace(t.target, sheetPoint, sheetOsm)) return Act.TapEditAgain
        return Act.Open(t)
    }

    companion object {
        const val KEEP_MS = 15 * 60_000L
        const val SAME_PLACE_M = 10.0
        const val TAP_EDIT_AGAIN = "Signed in. Tap Edit again to make your change."

        fun samePlace(t: EditTarget, sheetPoint: GeoPoint?, sheetOsm: String?): Boolean =
            (sheetOsm != null && (sheetOsm == t.osm || sheetOsm == t.packOsm)) ||
                (sheetPoint != null && Geo.haversineKm(t.lat, t.lon, sheetPoint.lat, sheetPoint.lon) * 1000.0 <= SAME_PLACE_M)
    }
}
