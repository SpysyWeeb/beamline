package io.github.spysyweeb.beamline.app.update

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.spysyweeb.beamline.app.BuildConfig
import io.github.spysyweeb.beamline.download.AppUpdater
import io.github.spysyweeb.beamline.download.DownloadRules
import io.github.spysyweeb.beamline.download.net.CatalogAddress
import io.github.spysyweeb.beamline.download.net.PackHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Item 41 (docs/app-updates-design.md 4): Beamline's own updates from the app repository's GitHub
 * releases. [AppUpdater] (`:core:download`) checks and downloads; this class adds what needs Android:
 * downloads by themselves only on an unmetered network (a tap may use mobile data), the signing
 * certificate and version of the downloaded APK, the install with [PackageInstaller] (silent when
 * Android allows it: Android 12+ and Beamline the installer of record, i.e. after the first update
 * the user confirmed), never while guiding, and the "Updated to" note after a new version starts.
 * Off in builds without an update address (debug builds).
 */
class AppUpdates(private val app: android.content.Context, private val scope: CoroutineScope) {
    private val dir = File(app.cacheDir, "app-update")
    private val seenFile = File(app.filesDir, "app-update-seen.json")
    private val lock = Mutex()
    private val updater: AppUpdater? = BuildConfig.UPDATE_URL.takeIf { it.isNotEmpty() }?.let { url ->
        val address = CatalogAddress.parse(url, allowCleartext = false) ?: return@let null
        AppUpdater(address, PackHttp(address, DownloadRules()), dir, BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT,
            Build.SUPPORTED_ABIS.toList())
    }

    /** True in a build that can update itself. */
    val available: Boolean get() = updater != null

    val state: StateFlow<AppUpdater.State> = updater?.state ?: MutableStateFlow(AppUpdater.State.Idle)

    private val _updatedNote = MutableStateFlow(updatedNoteAtStart())
    /** "Updated to 0.1.26" once after the app started as a newer version than it last ran as; null after. */
    val updatedNote: StateFlow<String?> = _updatedNote.asStateFlow()

    private val _problem = MutableStateFlow<String?>(null)
    /** The last install problem in words (a bad file, a refused install), for Settings; null when none. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** True while an activity of the app is started (MainActivity.onStart to onStop): Android's dialog may open. */
    @Volatile var foreground: Boolean = false

    /** An install session is being written or committed and its result is not back yet (UpdateReceiver). Audit F16: the chip says so. */
    private val _installing = MutableStateFlow(false)
    val installing: StateFlow<Boolean> = _installing.asStateFlow()

    /** Audit F16 (0.1.43): the dialog that explains Android's "Install unknown apps" page before it opens. */
    private val _askPermission = MutableStateFlow(false)
    val askPermission: StateFlow<Boolean> = _askPermission.asStateFlow()
    /** When Continue opened that page (monotonic); the install goes on by itself when the user is back in time. */
    @Volatile private var permissionAskedAtMs: Long? = null

    /** Failed installs of a version in this process (audit F13: two stop the silent install on leaving, nothing more). */
    private val failures = HashMap<Long, Int>()
    /** Audit F17: versions whose silent install Android wanted confirmed while the app was in the background (this process). */
    private val silentRefused = HashSet<Long>()
    /** Audit F17: the last file checked and its answer, by (path, length, last modified). */
    private var checked: Pair<Triple<String, Long, Long>, String?>? = null
    /** Audit F17: one Check now at a time. */
    private val checkJob = OneJob()

    fun dismissUpdatedNote() {
        _updatedNote.value = null
    }

