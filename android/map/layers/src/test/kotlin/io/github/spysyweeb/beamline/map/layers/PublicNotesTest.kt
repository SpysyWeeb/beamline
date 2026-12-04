package io.github.spysyweeb.beamline.map.layers

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The repository is public and the notes a release is planned in are not: the map modules cite the
 * audit's findings (F<n>) and the rules of docs/architecture.md, and say the thing itself, not who
 * decided it. Ids that begin with D, O or C are rule ids there and ids in those notes too, so a map
 * source may cite only the ones the docs define. Unit tests run in the module folder (android/map/layers).
 */
class PublicNotesTest {
    private val mapModules = File("..")
    private val docs = File("../../../docs")
    private val id = Regex("""\b[DOC]\d+[a-z]?\b""")

    @Test
    fun `every D, O or C id the map modules cite is a rule of docs architecture`() {
        val rules = docs.listFiles { f -> f.name.startsWith("architecture") && f.extension == "md" }.orEmpty()
            .flatMap { f -> id.findAll(f.readText(Charsets.UTF_8)).map { it.value }.toList() }
            .toSet()
        assertTrue(rules.isNotEmpty(), docs.absolutePath)
        val unknown = mapModules.walkTopDown()
            .onEnter { it.name != "build" }
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f ->
                f.readLines(Charsets.UTF_8).withIndex().flatMap { (i, line) ->
                    id.findAll(line).map { it.value }.filter { it !in rules }.map { "${f.relativeTo(mapModules)}:${i + 1} $it" }.toList()
                }
            }
            .toList()
        assertEquals(emptyList<String>(), unknown)
    }

    @Test
    fun `the gesture record says what MapLibre does, not who asked for it`() {
        val record = File("src/androidTest/kotlin/io/github/spysyweeb/beamline/map/layers/MapLibreControllerDeviceTest.kt")
        assertTrue(record.isFile, record.absolutePath)
        val words = Regex("""\b(plan|lead|decision)\b""", RegexOption.IGNORE_CASE)
        val found = record.readLines(Charsets.UTF_8).withIndex()
            .filter { (_, line) -> words.containsMatchIn(line) }
            .map { (i, line) -> "${i + 1}: ${line.trim()}" }
        assertEquals(emptyList<String>(), found)
    }
}
