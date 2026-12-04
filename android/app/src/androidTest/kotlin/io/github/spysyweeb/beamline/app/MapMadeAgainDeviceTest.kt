package io.github.spysyweeb.beamline.app

import android.content.Intent
import android.graphics.PointF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.spysyweeb.beamline.api.map.CameraTarget
import io.github.spysyweeb.beamline.api.map.MapGesture
import io.github.spysyweeb.beamline.api.model.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView

/**
 * Audit F62 beside part 7a (0.1.44, rule K1b): a map Android makes again while the app lives (the activity recreated,
 * as "Don't keep activities" or the system does) keeps the zoom it had, also with a tapped place's window open, whose
 * camera target has no zoom of its own. The new MapView starts at zoom 0; before the fix it came back at about z 0.9.
 * Made as FollowGesturesDeviceTest is (MainActivity with the test place files, PV7), run by the app's screen-test
 * recipe (`install -r` both APKs, `am instrument`, never :app:connectedDebugAndroidTest).
 */
@RunWith(AndroidJUnit4::class)
class MapMadeAgainDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<BeamlineApplication>()

    private fun <T> onMain(block: () -> T): T {
        var r: Result<T>? = null
        inst.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }

    private fun waitFor(what: String, ms: Long, ok: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + ms
        while (!ok()) {
            assertTrue("$what within $ms ms", SystemClock.uptimeMillis() < until)
            Thread.sleep(50)
        }
    }

    private fun find(v: View): MapView? = v as? MapView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }

    private fun mapOf(scenario: ActivityScenario<MainActivity>): Pair<MapView, MapLibreMap> {
        var view: MapView? = null
        waitFor("the activity's map view", 10_000) {
            scenario.onActivity { a -> view = find(a.window.decorView) }
            view != null
        }
        var map: MapLibreMap? = null
        onMain { view!!.getMapAsync { map = it } }
        waitFor("its map", 10_000) { map != null }
        return view!! to map!!
    }

    /** The camera unchanged for [stillMs], and no sooner than [atLeastMs] from now. */
    private fun rest(map: MapLibreMap, stillMs: Long = 700, atLeastMs: Long = 0) {
        val start = SystemClock.uptimeMillis()
        var last = onMain { map.cameraPosition }
        var since = start
        while (true) {
            Thread.sleep(100)
            val now = onMain { map.cameraPosition }
            val t = SystemClock.uptimeMillis()
            if (now != last) {
                last = now
                since = t
            } else if (t - since >= stillMs && t - start >= atLeastMs) {
                return
            }
            assertTrue("the camera at rest within 15 s", t - start < 15_000)
        }
    }

    @Test
    fun aMapMadeAgainKeepsItsZoomUnderAPlaceWindow() {
        val intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_PRIVATE_DATA, "test")
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val g = app.graph
            waitFor("the map shown", 20_000) { onMain { g.flows.mapReady } }
            val (view, map) = mapOf(scenario)
            try {
                // street level over Perry Square, as a user's move (the director browses)
                onMain { g.flows.cameraRequest = CameraTarget(center = GeoPoint(42.1292, -80.0851), zoom = 16.0) }
                waitFor("street level", 10_000) { onMain { Math.abs(map.cameraPosition.zoom - 16.0) < 0.05 } }
                rest(map)
                // a pin dropped low on the map: its window covers it, and the director centres it above the window
                // with a target that has no zoom (K1b)
                val low = onMain { map.projection.fromScreenLocation(PointF(view.width / 2f, view.height * 0.85f)) }
                onMain { g.flows.onGesture(MapGesture.LongPress(GeoPoint(low.latitude, low.longitude))) }
                waitFor("the window's camera target, without a zoom", 10_000) {
                    g.director.target.value.let { it != null && it.center != null && it.zoom == null }
                }
                rest(map)
                val zoom = onMain { map.cameraPosition.zoom }
                assertEquals("before: the zoom the user chose", 16.0, zoom, 0.1)

                scenario.recreate()
                val (again, againMap) = mapOf(scenario)
                assertTrue("a new map view", again !== view)
                // the style loads, the window measures itself and the camera takes its insets: then at rest
                rest(againMap, stillMs = 1_000, atLeastMs = 3_000)
                assertEquals("the map made again keeps its zoom", zoom, onMain { againMap.cameraPosition.zoom }, 0.1)
            } finally {
                onMain { g.flows.closeSheet() }
            }
        }
    }
}
