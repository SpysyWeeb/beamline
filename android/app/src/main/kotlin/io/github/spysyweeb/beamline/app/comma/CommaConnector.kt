package io.github.spysyweeb.beamline.app.comma

import io.github.spysyweeb.beamline.nav.GuidedRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take

/** What Settings says under "Send route to comma". */
enum class CommaStatus { OFF, NOT_ALLOWED, BLUETOOTH_OFF, NOT_CHOSEN, NOT_CONNECTED, CONNECTED, HAS_ROUTE }

/** True once a trip, when the comma has its route: not again after a re-route or a new connection. False between two trips. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun routeTaken(route: Flow<GuidedRoute?>, status: Flow<CommaStatus>): Flow<Boolean> =
    route.map { it != null }.distinctUntilChanged().flatMapLatest { guided ->
        if (guided) status.filter { it == CommaStatus.HAS_ROUTE }.take(1).map { true } else flowOf(false)
    }

/**
 * When the phone is connected to the comma (docs/architecture.md section 4): only while a real trip is guided, the switch
 * is on, a comma is chosen, Android allows it and Bluetooth is on. After a failure it tries again, 5 s later, then 10, 20
 * and every 30 s, from 5 s again once the comma had the route; another set of installed maps opens the connection anew.
 * Nothing that goes wrong here leaves here.
 * [bluetoothOn] is collected only while the switch is on; [connect] returns when the trip has ended and throws when the
 * connection fails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CommaConnector(
    private val settings: StateFlow<CommaSettings>,
    private val allowed: StateFlow<Boolean>,
    private val bluetoothOn: Flow<Boolean>,
    private val maps: Flow<CommaMaps>,
    private val route: StateFlow<GuidedRoute?>,
    private val connect: suspend (address: String, maps: CommaMaps, onStatus: (CommaStatus) -> Unit) -> Unit,
) {
    private val _status = MutableStateFlow(CommaStatus.OFF)
    val status: StateFlow<CommaStatus> = _status.asStateFlow()

    /** What to do now: connect to [address], or nothing but say [status]. */
    private data class Target(val status: CommaStatus, val address: String? = null, val maps: CommaMaps? = null)

    suspend fun run() {
        settings.flatMapLatest { s ->
            if (!s.on) flowOf(Target(CommaStatus.OFF))
            else combine(allowed, bluetoothOn, maps) { may, on, installed ->
                when {
                    !may -> Target(CommaStatus.NOT_ALLOWED)
                    !on -> Target(CommaStatus.BLUETOOTH_OFF)
                    s.address == null -> Target(CommaStatus.NOT_CHOSEN)
                    else -> Target(CommaStatus.NOT_CONNECTED, s.address, installed)
                }
            }
        }.distinctUntilChanged().collectLatest { t ->
            _status.value = t.status
            if (t.address != null && t.maps != null) keepConnected(t.address, t.maps)
        }
    }

    private suspend fun keepConnected(address: String, maps: CommaMaps) {
        var pauseMs = FIRST_PAUSE_MS
        while (true) {
            route.first { it != null && CommaFrames.fits(it) }
            val failed = try {
                connect(address, maps) {
                    if (it == CommaStatus.HAS_ROUTE) pauseMs = FIRST_PAUSE_MS
                    _status.value = it
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            _status.value = CommaStatus.NOT_CONNECTED
            if (failed) {
                delay(pauseMs)
                pauseMs = (2 * pauseMs).coerceAtMost(LONGEST_PAUSE_MS)
            }
        }
    }

    companion object {
        const val FIRST_PAUSE_MS = 5_000L
        const val LONGEST_PAUSE_MS = 30_000L
    }
}
