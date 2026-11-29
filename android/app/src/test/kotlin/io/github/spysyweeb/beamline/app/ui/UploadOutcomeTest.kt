package io.github.spysyweeb.beamline.app.ui

import com.sun.net.httpserver.HttpServer
import io.github.spysyweeb.beamline.app.online.AddPhase
import io.github.spysyweeb.beamline.app.online.AddSession
import io.github.spysyweeb.beamline.app.online.EditPhase
import io.github.spysyweeb.beamline.app.online.EditSession
import io.github.spysyweeb.beamline.app.online.EditTarget
import io.github.spysyweeb.beamline.app.online.OnlineTexts
import io.github.spysyweeb.beamline.app.online.OsmAccount
import io.github.spysyweeb.beamline.app.online.OsmHttp
import io.github.spysyweeb.beamline.app.online.OsmServer
import io.github.spysyweeb.beamline.app.online.OutboxSender
import io.github.spysyweeb.beamline.app.online.OutboxState
import io.github.spysyweeb.beamline.app.online.OutboxStore
import io.github.spysyweeb.beamline.app.online.PlaceTypes
import io.github.spysyweeb.beamline.app.online.SpeedPhase
import io.github.spysyweeb.beamline.app.online.SpeedSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * The review of audit F80 (0.1.43): an upload whose screen was closed while it went says how it ended also when OSM
 * changed meanwhile (409 twice: the edit comes back to be looked at again) or the place was deleted (410). The line is
 * decided once the session has landed, not at its first phase after "Uploading...". Against a local stand-in for OSM's
 * API that answers every PUT of the place (and of the road) with 409; made-up places only. The contract fixer (0.1.43): a
 * session whose screen was closed ([EditSession.left], [SpeedSession.left], [AddSession.left]) lands without reading OSM
 * once more.
 */
