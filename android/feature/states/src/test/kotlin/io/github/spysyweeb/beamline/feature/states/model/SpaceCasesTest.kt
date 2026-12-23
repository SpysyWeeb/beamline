package io.github.spysyweeb.beamline.feature.states.model

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.download.Catalog
import io.github.spysyweeb.beamline.download.CatalogLicence
import io.github.spysyweeb.beamline.download.CatalogPack
import io.github.spysyweeb.beamline.download.CatalogPart
import io.github.spysyweeb.beamline.download.CatalogState
import io.github.spysyweeb.beamline.download.CatalogView
import io.github.spysyweeb.beamline.download.NetworkState
import io.github.spysyweeb.beamline.download.RoadFile
import io.github.spysyweeb.beamline.download.TransferFile
import io.github.spysyweeb.beamline.feature.states.StatesMode
import io.github.spysyweeb.beamline.units.UnitFormatter
import io.github.spysyweeb.beamline.units.UnitRules
import io.github.spysyweeb.beamline.units.UnitSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File
import java.time.ZoneId

/** Every sheet that starts a download asks for the bytes of the shared cases, which the engine and the installer are held to as well. */
class SpaceCasesTest {
    private val table = Json.parseToJsonElement(File("../../core/download/src/test/resources/space-cases.json").readText()).jsonObject
    private val margin = table.getValue("margin_bytes").jsonPrimitive.long
    private val bounds = Bounds(-80.5, 39.7, -74.7, 42.5)

    private fun entry(state: String, version: Long, build: String, roads: Long, rest: Long): CatalogPack {
        fun file(bytes: Long) = TransferFile("../p/f", "identity", bytes, "a".repeat(64))
        fun part(name: String, bytes: Long) = CatalogPart(name, name, false, bytes, "a".repeat(64), file(bytes), "c")
        return CatalogPack("us-$state", state, state, version, 3, "2026-12-01", "c", bounds, file(table.getValue("manifest_bytes").jsonPrimitive.long),
            listOf(part("map", rest), part("routing", roads)), graphBuild = build)
    }

    private fun installed(state: String) = PackInfo("us-$state", state, state, "2026-11-14", bounds, "c", "/p/$state", "/p/$state/map.pmtiles",
        0, 14, null, null, true, null, null, true, true, 1, 1)

    @Test
    fun everySheetAsksForTheBytesOfTheSharedCases() {
        for (c in table.getValue("cases").jsonArray.map { it.jsonObject }) {
            val name = c.getValue("name").jsonPrimitive.content
            val onPhone = c.getValue("on_phone").jsonObject.mapValues { it.value.jsonPrimitive.long }
            val job = c.getValue("job").jsonObject.mapValues { it.value.jsonObject }
            val needs = c.getValue("needs").jsonPrimitive.long
            // several states change together because their road build is newer than the phone's; one alone has the phone's
            val build = if (job.size > 1) "new" else "old"
            val offered = job.map { (s, p) -> entry(s, 2, build, p.getValue("roads").jsonPrimitive.long, p.getValue("rest").jsonPrimitive.long) }
            val asBefore = (onPhone.keys - job.keys).map { entry(it, 1, "old", 1, 1) }
            val added = (job.keys - onPhone.keys).singleOrNull()
            fun sheet(free: Long) = StatesPresenter.present(
                StatesInput(
                    mode = StatesMode.MANAGE, names = (onPhone.keys + job.keys).associateWith { it },
                    catalog = CatalogState.Ready(CatalogView(Catalog(1, "2026-12-02T03:00:00Z", CatalogLicence("l", "l", "l", "l"), offered + asBefore, emptyList()), 0, fromCache = false)),
                    installed = InstalledSet(scanned = true, packs = onPhone.keys.map { installed(it) },
                        routing = RoutingSet("/r/valhalla.json", "old", "3.9.1", onPhone.keys.toList(), emptySet()).takeIf { onPhone.isNotEmpty() }),
                    job = null, network = NetworkState(connected = true, unmetered = true), units = UnitFormatter(UnitRules.bundled(), UnitSystem.IMPERIAL),
                    nowMs = 0, zone = ZoneId.of("America/New_York"), freeBytes = free, moves = true,
                    roads = RoadFile(c.getValue("road_file").jsonPrimitive.long, onPhone), marginBytes = margin,
                    selected = added ?: job.keys.singleOrNull(), sheetOpen = true, together = true,
                    sheetKind = if (added != null) SheetKind.STATE else if (job.size > 1) SheetKind.UPDATE_ALL else SheetKind.UPDATE,
                ),
            ).sheet!!
            assertEquals(StatesEvent.FreeUpSpace(needs), sheet(needs - 1).primary!!.event, name)
            assertEquals(StatesEvent.Download(false), sheet(needs).primary!!.event, name)
        }
    }
}
