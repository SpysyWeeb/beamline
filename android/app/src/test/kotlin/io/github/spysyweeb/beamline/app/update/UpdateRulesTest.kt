package io.github.spysyweeb.beamline.app.update

import android.content.pm.PackageInstaller
import io.github.spysyweeb.beamline.app.BuildConfig
import io.github.spysyweeb.beamline.download.AppUpdate
import io.github.spysyweeb.beamline.download.AppUpdater
import io.github.spysyweeb.beamline.download.UpdateApk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Audits F13-F18 and F6 (0.1.43): the app's side of its own updates. */
class UpdateRulesTest {
    @Test
    fun onlyABadFileIsRefusedAndEveryFailureSaysWhy() {
        assertFalse(InstallOutcome.of(PackageInstaller.STATUS_FAILURE_STORAGE).refuses, "a full phone never refuses the version")
        assertEquals(AppUpdates.TEXT_STORAGE, InstallOutcome.of(PackageInstaller.STATUS_FAILURE_STORAGE).text)
        assertFalse(InstallOutcome.of(PackageInstaller.STATUS_FAILURE_BLOCKED).refuses)
        assertEquals(AppUpdates.TEXT_BLOCKED, InstallOutcome.of(PackageInstaller.STATUS_FAILURE_BLOCKED).text)
        assertFalse(InstallOutcome.of(PackageInstaller.STATUS_FAILURE).refuses)
        assertEquals(AppUpdates.TEXT_INSTALL_FAILED, InstallOutcome.of(PackageInstaller.STATUS_FAILURE).text)
        for (bad in listOf(PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)) {
            assertTrue(InstallOutcome.of(bad).refuses, "status $bad: not a file this phone can use")
            assertEquals(AppUpdates.TEXT_BAD_FILE, InstallOutcome.of(bad).text)
        }
        assertEquals(AppUpdates.TEXT_NOT_INSTALLED, InstallOutcome.of(PackageInstaller.STATUS_FAILURE_ABORTED).text)
        assertFalse(InstallOutcome.of(PackageInstaller.STATUS_FAILURE_ABORTED).refuses)
        // F14: no promise of a retry that never comes
        assertEquals("The downloaded update could not be used and was deleted. Beamline waits for the next release.", AppUpdates.TEXT_BAD_FILE)
    }

    private val update = AppUpdate(versionCode = 99, versionName = "9.9.9", minSdk = 26, publishedUtc = "2026-11-28T00:00:00Z", notes = "Faster search.\nA new map style.", apks = emptyMap())
    private val apk = UpdateApk(file = "beamline-9.9.9.apk", size = 50L * 1_048_576, sha256 = "0".repeat(64))

    @Test
    fun settingsSaysWhatKindOfFailureItWas() {
        fun failed(kind: AppUpdater.FailKind, need: Long = 0) = UpdateTexts.line(AppUpdater.State.Failed("x", null, kind, need), null)
        assertEquals("Could not reach GitHub. Beamline will try again later.", failed(AppUpdater.FailKind.NETWORK))
        assertEquals("Not enough free space for the update (70 MB needed).", failed(AppUpdater.FailKind.SPACE, 70L * 1_048_576))
        assertEquals("The download was damaged. Beamline will download it again.", failed(AppUpdater.FailKind.BAD_DOWNLOAD))
        assertEquals("This release has no version for this phone.", failed(AppUpdater.FailKind.NO_APK))
        assertEquals("Could not read the update information. Beamline will try again later.", failed(AppUpdater.FailKind.BAD_UPDATE_JSON))
        assertEquals("Beamline 9.9.9 could not be used on this phone. Waiting for the next release.",
            UpdateTexts.line(AppUpdater.State.UpToDate(1L, refusedVersion = "9.9.9"), null))
        assertEquals("Beamline ${BuildConfig.VERSION_NAME} is the newest", UpdateTexts.line(AppUpdater.State.UpToDate(1L), null))
        assertEquals("Beamline 9.9.9 is ready. It installs after your trip.",
            UpdateTexts.line(AppUpdater.State.Ready(update, File("x.apk")), null, guiding = true))
        assertEquals("Beamline 9.9.9 is ready to install", UpdateTexts.line(AppUpdater.State.Ready(update, File("x.apk")), null))
    }

    @Test
    fun theReleaseNotesShowUnderTheLine() {
        assertEquals("What's new: Faster search.\nA new map style.", UpdateTexts.notes(AppUpdater.State.Ready(update, File("x.apk"))))
        assertEquals("What's new: Faster search.\nA new map style.", UpdateTexts.notes(AppUpdater.State.Available(update, "arm64-v8a", apk)))
        assertNull(UpdateTexts.notes(AppUpdater.State.Ready(update.copy(notes = " "), File("x.apk"))))
        assertNull(UpdateTexts.notes(AppUpdater.State.Idle))
    }

    @Test
    fun theInstallGoesOnByItselfOnlyWhenTheUserComesBackSoonWithThePermission() {
        assertTrue(UpdateRules.continueAfterPermission(askedAtMs = 1_000, nowMs = 61_000, granted = true))
        assertFalse(UpdateRules.continueAfterPermission(askedAtMs = 1_000, nowMs = 61_000, granted = false))
        assertFalse(UpdateRules.continueAfterPermission(askedAtMs = 1_000, nowMs = 1_000 + UpdateRules.PERMISSION_WAIT_MS + 1, granted = true))
        assertFalse(UpdateRules.continueAfterPermission(askedAtMs = null, nowMs = 61_000, granted = true))
    }

    @Test
    fun checkNowRunsOneCheckAtATime() = runBlocking<Unit> {
        val one = OneJob()
        val gate = CompletableDeferred<Unit>()
        val runs = AtomicInteger()
        assertTrue(one.launch(this, Dispatchers.Default) { runs.incrementAndGet(); gate.await() })
        assertFalse(one.launch(this, Dispatchers.Default) { runs.incrementAndGet() }, "a tap while one runs does nothing")
        assertTrue(one.running)
        gate.complete(Unit)
        while (one.running) kotlinx.coroutines.delay(5)
        assertEquals(1, runs.get())
        assertTrue(one.launch(this, Dispatchers.Default) { runs.incrementAndGet() }, "the next tap after it ended checks again")
    }
}