class UploadOutcomeTest {
    @Volatile private var gone = false
    /** OSM's map of the spot has a pizza place of the same name (a duplicate added meanwhile). */
    @Volatile private var duplicate = false
    private val duplicateNode = """,{"type":"node","id":9,"lat":40.0006,"lon":-77.0,"version":1,"tags":{"amenity":"restaurant","cuisine":"pizza","name":"Joes Pizza"}}"""
    /** The reads of the place (GET node/42) and of the area around the road (GET map). */
    private val placeReads = AtomicInteger()
    private val mapReads = AtomicInteger()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            ex.requestBody.readBytes()
            val path = ex.requestURI.path
            if (path == "/api/0.6/node/42.json") placeReads.incrementAndGet()
            if (path == "/api/0.6/map.json") mapReads.incrementAndGet()
            val (status, answer) = when {
                path == "/api/0.6/node/42.json" -> if (gone) 410 to "" else 200 to
                    """{"version":"0.6","elements":[{"type":"node","id":42,"lat":42.1,"lon":-80.1,"version":3,""" +
                    """"tags":{"amenity":"cafe","name":"Test Cafe","phone":"+1 814 555 0100"}}]}"""
                path == "/api/0.6/map.json" -> 200 to """{"version":"0.6","elements":[
                    {"type":"node","id":1,"lat":40.0,"lon":-77.0020},{"type":"node","id":2,"lat":40.0,"lon":-77.0},
                    {"type":"node","id":3,"lat":40.0,"lon":-76.9980},
                    {"type":"way","id":500,"version":4,"nodes":[1,2,3],"tags":{"highway":"secondary","name":"Main Street","maxspeed":"35 mph"}}
                    ${if (duplicate) duplicateNode else ""}
                    ]}"""
                path == "/api/0.6/way/500.json" -> 200 to """{"version":"0.6","elements":[{"type":"way","id":500,"version":4,""" +
                    """"nodes":[1,2,3],"tags":{"highway":"secondary","name":"Main Street","maxspeed":"35 mph"}}]}"""
                path == "/api/0.6/changeset/create" -> 200 to "900"
                path == "/api/0.6/node/42" -> 409 to "Version mismatch"
                path == "/api/0.6/way/500" -> 409 to "Version mismatch"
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

    @AfterEach
    fun stop() {
        runCatching { server.stop(0) }
    }

    private val target = EditTarget("n42", "Test Cafe", 42.1, -80.1, "Test Cafe", null, "+1 814 555 0100", null, packOsm = "n42")

    /**
     * An edit of the phone number, uploaded, and the line the closed screen would show once it has landed. [left]: the
     * screen was closed while it uploaded (as AppFlows.closeEdit does, before the upload's first answer).
     */
    private fun uploadAndLand(dir: File, deleteBeforeUpload: Boolean, left: Boolean = false): Pair<EditSession, String?> = runBlocking {
        val store = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        val sender = OutboxSender(store, http, local, { true }, Dispatchers.IO) { OsmAccount("T0KEN", "Test Mapper") }
        val s = EditSession(target, null, http, store, sender, this, Dispatchers.IO)
        s.load()
        var n = 0
        while (s.phase == EditPhase.LOADING && n++ < 500) delay(10)
        assertEquals(EditPhase.FORM, s.phase)
        s.f.phone = "814 555 0199"
        s.summary()
        gone = deleteBeforeUpload
        s.upload()
        assertEquals(EditPhase.UPLOADING, s.phase)
        if (left) s.left = true
        n = 0
        while (!UploadOutcomes.landed(s.phase) && n++ < 1000) delay(10)
        assertEquals(OutboxState.REVIEW, store.items.value.single().state, "it came back to be looked at again")
        s to UploadOutcomes.closed(s.phase)
    }

    /** Waits a little: a read of OSM started after the session landed would be counted by then. */
    private fun settled() = runBlocking { delay(300) }

    @Test
    fun anEditThatCameBackAfterTwo409sSaysSo(@TempDir dir: File) {
        val (s, line) = uploadAndLand(dir, deleteBeforeUpload = false)
        assertEquals(EditPhase.FORM, s.phase)
        assertEquals("OpenStreetMap changed meanwhile, so your change waits: look at it again in My reports.", line,
            "today null: the first phase after Uploading is LOADING")
    }

    @Test
    fun anEditOfAPlaceDeletedMeanwhileSaysSo(@TempDir dir: File) {
        val (s, line) = uploadAndLand(dir, deleteBeforeUpload = true)
        assertEquals(EditPhase.GONE, s.phase)
        assertEquals("The place was deleted from OpenStreetMap meanwhile, so your edit cannot go. See My reports.", line)
    }

    /**
     * The contract fixer (F80's "Left"): the edit came back (409 twice) after its screen was closed: the closed screen's line
     * is the same, but OSM is not read once more for the form (before: a third read of the place, and LOADING first).
     */
    @Test
    fun aClosedEditThatCameBackIsNotReadAgain(@TempDir dir: File) {
        val (s, line) = uploadAndLand(dir, deleteBeforeUpload = false, left = true)
        settled()
        assertEquals(UploadOutcomes.REVIEW, line)
        assertEquals(EditPhase.FORM, s.phase)
        assertEquals(2, placeReads.get(), "the form's first read and the pass's read after the first 409, no read for a closed form")
    }

    /** As above for a place deleted meanwhile: the item's status (410) says it is gone, without a read for the form. */
    @Test
    fun aClosedEditOfADeletedPlaceIsNotReadAgain(@TempDir dir: File) {
        val (s, line) = uploadAndLand(dir, deleteBeforeUpload = true, left = true)
        settled()
        assertEquals(UploadOutcomes.GONE, line)
        assertEquals(EditPhase.GONE, s.phase)
        assertEquals(2, placeReads.get(), "the form's first read and the pass's read that found it deleted")
    }

    /** A screen still open reads the place again, as before (the form shows OSM's new values). */
    @Test
    fun anOpenEditThatCameBackIsReadAgain(@TempDir dir: File) {
        uploadAndLand(dir, deleteBeforeUpload = false)
        assertEquals(3, placeReads.get())
    }

    /** A speed limit fix that came back (409 twice) after its screen was closed: the road's area is not read again. */
    @Test
    fun aClosedSpeedFixThatCameBackIsNotReadAgain(@TempDir dir: File) = runBlocking<Unit> {
        val store = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        val sender = OutboxSender(store, http, local, { true }, Dispatchers.IO) { OsmAccount("T0KEN", "Test Mapper") }
        val s = SpeedSession(40.00003, -77.0007, null, null, null, http, store, sender, this, Dispatchers.IO)
        s.load()
        var n = 0
        while (s.phase == SpeedPhase.LOADING && n++ < 500) delay(10)
        assertEquals(SpeedPhase.PICK, s.phase)
        s.pick(45)
        s.summary()
        s.upload()
        assertEquals(SpeedPhase.UPLOADING, s.phase)
        s.left = true
        n = 0
        while (!UploadOutcomes.landed(s.phase) && n++ < 1000) delay(10)
        delay(300)
        assertEquals(OutboxState.REVIEW, store.items.value.single().state, "it came back to be looked at again")
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(s.phase))
        assertEquals(SpeedPhase.PICK, s.phase)
        assertEquals(1, mapReads.get(), "the picker's first read only, no read for a closed picker")
    }

