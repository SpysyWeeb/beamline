package io.github.spysyweeb.beamline.feature.states.model

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.download.CatalogPack
import io.github.spysyweeb.beamline.download.CatalogPart
import io.github.spysyweeb.beamline.download.JobKind
import io.github.spysyweeb.beamline.download.PackChoice
import io.github.spysyweeb.beamline.download.TransferFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What a sheet's main button starts: the same list and the same offer the sheet is drawn from. */
class StartChoiceTest {
    private val hex = "a".repeat(64)
    private val old = 202611152241L
    private val new = 202612020300L

    private fun part(name: String, bytes: Long, optional: Boolean = false) =
        CatalogPart(name, "$name.bin", optional, bytes, hex, TransferFile("../p/$name.bin", "identity", bytes, hex), "© OpenStreetMap contributors")

    private fun entry(id: String, state: String, name: String, version: Long = new, build: String? = "T") = CatalogPack(
        id, state, name, version, 3, if (version > old) "2026-12-01" else "2026-11-14", "© OpenStreetMap contributors", Bounds(-80.5, 39.7, -74.7, 42.5),
        TransferFile("../p/manifest.json", "identity", 2210, hex),
        listOf(part("addresses", 80_000_000, optional = true), part("search", 154_705_920), part("routing", 634_429_440), part("map", 244_703_514)),
        graphBuild = build,
    )

    private fun installed(id: String, state: String, name: String, addresses: Boolean) = PackInfo(
        id, name, state, "2026-11-14", Bounds(-80.5, 39.7, -74.7, 42.5), "© OpenStreetMap contributors", "/p/$id", "/p/$id/map.pmtiles",
        0, 14, "/p/$id/search.sqlite", if (addresses) "/p/$id/addresses.sqlite" else null, !addresses, null, null, true, true, 1_113_841_084, old,
    )

    private val paOn = installed("us-pa", "PA", "Pennsylvania", addresses = true)
    private val ohOn = installed("us-oh", "OH", "Ohio", addresses = false)

    private fun phone(vararg packs: PackInfo) =
        InstalledSet(scanned = true, packs = packs.toList(), routing = RoutingSet("/r/valhalla.json", "P", "3.5.1", packs.map { it.state }, emptySet()))

    private val pa = entry("us-pa", "PA", "Pennsylvania")
    private val oh = entry("us-oh", "OH", "Ohio")
    private val ny = entry("us-ny", "NY", "New York")

    private fun choice(
        kind: SheetKind, packs: List<CatalogPack>, installed: InstalledSet, selected: String? = null, sheetPack: CatalogPack? = null,
        sheetAddresses: Boolean? = null, together: Boolean = true, includeAddresses: Boolean = false,
    ) = startChoice(kind, selected, sheetPack, sheetAddresses, packs, installed, together, includeAddresses)

    @Test
    fun updateAllStartsEveryUpdateWithItsOwnHouseNumbers() {
        val all = StartChoice.Several(listOf(PackChoice(oh, JobKind.UPDATE, false), PackChoice(pa, JobKind.UPDATE, true)))
        assertEquals(all, choice(SheetKind.UPDATE_ALL, listOf(pa, oh, ny), phone(ohOn, paOn)))
        // a selection left from before (another state, with its own entry) does not change it
        assertEquals(all, choice(SheetKind.UPDATE_ALL, listOf(pa, oh, ny), phone(ohOn, paOn), selected = "NY", sheetPack = ny, sheetAddresses = true))
        // on the phone's own build too
        val own = listOf(entry("us-pa", "PA", "Pennsylvania", build = "P"), entry("us-oh", "OH", "Ohio", build = "P"))
        assertEquals(StartChoice.Several(listOf(PackChoice(own[1], JobKind.UPDATE, false), PackChoice(own[0], JobKind.UPDATE, true))),
            choice(SheetKind.UPDATE_ALL, own, phone(ohOn, paOn)))
    }

