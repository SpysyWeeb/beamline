package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.download.net.CatalogAddress
import io.github.spysyweeb.beamline.download.net.PackHttp
import io.github.spysyweeb.beamline.download.net.PackRequest
import io.github.spysyweeb.beamline.download.net.PackResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Item 41 (docs/app-updates-design.md 4): finds a newer release of the app and downloads its APK,
 * through [PackHttp] and so under its rules (https only, every redirect checked, public addresses
 * only). [address] is the release's `update.json` (`.../releases/latest/download/update.json`); an
 * APK is fetched from the same folder. No Android here: the app decides when to check and download
 * (the daily check, Wi-Fi or a tap, never while guiding), checks the APK's signing certificate and
 * installs it. Blocking calls: run them on an IO thread, one at a time.
 *
 * Files in [dir]: `update-check.json` (when the last check answered, and the failures in a row with
 * the time of the last one), the last `update.json` that answered, and the APK (`<file>.part` while it
 * downloads; a download that breaks off keeps it and the next one asks only for the rest).
 *
 * After a failure (a check or a download that ends [State.Failed]) a check that is not forced, and the
 * download that follows it, wait [BACKOFF_FIRST_MS] doubled for each further failure in a row, at most
 * [BACKOFF_MAX_MS]; a forced check (Check now) and its download do not wait. A good check that finds
 * nothing to download, or a good download, ends the row.
 */
