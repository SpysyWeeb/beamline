package io.github.spysyweeb.beamline.app.online

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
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
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.1.43, audit F5 and F72, against a local stand-in for OSM's API that keeps the notes and nodes it was sent: a token
 * OSM no longer takes (401) keeps the item waiting and signs the account out; a note or a new place whose reply was lost
 * is found on the next pass and not sent twice; a failed write of the outbox file after a send does not send again;
 * put() on a full disk says so; a malformed item is kept in `.broken`; a busy OSM (503) skips one item, not the pass.
 * Made-up places only.
 */
class OutboxIntegrityTest {
    private class Seen(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: String)
    private class Note(val id: Long, val lat: Double, val lon: Double, val text: String)
    private class Node(val id: Long, val changeset: Long, val lat: Double, val lon: Double, val tags: String)

    @TempDir lateinit var dir: File
    private val seen = CopyOnWriteArrayList<Seen>()
    private val notes = CopyOnWriteArrayList<Note>()
    private val nodes = CopyOnWriteArrayList<Node>()
    private var nextNote = 70L
    private var nextChangeset = 800L
    private var nextNode = 5000L
    /** Each POST of a note, PUT of a changeset or a node takes the next status of its queue first (then 200). */
    private val noteStatuses = ConcurrentLinkedQueue<Int>()
    private val changesetStatuses = ConcurrentLinkedQueue<Int>()
    @Volatile private var loseNoteReply = false
    @Volatile private var loseNodeReply = false
    /** Runs when a note was taken (before its answer): a test makes the outbox file unwritable here. */
    @Volatile private var onNote: (() -> Unit)? = null

