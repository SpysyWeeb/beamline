package io.github.spysyweeb.beamline.feature.states

import android.app.NotificationManager
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.spysyweeb.beamline.download.FailReason
import io.github.spysyweeb.beamline.download.JobPhase
import io.github.spysyweeb.beamline.download.PauseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * F71 part 5: "Pennsylvania is ready" and a failed download arrive on the channel "Download results"
 * (default importance: the phone's normal sound, once); a pause stays on the silent "Downloads". The
 * notifications are built, not posted, in the test APK's own package (the app is not touched). The
 * sound itself cannot be heard on an emulator started with -no-audio.
 */
@RunWith(AndroidJUnit4::class)
class EndNotificationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val config = GetPacksConfig(
        catalogUrl = "", allowCleartext = false, minManifestVersion = 3, maxManifestVersion = 3,
        downloadsDir = File(context.cacheDir, "end-downloads"), stateDir = File(context.cacheDir, "end-getpacks"), freeBytes = { 0L },
        routingSetBytes = { 0L }, openStates = { Intent() }, openMap = { Intent() },
    )

    @Test
    fun readyAndFailedUseTheResultsChannel() {
        val done = StatesTestInputs.downloading.copy(phase = JobPhase.DONE)
        val failed = StatesTestInputs.downloading.copy(phase = JobPhase.FAILED, fail = FailReason.REJECTED)
        for (j in listOf(done, failed)) assertEquals("${j.phase}", "download_results", Notifications.end(context, config, j).channelId)
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel("download_results")
        assertNotNull("no channel download_results", channel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel!!.importance)
        assertEquals("Download results", channel.name.toString())
        val paused = StatesTestInputs.downloading.copy(phase = JobPhase.PAUSED, pause = PauseReason.USER)
        assertEquals("downloads", Notifications.end(context, config, paused).channelId)
    }
}
