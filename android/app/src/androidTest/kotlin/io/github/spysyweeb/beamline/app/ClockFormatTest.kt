package io.github.spysyweeb.beamline.app

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Audit F86 (0.1.43): the phone's 12/24-hour setting is followed while the app is open (MainActivity's ContentObserver on
 * Settings.System.TIME_12_24), not only at the next start. The activity runs with the test place files
 * (`private_data test`, PV7); the phone's own setting is put back afterwards.
 */
@RunWith(AndroidJUnit4::class)
class ClockFormatTest {
    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }.trim()
    }

    private fun waitFor(what: String, ms: Long, ok: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + ms
        while (!ok()) {
            assertTrue("$what within $ms ms", SystemClock.uptimeMillis() < until)
            Thread.sleep(50)
        }
    }

    @Test
    fun theClockFormatFollowsThePhonesSettingWhileTheAppIsOpen() {
        val before = shell("settings get system time_12_24")
        val app = ApplicationProvider.getApplicationContext<BeamlineApplication>()
        val intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_PRIVATE_DATA, "test")
        try {
            ActivityScenario.launch<MainActivity>(intent).use {
                val clock24h = app.graph.clock24h
                shell("settings put system time_12_24 24")
                waitFor("24-hour", 2_000) { clock24h.value }
                shell("settings put system time_12_24 12")
                waitFor("12-hour", 2_000) { !clock24h.value }
                shell("settings put system time_12_24 24")
                waitFor("24-hour again", 2_000) { clock24h.value }
            }
        } finally {
            if (before.isEmpty() || before == "null") shell("settings delete system time_12_24") else shell("settings put system time_12_24 $before")
        }
    }
}
