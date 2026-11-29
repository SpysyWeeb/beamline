package io.github.spysyweeb.beamline.app.update

import io.github.spysyweeb.beamline.app.BuildConfig
import io.github.spysyweeb.beamline.download.AppUpdater
import io.github.spysyweeb.beamline.feature.states.MapChip

/** Item 41: the words of app updates (the map's chip, Settings' line). */
object UpdateTexts {
    fun readyChip(version: String): MapChip =
        MapChip("Beamline $version is ready · Install", "Beamline $version is ready. Installs the update")

    /** Audit F16 (0.1.43): the chip while Android installs the update (not a button). */
    fun installingChip(version: String): MapChip = MapChip("Installing Beamline $version…", "Installing Beamline $version")

    /** Audit F16: the explanation before Android's "Install unknown apps" page, with Continue and Cancel. */
    const val PERMISSION_FIRST = "To install updates, Android needs your OK for Beamline to install apps. Turn on Allow from this source on the next screen, then come back."
    const val CONTINUE = "Continue"
    const val CANCEL = "Cancel"

    /**
     * Settings' line under "Check for an update now"; [guiding]: a trip is being guided now. Audit F13 (0.1.43): a failure
     * says what kind it was; a version refused on this phone is named.
     */
    fun line(s: AppUpdater.State, problem: String?, guiding: Boolean = false): String = problem ?: when (s) {
        AppUpdater.State.Idle -> "This is Beamline ${BuildConfig.VERSION_NAME}"
        AppUpdater.State.Checking -> "Checking…"
        is AppUpdater.State.UpToDate -> s.refusedVersion?.let { "Beamline $it could not be used on this phone. Waiting for the next release." }
            ?: "Beamline ${BuildConfig.VERSION_NAME} is the newest"
        is AppUpdater.State.Available -> "Beamline ${s.update.versionName} is available (${mb(s.apk.size)}); it downloads on Wi-Fi, or tap"
        is AppUpdater.State.Downloading -> "Downloading Beamline ${s.update.versionName} · ${percent(s.doneBytes, s.apk.size)} %"
        // audit F16: while guiding the chip is hidden and nothing installs: say when it will
        is AppUpdater.State.Ready -> if (guiding) "Beamline ${s.update.versionName} is ready. It installs after your trip."
            else "Beamline ${s.update.versionName} is ready to install"
        is AppUpdater.State.Failed -> when (s.kind) {
            AppUpdater.FailKind.NETWORK -> "Could not reach GitHub. Beamline will try again later."
            AppUpdater.FailKind.SPACE -> "Not enough free space for the update (${mb(s.needBytes)} needed)."
            AppUpdater.FailKind.BAD_DOWNLOAD -> "The download was damaged. Beamline will download it again."
            AppUpdater.FailKind.NO_APK -> "This release has no version for this phone."
            AppUpdater.FailKind.BAD_UPDATE_JSON -> "Could not read the update information. Beamline will try again later."
        }
    }

    /** Audit F18 (0.1.43): the release's notes under the Available or Ready line ("What's new: ..."), or null. */
    fun notes(s: AppUpdater.State): String? {
        val n = when (s) {
            is AppUpdater.State.Available -> s.update.notes
            is AppUpdater.State.Ready -> s.update.notes
            else -> null
        }
        return n?.trim()?.takeIf { it.isNotEmpty() }?.let { "What's new: $it" }
    }

    /** Check now cannot start another check while one runs (audit F17). */
    fun checking(s: AppUpdater.State): Boolean = s is AppUpdater.State.Checking || s is AppUpdater.State.Downloading

    private fun mb(bytes: Long) = "${(bytes + 524_288) / 1_048_576} MB"
    private fun percent(done: Long, total: Long) = if (total <= 0) 0 else (done * 100 / total).toInt()
}
