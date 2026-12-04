package io.github.spysyweeb.beamline.app.map

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.app.MapStyleState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Audit F23 part 4 (0.1.44): makes the map's style from an installed set and a theme ([compose]: null when it could not
 * be made), one at a time, and keeps what the last attempt was given, so the failed-map card's Try again makes the same
 * map once more. Audit F23 part 3: each failure is a new [MapStyleState.Failed], so a style that fails again shows the
 * card again after OK hid it.
 */
internal class StyleMaker(private val compose: suspend (InstalledSet, Boolean) -> MapStyleState.Ready?) {
    private val mutex = Mutex()
    private var last: Pair<InstalledSet, Boolean>? = null
    private var failures = 0

    /** The style for [set] at [night] or by day. */
    suspend fun make(set: InstalledSet, night: Boolean): MapStyleState = mutex.withLock {
        last = set to night
        compose(set, night) ?: MapStyleState.Failed(++failures)
    }

    /** The last [make]'s style made once more; null before any. */
    suspend fun again(): MapStyleState? = mutex.withLock {
        val (set, night) = last ?: return@withLock null
        compose(set, night) ?: MapStyleState.Failed(++failures)
    }
}
