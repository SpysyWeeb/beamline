package io.github.spysyweeb.beamline.feature.states.model

import kotlinx.coroutines.delay

/**
 * F68: how long the busy-installer watcher waits before it tries the hand-off again, so a repair or a
 * removal that holds the installer does not start the service at every change of the installer's state.
 */
internal class BusyRetry(private val everyMs: Long = 5_000) {
    private var lastMs: Long? = null

    /** 0 when there was no try yet or the last one is [everyMs] old or more (this call then counts as a try); else the time left. */
    fun waitMs(nowMs: Long): Long {
        val last = lastMs
        if (last == null || nowMs - last >= everyMs) {
            lastMs = nowMs
            return 0
        }
        return everyMs - (nowMs - last)
    }

    /**
     * One look of the watcher: [tryNow] at once when a try is due, else after the time left, and that try
     * counts. It is not asked again after the wait: a main-thread timer can end a moment before the clock
     * shows the whole wait, and nothing else would wake the download (audit F68 part 5).
     */
    suspend fun tryAfterWait(nowMs: () -> Long, sleep: suspend (Long) -> Unit = { delay(it) }, tryNow: () -> Unit) {
        val wait = waitMs(nowMs())
        if (wait > 0) {
            sleep(wait)
            lastMs = nowMs()
        }
        tryNow()
    }
}
