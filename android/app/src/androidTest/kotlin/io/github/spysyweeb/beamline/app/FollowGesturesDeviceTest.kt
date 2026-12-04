package io.github.spysyweeb.beamline.app

import android.content.Intent
import android.graphics.PointF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.spysyweeb.beamline.api.map.CameraMode
import io.github.spysyweeb.beamline.map.scene.CameraRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView

/**
 * Audit F62 parts 1-3 (0.1.44, rules K1, K4): what two fingers do while the map follows the user
 * (a pinch, also with one finger held still or with the first finger slipping alone first) and a double tap keep
 * following at the zoom the user left; a drag with one finger ends it; fingers that moved nothing change nothing. The
 * whole app with injected fingers (Instrumentation.sendPointerSync at the map's middle), made as ClockFormatTest is:
 * MainActivity with the test place files (`private_data test`, PV7). Run after `play.py i geo 42.1292 -80.0851` (Perry
 * Square), with location allowed, by the app's screen-test recipe (`install -r` both APKs, `am instrument -w -e class
 * io.github.spysyweeb.beamline.app.FollowGesturesDeviceTest io.github.spysyweeb.beamline.test/androidx.test.runner.AndroidJUnitRunner`,
 * never :app:connectedDebugAndroidTest). MapLibre takes two fingers for a pinch only when their span grows faster
 * than its maplibre_minimum_scale_speed (0.6 dp a millisecond, measured from the events' own times): the two-finger
 * events carry made-up times 16 ms apart, so a busy emulator does not slow the pinch MapLibre measures.
 */
