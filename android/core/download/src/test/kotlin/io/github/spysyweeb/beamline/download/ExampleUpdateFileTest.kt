package io.github.spysyweeb.beamline.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/** The example update.json that the tests of tools/release.py hold the tool to: the app understands the same file. */
class ExampleUpdateFileTest {
    @Test
    fun theAppReadsEveryFieldOfTheFileTheReleaseToolWrites() {
        val text = File(System.getProperty("beamline.repoRoot"), "tools/release_tests/example-update.json").readText()
        val expected = AppUpdate(
            versionCode = 60,
            versionName = "0.2.0",
            minSdk = 26,
            publishedUtc = "2026-12-01T12:00:00Z",
            notes = "Clearer signs – and quicker search.",
            apks = mapOf(
                "arm64-v8a" to UpdateApk("beamline-0.2.0-arm64.apk", 29_000_000, "a".repeat(64)),
                "universal" to UpdateApk("beamline-0.2.0.apk", 85_000_000, "b".repeat(64)),
            ),
        )
        assertEquals(expected, AppUpdate.parse(text))
    }
}
