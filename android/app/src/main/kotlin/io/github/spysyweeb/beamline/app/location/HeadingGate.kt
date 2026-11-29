package io.github.spysyweeb.beamline.app.location

import io.github.spysyweeb.beamline.location.Compass

/**
 * Audit F85 (0.1.43): what the rotation-vector sensor's heading may be used for. No heading until the magnetic
 * declination is known (from a fix, else the phone's last known position): true north, never magnetic north; and none
 * while the sensor's accuracy is below [ACCURACY_MEDIUM] (a magnetic mount, a compass that needs calibrating).
 * Plain Kotlin.
 */
object HeadingGate {
    /** SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM. */
    const val ACCURACY_MEDIUM = 2

    /** The true heading for [magneticDeg] with [declinationDeg] at [accuracy], or null when none may be sent. */
    fun heading(magneticDeg: Float, declinationDeg: Float?, accuracy: Int): Float? =
        if (declinationDeg == null || low(accuracy)) null else Compass.normalize(magneticDeg + declinationDeg)

    /** The accuracy is low (the hint "Compass accuracy is low" while the map turns with the compass). */
    fun low(accuracy: Int): Boolean = accuracy < ACCURACY_MEDIUM

    const val LOW_HINT = "Compass accuracy is low. Move the phone in a figure 8 to calibrate it."
}

/**
 * The review of audit F85 (0.1.43): the compass's calibration. Android hands a rotation vector's events and its
 * onAccuracyChanged a status of HIGH always (its sensor JNI passes the real status only for the raw sensors), so the
 * accuracy that counts is the magnetometer's (TYPE_MAGNETIC_FIELD, read beside the rotation vector at a low rate).
 * HIGH until the magnetometer reports one (no magnetometer: no hint, headings sent). Plain Kotlin.
 */
class CompassAccuracy {
    var accuracy: Int = ACCURACY_HIGH
        private set

    /** The magnetometer's status (its events' accuracy, or its onAccuracyChanged). */
    fun onMagnetometer(a: Int) {
        accuracy = a
    }

    /** A rotation vector's status: always HIGH on Android, so it tells nothing and is not used. */
    @Suppress("UNUSED_PARAMETER")
    fun onRotationVector(a: Int) = Unit

    val low: Boolean get() = HeadingGate.low(accuracy)

    companion object {
        /** SensorManager.SENSOR_STATUS_ACCURACY_HIGH. */
        const val ACCURACY_HIGH = 3
    }
}

/**
 * The review of audit F85: a lookup that found nothing (the phone's last known position, for the declination) is tried
 * again only once every [everyMs], not on every sensor event (125 a second for the compass-turned map). Plain Kotlin.
 */
class RetryEvery(private val everyMs: Long, private val clock: () -> Long) {
    private var lastMs: Long? = null

    /** True when the lookup may run now (and the time is taken). */
    fun due(): Boolean {
        val now = clock()
        val last = lastMs
        if (last != null && now - last < everyMs) return false
        lastMs = now
        return true
    }

    companion object {
        /** The last known position, looked up again at most this often while none is found. */
        const val LAST_KNOWN_MS = 5_000L
    }
}
