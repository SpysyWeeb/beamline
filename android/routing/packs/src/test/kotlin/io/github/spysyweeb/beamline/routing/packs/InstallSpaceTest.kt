package io.github.spysyweeb.beamline.routing.packs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The free bytes asked for before an install, against what the new tile set then takes. */
class InstallSpaceTest {
    @TempDir
    lateinit var tmp: File

    /** Three neighbours: a tile all of them share, and two tiles of their own each. */
    private fun pack(state: String, salt: Int, dir: String): PackSource {
        val n = listOf("pa", "oh", "wv", "ny").indexOf(state)
        val tiles = mapOf("2/000/752/000.gph" to 0, "2/000/752/10$n.gph" to salt, "1/047/00$n.gph" to salt)
        return MiniPacks.write(File(tmp, dir), state, "B1", tiles.mapValues { (p, s) -> MiniPacks.tile(p, salt = s + 20_000) })
    }

    private fun device(name: String) = RoutingPackManager(File(tmp, name), "3.9.1").apply { install(listOf("pa", "oh", "wv").map { pack(it, 0, "old") }) }

    @Test
    fun `the space asked for covers the new tile set, whichever states stay`() {
        val parts = listOf("pa", "oh", "wv").associateWith { pack(it, 0, "old").manifest.tarBytes }
        for (change in listOf(setOf("pa", "oh", "wv"), setOf("pa", "oh"), setOf("wv"), setOf("ny"), setOf("ny", "pa", "oh", "wv"))) {
            val m = device("device-${change.joinToString("-")}")
            val packs = change.map { pack(it, 900, "new") }
            val new = packs.sumOf { it.manifest.tarBytes }
            val asked = m.bytesForInstall(change, new)
            val stay = (parts - change).values.sum()
            assertEquals(minOf(stay, m.tileSet.length()) + new + RoutingPackManager.STAGING_RESERVE, asked, "$change")
            var written = 0L
            m.faultHook = { if (it == "tileset-written") written = File(m.deviceDir, "routing.tar.new").length() }
            m.install(packs)
            assertTrue(written in 1..asked - RoutingPackManager.STAGING_RESERVE, "$change: $written bytes written, $asked asked")
        }
    }

    @Test
    fun `asking while a change runs leaves the change alone`() {
        val m = device("device")
        var asked = 0L
        m.faultHook = { if (it == "tileset-written") asked = m.bytesForInstall(setOf("pa"), 1) }
        m.install(listOf(pack("pa", 900, "new")))
        assertTrue(asked > 1)
        assertEquals(setOf("pa", "oh", "wv"), m.installed().keys)
    }
}
