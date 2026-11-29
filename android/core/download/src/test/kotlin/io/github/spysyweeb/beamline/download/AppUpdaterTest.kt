package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.download.net.CatalogAddress
import io.github.spysyweeb.beamline.download.net.PackHttp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/** The check and the download of an app update (item 41, docs/app-updates-design.md 4). */
class AppUpdaterTest {
    @TempDir lateinit var dir: File
    private val server = TestPackServer()
    private val address = CatalogAddress.parse(server.url("/releases/latest/download/update.json"), allowCleartext = true)!!
    private val http = PackHttp(address, DownloadRules())
    private var now = 1_800_000_000_000L
    private val apk = ByteArray(200_000) { (it * 31).toByte() }

    @AfterEach
    fun close() = server.close()

    private fun publish(code: Long, bytes: ByteArray = apk, size: Long = bytes.size.toLong(), hash: String = sha256(bytes), minSdk: Int = 26) {
        server.put("/releases/latest/download/update.json", """{"format":"beamline-update/1","version_code":$code,"version_name":"0.1.$code",
            "min_sdk":$minSdk,"notes":"n","apks":{"arm64-v8a":{"file":"beamline-$code-arm64.apk","size":$size,"sha256":"$hash"}}}""".toByteArray())
        server.put("/releases/latest/download/beamline-$code-arm64.apk", bytes)
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun updater(installed: Long = 28, abis: List<String> = listOf("arm64-v8a"), freeBytes: ((File) -> Long)? = null) =
        if (freeBytes == null) AppUpdater(address, http, File(dir, "update"), installed, 36, abis, clock = { now })
        else AppUpdater(address, http, File(dir, "update"), installed, 36, abis, clock = { now }, freeBytes = freeBytes)

    private companion object {
        const val MINUTE = 60_000L
        const val UPDATE_JSON = "/releases/latest/download/update.json"
        const val APK_29 = "/releases/latest/download/beamline-29-arm64.apk"
    }

    @Test
    fun aNewerReleaseIsFoundDownloadedAndCheckedOncePerDay() {
        publish(29)
        val u = updater()
        val a = u.check(force = false) as AppUpdater.State.Available
        assertEquals("arm64-v8a", a.abi)
        val r = u.download() as AppUpdater.State.Ready
        assertTrue(r.file.readBytes().contentEquals(apk))
        assertFalse(File(r.file.path + ".part").exists())
        // within a day: no new request; a new process finds the downloaded file again
        val asked = server.requests("/releases/latest/download/update.json").size
        assertTrue(updater().check(force = false) is AppUpdater.State.Ready, "a new process the same day: the kept update.json and the file, nothing asked")
        assertEquals(asked, server.requests("/releases/latest/download/update.json").size)
        now += AppUpdater.DAY_MS
        assertTrue(updater().check(force = false) is AppUpdater.State.Ready, "the APK on disk still matches")
    }

    @Test
    fun aRefusedVersionIsNeverFetchedAgainButANewerOneIs() {
        publish(29)
        val u = updater()
        u.check(force = false)
        val r = u.download() as AppUpdater.State.Ready
        u.refuse(29, r.file)
        assertFalse(r.file.exists())
        assertEquals(AppUpdater.State.Idle, u.state.value)
        assertTrue(updater().check(force = true) is AppUpdater.State.UpToDate, "29 was refused: no new download")
        publish(30)
        assertTrue(updater().check(force = true) is AppUpdater.State.Available, "a newer release replaces it")
    }

    @Test
    fun aFailedCheckIsTriedAgainAtTheNextStart() {
        val u = updater()
        assertTrue(u.check(force = false) is AppUpdater.State.Failed, "nothing published yet: 404")
        publish(29)
        now += 15 * MINUTE
        assertTrue(u.check(force = false) is AppUpdater.State.Available, "a failure does not wait a day")
    }

    @Test
    fun aFailedCheckKeepsWhatWasFoundOrDownloaded() {
        publish(29)
        val u = updater()
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        server.fail503 = true
        assertTrue(u.check(force = true) is AppUpdater.State.Available, "no signal: the update found stays")
        assertTrue(u.state.value is AppUpdater.State.Available)
        server.fail503 = false
        assertTrue(u.download() is AppUpdater.State.Ready)
        server.fail503 = true
        val r = u.check(force = true)
        assertTrue(r is AppUpdater.State.Ready, "no signal: the downloaded APK stays ready to install ($r)")
        assertTrue(u.state.value is AppUpdater.State.Ready)
        now += AppUpdater.DAY_MS
        assertTrue(u.check(force = false) is AppUpdater.State.Ready, "the daily check fails too: still ready")
    }

    @Test
    fun aDroppedDownloadGoesOnFromWhereItStopped() {
        publish(29)
        server.cutOnce[APK_29] = 120_000
        val u = updater()
        assertTrue(u.check(force = false) is AppUpdater.State.Available)
        assertTrue(u.download() is AppUpdater.State.Failed, "the connection dropped")
        val part = File(dir, "update/beamline-29-arm64.apk.part")
        assertTrue(part.isFile && part.length() in 1 until apk.size, "the bytes already here are kept")
        val have = part.length()
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        val r = u.download() as AppUpdater.State.Ready
        assertTrue(r.file.readBytes().contentEquals(apk))
        assertFalse(part.exists())
        val last = server.requests(APK_29).last()
        assertEquals("bytes=$have-", last.header("Range"), "only the rest is asked for")
        assertEquals(206, last.status)
    }

    @Test
    fun aServerThatIgnoresTheRangeSendsTheWholeFileAgain() {
        publish(29)
        server.cutOnce[APK_29] = 70_000
        val u = updater()
        u.check(force = false)
        assertTrue(u.download() is AppUpdater.State.Failed)
        server.ignoreRange = true
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        val r = u.download() as AppUpdater.State.Ready
        assertTrue(r.file.readBytes().contentEquals(apk), "a 200 starts from zero")
        val last = server.requests(APK_29).last()
        assertTrue(last.header("Range") != null && last.status == 200, "$last")
    }

    @Test
    fun aWholePartLeftByAnEndedProcessIsCheckedWithoutDownloading() {
        publish(29)
        File(dir, "update").mkdirs()
        File(dir, "update/beamline-29-arm64.apk.part").writeBytes(apk)
        val u = updater()
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        val r = u.download() as AppUpdater.State.Ready
        assertTrue(r.file.readBytes().contentEquals(apk))
        assertEquals(0, server.requests(APK_29).size, "nothing asked: the part was all there")
    }

    @Test
    fun failedChecksWaitLongerEachTimeButCheckNowAsksAtOnce() {
        val u = updater()
        fun asked() = server.requests(UPDATE_JSON).size
        assertTrue(u.check(force = false) is AppUpdater.State.Failed, "404")
        assertEquals(1, asked())
        now += MINUTE
        assertTrue(u.check(force = false) is AppUpdater.State.Failed)
        assertEquals(1, asked(), "1 min after the first failure: no new request (15 min)")
        updater().check(force = false)
        assertEquals(1, asked(), "a new process waits too")
        u.check(force = true)
        assertEquals(2, asked(), "Check now asks at once")
        now += 29 * MINUTE
        u.check(force = false)
        assertEquals(2, asked(), "the second failure in a row waits 30 min")
        now += MINUTE
        u.check(force = false)
        assertEquals(3, asked())
        now += 59 * MINUTE
        u.check(force = false)
        assertEquals(3, asked(), "the third waits 60 min")
        now += MINUTE
        u.check(force = false)
        assertEquals(4, asked())
        repeat(20) { u.check(force = true) }
        assertEquals(24, asked())
        now += AppUpdater.DAY_MS - MINUTE
        u.check(force = false)
        assertEquals(24, asked(), "never more than a day")
        now += MINUTE
        publish(29)
        assertTrue(u.check(force = false) is AppUpdater.State.Available)
        assertEquals(25, asked())
        assertTrue(u.download() is AppUpdater.State.Ready)
        server.fail503 = true
        now += AppUpdater.DAY_MS
        assertTrue(u.check(force = false) is AppUpdater.State.Ready)
        assertEquals(26, asked(), "the next daily check fails")
        now += 14 * MINUTE
        u.check(force = false)
        assertEquals(26, asked(), "a good answer ended the row: 15 min again")
        now += MINUTE
        assertTrue(u.check(force = false) is AppUpdater.State.Ready)
        assertEquals(27, asked())
    }

    @Test
    fun theAutomaticDownloadWaitsAfterAFailedOneButCheckNowDoesNot() {
        publish(29)
        server.cutOnce[APK_29] = 50_000
        val u = updater()
        assertTrue(u.check(force = false) is AppUpdater.State.Available)
        assertTrue(u.download() is AppUpdater.State.Failed)
        assertEquals(1, server.requests(APK_29).size)
        now += MINUTE
        val again = updater()
        assertTrue(again.check(force = false) is AppUpdater.State.Available, "the next start: the update kept on disk")
        assertTrue(again.download() is AppUpdater.State.Available, "the automatic download waits")
        assertEquals(1, server.requests(APK_29).size)
        assertTrue(again.check(force = true) is AppUpdater.State.Available)
        assertTrue(again.download() is AppUpdater.State.Ready, "after Check now it downloads at once")
        assertEquals(2, server.requests(APK_29).size)
    }

    @Test
    fun tooLittleFreeSpaceFailsBeforeAnythingIsAsked() {
        publish(29)
        var free = 1_000_000L
        val u = updater(freeBytes = { free })
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        val f = u.download() as AppUpdater.State.Failed
        assertEquals(AppUpdater.FailKind.SPACE, f.kind)
        assertEquals(apk.size + 20L * 1024 * 1024, f.needBytes, "the APK and 20 MB")
        assertEquals(0, server.requests(APK_29).size)
        // with part of the APK here, only the rest is needed
        free = Long.MAX_VALUE
        server.cutOnce[APK_29] = 90_000
        u.check(force = true)
        assertEquals(AppUpdater.FailKind.NETWORK, (u.download() as AppUpdater.State.Failed).kind)
        val have = File(dir, "update/beamline-29-arm64.apk.part").length()
        free = 1_000_000L
        u.check(force = true)
        val f2 = u.download() as AppUpdater.State.Failed
        assertEquals(AppUpdater.FailKind.SPACE, f2.kind)
        assertEquals(apk.size - have + 20L * 1024 * 1024, f2.needBytes)
        assertEquals(have, File(dir, "update/beamline-29-arm64.apk.part").length(), "the part stays")
        free = f2.needBytes
        u.check(force = true)
        assertTrue(u.download() is AppUpdater.State.Ready, "exactly enough is enough")
    }

    @Test
    fun eachFailureSaysWhatKindItIs() {
        val u = updater()
        assertEquals(AppUpdater.FailKind.NETWORK, (u.check(force = true) as AppUpdater.State.Failed).kind, "404")
        server.put(UPDATE_JSON, "<html>not an update</html>".toByteArray())
        assertEquals(AppUpdater.FailKind.BAD_UPDATE_JSON, (u.check(force = true) as AppUpdater.State.Failed).kind)
        server.put(UPDATE_JSON, ByteArray(70_000) { 'a'.code.toByte() })
        assertEquals(AppUpdater.FailKind.BAD_UPDATE_JSON, (u.check(force = true) as AppUpdater.State.Failed).kind, "too large")
        publish(29)
        val other = updater(abis = listOf("x86_64"))
        val noApk = other.check(force = true) as AppUpdater.State.Failed
        assertEquals(AppUpdater.FailKind.NO_APK, noApk.kind)
        assertEquals("0.1.29", noApk.update?.versionName)
        publish(30, hash = "b".repeat(64))
        u.check(force = true)
        assertEquals(AppUpdater.FailKind.BAD_DOWNLOAD, (u.download() as AppUpdater.State.Failed).kind)
    }

    @Test
    fun aResumedFileThatChangedOnTheServerIsDroppedAndFetchedWhole() {
        publish(29)
        server.cutOnce[APK_29] = 80_000
        val u = updater()
        u.check(force = true)
        assertTrue(u.download() is AppUpdater.State.Failed)
        val rebuilt = ByteArray(apk.size) { (it * 7 + 3).toByte() }
        publish(29, bytes = rebuilt)
        u.check(force = true)
        val f = u.download() as AppUpdater.State.Failed
        assertEquals(AppUpdater.FailKind.BAD_DOWNLOAD, f.kind, "old start, new end: the SHA-256 does not match")
        assertFalse(File(dir, "update/beamline-29-arm64.apk.part").exists(), "the part is dropped")
        u.check(force = true)
        val r = u.download() as AppUpdater.State.Ready
        assertTrue(r.file.readBytes().contentEquals(rebuilt))
        assertEquals(null, server.requests(APK_29).last().header("Range"))
    }

    @Test
    fun aRefusedVersionIsReportedByName() {
        publish(43)
        val u = updater()
        u.check(force = true)
        val r = u.download() as AppUpdater.State.Ready
        u.refuse(43, r.file)
        val s = u.check(force = true) as AppUpdater.State.UpToDate
        assertEquals("0.1.43", s.refusedVersion, "Settings can say 0.1.43 was not used")
        assertEquals("0.1.43", (updater().check(force = false) as AppUpdater.State.UpToDate).refusedVersion, "a new process, from the kept update.json")
        publish(28)
        assertEquals(null, (updater().check(force = true) as AppUpdater.State.UpToDate).refusedVersion, "no newer release: plain up to date")
        publish(44)
        assertTrue(updater().check(force = true) is AppUpdater.State.Available)
    }

    @Test
    fun theSameOrAnOlderVersionOrATooNewAndroidIsNoUpdate() {
        publish(28)
        assertTrue(updater(installed = 28).check(force = true) is AppUpdater.State.UpToDate)
        publish(27)
        assertTrue(updater(installed = 28).check(force = true) is AppUpdater.State.UpToDate, "never a downgrade")
        publish(29, minSdk = 99)
        assertTrue(updater(installed = 28).check(force = true) is AppUpdater.State.UpToDate, "needs a newer Android")
    }

    @Test
    fun anApkThatDoesNotMatchUpdateJsonIsDropped() {
        publish(29, hash = "b".repeat(64))
        val u = updater()
        assertTrue(u.check(force = true) is AppUpdater.State.Available)
        val f = u.download() as AppUpdater.State.Failed
        assertTrue(f.reason.contains("does not match"), f.reason)
        assertTrue(File(dir, "update").listFiles().orEmpty().none { it.name.endsWith(".apk") || it.name.endsWith(".part") })
        publish(30, size = 1000)
        val u2 = updater()
        u2.check(force = true)
        assertTrue((u2.download() as AppUpdater.State.Failed).reason.contains("longer"))
    }
}