    /** The file of Ohio's house numbers is damaged: the driver did not leave them out, so every update brings them back. */
    @Test
    fun anUpdateBringsDamagedHouseNumbersBack() {
        val ohNone = ohOn.copy(addressesSkipped = false)
        val damaged = phone(ohNone, paOn).copy(issues = listOf(PackIssue("us-oh", "addresses part addresses.sqlite: install the state again")))
        assertEquals(StartChoice.Several(listOf(PackChoice(oh, JobKind.UPDATE, true), PackChoice(pa, JobKind.UPDATE, true))), choice(SheetKind.UPDATE_ALL, listOf(pa, oh), damaged))
        assertEquals(StartChoice.Several(listOf(PackChoice(ny, JobKind.INSTALL, false), PackChoice(oh, JobKind.UPDATE, true), PackChoice(pa, JobKind.UPDATE, true))),
            choice(SheetKind.STATE, listOf(pa, oh, ny), damaged, selected = "NY"), "a state added with updates")
        assertEquals(StartChoice.One(oh, JobKind.UPDATE, true), choice(SheetKind.UPDATE, listOf(oh), damaged.copy(packs = listOf(ohNone)), selected = "OH"))
        assertEquals(StartChoice.One(oh, JobKind.UPDATE, false),
            choice(SheetKind.UPDATE, listOf(oh), damaged.copy(packs = listOf(ohNone)), selected = "OH", sheetAddresses = false), "the box's choice")

        // no damage: a pack built without them. Damage of another file: they stay left out.
        val without = StartChoice.Several(listOf(PackChoice(oh, JobKind.UPDATE, false), PackChoice(pa, JobKind.UPDATE, true)))
        assertEquals(without, choice(SheetKind.UPDATE_ALL, listOf(pa, oh), phone(ohNone, paOn)))
        assertEquals(without, choice(SheetKind.UPDATE_ALL, listOf(pa, oh), phone(ohOn, paOn).copy(issues = listOf(PackIssue("us-oh", "search part search.sqlite: install the state again")))))
        assertEquals(without, choice(SheetKind.UPDATE_ALL, listOf(pa, oh), phone(ohNone, paOn).copy(issues = listOf(PackIssue("us-pa", "x")))), "another state's damage")
    }