@RunWith(AndroidJUnit4::class)
class FollowGesturesDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<BeamlineApplication>()
    private val followZoom = CameraRules.bundled().browseFollowZoom
    private lateinit var view: MapView
    private lateinit var map: MapLibreMap

    private fun <T> onMain(block: () -> T): T {
        var r: Result<T>? = null
        inst.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }

    private fun dp(v: Float) = v * view.resources.displayMetrics.density

    private fun waitFor(what: String, ms: Long, ok: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + ms
        while (!ok()) {
            assertTrue("$what within $ms ms", SystemClock.uptimeMillis() < until)
            Thread.sleep(50)
        }
    }

    private fun mode() = app.graph.director.state.value.mode
    private fun targetZoom() = app.graph.director.target.value?.zoom

    private fun find(v: View): MapView? = v as? MapView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }

    /** The app on the map, following the user north up, the camera at rest on them. */
    private fun following(body: () -> Unit) {
        val intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_PRIVATE_DATA, "test")
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val g = app.graph
            waitFor("the map shown", 20_000) { onMain { g.flows.mapReady } }
            scenario.onActivity { a -> view = find(a.window.decorView)!! }
            onMain { view.getMapAsync { map = it } }
            onMain { g.puck.start(g.scope) }
            // my-location: following north up (a press while following turns the compass on: then once more)
            val until = SystemClock.uptimeMillis() + 10_000
            while (!(mode() == CameraMode.BROWSE_FOLLOW && !g.director.compassFollow.value)) {
                assertTrue("following north up within 10 s: ${mode()}", SystemClock.uptimeMillis() < until)
                onMain { g.director.onMyLocation() }
                Thread.sleep(500)
            }
            waitFor("a position to follow", 15_000) { targetZoom() != null }
            rest()
            body()
        }
    }

    /** The camera at the director's zoom, unchanged for 700 ms. */
    private fun rest() {
        var last = onMain { map.cameraPosition }
        var since = SystemClock.uptimeMillis()
        val until = since + 10_000
        while (true) {
            Thread.sleep(100)
            val now = onMain { map.cameraPosition }
            if (now != last) {
                last = now
                since = SystemClock.uptimeMillis()
            } else if (SystemClock.uptimeMillis() - since >= 700) {
                val z = targetZoom()
                if (z == null || Math.abs(now.zoom - z) < 0.05) return
            }
            assertTrue("the camera at rest within 10 s", SystemClock.uptimeMillis() < until)
        }
    }

    private fun middle(): PointF = PointF(view.width / 2f, view.height / 2f)

    private fun screen(p: PointF): PointF {
        val loc = IntArray(2).also { a -> onMain { view.getLocationOnScreen(a) } }
        return PointF(p.x + loc[0], p.y + loc[1])
    }

    private fun touch(at: PointF, holdMs: Long = 50) {
        val s = screen(at)
        val down = SystemClock.uptimeMillis()
        inst.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, s.x, s.y, 0))
        Thread.sleep(holdMs)
        inst.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, s.x, s.y, 0))
    }

    private fun swipe(from: PointF, dx: Float, dy: Float) {
        val s = screen(from)
        val down = SystemClock.uptimeMillis()
        inst.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, s.x, s.y, 0))
        for (i in 1..12) {
            Thread.sleep(16)
            inst.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, s.x + dx * i / 12, s.y + dy * i / 12, 0))
        }
        inst.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, s.x + dx, s.y + dy, 0))
    }

    /**
     * Two fingers, as the helper of MapLibreControllerDeviceTest in :map:layers (test sources are not shared between
     * modules): the first goes down (with [slip], it first moves that far alone in 2 steps to where [path] starts it),
     * then the second; both move along [path] (view points at 0..1) in [steps] steps; they stay [holdMs] on the map; the
     * second lifts, then the first. The events are 16 ms apart by their own times, however long the device takes.
     */
    private fun twoFingers(steps: Int = 10, slip: PointF? = null, holdMs: Long = 0, path: (Float) -> Pair<PointF, PointF>) {
        val loc = IntArray(2).also { a -> onMain { view.getLocationOnScreen(a) } }
        val props = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val down = SystemClock.uptimeMillis()
        var time = down
        fun send(action: Int, pointers: Int, a: PointF, b: PointF) {
            val coords = arrayOf(a, b).map { p ->
                MotionEvent.PointerCoords().apply { x = p.x + loc[0]; y = p.y + loc[1]; pressure = 1f; size = 1f }
            }.toTypedArray()
            inst.sendPointerSync(
                MotionEvent.obtain(down, time, action, pointers, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0),
            )
        }
        fun send(action: Int, pointers: Int, t: Float) = path(t).let { (a, b) -> send(action, pointers, a, b) }
        fun later() {
            Thread.sleep(16)
            time += 16
        }
        val (a0, b0) = path(0f)
        if (slip == null) {
            send(MotionEvent.ACTION_DOWN, 1, 0f)
        } else {
            send(MotionEvent.ACTION_DOWN, 1, PointF(a0.x - slip.x, a0.y - slip.y), b0)
            for (i in 1..2) {
                later()
                send(MotionEvent.ACTION_MOVE, 1, PointF(a0.x - slip.x * (2 - i) / 2, a0.y - slip.y * (2 - i) / 2), b0)
            }
        }
        later()
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_POINTER_DOWN or second, 2, 0f)
        for (i in 1..steps) {
            later()
            send(MotionEvent.ACTION_MOVE, 2, i / steps.toFloat())
        }
        later()
        if (holdMs > 0) {
            Thread.sleep(holdMs)
            time = maxOf(time, SystemClock.uptimeMillis())
        }
        send(MotionEvent.ACTION_POINTER_UP or second, 2, 1f)
        time += 1
        send(MotionEvent.ACTION_UP, 1, 1f)
    }

    private fun at(dx: Float, dy: Float) = middle().let { PointF(it.x + dx, it.y + dy) }

    /** Two fingers 60 dp apart spread evenly to 240 dp apart. */
    private val evenPinch = { t: Float -> val half = dp(30f + 90f * t); at(-half, 0f) to at(half, 0f) }

    /**
     * Two fingers 60 dp apart spread evenly to 120 dp apart in 20 steps (0.19 dp a millisecond, under MapLibre's pinch
     * speed), their middle point still: MapLibre reports only `moveBegin p=2`, no camera move and no rest.
     */
    private val slowSpread = { t: Float -> val half = dp(30f + 30f * t); at(-half, 0f) to at(half, 0f) }

    /** Following goes on for [ms]. */
    private fun assertStillFollowing(what: String, ms: Long = 2_000) {
        val until = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < until) {
            assertEquals(what, CameraMode.BROWSE_FOLLOW, mode())
            Thread.sleep(50)
        }
    }

    /** After [touch]: following again, at the zoom the user chose (more than 0.5 above follow_zoom and above the zoom before). */
    private fun assertFollowsZoomedIn(what: String, touch: () -> Unit) {
        val before = targetZoom()!!
        touch()
        waitFor("$what: following again, zoomed in from $before (${mode()}, ${targetZoom()})", 5_000) {
            mode() == CameraMode.BROWSE_FOLLOW && (targetZoom() ?: 0.0).let { it > followZoom + 0.5 && it > before + 0.5 }
        }
    }

    @Test
    fun aPinchWhileFollowingKeepsFollowingAtThePinchedZoom() = following {
        assertFollowsZoomedIn("a pinch") { twoFingers(steps = 10, path = evenPinch) }
    }

    @Test
    fun aPinchWithOneFingerHeldStillKeepsFollowing() = following {
        assertFollowsZoomedIn("a pinch with one finger held still") {
            twoFingers(steps = 10) { t -> at(dp(-120f), 0f) to at(dp(-60f + 180f * t), 0f) }
        }
    }

    @Test
    fun aPinchWhoseFirstFingerSlippedKeepsFollowing() = following {
        assertFollowsZoomedIn("a pinch whose first finger slipped 10 dp alone") {
            twoFingers(steps = 10, slip = PointF(0f, dp(10f)), path = evenPinch)
        }
    }

    @Test
    fun aDragWhileFollowingEndsIt() = following {
        swipe(middle(), 0f, dp(150f))
        waitFor("a drag: browsing (${mode()})", 3_000) { mode() == CameraMode.BROWSE }
        val until = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < until) {
            assertEquals("a drag ends following for good", CameraMode.BROWSE, mode())
            Thread.sleep(50)
        }
    }

    /**
     * Audit F62 part 3 (rule K4): two fingers on the map for more than a second that moved nothing are not repeated as
     * a gesture: the map never moved, so following goes on (repeated, they ended it with no end to give it back).
     */
    @Test
    fun aTwoFingerHoldThatMovesNothingKeepsFollowing() = following {
        twoFingers(steps = 20, holdMs = 1_500, path = slowSpread)
        assertStillFollowing("two fingers held still, nothing moved")
    }

    /**
     * Audit F62 parts 1, 2 (rule K1): after two fingers that moved nothing, a short drag with one finger (20 dp, under
     * the 25 dp a lone finger may move in a pinch) still ends following: the earlier touch's pair is not this touch's.
     */
    @Test
    fun aShortDragAfterTwoFingersThatMovedNothingEndsFollowing() = following {
        twoFingers(steps = 20, path = slowSpread)
        assertStillFollowing("two fingers that moved nothing", 500)
        swipe(middle(), 0f, dp(20f))
        waitFor("a short drag: browsing (${mode()})", 3_000) { mode() == CameraMode.BROWSE }
        val until = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < until) {
            assertEquals("a short drag ends following for good", CameraMode.BROWSE, mode())
            Thread.sleep(50)
        }
    }

    @Test
    fun aDoubleTapWhileFollowingKeepsFollowing() = following {
        val before = targetZoom()!!
        touch(middle())
        Thread.sleep(80)
        touch(middle())
        waitFor("a double tap: following again, zoomed in from $before (${mode()}, ${targetZoom()})", 5_000) {
            mode() == CameraMode.BROWSE_FOLLOW && (targetZoom() ?: 0.0) > before + 0.5
        }
    }
}