    /** The daily check (MainActivity.onStart, when the user allows it); a found update downloads by itself on Wi-Fi only. */
    fun onAppVisible(allowed: Boolean, guiding: () -> Boolean) {
        val u = updater ?: return
        if (!allowed) return
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                _problem.value = null   // audit F14: an old install problem does not outlive a new check
                u.check(force = false)
                if (u.state.value is AppUpdater.State.Available && unmetered() && !guiding()) u.download()
            }
        }
    }

    /** Settings' "Check now": asks at once and downloads on any network (the user's tap); a tap while one runs does nothing (F17). */
    fun checkNow(guiding: () -> Boolean) {
        val u = updater ?: return
        if (UpdateTexts.checking(u.state.value)) return
        checkJob.launch(scope, Dispatchers.IO) {
            lock.withLock {
                _problem.value = null
                u.check(force = true)
                if (u.state.value is AppUpdater.State.Available && !guiding()) u.download()
            }
        }
    }

    /**
     * Installs a downloaded update: on the chip's tap or Settings' Install ([activity] given: the first update shows Android's
     * dialogs) or when the user leaves the app ([activity] null: only when it can be silent, and not for a version that
     * failed twice or that Android wanted confirmed in the background in this process: F13, F17). Never while guiding.
     * Audit F16: without Android's "Install unknown apps" permission a dialog explains it first ([askPermission]).
     */
    fun install(activity: Activity?, guiding: Boolean) {
        val u = updater ?: return
        val r = state.value as? AppUpdater.State.Ready ?: return
        if (guiding || _installing.value) return
        if (activity == null) {
            val v = r.update.versionCode
            if ((failures[v] ?: 0) >= 2 || v in silentRefused || !canBeSilent()) return
        }
        val pm = app.packageManager
        if (!pm.canRequestPackageInstalls()) {
            if (activity != null) _askPermission.value = true
            return
        }
        scope.launch(Dispatchers.IO) { lock.withLock {
            // under the lock: no check or download runs meanwhile, and the state is read again
            val ready = u.state.value as? AppUpdater.State.Ready ?: return@withLock
            if (!_installing.compareAndSet(false, true)) return@withLock
            _problem.value = null   // audit F14
            var committed = false
            var id = -1
            // audit F15: whatever throws here, the flag is reset and the problem said; only a file that is not a newer
            // Beamline signed like this one is refused
            try {
                val bad = checkFileOnce(ready.file)
                if (bad != null) {
                    _problem.value = bad
                    u.refuse(ready.update.versionCode, ready.file)
                    return@withLock
                }
                val installer = pm.packageInstaller
                // a session left by an earlier attempt (the process ended, a dialog never opened) goes first
                installer.mySessions.forEach { s -> try { installer.abandonSession(s.sessionId) } catch (_: Exception) {} }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(ready.file.length())
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                id = installer.createSession(params)
                installer.openSession(id).use { s ->
                    s.openWrite("beamline.apk", 0, ready.file.length()).use { out ->
                        ready.file.inputStream().use { it.copyTo(out) }
                        s.fsync(out)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pi = PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java).setPackage(app.packageName), flags)
                    s.commit(pi.intentSender)
                }
                committed = true
            } catch (e: Exception) {
                Log.w(TAG, "install failed: ${e.javaClass.simpleName}") // log-ok: an exception's class
                if (id >= 0) try { pm.packageInstaller.abandonSession(id) } catch (_: Exception) {}
                _problem.value = TEXT_INSTALL_FAILED
            } finally {
                if (!committed) _installing.value = false
            }
        } }
    }

    /** Audit F16: Continue on the dialog: Android's page opens; back with the permission, the install goes on ([onResume]). */
    fun openPermissionPage(activity: Activity) {
        _askPermission.value = false
        permissionAskedAtMs = SystemClock.elapsedRealtime()
        try {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
        } catch (e: RuntimeException) {
            Log.w(TAG, "install permission page not opened: ${e.javaClass.simpleName}") // log-ok: an exception's class
            permissionAskedAtMs = null
        }
    }

    /** Audit F16: Cancel on the dialog. */
    fun cancelPermission() {
        _askPermission.value = false
    }

    /** Audit F16: the activity is in front again: an install whose permission was just given goes on. */
    fun onResume(activity: Activity, guiding: Boolean) {
        val at = permissionAskedAtMs ?: return
        if (!UpdateRules.continueAfterPermission(at, SystemClock.elapsedRealtime(), app.packageManager.canRequestPackageInstalls())) {
            if (SystemClock.elapsedRealtime() - at > UpdateRules.PERMISSION_WAIT_MS) permissionAskedAtMs = null
            return
        }
        permissionAskedAtMs = null
        install(activity, guiding)
    }

    /**
     * UpdateReceiver: Android answered the install with [status] (PackageInstaller.EXTRA_STATUS). [background]: Android wanted
     * the user to confirm while the app was in the background, so the dialog did not open (F17: that version is not tried
     * silently again in this process; nothing is said). Otherwise [InstallOutcome]: only a file Android cannot use for this
     * app is refused (F13); a full phone, a blocked or failed install, or the user's no is said and can be tried again.
     */
    fun installEnded(status: Int, background: Boolean = false) {
        _installing.value = false
        val ready = state.value as? AppUpdater.State.Ready ?: return
        val v = ready.update.versionCode
        if (background) {
            silentRefused += v
            return
        }
        val o = InstallOutcome.of(status)
        if (o == InstallOutcome.SUCCESS) return
        _problem.value = o.text
        if (o == InstallOutcome.ABORTED) return
        failures[v] = (failures[v] ?: 0) + 1
        if (o.refuses) scope.launch(Dispatchers.IO) { lock.withLock { updater?.refuse(v, ready.file) } }
    }

    /** Audit F17: [checkFile], once per file as it is on disk (a silent attempt after each backgrounding read the APK anew). */
    private fun checkFileOnce(file: File): String? {
        val key = Triple(file.path, file.length(), file.lastModified())
        checked?.takeIf { it.first == key }?.let { return it.second }
        val answer = checkFile(file)
        checked = key to answer
        return answer
    }

    /** Silent installs need Android 12+ and Beamline as the app that installed the current version. */
    private fun canBeSilent(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return try {
            app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName == app.packageName
        } catch (_: Exception) {
            false
        }
    }

    /** Null when the file is this app, newer, and signed like the installed one; else the problem in words. */
    private fun checkFile(file: File): String? {
        val pm = app.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.path, flags) ?: return TEXT_BAD_FILE
        if (archive.packageName != app.packageName) return TEXT_BAD_FILE
        val installed = pm.getPackageInfo(app.packageName, flags)
        if (versionCode(archive) <= versionCode(installed)) return TEXT_BAD_FILE
        if (signers(archive) != signers(installed)) return TEXT_BAD_FILE
        return null
    }

    private fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()

    private fun signers(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") p.signatures
        return sigs.orEmpty().map { it.toCharsString() }.toSet()
    }

    private fun unmetered(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Reads and updates app-update-seen.json: the version code the app last started as. */
    private fun updatedNoteAtStart(): String? = try {
        val last = seenFile.takeIf { it.isFile }?.readText()?.let { Regex("\"version_code\":(\\d+)").find(it)?.groupValues?.get(1)?.toLong() }
        val now = BuildConfig.VERSION_CODE.toLong()
        if (last != now) {
            seenFile.parentFile?.mkdirs()
            seenFile.writeText("{\"version_code\":$now}")
        }
        if (last != null && now > last) "$TEXT_UPDATED ${BuildConfig.VERSION_NAME}" else null
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "Beamline.update"
        const val TEXT_UPDATED = "Updated to"
        /** Audit F14 (0.1.43): a refused version is never tried again; the next release replaces it. */
        const val TEXT_BAD_FILE = "The downloaded update could not be used and was deleted. Beamline waits for the next release."
        const val TEXT_INSTALL_FAILED = "The update could not be installed. Try again from Settings."
        /** Audit F13 (0.1.43): the installer's own reasons, said; the version is not refused for them. */
        const val TEXT_STORAGE = "Not enough free space to install the update. Free some space, then tap Install."
        const val TEXT_BLOCKED = "Android blocked the update. Try again from Settings."
        /** Audit F16 (0.1.43): the user said no in Android's dialog. */
        const val TEXT_NOT_INSTALLED = "The update was not installed. Tap Install to try again."
    }
}
