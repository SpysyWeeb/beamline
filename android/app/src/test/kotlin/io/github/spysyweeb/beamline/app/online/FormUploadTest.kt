package io.github.spysyweeb.beamline.app.online

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.1.43 (the fixer's review of audit F5 and F72): the edit, add and speed forms say why their Upload waits. The item went
 * into the outbox, but the pass left it waiting: OSM refused the account's token (401: signed out, it needs a new sign-in),
 * OSM was busy (503), the outbox could not be written after OSM took it, or there was no connection (today's words). The
 * result screen and the line after a screen closed while it uploaded (F80) both say it. Against a local stand-in for OSM's
 * API; made-up places only.
 */
class FormUploadTest {
    @TempDir lateinit var dir: File
    private val seen = CopyOnWriteArrayList<String>()
    /** Each changeset opened takes the next status of this queue first (then 200). */
    private val changesetStatuses = ConcurrentLinkedQueue<Int>()
    /** Runs when a place, a road or a new node was written, before the answer: a test makes the outbox unwritable here. */
    @Volatile private var onWrite: (() -> Unit)? = null

    private fun map() = """{"version":"0.6","elements":[
        {"type":"node","id":1,"lat":40.0,"lon":-77.0020},{"type":"node","id":2,"lat":40.0,"lon":-77.0},
        {"type":"node","id":3,"lat":40.0,"lon":-76.9980},
        {"type":"way","id":500,"version":4,"nodes":[1,2,3],"tags":{"highway":"secondary","name":"Main Street","maxspeed":"35 mph"}}
    ]}"""

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            ex.requestBody.readBytes()
            val path = ex.requestURI.path
            seen += "${ex.requestMethod} $path"
            val (status, answer) = when {
                path == "/api/0.6/node/42.json" -> 200 to """{"version":"0.6","elements":[{"type":"node","id":42,"lat":42.1,"lon":-80.1,""" +
                    """"version":3,"tags":{"amenity":"cafe","name":"Test Cafe","phone":"+1 814 555 0100"}}]}"""
                path == "/api/0.6/way/500.json" -> 200 to """{"version":"0.6","elements":[{"type":"way","id":500,"version":4,""" +
                    """"nodes":[1,2,3],"tags":{"highway":"secondary","name":"Main Street","maxspeed":"35 mph"}}]}"""
                path == "/api/0.6/map.json" -> 200 to map()
                path == "/api/0.6/changeset/create" -> when (val st = changesetStatuses.poll() ?: 200) {
                    200 -> 200 to "900"
                    else -> st to ""
                }
                path == "/api/0.6/node/42" -> {
                    onWrite?.invoke()
                    200 to "4"
                }
                path == "/api/0.6/way/500" -> {
                    onWrite?.invoke()
                    200 to "5"
                }
                path == "/api/0.6/node/create" -> {
                    onWrite?.invoke()
                    200 to "5000"
                }
                path.endsWith("/close") -> 200 to ""
                else -> 404 to ""
            }
            val bytes = answer.toByteArray()
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
        }
        start()
    }
    private val local = OsmServer("http://127.0.0.1:${server.address.port}", "https://web.test", local = true)
    private val http = OsmHttp(local, "0.1.43", { true })
    private val nowhere = OsmHttp(OsmServer("http://127.0.0.1:9", "https://web.test", local = true), "0.1.43", { true })

    @Volatile private var account: OsmAccount? = null
    private val rejected = CopyOnWriteArrayList<String>()

    @AfterEach
    fun stop() {
        runCatching { server.stop(0) }
    }

    /** The four ways a form's upload can end up waiting; each case gets its own outbox folder. */
    private enum class Case { SIGNED_OUT, BUSY, NOT_SAVED, OFFLINE }

    private class Setup(val store: OutboxStore, val sender: OutboxSender, val folder: File)

    /** A fresh outbox and sender for [case], signed in; the stand-in set up to answer as the case says. */
    private fun setup(case: Case): Setup {
        val folder = File(dir, case.name).apply { mkdirs() }
        val store = OutboxStore(File(folder, OutboxStore.FILE_NAME))
        account = OsmAccount("T0KEN", "Test Mapper")
        rejected.clear()
        changesetStatuses.clear()
        onWrite = null
        when (case) {
            Case.SIGNED_OUT -> changesetStatuses += 401
            Case.BUSY -> changesetStatuses += 503
            // OSM takes the change, then the phone cannot write it down (its temporary file's name is taken by a folder)
            Case.NOT_SAVED -> onWrite = { File(folder, OutboxStore.FILE_NAME + ".tmp").mkdirs() }
            Case.OFFLINE -> Unit
        }
        val sender = OutboxSender(store, if (case == Case.OFFLINE) nowhere else http, local, { true }, Dispatchers.IO,
            onTokenRejected = { t ->
                rejected += t
                account = null
            }) { account }
        return Setup(store, sender, folder)
    }

    private fun done(s: Setup) {
        onWrite = null
        File(s.folder, OutboxStore.FILE_NAME + ".tmp").deleteRecursively()
    }

    private suspend fun settle(busy: () -> Boolean) {
        var n = 0
        while (busy() && n++ < 500) delay(10)
    }

    /** What every case must leave: the item waiting, the account dropped only for a refused token. */
    private fun assertWaits(case: Case, s: Setup) {
        assertEquals(OutboxState.WAITING, s.store.items.value.single().state, "$case: it waits")
        assertEquals(if (case == Case.SIGNED_OUT) listOf("T0KEN") else emptyList<String>(), rejected.toList(), "$case: the account")
    }

    /** The words of a form's waiting result for [case]: [offline] is today's (no connection). */
    private fun expected(case: Case, offline: String): String = when (case) {
        Case.SIGNED_OUT -> OnlineTexts.SIGNED_OUT_BY_OSM
        Case.BUSY -> OnlineTexts.NOTE_BUSY
        Case.NOT_SAVED -> OnlineTexts.OUTBOX_NOT_SAVED
        Case.OFFLINE -> offline
    }

    @Test
    fun anEditThatWaitsSaysWhy() = runBlocking<Unit> {
        val phases = mutableMapOf<Case, EditPhase>()
        for (case in Case.values()) {
            val su = setup(case)
            val t = EditTarget("n42", "Test Cafe", 42.1, -80.1, "Test Cafe", null, "+1 814 555 0100", null, packOsm = "n42")
            val s = EditSession(t, null, http, su.store, su.sender, this, Dispatchers.IO)
            s.load()
            settle { s.phase == EditPhase.LOADING }
            s.f.phone = "814 555 0199"
            s.summary()
            assertEquals(EditPhase.SUMMARY, s.phase)
            s.upload()
            settle { s.phase == EditPhase.UPLOADING }
            phases[case] = s.phase
            assertWaits(case, su)
            assertEquals(expected(case, OnlineTexts.EDIT_WAITING), OnlineTexts.waitingText(s.phase), "$case: the result screen")
            assertEquals(expected(case, OnlineTexts.OUTCOME_WAITING), OnlineTexts.uploadOutcome(s.phase), "$case: the line after a closed screen")
            done(su)
        }
        assertEquals(mapOf(Case.SIGNED_OUT to EditPhase.WAITING_SIGN_IN, Case.BUSY to EditPhase.WAITING_BUSY,
            Case.NOT_SAVED to EditPhase.WAITING_NOT_SAVED, Case.OFFLINE to EditPhase.WAITING), phases)
        assertEquals("OpenStreetMap signed you out. Sign in again in Settings to send your edits.", OnlineTexts.waitingText(EditPhase.WAITING_SIGN_IN))
        assertEquals("Your edit waits in My reports and goes by itself when you're online and Beamline is open.", OnlineTexts.waitingText(EditPhase.WAITING))
    }

    @Test
    fun aNewPlaceThatWaitsSaysWhy() = runBlocking<Unit> {
        val phases = mutableMapOf<Case, AddPhase>()
        for (case in Case.values()) {
            val su = setup(case)
            val s = AddSession(40.0005, -77.0, null, http, su.store, su.sender, this, Dispatchers.IO, packNear = { emptyList() })
            s.load()
            settle { s.checking }
            s.f.type = PlaceTypes.byCode("pizza")
            s.f.name = "Joe's Pizza"
            s.next { }
            assertEquals(AddPhase.SUMMARY, s.phase)
            s.upload()
            settle { s.phase == AddPhase.UPLOADING }
            phases[case] = s.phase
            assertWaits(case, su)
            assertEquals(expected(case, OnlineTexts.ADD_WAITING), OnlineTexts.waitingText(s.phase), "$case: the result screen")
            assertEquals(expected(case, OnlineTexts.OUTCOME_WAITING), OnlineTexts.uploadOutcome(s.phase), "$case: the line after a closed screen")
            done(su)
        }
        assertEquals(mapOf(Case.SIGNED_OUT to AddPhase.WAITING_SIGN_IN, Case.BUSY to AddPhase.WAITING_BUSY,
            Case.NOT_SAVED to AddPhase.WAITING_NOT_SAVED, Case.OFFLINE to AddPhase.WAITING), phases)
    }

    @Test
    fun aSpeedLimitFixThatWaitsSaysWhy() = runBlocking<Unit> {
        val phases = mutableMapOf<Case, SpeedPhase>()
        for (case in Case.values()) {
            val su = setup(case)
            val s = SpeedSession(40.00003, -77.0007, null, null, null, http, su.store, su.sender, this, Dispatchers.IO)
            s.load()
            settle { s.phase == SpeedPhase.LOADING }
            assertEquals(SpeedPhase.PICK, s.phase)
            s.pick(45)
            s.summary()
            assertEquals(SpeedPhase.SUMMARY, s.phase)
            s.upload()
            settle { s.phase == SpeedPhase.UPLOADING }
            phases[case] = s.phase
            assertWaits(case, su)
            assertEquals(expected(case, OnlineTexts.EDIT_WAITING), OnlineTexts.waitingText(s.phase), "$case: the result screen")
            assertEquals(expected(case, OnlineTexts.OUTCOME_WAITING), OnlineTexts.uploadOutcome(s.phase), "$case: the line after a closed screen")
            done(su)
        }
        assertEquals(mapOf(Case.SIGNED_OUT to SpeedPhase.WAITING_SIGN_IN, Case.BUSY to SpeedPhase.WAITING_BUSY,
            Case.NOT_SAVED to SpeedPhase.WAITING_NOT_SAVED, Case.OFFLINE to SpeedPhase.WAITING), phases)
    }
}