    @Test
    fun updateAllWithoutAnOfferOfAllStartsNothing() {
        val nothing = listOf(entry("us-pa", "PA", "Pennsylvania", old, "P"), entry("us-oh", "OH", "Ohio", old, "P"))
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE_ALL, nothing, phone(ohOn, paOn)), "None")
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE_ALL, listOf(pa, oh), phone(ohOn, paOn), together = false), "Alone")
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE_ALL, listOf(pa, entry("us-oh", "OH", "Ohio", old, "P")), phone(ohOn, paOn)), "Waits")
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE_ALL, emptyList(), phone(ohOn, paOn)), "no list")
    }

    @Test
    fun aStateAddedWithUpdates() {
        val c = choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "OH", sheetPack = oh, includeAddresses = false)
        assertEquals(StartChoice.Several(listOf(PackChoice(oh, JobKind.INSTALL, false), PackChoice(pa, JobKind.UPDATE, true))), c)
        // the list's entry when the sheet opened without one
        assertEquals(c, choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "OH", includeAddresses = false))
        assertEquals(StartChoice.Several(listOf(PackChoice(oh, JobKind.INSTALL, true), PackChoice(pa, JobKind.UPDATE, true))),
            choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "OH", includeAddresses = true))
    }

    @Test
    fun aStateThatCantBeAddedThisWeekStartsNothing() {
        val behind = listOf(entry("us-pa", "PA", "Pennsylvania", old, "P"), oh)
        assertEquals(StartChoice.None, choice(SheetKind.STATE, behind, phone(paOn), selected = "OH", sheetPack = oh))
    }

    @Test
    fun aStateAddedAlone() {
        val ownBuild = entry("us-oh", "OH", "Ohio", build = "P")
        assertEquals(StartChoice.One(ownBuild, JobKind.INSTALL, true),
            choice(SheetKind.STATE, listOf(pa, ownBuild), phone(paOn), selected = "OH", includeAddresses = true))
        assertEquals(StartChoice.One(oh, JobKind.INSTALL, false), choice(SheetKind.STATE, listOf(pa, oh), InstalledSet(scanned = true), selected = "OH"))
        assertEquals(StartChoice.One(oh, JobKind.INSTALL, false), choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "OH", together = false))
    }

    @Test
    fun anUpdateSheet() {
        val own = listOf(entry("us-pa", "PA", "Pennsylvania", build = "P"), entry("us-oh", "OH", "Ohio", build = "P"))
        assertEquals(StartChoice.One(own[0], JobKind.UPDATE, false),
            choice(SheetKind.UPDATE, own, phone(ohOn, paOn), selected = "PA", sheetPack = own[0], sheetAddresses = false), "the box's choice")
        assertEquals(StartChoice.One(own[0], JobKind.UPDATE, true),
            choice(SheetKind.UPDATE, own, phone(ohOn, paOn), selected = "PA", sheetPack = own[0]), "as the state has them")
        assertEquals(StartChoice.One(pa, JobKind.UPDATE, true), choice(SheetKind.UPDATE, listOf(pa), phone(paOn), selected = "PA"), "one state")
        val waits = listOf(pa, entry("us-oh", "OH", "Ohio", old, "P"))
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE, waits, phone(ohOn, paOn), selected = "PA", sheetPack = pa), "the offer became Waits")
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE, listOf(pa, oh), phone(ohOn, paOn), selected = "PA", sheetPack = pa), "only together")
    }

    @Test
    fun addingHouseNumbers() {
        val same = entry("us-pa", "PA", "Pennsylvania", old, "P")
        assertEquals(StartChoice.One(same, JobKind.ADD_OPTIONAL, true),
            choice(SheetKind.ADD_HOUSE_NUMBERS, listOf(same), phone(installed("us-pa", "PA", "Pennsylvania", addresses = false)), selected = "PA", sheetPack = same))
    }

    /** The engine call of each choice: start for one state, startAll for several, each with the one metered choice, made only when asked. */
    @Test
    fun theEngineCallOfEachChoice() {
        val calls = ArrayList<List<Any?>>()
        fun call(c: StartChoice, metered: Boolean, firstRun: Boolean = false): List<Any?>? {
            val made = startCall(c, metered, firstRun,
                start = { pack, kind, optional, m, f -> listOf("start", pack, kind, optional, m, f).also { calls += it } },
                startAll = { packs, m -> listOf("startAll", packs, m).also { calls += it } },
            ) ?: return null
            assertEquals(emptyList<List<Any?>>(), calls, "nothing is called before it is made")
            return made().also { calls.clear() }
        }
        val own = listOf(entry("us-pa", "PA", "Pennsylvania", build = "P"), entry("us-oh", "OH", "Ohio", build = "P"))
        assertEquals(listOf("start", own[0], JobKind.UPDATE, false, true, false),
            call(choice(SheetKind.UPDATE, own, phone(ohOn, paOn), selected = "PA", sheetPack = own[0], sheetAddresses = false), metered = true), "one state's update")
        assertEquals(listOf("start", oh, JobKind.INSTALL, true, false, true),
            call(choice(SheetKind.STATE, listOf(pa, oh), InstalledSet(scanned = true), selected = "OH", includeAddresses = true), metered = false, firstRun = true), "the first state")
        assertEquals(listOf("startAll", listOf(PackChoice(oh, JobKind.UPDATE, false), PackChoice(pa, JobKind.UPDATE, true)), true),
            call(choice(SheetKind.UPDATE_ALL, listOf(pa, oh, ny), phone(ohOn, paOn)), metered = true), "update all")
        assertEquals(listOf("startAll", listOf(PackChoice(oh, JobKind.INSTALL, true), PackChoice(pa, JobKind.UPDATE, true)), false),
            call(choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "OH", includeAddresses = true), metered = false), "a state added with updates")
        assertNull(call(StartChoice.None, metered = true))
    }

    @Test
    fun noEntryStartsNothing() {
        assertEquals(StartChoice.None, choice(SheetKind.STATE, listOf(pa, oh), phone(paOn)))
        assertEquals(StartChoice.None, choice(SheetKind.STATE, listOf(pa, oh), phone(paOn), selected = "NY"))
        assertEquals(StartChoice.None, choice(SheetKind.UPDATE, emptyList(), phone(paOn), selected = "PA"))
    }
}
