package io.github.spysyweeb.beamline.app.location

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.location.Compass
import io.github.spysyweeb.beamline.location.Heading
import io.github.spysyweeb.beamline.location.HeadingSource
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Compass headings from the rotation-vector sensor (gyroscope, accelerometer and magnetometer
 * fused by Android). The direction math is in :core:location ([Compass]); this class only reads
 * the sensor and turns magnetic north into true north with the declination at the last fix.
 * No sensor: no headings, and the puck has no cone. The review of audit F85 (0.1.43): its accuracy
 * is the magnetometer's, read beside it at a low rate ([CompassAccuracy]).
 */
class RotationVectorHeadingSource(
    private val context: Context,
    /** SensorManager's delay: SENSOR_DELAY_UI for the puck's cone; for the compass-turned map (K1a) a period in microseconds (8000). */
    private val delay: Int = SensorManager.SENSOR_DELAY_UI,
    /** Audit F85 (0.1.43): the phone's last known position, for the declination before the first fix; null: none. */
    private val lastKnown: () -> GeoPoint? = { null },
    /** Audit F85: the compass's accuracy (the magnetometer's) went below medium (true) or back (false); called on a change only. */
    private val onAccuracy: (low: Boolean) -> Unit = {},
    private val lastLocation: () -> Location?,
) : HeadingSource {

    override fun headings(): Flow<Heading> = callbackFlow {
        val sm = context.getSystemService(SensorManager::class.java)
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensor == null) {
            close()
            return@callbackFlow
        }
        // the review of F85: the calibration is the magnetometer's, read beside it at a low rate (Android reports every
        // rotation vector's accuracy as HIGH); no magnetometer: HIGH
        val magnetometer = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        val r = FloatArray(9)
        var declination: Float? = null
        var declinationAt: Location? = null
        /** F85: the declination from the last known position, used until a fix gives one. */
        var knownDeclination: Float? = null
        val calibration = CompassAccuracy()
        // the review of F85: no last known position: asked again every few seconds, not on each event (binder calls)
        val lookUp = RetryEvery(RetryEvery.LAST_KNOWN_MS) { SystemClock.elapsedRealtime() }
        var low: Boolean? = null
        fun noteAccuracy() {
            val now = calibration.low
            if (now != low) {
                low = now
                onAccuracy(now)
                Log.i(TAG, if (now) "compass accuracy low" else "compass accuracy ok") // log-ok: one of two fixed texts
            }
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_MAGNETIC_FIELD) {
                    calibration.onMagnetometer(event.accuracy)
                    noteAccuracy()
                    return
                }
                calibration.onRotationVector(event.accuracy)
                noteAccuracy()
                SensorManager.getRotationMatrixFromVector(r, event.values)
                val magnetic = Compass.azimuth(r, displayRotation()) ?: return
                val loc = lastLocation()
                if (loc != null && (declinationAt == null || declinationAt!!.distanceTo(loc) > 10_000f)) {
                    declination = GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), loc.altitude.toFloat(), System.currentTimeMillis()).declination
                    declinationAt = loc
                }
                if (declination == null && knownDeclination == null && lookUp.due()) {
                    knownDeclination = lastKnown()?.let { GeomagneticField(it.lat.toFloat(), it.lon.toFloat(), 0f, System.currentTimeMillis()).declination }
                }
                // F85: no heading until the declination is known (never magnetic north), none at low accuracy
                val heading = HeadingGate.heading(magnetic, declination ?: knownDeclination, calibration.accuracy) ?: return
                trySend(Heading(heading, SystemClock.elapsedRealtime()))
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD) {
                    calibration.onMagnetometer(accuracy)
                    noteAccuracy()
                }
            }
        }
        sm.registerListener(listener, sensor, delay)
        magnetometer?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        awaitClose { sm.unregisterListener(listener) }
    }

    companion object {
        private const val TAG = "BeamlineLocation"

        /** Audit F63 part 2 (0.1.44): the phone has the rotation-vector sensor the compass-turned map needs. */
        fun hasSensor(context: Context): Boolean =
            context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
    }

    // The application context has no display of its own (Context.getDisplay throws there), so ask
    // the display manager for the built-in display.
    private fun displayRotation(): Int =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
}
