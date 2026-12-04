package io.github.spysyweeb.beamline.feature.states.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * F68: onAppVisible's recovery of an unfinished download, run once. A second call while the first still
 * runs waits for it (GetPacksCore.actions runs one task at a time but gives no exclusion across a
 * suspension): [done] turns true only after [recover] has ended, so the first-run picker is decided on
 * the recovered job (before: the map showed for a moment).
 */
internal class Recovery(private val recover: suspend () -> Unit) {
    private val lock = Mutex()
    private var ran = false
    private val _done = MutableStateFlow(false)
    val done: StateFlow<Boolean> get() = _done

    suspend fun run() {
        lock.withLock {
            if (!ran) {
                recover()
                ran = true
            }
        }
        _done.value = true
    }
}
