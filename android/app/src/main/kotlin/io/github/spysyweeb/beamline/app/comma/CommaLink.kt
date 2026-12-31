package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.location.Clock
import io.github.spysyweeb.beamline.location.Fix
import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A connection to the comma that [connect] opens; its calls block until [close]. */
internal interface CommaSocket : Closeable {
    fun connect()
    val input: InputStream
    val output: OutputStream
}

/**
 * One connection to a comma device (docs/comma-link.md), the phone's side: the guided [route] and a new one with every
 * change, the state with each new position of the phone ([fix]) and at least each second, and the road tiles the comma asks for.
 * [onStatus]: the comma answered (CONNECTED), it uses the route (HAS_ROUTE); called on an IO thread.
 */
internal class CommaLink(
    private val socket: CommaSocket,
    private val build: Int,
    private val maps: CommaMaps,
    private val route: StateFlow<GuidedRoute?>,
    private val fix: StateFlow<Fix?>,
    private val clock: Clock,
    private val onStatus: (CommaStatus) -> Unit,
) {
    /** The comma's last list, less what was answered; the reader puts a new one in its place, the writer takes from it. */
    @Volatile
    private var wanted = ArrayDeque<TileXY>()

    @Volatile
    private var sent: GuidedRoute? = null

    @Volatile
    private var used: Long? = null

    /** Something new to send: the writer need not wait for its next second. */
    private val news = Channel<Unit>(Channel.CONFLATED)
    private val answered = CompletableDeferred<Unit>()

    /** When the write under way began; null between two. */
    @Volatile
    private var sendingSinceMs: Long? = null

    /** Runs until the trip has ended; an IOException when the connection fails, the comma closes it or reads no more. Closes the socket in every case. */
    suspend fun run(): Unit = coroutineScope {
        // a blocked call ends only when the socket closes: at the end, on a failure of the other side, on a cancellation
        launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            }
        }
        withContext(Dispatchers.IO) { socket.connect() }
        launch(Dispatchers.IO) {
            try {
                read()
            } catch (e: IOException) {
                ensureActive() // the socket closed at the end of the trip is no failure
                throw e
            }
        }
        launch { route.collect { news.trySend(Unit) } }
        launch { fix.collect { news.trySend(Unit) } }
        launch {
            while (true) {
                delay(STATE_MS)
                if (sendingSinceMs?.let { clock.elapsedMs() - it >= BLOCKED_MS } == true) throw IOException("the comma reads no more")
            }
        }
        withContext(Dispatchers.IO) { RoadTiles(maps.files).use { write(it) } }
        coroutineContext.cancelChildren()
    }

    private suspend fun write(tiles: RoadTiles) {
        send(CommaFrames.HELLO, CommaFrames.hello(build, maps.id, maps.zoom))
        withTimeoutOrNull(ANSWER_MS) { answered.await() } ?: throw IOException("no answer")
        var nextStateMs = clock.elapsedMs()
        var sentFix: Fix? = null
        while (true) {
            val r = route.value?.takeIf(CommaFrames::fits)
            if (r !== sent) {
                sent = r
                tell()
                if (r != null) send(CommaFrames.ROUTE, CommaFrames.route(r))
                nextStateMs = clock.elapsedMs()
            }
            val f = fix.value
            val now = clock.elapsedMs()
            if (now >= nextStateMs || f !== sentFix) {
                sentFix = f
                send(CommaFrames.STATE, CommaFrames.state(r?.id, f, now))
                nextStateMs = now + STATE_MS
            }
            if (r == null) {
                delay(LAST_WORD_MS)
                return
            }
            val t = wanted.removeFirstOrNull()
            if (t != null) send(CommaFrames.TILE, CommaFrames.tile(t, tiles.roads(maps.zoom, t)))
            else withTimeoutOrNull(nextStateMs - clock.elapsedMs()) { news.receive() }
        }
    }

    private fun send(type: Int, payload: ByteArray) {
        CommaFrames.write(socket.output, type, payload) { sendingSinceMs = clock.elapsedMs() }
        sendingSinceMs = null
    }

    private fun read() {
        val input = DataInputStream(BufferedInputStream(socket.input))
        val first = CommaFrames.read(input)
        if (first.type != CommaFrames.HELLO || CommaFrames.helloVersion(first.payload) != CommaFrames.VERSION) throw BadFrame()
        tell()
        answered.complete(Unit)
        while (true) {
            val f = CommaFrames.read(input)
            when (f.type) {
                CommaFrames.TILES_WANTED -> {
                    wanted = ArrayDeque(CommaFrames.tilesWanted(f.payload))
                    news.trySend(Unit)
                }
                CommaFrames.ROUTE_OK -> {
                    used = CommaFrames.routeOk(f.payload)
                    tell()
                }
            }
        }
    }

    private fun tell() = onStatus(if (sent != null && sent?.id == used) CommaStatus.HAS_ROUTE else CommaStatus.CONNECTED)

    private companion object {
        const val STATE_MS = 1_000L
        /** How long the comma may take to answer the first HELLO. */
        const val ANSWER_MS = 10_000L
        /** One write may take this long. A comma that works has given up by then: it closes after 10 s without a byte. */
        const val BLOCKED_MS = 30_000L
        /** The last state ("no route") gets this long to reach the comma before the connection closes. */
        const val LAST_WORD_MS = 500L
    }
}