class AppUpdater(
    private val address: CatalogAddress,
    private val http: PackHttp,
    private val dir: File,
    private val installedVersionCode: Long,
    private val sdkInt: Int,
    private val supportedAbis: List<String>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Free bytes for [dir]'s files; a download needs the rest of the APK + [SPACE_MARGIN_BYTES]. */
    private val freeBytes: (File) -> Long = { it.usableSpace },
) {
    /** Why a check or a download failed. */
    enum class FailKind {
        /** No answer, or an answer that is not the file (no signal, a server error, a broken-off download). */
        NETWORK,
        /** Too little free space for the download: [State.Failed.needBytes]. */
        SPACE,
        /** The APK did not match update.json (size or SHA-256): it was deleted and is fetched again whole. */
        BAD_DOWNLOAD,
        /** The release has no APK for this phone's ABIs. */
        NO_APK,
        /** update.json could not be read (not the format, or too large). */
        BAD_UPDATE_JSON,
    }

    sealed interface State {
        data object Idle : State
        data object Checking : State
        /**
         * Nothing to install. [refusedVersion]: the name of the newer release that is here but was
         * refused on this phone (AppUpdates: a file that could not be used), so it is not used; null when
         * there is no newer release.
         */
        data class UpToDate(val checkedAtMs: Long, val refusedVersion: String? = null) : State
        data class Available(val update: AppUpdate, val abi: String, val apk: UpdateApk) : State
        data class Downloading(val update: AppUpdate, val apk: UpdateApk, val doneBytes: Long) : State
        /** [file] holds the APK whose size and SHA-256 match the release's update.json. */
        data class Ready(val update: AppUpdate, val file: File) : State
        /** [needBytes]: with [FailKind.SPACE], the free space the download needs (the rest of the APK + 20 MB); else 0. */
        data class Failed(val reason: String, val update: AppUpdate?, val kind: FailKind = FailKind.NETWORK, val needBytes: Long = 0) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val checkFile = File(dir, "update-check.json")
    /** The last update.json that answered, so a new process knows what it found. */
    private val keptFile = File(dir, "update.json")
    /** Version codes refused by the app (comma-separated). */
    private val refusedFile = File(dir, "update-refused.txt")

    /** The force of the last [check]: the default of [download] (Check now downloads at once, the automatic download waits). */
    @Volatile private var lastCheckForced = false

    /** update-check.json: the last check that answered, and the failures in a row with the time of the last one. */
    private data class Record(val checkedMs: Long?, val failedMs: Long?, val failures: Int)

    private fun record(): Record = try {
        val text = checkFile.takeIf { it.isFile }?.readText().orEmpty()
        fun num(key: String) = Regex("\"$key\":(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
        Record(num("checked_ms"), num("failed_ms"), (num("failures") ?: 0).coerceAtMost(1000).toInt())
    } catch (_: IOException) {
        Record(null, null, 0)
    }

    private fun write(r: Record) {
        dir.mkdirs()
        val parts = listOfNotNull(r.checkedMs?.let { "\"checked_ms\":$it" }, r.failedMs?.let { "\"failed_ms\":$it" }, "\"failures\":${r.failures}".takeIf { r.failures > 0 })
        checkFile.writeText(parts.joinToString(",", "{", "}"))
    }

    /** One more failure in a row, at [now]; a file that cannot be written only loses the wait. */
    private fun noteFailure(now: Long) {
        try {
            val r = record()
            write(r.copy(failedMs = now, failures = r.failures + 1))
        } catch (_: Exception) {
        }
    }

    /** True while the failures in a row of [r] make a check or download that is not forced wait. */
    private fun waiting(r: Record, now: Long): Boolean {
        val at = r.failedMs ?: return false
        return r.failures > 0 && at <= now && now - at < backoffMs(r.failures)
    }

    /** When the last check answered (epoch ms), or null. */
    fun lastCheckMs(): Long? = record().checkedMs

    /** The version codes the app refused after download (a wrong file, a failed install): never downloaded again. */
    fun refused(): Set<Long> = try {
        refusedFile.takeIf { it.isFile }?.readText()?.split(',')?.mapNotNull { it.trim().toLongOrNull() }?.toSet().orEmpty()
    } catch (_: IOException) {
        emptySet()
    }

    /**
     * The app refused [file] of version [versionCode] (AppUpdates: not this app, not newer, another
     * signer, or Android refused the install): the file is deleted, the version is never fetched again,
     * and the state goes back to Idle, so the next start asks again (a newer release replaces it).
     */
    fun refuse(versionCode: Long, file: File?) {
        file?.delete()
        dir.mkdirs()
        refusedFile.writeText((refused() + versionCode).sorted().joinToString(","))
        _state.value = State.Idle
    }

    /**
     * Asks for update.json when [force], when there was no check yet, when the last one is [everyMs]
     * old or more (or lies in the future: the clock was set back), or when the last attempt in this
     * process failed, but without [force] never while failures make it wait (see the class). Else it
     * keeps its state, and a new process rebuilds it from the update.json kept on disk (an update found
     * or downloaded earlier is not forgotten when Android ends the app). A check that gets no usable
     * answer leaves a Ready, Available or Downloading state as it was (the failure only counts for the
     * wait).
     */
    fun check(force: Boolean, everyMs: Long = DAY_MS): State {
        val now = clock()
        val rec = record()
        val last = rec.checkedMs
        val current = _state.value
        lastCheckForced = force
        if (!force) {
            val waiting = waiting(rec, now)
            if (waiting || (last != null && now - last < everyMs && last <= now && current !is State.Failed)) {
                if (current != State.Idle) return current
                val kept = try {
                    keptFile.takeIf { it.isFile && last != null }?.readText()?.let(AppUpdate::parse)
                } catch (_: Exception) {
                    null
                }
                if (kept != null && last != null) {
                    val restored = decide(kept, last)
                    _state.value = restored
                    return restored
                }
                if (waiting) return current
            }
        }
        _state.value = State.Checking
        val next = try {
            val text = http.get(PackRequest(address.url)).use { r ->
                if (r.status != 200) throw IOException("HTTP ${r.status}")
                // a bounded read by hand: InputStream.readNBytes is not on Android before 13 (minSdk 26)
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = r.body.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_UPDATE_JSON) throw BadUpdateJson("update.json too large")
                }
                out.toByteArray()
            }.decodeToString()
            val update = try {
                AppUpdate.parse(text)
            } catch (e: IllegalArgumentException) {
                throw BadUpdateJson(e.message ?: "update.json")
            }
            dir.mkdirs()
            keptFile.writeText(text)
            val decided = decide(update, now)
            // a good answer ends the row of failures, unless a download is still to come (its failures
            // add to the row) or the answer is a failure itself (no APK for this phone)
            val keepRow = decided is State.Available || decided is State.Failed
            write(if (keepRow) rec.copy(checkedMs = now) else Record(now, null, 0))
            if (decided is State.Failed) noteFailure(now)
            decided
        } catch (e: Exception) {
            noteFailure(now)
            val kind = if (e is BadUpdateJson) FailKind.BAD_UPDATE_JSON else FailKind.NETWORK
            if (current is State.Ready || current is State.Available || current is State.Downloading) current
            else State.Failed(e.message ?: e.javaClass.simpleName, null, kind)
        }
        _state.value = next
        return next
    }

    /**
     * Downloads the [State.Available] APK: Ready when its size and SHA-256 match, else Failed. A part
     * left by an earlier attempt is hashed again and only the rest is asked for (a server that does
     * not answer from that byte sends it all again); a mismatch deletes it. Without [force] it does
     * nothing while failures make it wait (the class); by default it follows the last [check]'s force.
     * Before any request the folder needs the rest of the APK + [SPACE_MARGIN_BYTES] free, else Failed
     * [FailKind.SPACE].
     */
    fun download(force: Boolean = lastCheckForced): State {
        val a = _state.value as? State.Available ?: return _state.value
        val now = clock()
        if (!force && waiting(record(), now)) return a
        dir.mkdirs()
        dir.listFiles { f -> f.name.endsWith(".apk") || f.name.endsWith(".apk.part") }?.forEach { if (it.name != a.apk.file && it.name != a.apk.file + ".part") it.delete() }
        val part = File(dir, a.apk.file + ".part")
        val next = try {
            fetch(a, part)
        } catch (e: Damaged) {
            part.delete()
            State.Failed(e.message ?: "the APK does not match update.json", a.update, FailKind.BAD_DOWNLOAD)
        } catch (e: NoRoom) {
            State.Failed("not enough free space", a.update, FailKind.SPACE, e.needBytes)
        } catch (e: Exception) {
            // the bytes already written stay in the part: the next download asks only for the rest
            State.Failed(e.message ?: e.javaClass.simpleName, a.update)
        }
        if (next is State.Failed) noteFailure(now) else try {
            write(record().copy(failedMs = null, failures = 0))
        } catch (_: Exception) {
        }
        _state.value = next
        return next
    }

    /** The download itself: the part's bytes, then the rest from the server (or all of it again). */
    private fun fetch(a: State.Available, part: File): State.Ready {
        val size = a.apk.size
        if (part.isFile && part.length() > size) part.delete()
        val have = if (part.isFile) part.length() else 0L
        val need = size - have + SPACE_MARGIN_BYTES
        if (freeBytes(dir) < need) throw NoRoom(need)
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        if (have == size) {
            hashInto(digest, part)
            done = size
        } else {
            val (r, start) = open(address.resolve(a.apk.file), have)
            r.use {
                if (start > 0) hashInto(digest, part)
                done = start
                _state.value = State.Downloading(a.update, a.apk, done)
                FileOutputStream(part, start > 0).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = r.body.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > size) throw Damaged("the APK is longer than update.json says")
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                        _state.value = State.Downloading(a.update, a.apk, done)
                    }
                    out.fd.sync()
                }
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (done != size || hex != a.apk.sha256) throw Damaged("the APK does not match update.json")
        val file = File(dir, a.apk.file)
        file.delete()
        if (!part.renameTo(file)) throw IOException("cannot keep the APK")
        return State.Ready(a.update, file)
    }

    /** The answer to read and the byte it starts at: the rest from [have] on a 206 from there, else the whole file. */
    private fun open(url: String, have: Long): Pair<PackResponse, Long> {
        if (have > 0) {
            val r = http.get(PackRequest(url, rangeFrom = have))
            if (r.status == 206 && r.rangeStart == have) return r to have
            if (r.status == 200) return r to 0L
            r.close()
        }
        val r = http.get(PackRequest(url))
        if (r.status != 200) {
            r.close()
            throw IOException("HTTP ${r.status}")
        }
        return r to 0L
    }

    private fun hashInto(digest: MessageDigest, f: File) {
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
    }

    /** What [update] means for this phone: nothing to do, a version refused before, an APK to get, or one already here. */
    private fun decide(update: AppUpdate, checkedMs: Long): State {
        val pick = update.apkFor(supportedAbis)
        return when {
            !update.isNewerThan(installedVersionCode) || update.minSdk > sdkInt -> State.UpToDate(checkedMs)
            update.versionCode in refused() -> State.UpToDate(checkedMs, refusedVersion = update.versionName)
            pick == null -> State.Failed("no APK for this phone", update, FailKind.NO_APK)
            else -> readyFile(pick.second)?.let { State.Ready(update, it) } ?: State.Available(update, pick.first, pick.second)
        }
    }

    /** An APK already downloaded for [apk] whose size and SHA-256 still match, or null. */
    private fun readyFile(apk: UpdateApk): File? {
        val f = File(dir, apk.file).takeIf { it.isFile && it.length() == apk.size } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        hashInto(digest, f)
        return f.takeIf { digest.digest().joinToString("") { "%02x".format(it) } == apk.sha256 }
    }

    /** The APK's size or SHA-256 does not match update.json: the part is deleted. */
    private class Damaged(message: String) : IOException(message)

    /** Too little free space: [needBytes] are needed. */
    private class NoRoom(val needBytes: Long) : IOException("not enough free space")

    /** update.json is not the format, or larger than [MAX_UPDATE_JSON]. */
    private class BadUpdateJson(message: String) : IOException(message)

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        /** update.json is a few hundred bytes; more is not an update file. */
        const val MAX_UPDATE_JSON = 64 * 1024
        /** The wait after the first failure in a row; it doubles with each further one. */
        const val BACKOFF_FIRST_MS = 15L * 60 * 1000
        /** The longest wait. */
        const val BACKOFF_MAX_MS = DAY_MS
        /** Free space a download keeps beside the rest of the APK. */
        const val SPACE_MARGIN_BYTES = 20L * 1024 * 1024

        /** The wait after [failures] failures in a row: 15 min × 2^(n−1), at most a day. */
        fun backoffMs(failures: Int): Long =
            if (failures <= 0) 0 else minOf(BACKOFF_FIRST_MS shl minOf(failures - 1, 16), BACKOFF_MAX_MS)
    }
}
