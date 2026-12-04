package io.github.spysyweeb.beamline.app

import io.github.spysyweeb.beamline.api.map.CameraTarget
import io.github.spysyweeb.beamline.api.map.EdgeInsetsDp
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.app.map.onNewMap
import io.github.spysyweeb.beamline.app.map.LastCameraStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Where the map was left (K1, docs/next-round.md item 5): kept for the next cold start without a position. */
class LastCameraTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `the camera is kept and read back, a missing, broken or foreign file reads as none`() {
        val file = File(dir, LastCameraStore.FILE_NAME)
        val store = LastCameraStore(file)
        assertNull(store.read())
        // downtown Erie, street level
        store.write(LastCameraStore.Camera(GeoPoint(42.1292, -80.0851), 16.25))
        assertEquals(LastCameraStore.Camera(GeoPoint(42.1292, -80.0851), 16.25), store.read())
        assertEquals(false, File(dir, LastCameraStore.FILE_NAME + ".tmp").exists())
        for (text in listOf("", "{\"lat\": 42.1}", "beamline-last-camera/2 42.1 -80.1 16", "beamline-last-camera/1 42.1 -80.1",
            "beamline-last-camera/1 95 -80.1 16", "beamline-last-camera/1 42.1 -80.1 40", "beamline-last-camera/1 a b c")) {
            file.writeText(text)
            assertNull(store.read(), text)
        }
    }
    /** Audit F62 beside part 7a (0.1.44, rule K1b): a map Android made again keeps its zoom under a target without one (K1b, F59). */
    @Test
    fun aMapMadeAgainKeepsItsZoomUnderATargetThatHasNone() {
        val square = GeoPoint(42.1292, -80.0851)
        val k1b = CameraTarget(center = square, padding = EdgeInsetsDp(top = 120f))
        assertEquals(k1b.copy(zoom = 15.2), k1b.onNewMap(placed = false, againCenter = square, againZoom = 15.2))
        val reset = CameraTarget(bearingDeg = 0.0)
        assertEquals(CameraTarget(center = square, zoom = 15.2), reset.onNewMap(placed = false, againCenter = square, againZoom = 15.2), "no centre: the one it had")
        val zoomed = CameraTarget(center = square, zoom = 16.0)
        assertEquals(zoomed, zoomed.onNewMap(placed = false, againCenter = square, againZoom = 15.2), "a target with a zoom")
        val fit = CameraTarget(fit = Bounds(west = -80.09, south = 42.12, east = -80.08, north = 42.14))
        assertEquals(fit, fit.onNewMap(placed = false, againCenter = square, againZoom = 15.2), "a fit")
        assertEquals(k1b, k1b.onNewMap(placed = true, againCenter = square, againZoom = 15.2), "the camera is placed already")
        assertEquals(k1b, k1b.onNewMap(placed = false, againCenter = null, againZoom = 0.0), "no earlier map")
    }

    /**
     * Audit F62 beside part 7a: the director's K1b target eases (800 ms), but a map made again is placed at once. Its
     * MapView starts at zoom 0, and a target without a zoom that came while an ease from there still ran (the window's
     * insets settling a moment after the style loaded) kept the zoom the ease had reached: the map came back at z 0.9.
     */
    @Test
    fun aMapMadeAgainIsPlacedAtOnceNotEasedFromZoomZero() {
        val square = GeoPoint(42.1292, -80.0851)
        val k1b = CameraTarget(center = square, padding = EdgeInsetsDp(top = 120f), animateMs = 800)
        assertEquals(k1b.copy(zoom = 15.2, animateMs = 0, ease = false), k1b.onNewMap(placed = false, againCenter = square, againZoom = 15.2))
        val reset = CameraTarget(bearingDeg = 0.0, animateMs = 800, ease = true)
        assertEquals(CameraTarget(center = square, zoom = 15.2), reset.onNewMap(placed = false, againCenter = square, againZoom = 15.2))
        assertEquals(k1b, k1b.onNewMap(placed = true, againCenter = square, againZoom = 15.2), "placed: the director's ease as it is")
    }
}