    private fun form(body: String): Map<String, String> = body.split('&').filter { it.contains('=') }.associate {
        val (k, v) = it.split('=', limit = 2)
        URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            val headers = ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(",") }
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery
            seen += Seen(ex.requestMethod, path, query, headers, body)
            val (status, answer) = when {
                path == "/api/0.6/notes.json" && ex.requestMethod == "GET" -> {
                    val q = form(query.orEmpty())
                    val (w, s, e, n) = q.getValue("bbox").split(',').map { it.toDouble() }
                    200 to """{"type":"FeatureCollection","features":[""" + notes.filter { it.lon in w..e && it.lat in s..n }.joinToString(",") {
                        """{"type":"Feature","geometry":{"type":"Point","coordinates":[${it.lon},${it.lat}]},"properties":{"id":${it.id},""" +
                            """"status":"open","comments":[{"action":"opened","text":"${esc(it.text)}","html":"<p>x</p>"}]}}"""
                    } + "]}"
                }
                path == "/api/0.6/notes.json" -> when (val st = noteStatuses.poll() ?: 200) {
                    200 -> {
                        val f = form(body)
                        val note = Note(nextNote++, f.getValue("lat").toDouble(), f.getValue("lon").toDouble(), f.getValue("text"))
                        notes += note
                        onNote?.invoke()
                        if (loseNoteReply) {
                            ex.close()   // taken, but the connection drops before the answer
                            return@createContext
                        }
                        200 to """{"type":"Feature","properties":{"id":${note.id},"status":"open"}}"""
                    }
                    else -> st to ""
                }
                path == "/api/0.6/map.json" -> 200 to """{"version":"0.6","elements":[""" + nodes.joinToString(",") {
                    """{"type":"node","id":${it.id},"lat":${it.lat},"lon":${it.lon},"version":1,"changeset":${it.changeset},"tags":{${it.tags}}}"""
                } + "]}"
                path == "/api/0.6/changeset/create" -> when (val st = changesetStatuses.poll() ?: 200) {
                    200 -> 200 to (nextChangeset++).toString()
                    else -> st to ""
                }
                path == "/api/0.6/node/create" -> {
                    val cs = Regex("""changeset="(\d+)"""").find(body)!!.groupValues[1].toLong()
                    val lat = Regex("""lat="([-\d.]+)"""").find(body)!!.groupValues[1].toDouble()
                    val lon = Regex("""lon="([-\d.]+)"""").find(body)!!.groupValues[1].toDouble()
                    val tags = Regex("""<tag k="([^"]*)" v="([^"]*)"/>""").findAll(body).joinToString(",") { "\"${it.groupValues[1]}\":\"${it.groupValues[2].replace("&apos;", "'")}\"" }
                    val node = Node(nextNode++, cs, lat, lon, tags)
                    nodes += node
                    if (loseNodeReply) {
                        ex.close()
                        return@createContext
                    }
                    200 to node.id.toString()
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

    @AfterEach
    fun stop() {
        runCatching { server.stop(0) }
    }

    @Volatile private var account: OsmAccount? = OsmAccount("T0KEN", "Test Mapper")
    private val rejected = CopyOnWriteArrayList<String>()

    private fun sender(store: OutboxStore) = OutboxSender(store, http, local, { true }, Dispatchers.IO, onTokenRejected = { t ->
        rejected += t
        account = null
    }) { account }

    private fun file() = File(dir, OutboxStore.FILE_NAME)

    private fun note(id: String, text: String, ms: Long, withName: Boolean = false, lat: Double = 42.1, lon: Double = -80.1) =
        OutboxItem(id, lat, lon, text, null, createdMs = ms, withName = withName)

    private fun addItem(id: String = "add1") = OutboxItem(
        id, 42.1291546, -80.0852982, "A new pizza", "Joe's Pizza", 1L,
        add = AddData("pizza", linkedMapOf("amenity" to "restaurant", "cuisine" to "pizza", "name" to "Joe's Pizza"), "Added pizza Joe's Pizza"),
    )

    private fun posts() = seen.count { it.method == "POST" && it.path == "/api/0.6/notes.json" }

    /** The outbox file cannot be written while this is there (its temporary file's name is taken by a folder). */
    private fun blockWrites() = File(dir, OutboxStore.FILE_NAME + ".tmp").mkdirs()

    private fun allowWrites() = File(dir, OutboxStore.FILE_NAME + ".tmp").deleteRecursively()

    // ---------------------------------------------------------------- F5: a token OSM no longer takes

    @Test
    fun aRejectedTokenKeepsTheItemWaitingAndSignsOut() = runBlocking {
        val store = OutboxStore(file())
        store.add(addItem())
        store.add(note("n1", "Named note", 2, withName = true))
        changesetStatuses += 401
        val r = sender(store).sendWaiting()
        assertTrue(r.signInNeeded)
        assertEquals(listOf("T0KEN"), rejected, "the app is told which token OSM refused")
        assertEquals(OutboxState.WAITING, store.byId("add1")!!.state, "waits for a new sign-in, not refused")
        assertNull(store.byId("add1")!!.status)
        assertEquals(0, posts(), "the pass stops")
        // signed out now: the note asked to go with the name goes anonymously, the new place waits
        val again = sender(store).sendWaiting()
        assertEquals(1, again.sent)
        assertNull(seen.last { it.path == "/api/0.6/notes.json" }.headers["authorization"])
        assertEquals(OutboxState.WAITING, store.byId("add1")!!.state)
        // a named note whose token is refused waits too, and the account is dropped
        account = OsmAccount("T0KEN2", "Test Mapper")
        store.add(note("n2", "Another named note", 3, withName = true))
        noteStatuses += 401
        val third = sender(store).sendWaiting()
        assertTrue(third.signInNeeded)
        assertEquals(OutboxState.WAITING, store.byId("n2")!!.state)
        assertEquals(listOf("T0KEN", "T0KEN2"), rejected)
        assertEquals("OpenStreetMap signed you out. Sign in again in Settings to send your edits.", OnlineTexts.SIGNED_OUT_BY_OSM)
    }

    // ---------------------------------------------------------------- F72a: a reply lost after OSM took it

    @Test
    fun aNoteWhoseReplyWasLostIsNotPostedTwice() = runBlocking {
        val store = OutboxStore(file())
        store.add(note("n1", "The bridge is closed", 1))
        loseNoteReply = true
        assertTrue(sender(store).sendWaiting().offline, "no answer: it counts as offline")
        assertEquals(1, notes.size, "but OSM has it")
        assertEquals(OutboxState.WAITING, store.byId("n1")!!.state)
        loseNoteReply = false
        // the app was closed and opened again: the next pass finds the note at its point and does not post it again
        val again = OutboxStore(file())
        assertEquals(1, sender(again).sendWaiting().sent)
        assertEquals(1, posts(), "one POST in all")
        val n1 = again.byId("n1")!!
        assertEquals(OutboxState.SENT, n1.state)
        assertEquals(70L, n1.noteId)
        assertEquals("https://web.test/note/70", n1.link)
        val near = seen.single { it.method == "GET" && it.path == "/api/0.6/notes.json" }
        assertEquals("bbox=-80.1002000,42.0998000,-80.0998000,42.1002000&closed=0&limit=50", near.query)
        assertNull(near.headers["authorization"], "no account")
        assertEquals("Beamline/0.1.43", near.headers["user-agent"])
        // a note that never reached OSM goes as usual on the next pass (another note at the point is not it)
        store.add(note("n2", "The road is flooded", 2))
        noteStatuses += 503
        sender(store).sendWaiting()
        assertEquals(2, posts())
        assertEquals(1, sender(store).sendWaiting().sent)
        assertEquals(3, posts())
        assertEquals(listOf("The bridge is closed\n\nvia Beamline", "The road is flooded\n\nvia Beamline"), notes.map { it.text })
    }

    @Test
    fun aNewPlaceWhoseReplyWasLostIsSentNotReview() = runBlocking {
        val store = OutboxStore(file())
        store.add(addItem())
        loseNodeReply = true
        assertTrue(sender(store).sendWaiting().offline)
        assertEquals(1, nodes.size, "OSM made the node")
        loseNodeReply = false
        val again = OutboxStore(file())
        val r = sender(again).sendWaiting()
        assertEquals(1, r.sent, "its own node, not a duplicate")
        assertEquals(0, r.review)
        val item = again.byId("add1")!!
        assertEquals(OutboxState.SENT, item.state)
        assertEquals(5000L, item.add!!.node)
        assertEquals(800L, item.add!!.changeset)
        assertEquals("https://web.test/node/5000", item.link)
        assertEquals(1, seen.count { it.path == "/api/0.6/node/create" }, "made once")
        // a node of another changeset with the same name is a duplicate, as before
        again.add(addItem("add2"))
        assertEquals(1, sender(again).sendWaiting().review)
    }

    // ---------------------------------------------------------------- F72b: the outbox file cannot be written after a send

    @Test
    fun aWriteFailureAfterThePostDoesNotSendAgain() = runBlocking {
        val store = OutboxStore(file())
        store.add(note("n1", "The bridge is closed", 1))
        onNote = { blockWrites() }
        val r = sender(store).sendWaiting()
        assertTrue(r.writeFailed, "said, not taken for offline")
        assertFalse(r.offline)
        onNote = null
        allowWrites()
        assertEquals(1, sender(store).sendWaiting().sent)
        assertEquals(1, posts(), "no second POST")
        assertEquals(OutboxState.SENT, OutboxStore(file()).byId("n1")!!.state)
    }

    // ---------------------------------------------------------------- F72c: put on a full disk

    @Test
    fun putOnAStoreThatCannotBeWrittenSaysSo() {
        val store = OutboxStore(file())
        assertEquals(PutResult.ADDED, store.put(note("n1", "Pothole", 1)))
        assertEquals(PutResult.SAME_NOTE, store.put(note("n2", " Pothole ", 2)))
        blockWrites()
        assertEquals(PutResult.NOT_SAVED, store.put(note("n3", "Another pothole", 3)))
        assertEquals(listOf("n1"), store.items.value.map { it.id }, "nothing changed")
        assertEquals("Could not save to My reports. The phone may be out of space.", OnlineTexts.OUTBOX_NOT_SAVED)
        allowWrites()
        assertEquals(PutResult.ADDED, store.put(note("n3", "Another pothole", 3)))
        assertEquals(listOf("n3", "n1"), OutboxStore(file()).items.value.map { it.id })
    }

    /** F72c: the add form's Upload on a disk that cannot be written stays on the summary and says so. */
    @Test
    fun anUploadThatCannotBeSavedSaysSo() = runBlocking<Unit> {
        val store = OutboxStore(file())
        val s = AddSession(42.1, -80.1, null, http, store, sender(store), this, Dispatchers.IO, packNear = { emptyList() })
        s.f.type = PlaceTypes.byCode("pizza")
        s.f.name = "Joe's Pizza"
        s.next { }
        assertEquals(AddPhase.SUMMARY, s.phase)
        blockWrites()
        s.upload()
        assertEquals(AddPhase.SUMMARY, s.phase)
        assertEquals(OnlineTexts.OUTBOX_NOT_SAVED, s.saveProblem)
        assertTrue(store.items.value.isEmpty())
        allowWrites()
    }

    /** 0.1.43 (F79, F81): an item removed (or replaced by a pick) can be put back where it was, for the app's Undo. */
    @Test
    fun aRemovedItemCanBePutBack() {
        val store = OutboxStore(file())
        store.add(note("n1", "First", 1))
        store.add(note("n2", "Second", 2))
        store.add(note("n3", "Third", 3))
        val n2 = store.byId("n2")!!
        store.delete("n2")
        assertEquals(PutResult.ADDED, store.restore(n2))
        assertEquals(listOf("n3", "n2", "n1"), OutboxStore(file()).items.value.map { it.id }, "back in its place")
        store.delete("n2")
        blockWrites()
        assertEquals(PutResult.NOT_SAVED, store.restore(n2))
        allowWrites()
        assertEquals(listOf("n3", "n1"), store.items.value.map { it.id })
    }

    // ---------------------------------------------------------------- F72d: a malformed item is kept aside

    @Test
    fun aMalformedItemIsKeptInTheBrokenFile() {
        val text = """{"format":"beamline-outbox/1","items":[""" +
            """{"id":"a","kind":"note","lat":42.1,"lon":-80.1,"text":"Pothole","created_ms":1,"state":"waiting"},""" +
            """{"id":"b","kind":"note","lon":-80.1,"text":"No point","created_ms":2,"state":"waiting"}]}"""
        file().writeText(text)
        val store = OutboxStore(file())
        assertEquals(listOf("a"), store.items.value.map { it.id })
        val broken = File(dir, OutboxStore.FILE_NAME + ".broken")
        assertTrue(broken.isFile, "the item that could not be read is kept aside")
        assertEquals(text, broken.readText())
        // a file whose items all read leaves no copy
        broken.delete()
        store.add(note("c", "Another", 3))
        OutboxStore(file())
        assertFalse(broken.exists())
    }

    // ---------------------------------------------------------------- F72e: a busy OSM skips one item

    @Test
    fun aBusyAnswerSkipsOneItemNotThePass() = runBlocking {
        val store = OutboxStore(file())
        store.add(note("n1", "First", 1))
        store.add(note("n2", "Second", 2, lat = 42.2))
        noteStatuses += 503
        val r = sender(store).sendWaiting()
        assertEquals(1, r.busy)
        assertFalse(r.offline)
        assertEquals(1, r.sent)
        assertEquals(OutboxState.WAITING, store.byId("n1")!!.state)
        assertEquals(OutboxState.SENT, store.byId("n2")!!.state)
        assertEquals("OpenStreetMap is busy. Your report waits in My reports and goes later.", OnlineTexts.NOTE_BUSY)
        assertEquals(1, sender(store).sendWaiting().sent)
    }
}
