package io.github.spysyweeb.beamline.app.ui

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.api.model.Bounds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The notice on the map about the files of installed states that are not used: one line for each issue, in the installer's exact words. */
class ProblemLineTest {
    private fun state(id: String, name: String) = PackInfo(
        packId = id, name = name, state = id.removePrefix("us-").uppercase(), osmSnapshot = "2026-12-01", bounds = Bounds(-75.8, 38.4, -75.0, 39.9),
        attribution = "x", folder = "/p/$id", mapFile = "/p/$id/map.pmtiles", mapMinZoom = 0, mapMaxZoom = 14, searchFile = null, addressesFile = null,
        addressesSkipped = false, searchProblem = null, searchRankingSha256 = null, inRoutingSet = true, verified = true, bytesOnDisk = 1L,
    )

    private val set = InstalledSet(scanned = true, packs = listOf(state("us-dc", "District of Columbia"), state("us-de", "Delaware")))

    private fun line(folder: String, reason: String) = problemLine(PackIssue(folder, reason), set)

    /** A state in use with one damaged file: its name, what does not work and what helps; never cut off, however large the phone's font is. */
    @Test
    fun aDamagedSearchOrHouseNumberFileSaysWhatToDo() {
        assertEquals("Delaware: search doesn't work. Remove the state and download it again." to Int.MAX_VALUE,
            line("us-de", "search part search.sqlite: install the state again"))
        assertEquals("Delaware: house numbers don't work. Remove the state and download it again." to Int.MAX_VALUE,
            line("us-de", "addresses part addresses.sqlite: install the state again"))
        assertEquals("District of Columbia: search doesn't work. Remove the state and download it again." to Int.MAX_VALUE,
            line("us-dc", "search part search.sqlite: install the state again"))
    }

    /** Any other issue keeps its words and its two rows: the roads of a state in use, a state that cannot be used at all, the road file. */
    @Test
    fun everyOtherIssueKeepsItsWords() {
        for ((folder, reason) in listOf(
            "us-de" to "its routing tiles are not in the routing set: install the state again",
            "us-oh" to "map part map.pmtiles: file has 100 bytes, the manifest says 200 (copy not finished?)",
            "us-oh" to "no manifest.json",
            "routing" to "the route planner does not have the settings of this version of Beamline",
        )) assertEquals("Not used: $folder: $reason" to 2, line(folder, reason))
    }
}
