package io.github.spysyweeb.beamline.app.comma

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/** "Send route to comma": [on] until the user turns it off again; [address]: the paired comma's Bluetooth address, kept while it is off. */
data class CommaSettings(val on: Boolean = false, val address: String? = null) {
    /** The address is the user's own device: never in a log (PV2). */
    override fun toString(): String = "CommaSettings"
}

/** comma.json in the app's files folder, written atomically like online.json. A missing, broken or foreign file reads as off. */
class CommaSettingsStore(private val file: File) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<CommaSettings> = _state.asStateFlow()

    @Synchronized
    fun update(change: (CommaSettings) -> CommaSettings) {
        val next = change(_state.value)
        if (next == _state.value) return
        save(next)
        _state.value = next
    }

    private fun load(): CommaSettings = try {
        val o = Json.parseToJsonElement(file.readText()) as JsonObject
        CommaSettings(
            on = (o[ON] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false,
            address = (o[ADDRESS] as? JsonPrimitive)?.contentOrNull,
        )
    } catch (_: Exception) {
        CommaSettings()
    }

    private fun save(s: CommaSettings) {
        val text = buildJsonObject {
            put(ON, s.on)
            put(ADDRESS, s.address)
        }.toString()
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("cannot write comma.json")
        }
    }

    companion object {
        const val FILE_NAME = "comma.json"
        const val ON = "on"
        const val ADDRESS = "address"
    }
}
