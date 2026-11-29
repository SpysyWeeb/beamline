package io.github.spysyweeb.beamline.app.update

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * Audit F13, F14 (0.1.43): what an answer of Android's installer means. Only a file that is not a newer Beamline signed
 * like this one is refused ([refuses]: deleted, never used again, until a newer release); a full phone, a blocked or
 * failed install is said and tried again.
 */
enum class InstallOutcome(val refuses: Boolean, val text: String?) {
    SUCCESS(false, null),
    /** The user said no in Android's dialog. */
    ABORTED(false, AppUpdates.TEXT_NOT_INSTALLED),
    STORAGE(false, AppUpdates.TEXT_STORAGE),
    BLOCKED(false, AppUpdates.TEXT_BLOCKED),
    /** Not an APK Android can use for this app (invalid, conflicting, incompatible). */
    BAD_FILE(true, AppUpdates.TEXT_BAD_FILE),
    FAILED(false, AppUpdates.TEXT_INSTALL_FAILED);

    companion object {
        /** [status]: PackageInstaller.EXTRA_STATUS (PENDING_USER_ACTION is the receiver's, never passed here). */
        fun of(status: Int): InstallOutcome = when (status) {
            PackageInstaller.STATUS_SUCCESS -> SUCCESS
            PackageInstaller.STATUS_FAILURE_ABORTED -> ABORTED
            PackageInstaller.STATUS_FAILURE_STORAGE -> STORAGE
            PackageInstaller.STATUS_FAILURE_BLOCKED -> BLOCKED
            PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> BAD_FILE
            else -> FAILED
        }
    }
}

/** Audit F16, F17 (0.1.43): small rules of the update flow. */
object UpdateRules {
    /** F16: how long a trip to Android's "Install unknown apps" page may take for the install to go on by itself. */
    const val PERMISSION_WAIT_MS = 5 * 60_000L

    /** F18: the "Updated to" chip goes after this. */
    const val UPDATED_CHIP_MS = 10_000L

    /**
     * F16: back from Android's page ([askedAtMs] when Continue opened it, monotonic) with the permission [granted]: the
     * install goes on by itself within [PERMISSION_WAIT_MS].
     */
    fun continueAfterPermission(askedAtMs: Long?, nowMs: Long, granted: Boolean): Boolean =
        granted && askedAtMs != null && nowMs - askedAtMs in 0..PERMISSION_WAIT_MS
}

/** Audit F17 (0.1.43): one job at a time (Check now): a call while one runs does nothing. */
class OneJob {
    private var job: Job? = null

    /** True while the job runs. */
    val running: Boolean @Synchronized get() = job?.isActive == true

    /** Starts [block] in [scope] unless one is running; false when it was not started. */
    @Synchronized
    fun launch(scope: CoroutineScope, context: CoroutineContext, block: suspend () -> Unit): Boolean {
        if (job?.isActive == true) return false
        job = scope.launch(context) { block() }
        return true
    }
}
