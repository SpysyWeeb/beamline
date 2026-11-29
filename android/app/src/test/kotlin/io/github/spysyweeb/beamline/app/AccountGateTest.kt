package io.github.spysyweeb.beamline.app

import com.sun.net.httpserver.HttpServer
import io.github.spysyweeb.beamline.app.online.OsmAccount
import io.github.spysyweeb.beamline.app.online.OsmAccountStore
import io.github.spysyweeb.beamline.app.online.OsmHttp
import io.github.spysyweeb.beamline.app.online.OsmServer
import io.github.spysyweeb.beamline.app.online.OutboxItem
import io.github.spysyweeb.beamline.app.online.OutboxSender
import io.github.spysyweeb.beamline.app.online.OutboxState
import io.github.spysyweeb.beamline.app.online.OutboxStore
import io.github.spysyweeb.beamline.app.online.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator

/**
 * The review of audit F78 (0.1.43): a note marked "Post with my OSM name" never goes anonymously because the account
 * was not read yet (the store reads it off the main thread, after the first network callback may have come) or the
 * Keystore could not serve it a moment ago. The outbox waits until the account is known, and it is read again before a
 * pass. Against a local stand-in for OSM's notes API that keeps each POST's Authorization header; made-up places only.
 */
class AccountGateTest {
    /** The Authorization header of each note POST ("" for none). */
    private val posts = CopyOnWriteArrayList<String>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            ex.requestBody.readBytes()
            val (status, answer) = if (ex.requestMethod == "POST" && ex.requestURI.path == OsmHttp.NOTES_PATH) {
                posts += ex.requestHeaders.getFirst("Authorization").orEmpty()
                200 to """{"type":"Feature","properties":{"id":77}}"""
            } else 404 to ""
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

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val named = OutboxItem("n1", 42.1, -80.1, "The bridge on Test Road is closed", null, 1_000L, withName = true)

    /** The app's wiring: the sender's pass goes only while [gate] knows the account; it reads the store's account. */
    private fun sender(outbox: OutboxStore, store: OsmAccountStore, gate: AccountGate) =
        OutboxSender(outbox, http, local, { gate.known() }, Dispatchers.IO) { store.account.value }

    private fun sealedAccount(dir: File): File {
        OsmAccountStore(dir, SecretBox { key }).save(OsmAccount("T0KEN", "Test Mapper"))
        return File(dir, OsmAccountStore.ACCOUNT_FILE)
    }

    @Test
    fun aNamedNoteWaitsUntilTheAccountIsRead(@TempDir dir: File) = runBlocking {
        val file = sealedAccount(dir)
        val store = OsmAccountStore(dir, SecretBox { key }, readNow = false)   // as the app builds it
        val gate = AccountGate(store, file)
        val outbox = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        outbox.put(named)
        val s = sender(outbox, store, gate)
        s.sendWaiting()
        assertTrue(posts.isEmpty(), "posted with ${posts.map { "[$it]" }} before the account was read (today anonymously, [])")
        assertEquals(OutboxState.WAITING, outbox.byId("n1")!!.state)
        gate.readIfUnread()
        s.sendWaiting()
        assertEquals(listOf("Bearer T0KEN"), posts.toList(), "with the name once read")
        assertEquals(OutboxState.SENT, outbox.byId("n1")!!.state)
    }

    @Test
    fun aKeystoreErrorHoldsThePassUntilARereadServesIt(@TempDir dir: File) = runBlocking {
        val file = sealedAccount(dir)
        var keyFails = true
        val store = OsmAccountStore(dir, SecretBox { if (keyFails) throw java.security.KeyStoreException("not ready") else key }, readNow = false)
        val gate = AccountGate(store, file)
        val outbox = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        outbox.put(named)
        val s = sender(outbox, store, gate)
        gate.readIfUnread()
        assertTrue(file.isFile, "the file is kept")
        assertFalse(gate.known(), "the file is there but could not be read")
        s.sendWaiting()
        assertTrue(posts.isEmpty(), "posted with ${posts.map { "[$it]" }} while the account could not be read")
        keyFails = false
        gate.readIfUnread()
        assertTrue(gate.known())
        s.sendWaiting()
        assertEquals(listOf("Bearer T0KEN"), posts.toList())
    }

    /** No account file: nothing to wait for (an anonymous note goes); signed out or in later, the gate follows. */
    @Test
    fun withNoAccountFileTheOutboxGoes(@TempDir dir: File) = runBlocking {
        val store = OsmAccountStore(dir, SecretBox { key }, readNow = false)
        val gate = AccountGate(store, File(dir, OsmAccountStore.ACCOUNT_FILE))
        gate.readIfUnread()
        assertTrue(gate.known())
        val outbox = OutboxStore(File(dir, OutboxStore.FILE_NAME))
        outbox.put(named.copy(withName = false))
        sender(outbox, store, gate).sendWaiting()
        assertEquals(listOf(""), posts.toList(), "anonymous, as asked")
        store.save(OsmAccount("T0KEN", "Test Mapper"))
        assertTrue(gate.known(), "signed in")
        store.clear()
        assertTrue(gate.known(), "signed out: no file")
    }
}
