package io.github.spysyweeb.beamline.app.comma

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** "Send route to comma" and its file. */
class CommaSettingsTest {
    @Test
    fun offUntilTurnedOnAndTheCommaIsKeptWhileItIsOff(@TempDir dir: File) {
        val f = File(dir, CommaSettingsStore.FILE_NAME)
        assertEquals(CommaSettings(on = false, address = null), CommaSettingsStore(f).state.value)
        CommaSettingsStore(f).update { it.copy(on = true, address = "00:00:5E:00:53:01") }
        CommaSettingsStore(f).update { it.copy(on = false) }
        assertEquals(CommaSettings(on = false, address = "00:00:5E:00:53:01"), CommaSettingsStore(f).state.value)
        for (broken in listOf("[1", "[]", "", """{"on":"true","address":null}""")) {
            f.writeText(broken)
            assertEquals(CommaSettings(), CommaSettingsStore(f).state.value, broken)
        }
    }

    @Test
    fun theAddressIsNeverPrinted() {
        assertFalse("5E" in CommaSettings(true, "00:00:5E:00:53:01").toString())
    }

    @Test
    fun everyLineIsShortAndItsOwn() {
        val lines = CommaStatus.entries.map(CommaTexts::line)
        assertEquals(lines.size, lines.toSet().size)
        assertTrue(lines.all { it.length <= 90 }, "$lines")
    }
}