    /** A new place that came back (a duplicate added meanwhile) after its screen was closed: the spot is not read again. */
    @Test
    fun aClosedNewPlaceThatCameBackIsNotReadAgain(@TempDir dir: File) = runBlocking<Unit> {
        val store = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        val sender = OutboxSender(store, http, local, { true }, Dispatchers.IO) { OsmAccount("T0KEN", "Test Mapper") }
        val s = AddSession(40.0005, -77.0, null, http, store, sender, this, Dispatchers.IO, packNear = { emptyList() })
        s.load()
        var n = 0
        while (s.checking && n++ < 500) delay(10)
        s.f.type = PlaceTypes.byCode("pizza")
        s.f.name = "Joe's Pizza"
        s.next { }
        assertEquals(AddPhase.SUMMARY, s.phase)
        duplicate = true
        s.upload()
        assertEquals(AddPhase.UPLOADING, s.phase)
        s.left = true
        n = 0
        while (!UploadOutcomes.landed(s.phase) && n++ < 1000) delay(10)
        delay(300)
        assertEquals(OutboxState.REVIEW, store.items.value.single().state, "it came back to be looked at again")
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(s.phase))
        assertEquals(AddPhase.FORM, s.phase)
        assertEquals(2, mapReads.get(), "the form's spot check and the pass's, no read for a closed form")
    }

    /** The other forms: what OnlineTexts.uploadOutcome says first; back on the form or its checks: changed meanwhile. */
    @Test
    fun whereTheOtherFormsLandSaysHowTheyEnded() {
        assertEquals(OnlineTexts.OUTCOME_DONE, UploadOutcomes.closed(EditPhase.DONE))
        assertEquals(OnlineTexts.OUTCOME_REFUSED, UploadOutcomes.closed(AddPhase.REFUSED))
        assertEquals(OnlineTexts.uploadOutcome(SpeedPhase.WAITING), UploadOutcomes.closed(SpeedPhase.WAITING))
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(AddPhase.FORM), "a duplicate found on OSM meanwhile")
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(AddPhase.DUPLICATES))
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(SpeedPhase.PICK), "the road read again")
        assertEquals(UploadOutcomes.REVIEW, UploadOutcomes.closed(SpeedPhase.NO_ROAD))
        assertFalse(UploadOutcomes.landed(SpeedPhase.LOADING), "the road is still being read again")
        assertFalse(UploadOutcomes.landed(EditPhase.LOADING))
        assertFalse(UploadOutcomes.landed(AddPhase.UPLOADING))
        assertTrue(UploadOutcomes.landed(AddPhase.CHECKING))
        assertNull(UploadOutcomes.closed(EditPhase.UPLOADING))
    }
}
