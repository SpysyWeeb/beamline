package io.github.spysyweeb.beamline.feature.states.model

import io.github.spysyweeb.beamline.api.data.InstallStep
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
import io.github.spysyweeb.beamline.download.DownloadJob
import io.github.spysyweeb.beamline.download.FailReason
import io.github.spysyweeb.beamline.download.JobKind
import io.github.spysyweeb.beamline.download.JobPack
import io.github.spysyweeb.beamline.download.JobPhase
import io.github.spysyweeb.beamline.download.JobProgress
import io.github.spysyweeb.beamline.download.NetworkState
import io.github.spysyweeb.beamline.download.PackChoice
import io.github.spysyweeb.beamline.download.PauseReason
import io.github.spysyweeb.beamline.download.RoadFile
import io.github.spysyweeb.beamline.download.TransferFile
import io.github.spysyweeb.beamline.download.WaitReason
import io.github.spysyweeb.beamline.download.spaceNeeded
import io.github.spysyweeb.beamline.feature.states.ScreenState
import io.github.spysyweeb.beamline.feature.states.StatesMode
import io.github.spysyweeb.beamline.feature.states.mapChipOf
import io.github.spysyweeb.beamline.feature.states.readyAfter
import io.github.spysyweeb.beamline.units.UnitFormatter
import io.github.spysyweeb.beamline.units.UnitRules
import io.github.spysyweeb.beamline.units.UnitSystem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneId

/**
 * The states on this phone updated together when the installer takes several states in one change, and
 * a state added with the updates it needs. The phone's routing set is of road build "P"; the newer packs
 * are of build "T" unless a case says otherwise.
 */
class UpdateAllTest {
    private val units = UnitFormatter(UnitRules.bundled(), UnitSystem.IMPERIAL)
    private val zone = ZoneId.of("America/New_York")
    private val now = 1_794_830_400_000L // Nov 16, 2026, 12:00 UTC
    private val hex = "a".repeat(64)
    private val old = 202611152241L
    private val new = 202612020300L
    private val margin = 200_000_000L

    private fun part(name: String, file: String, bytes: Long, transfer: Long, optional: Boolean = false, credit: String = "© OpenStreetMap contributors") =
        CatalogPart(name, file, optional, bytes, hex, TransferFile("../p/$file.gz", if (transfer == bytes) "identity" else "gzip", transfer, hex), credit)

    /** A state of Pennsylvania's size: 548 MB plus 31 MB of house numbers to download; [version] above [old] is of Dec 1, 2026. */
    private fun entry(id: String, state: String, name: String, version: Long = new, build: String? = "T", houseNumbers: Boolean = true) = CatalogPack(
        id, state, name, version, 3, if (version > old) "2026-12-01" else "2026-11-14", "© OpenStreetMap contributors", Bounds(-80.5, 39.7, -74.7, 42.5),
        TransferFile("../p/manifest.json", "identity", 2210, hex),
        listOfNotNull(
            part("addresses", "addresses.sqlite", 80_000_000, 31_000_000, optional = true, credit = "© OpenStreetMap contributors; U.S. Census Bureau TIGER/Line")
                .takeIf { houseNumbers },
            part("search", "search.sqlite", 154_705_920, 63_346_936),
            part("routing", "routing.tar", 634_429_440, 240_430_789),
            part("map", "map.pmtiles", 244_703_514, 244_703_514),
        ),
        graphBuild = build,
    )

    private fun pa(version: Long = new, build: String? = "T") = entry("us-pa", "PA", "Pennsylvania", version, build)
    private fun oh(version: Long = new, build: String? = "T") = entry("us-oh", "OH", "Ohio", version, build)
    private fun ny(version: Long = new, build: String? = "T") = entry("us-ny", "NY", "New York", version, build)
    private fun ct(version: Long = new, build: String? = "T") = entry("us-ct", "CT", "Connecticut", version, build)
    private fun de(version: Long = new, build: String? = "T") = entry("us-de", "DE", "Delaware", version, build)

    private val licence = CatalogLicence("ODbL-1.0", "Open Database License 1.0", "https://opendatacommons.org/licenses/odbl/1-0/",
        "Map data © OpenStreetMap contributors, available under the Open Database License.")

    private fun catalog(vararg packs: CatalogPack) =
        CatalogState.Ready(CatalogView(Catalog(1, "2026-12-02T03:00:00Z", licence, packs.toList(), emptyList()), now, fromCache = false))

    private fun installed(id: String, state: String, name: String, addresses: Boolean = true) = PackInfo(
        id, name, state, "2026-11-14", Bounds(-80.5, 39.7, -74.7, 42.5), "© OpenStreetMap contributors", "/p/$id", "/p/$id/map.pmtiles",
        0, 14, "/p/$id/search.sqlite", if (addresses) "/p/$id/addresses.sqlite" else null, !addresses, null, null, true, true, 1_113_841_084, old,
    )

    private val paOn = installed("us-pa", "PA", "Pennsylvania")
    /** Ohio without house numbers: it keeps them off in an update of all. */
    private val ohOn = installed("us-oh", "OH", "Ohio", addresses = false)
    private val nyOn = installed("us-ny", "NY", "New York")
    private val ctOn = installed("us-ct", "CT", "Connecticut")
    private val deOn = installed("us-de", "DE", "Delaware")

    private fun phone(vararg packs: PackInfo, build: String = "P") =
        InstalledSet(scanned = true, packs = packs.toList(), routing = RoutingSet("/r/valhalla.json", build, "3.5.1", packs.map { it.state }, emptySet()))

    /** The road file of [phone]: every state's road part is as large as in [entry]. */
    private fun roads(phone: InstalledSet) = RoadFile(634_429_440L * phone.packs.size, phone.packs.associate { it.state to 634_429_440L })

    private val names = mapOf("PA" to "Pennsylvania", "OH" to "Ohio", "NY" to "New York", "CT" to "Connecticut", "DE" to "Delaware")
    private val wifi = NetworkState(connected = true, unmetered = true)

    private fun input(
        catalog: CatalogState,
        installed: InstalledSet,
        job: DownloadJob? = null,
        mode: StatesMode = StatesMode.MANAGE,
        together: Boolean = true,
        network: NetworkState = wifi,
        free: Long = 24_000_000_000,
        selected: String? = null,
        sheet: Boolean = false,
        kind: SheetKind = SheetKind.STATE,
        sheetPack: CatalogPack? = null,
        query: String = "",
        dialog: Dialog? = null,
        readyPackId: String? = null,
        readyNames: List<String> = emptyList(),
    ) = StatesInput(
        mode = mode, names = names, catalog = catalog, installed = installed, job = job, network = network, units = units, nowMs = now, zone = zone,
        freeBytes = free, moves = true, roads = roads(installed), marginBytes = margin, selected = selected, sheetPack = sheetPack, sheetKind = kind,
        sheetOpen = sheet, query = query, dialog = dialog, readyPackId = readyPackId, changesOptionalParts = true, together = together, readyNames = readyNames,
    )

    private fun present(i: StatesInput) = StatesPresenter.present(i)

    private val ohUp = JobPack("us-oh", "Ohio", "OH", JobKind.UPDATE)
    private val paUp = JobPack("us-pa", "Pennsylvania", "PA", JobKind.UPDATE)
    private val ohAdd = JobPack("us-oh", "Ohio", "OH", JobKind.INSTALL)

    /** A job of [members] (one member: a job of one state, as the engine records it), 238 MB of 1.1 GB done. */
    private fun job(
        phase: JobPhase, vararg members: JobPack, wait: WaitReason? = null, pause: PauseReason? = null, fail: FailReason? = null,
        waitsFor: List<String> = emptyList(), speed: Long? = null, detail: String? = null,
    ): DownloadJob {
        val first = members.first()
        return DownloadJob(
            first.packId, new, first.name, first.state, "2026-12-01", first.kind, true, false, false, phase,
            JobProgress(238_000_000, 1_127_966_898, null, speed), wait, null, pause, fail, detail, 4_885_399_928, 2_100_000_000,
            if (phase == JobPhase.INSTALLING) InstallStep.CHECKING else null, 0, 0,
            packs = if (members.size > 1) members.toList() else emptyList(), waitsFor = waitsFor,
        )
    }

    private fun labels(actions: List<Action>) = actions.map { it.label }

    // ---------------------------------------------------------------- one state

    /** A phone with one state sees what it saw before, whether or not the installer takes several states at once. */
    @Test
    fun oneStateWithAnUpdateLooksAsBefore() {
        for (list in listOf(catalog(pa(), oh(version = old, build = "P")), catalog(pa(build = null)), catalog(pa(build = "P")))) {
            val phone = phone(paOn)
            fun both(make: (Boolean) -> StatesInput) = assertEquals(present(make(false)), present(make(true)))
            both { input(list, phone, together = it) }
            both { input(list, phone, together = it, mode = StatesMode.FIRST_RUN) }
            both { input(list, phone, together = it, selected = "PA", sheet = true) }
            both { input(list, phone, together = it, selected = "PA", sheet = true, kind = SheetKind.UPDATE) }
            both { input(list, phone, together = it, selected = "PA", sheet = true, kind = SheetKind.ADD_HOUSE_NUMBERS) }
            both { input(list, phone, together = it, job = job(JobPhase.DOWNLOADING, paUp, speed = 1_900_000)) }
            both { input(list, phone, together = it, job = job(JobPhase.PAUSED, paUp, pause = PauseReason.USER), dialog = Dialog.CancelJob) }
            both { input(list, phone, together = it, readyPackId = "us-pa") }
            assertEquals(StatesPresenter.updates(list, phone, emptyMap()), StatesPresenter.updates(list, phone, emptyMap(), together = true))
            val ui = present(input(list, phone))
            assertNull(ui.updateAll)
            assertEquals("Update available · data from Dec 1, 2026 · 579 MB download", ui.onPhone.single().line)
            assertEquals(Action("Update", StatesEvent.Update("us-pa")), ui.onPhone.single().actions.first())
            assertEquals("Pennsylvania: new map data", StatesPresenter.updateChip(StatesPresenter.updates(list, phone, emptyMap(), together = true))!!.first)
        }
    }

    // ---------------------------------------------------------------- the card and the sheet of all

    @Test
    fun twoStatesWithUpdatesGetTheCard() {
        val list = catalog(oh(), pa(), ny(build = "P", version = old))
        val phone = phone(ohOn, paOn)
        val ui = present(input(list, phone))
        assertEquals(BannerUi("New map data for 2 states · 1.1 GB download", action = Action("Update all", StatesEvent.UpdateAll)), ui.updateAll)
        val keys = listEntries(ui, withMap = true).map { it.key }
        val title = keys.indexOf("title-On this phone")
        assertEquals(listOf("title-On this phone", "update-all", "row-on-phone-OH", "row-on-phone-PA"), keys.subList(title, title + 4))
        assertEquals(listOf("Update available · data from Dec 1, 2026 · 548 MB download", "Update available · data from Dec 1, 2026 · 579 MB download"), ui.onPhone.map { it.line })
        assertTrue(ui.onPhone.all { r -> r.actions.any { it.label == "Update" } })
        assertEquals(StateStatus.UPDATE_AVAILABLE, ui.mapStatus["OH"])
        assertEquals(StateStatus.UPDATE_AVAILABLE, ui.mapStatus["PA"])
        assertEquals(" ↻", StatesPresenter.mapMark(ui.mapStatus["OH"]))
        val updates = StatesPresenter.updates(list, phone, emptyMap(), together = true)
        assertEquals(listOf("us-oh", "us-pa"), updates.map { it.first.packId }.sorted())
        assertEquals("New map data for 2 states", StatesPresenter.updateChip(updates)!!.first)
        assertEquals(1, StatesPresenter.updates(list, phone, mapOf("us-oh" to new), together = true).size, "Ohio's update was seen")
    }

    @Test
    fun theSheetOfAllOnEveryConnection() {
        val list = catalog(oh(), pa(), ny(build = "P", version = old))
        val phone = phone(ohOn, paOn)
        fun sheet(network: NetworkState = wifi, free: Long = 24_000_000_000, selected: String? = null) =
            present(input(list, phone, network = network, free = free, selected = selected, sheet = true, kind = SheetKind.UPDATE_ALL)).sheet!!
        val need = spaceNeeded(listOf(PackChoice(oh(), JobKind.UPDATE, false), PackChoice(pa(), JobKind.UPDATE, true)), true, roads(phone), 0, margin)
        assertEquals(3_620_735_352, need)
        val s = sheet()
        assertEquals("", s.code)
        assertEquals("Update Ohio and Pennsylvania", s.title)
        assertEquals(
            listOf(
                "The states on this phone are updated together.",
                "Ohio · data from Dec 1, 2026 · 548 MB",
                "Pennsylvania · data from Dec 1, 2026 · 579 MB",
                "Download: 1.1 GB",
                "Your states keep working until the update is installed.",
            ),
            s.lines,
        )
        assertNull(s.houseNumbers, "each state keeps house numbers as it has them")
        assertEquals("Needs about 3.6 GB free. Free now: 24 GB.", s.spaceLine)
        assertEquals(Texts.spaceForAll(need, 24_000_000_000), s.spaceLine)
        assertNull(s.connectionLine)
        assertEquals(Action("Update all", StatesEvent.Download(false)), s.primary)
        assertEquals(Action("Not now", StatesEvent.CloseSheet), s.secondary)
        assertEquals(licence.notice, s.creditLine)
        assertEquals("Downloading tells the download server your IP address and which states you chose. Nothing else is sent.", s.privacyLine)
        assertTrue(s.actions.isEmpty())
        // a selection left from before does not change it
        assertEquals(s, sheet(selected = "NY"))

        val mobile = sheet(network = NetworkState(connected = true, unmetered = false))
        assertEquals("You're on mobile data. This download uses 1.1 GB of your data plan.", mobile.connectionLine)
        assertEquals(Action("Download on Wi-Fi only", StatesEvent.Download(false)), mobile.primary)
        assertEquals(Action("Use mobile data", StatesEvent.Download(true)), mobile.secondary)

        val offline = sheet(network = NetworkState(connected = false, unmetered = false))
        assertEquals("You're offline. The download starts when you're connected.", offline.connectionLine)
        assertEquals(Action("Download when online", StatesEvent.Download(false)), offline.primary)
        assertEquals(Action("Not now", StatesEvent.CloseSheet), offline.secondary)

        val short = sheet(free = 2_100_000_000)
        assertEquals("Needs about 3.6 GB free. This phone has 2.1 GB free.", short.spaceLine)
        assertNull(short.connectionLine)
        assertEquals(Action("Free up space", StatesEvent.FreeUpSpace(need)), short.primary)
        assertEquals(Action("Cancel", StatesEvent.CloseSheet), short.secondary)
        // just short: both sizes would read 3.6 GB
        assertEquals("Needs about 3.6 GB free. This phone is 2.0 MB short.", sheet(free = need - 2_000_000).spaceLine)
    }

    /**
     * The offer went away while the sheet was open: under the sheet's own title, the one line and Close; the same for
     * a state's Update sheet that can no longer go alone.
     */
    @Test
    fun aSheetWhoseOfferWentAway() {
        val gone = SheetUi("", "Update all", listOf("The list of states changed. Check the list again."), secondary = Action("Close", StatesEvent.CloseSheet))
        val phone = phone(ohOn, paOn)
        val waits = catalog(oh(version = old, build = "P"), pa())
        val nothing = catalog(oh(version = old, build = "P"), pa(version = old, build = "P"))
        for (list in listOf(waits, nothing)) {
            assertEquals(gone, present(input(list, phone, sheet = true, kind = SheetKind.UPDATE_ALL)).sheet, "$list")
        }
        assertEquals(gone, present(input(catalog(oh(), pa()), phone, together = false, sheet = true, kind = SheetKind.UPDATE_ALL)).sheet, "each alone")

        val paGone = gone.copy(code = "PA", title = "Update Pennsylvania")
        // the state's own Update sheet: the offer became Waits, or all must now go together
        assertEquals(paGone, present(input(waits, phone, selected = "PA", sheet = true, kind = SheetKind.UPDATE)).sheet)
        assertEquals(paGone, present(input(catalog(oh(), pa()), phone, selected = "PA", sheet = true, kind = SheetKind.UPDATE)).sheet)
        // still on the phone's build: the state can go alone, as today
        val alone = present(input(catalog(oh(build = "P"), pa(build = "P")), phone, selected = "PA", sheet = true, kind = SheetKind.UPDATE)).sheet!!
        assertEquals("Update Pennsylvania", alone.title)
        assertEquals(Action("Update", StatesEvent.Download(false)), alone.primary)
    }

    // ---------------------------------------------------------------- a row's Update, a state kept back

    @Test
    fun whatARowsUpdateOpens() {
        val phone = phone(ohOn, paOn)
        // (a) another build, or no build named: only together
        for (list in listOf(catalog(oh(), pa()), catalog(oh(build = null), pa(build = null)))) {
            val ui = present(input(list, phone))
            assertEquals(listOf(StatesEvent.UpdateAll, StatesEvent.UpdateAll), ui.onPhone.map { r -> r.actions.first { it.label == "Update" }.event }, "$list")
            assertEquals("Update all", ui.updateAll!!.action!!.label)
        }
        // (b) the phone's own build: each alone as today, and the card for all at once
        val own = present(input(catalog(oh(build = "P"), pa(build = "P")), phone))
        assertEquals(listOf(StatesEvent.Update("us-oh"), StatesEvent.Update("us-pa")), own.onPhone.map { r -> r.actions.first { it.label == "Update" }.event })
        assertEquals("New map data for 2 states · 1.1 GB download", own.updateAll!!.text)
        val sheet = present(input(catalog(oh(build = "P"), pa(build = "P")), phone, selected = "PA", sheet = true, kind = SheetKind.UPDATE)).sheet!!
        assertEquals("Update Pennsylvania", sheet.title)
        assertEquals("House numbers", sheet.houseNumbers!!.label)
        // one newer state, of the phone's build
        val one = present(input(catalog(oh(version = old, build = "P"), pa(build = "P")), phone))
        assertNull(one.updateAll)
        assertEquals(listOf(StatesEvent.Update("us-pa")), one.onPhone.flatMap { r -> r.actions.filter { it.label == "Update" }.map { it.event } })
        assertEquals(StateStatus.INSTALLED, one.mapStatus["OH"])
        assertEquals(StateStatus.UPDATE_AVAILABLE, one.mapStatus["PA"])
    }

    @Test
    fun aStateKeptBackHoldsTheUpdate() {
        val paNoNumbers = installed("us-pa", "PA", "Pennsylvania", addresses = false)
        val phone = phone(ohOn, paNoNumbers)
        val list = catalog(oh(version = old, build = "P"), pa())
        val ui = present(input(list, phone))
        assertEquals(
            BannerUi("The update is waiting for Ohio.", detail = "States on this phone are updated together, and new map data for Ohio isn't out yet."),
            ui.updateAll,
        )
        assertTrue(ui.onPhone.none { r -> r.actions.any { it.label == "Update" } })
        assertEquals(listOf("Data from Nov 14, 2026 · 1.1 GB", "Data from Nov 14, 2026 · 1.1 GB"), ui.onPhone.map { it.line })
        assertEquals(listOf(StateStatus.INSTALLED, StateStatus.INSTALLED), ui.onPhone.map { it.status })
        assertEquals(StateStatus.INSTALLED, ui.mapStatus["PA"])
        assertEquals(" ✓", StatesPresenter.mapMark(ui.mapStatus["PA"]))
        assertTrue(StatesPresenter.updates(list, phone, emptyMap(), together = true).isEmpty())
        assertNull(StatesPresenter.updateChip(StatesPresenter.updates(list, phone, emptyMap(), together = true)))
        val pa = ui.onPhone.single { it.code == "PA" }
        assertFalse(pa.note.orEmpty().contains("To add house numbers"), "no offer to remove the state: ${pa.note}")
        val sheet = present(input(list, phone, selected = "PA", sheet = true)).sheet!!
        assertEquals(listOf("On this phone · data from Nov 14, 2026 · 1.1 GB", "Built Nov 15, 2026", "The update is waiting for Ohio."), sheet.lines)
        // several: every name, sorted
        val three = present(input(catalog(oh(version = old, build = "P"), pa(), ny(version = old, build = "P")), phone(ohOn, paOn, nyOn))).updateAll!!
        assertEquals("The update is waiting for New York and Ohio.", three.text)
        assertEquals("States on this phone are updated together, and new map data for New York and Ohio isn't out yet.", three.detail)
        assertNull(three.action)
    }

    /** However many states the update waits for, each is named, never "4 states": the card, the job's card, its notification and chip. */
    @Test
    fun theWaitingSentencesNameEveryState() {
        val waiting = "Connecticut, Delaware, New York and Ohio"
        val list = catalog(ct(version = old, build = "P"), de(version = old, build = "P"), ny(version = old, build = "P"), oh(version = old, build = "P"), pa())
        val phone = phone(ctOn, deOn, nyOn, ohOn, paOn)
        assertEquals(
            BannerUi("The update is waiting for $waiting.", detail = "States on this phone are updated together, and new map data for $waiting isn't out yet."),
            present(input(list, phone)).updateAll,
        )
        assertEquals(listOf("On this phone · data from Nov 14, 2026 · 1.1 GB", "Built Nov 15, 2026", "The update is waiting for $waiting."),
            present(input(list, phone, selected = "PA", sheet = true)).sheet!!.lines)
        val j = job(JobPhase.FAILED, paUp, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("Connecticut", "Delaware", "New York", "Ohio"))
        val card = StatesPresenter.jobUi(j, input(list, phone))
        assertEquals("The update is waiting for $waiting" to "States on this phone are updated together, and new map data for $waiting isn't out yet.", card.title to card.line)
        assertEquals("The update is waiting for $waiting", StatesPresenter.notification(j).title)
        assertEquals("The update is waiting for $waiting", StatesPresenter.chip(j, phone)!!.first)
    }

    @Test
    fun threeAndFourStates() {
        val three = present(input(catalog(oh(), pa(), ny()), phone(ohOn, paOn, nyOn), sheet = true, kind = SheetKind.UPDATE_ALL))
        assertEquals("New map data for 3 states · 1.7 GB download", three.updateAll!!.text)
        val sheet = three.sheet!!
        assertEquals("Update New York, Ohio and Pennsylvania", sheet.title)
        assertEquals(listOf("New York · data from Dec 1, 2026 · 579 MB", "Ohio · data from Dec 1, 2026 · 548 MB", "Pennsylvania · data from Dec 1, 2026 · 579 MB"),
            sheet.lines.subList(1, 4))

        val four = input(catalog(ct(), oh(), pa(), ny()), phone(ctOn, ohOn, paOn, nyOn), sheet = true, kind = SheetKind.UPDATE_ALL)
        assertEquals("Update 4 states", present(four).sheet!!.title)
        assertEquals("New map data for 4 states · 2.3 GB download", present(four).updateAll!!.text)
        val all = job(JobPhase.DOWNLOADING, JobPack("us-ct", "Connecticut", "CT", JobKind.UPDATE), JobPack("us-ny", "New York", "NY", JobKind.UPDATE), ohUp, paUp)
        assertEquals("Downloading 4 states", StatesPresenter.jobUi(all, four).title)
        assertEquals("Downloading 4 states · 21 %", StatesPresenter.chip(all, four.installed)!!.first)
        assertEquals("Downloading 4 states", StatesPresenter.notification(all).title)

        // two of three newer, on the phone's build
        val two = present(input(catalog(oh(build = "P"), pa(build = "P"), ny(version = old, build = "P")), phone(ohOn, paOn, nyOn), sheet = true, kind = SheetKind.UPDATE_ALL))
        assertEquals("New map data for 2 states · 1.1 GB download", two.updateAll!!.text)
        assertEquals("Update Ohio and Pennsylvania", two.sheet!!.title)
        assertEquals(StateStatus.INSTALLED, two.mapStatus["NY"])
    }

    // ---------------------------------------------------------------- adding a state

    private fun todaysSheet(list: CatalogState, phone: InstalledSet) =
        present(input(list, phone, together = false, selected = "OH", sheet = true)).sheet

    @Test
    fun addingAStateWithTheUpdatesItNeeds() {
        val list = catalog(oh(), pa(), ny(version = old, build = "P"))
        val phone = phone(paOn)
        val s = present(input(list, phone, selected = "OH", sheet = true)).sheet!!
        assertEquals("OH", s.code)
        assertEquals("Add Ohio and update Pennsylvania", s.title)
        assertEquals(
            listOf(
                "Maps, directions and search for Ohio, from OpenStreetMap data of Dec 1, 2026.",
                "Pennsylvania on this phone has older road data, so it is updated in the same step.",
                "Download: 1.2 GB",
                "Your Pennsylvania keeps working until the update is installed.",
            ),
            s.lines,
        )
        val need = spaceNeeded(listOf(PackChoice(oh(), JobKind.INSTALL, true), PackChoice(pa(), JobKind.UPDATE, true)), true, roads(phone), 0, margin)
        assertEquals("Needs about ${Texts.space(need)} free. Free now: 24 GB.", s.spaceLine)
        assertEquals("Needs about 3.7 GB free. Free now: 24 GB.", s.spaceLine)
        assertEquals(HouseNumbersUi(true, "House numbers for Ohio", "Find addresses like \"4319 Peach St\". Adds 31 MB.", "Sources: © OpenStreetMap contributors; U.S. Census Bureau TIGER/Line"), s.houseNumbers)
        assertNull(s.connectionLine)
        assertEquals(Action("Download", StatesEvent.Download(false)), s.primary)
        assertEquals(Action("Cancel", StatesEvent.CloseSheet), s.secondary)
        assertEquals(licence.notice, s.creditLine)
        assertEquals(Texts.PRIVACY_ALL, s.privacyLine)
        val mobile = present(input(list, phone, selected = "OH", sheet = true, network = NetworkState(connected = true, unmetered = false))).sheet!!
        assertEquals("You're on mobile data. This download uses 1.2 GB of your data plan.", mobile.connectionLine)

        // two states on the phone
        val two = present(input(catalog(oh(), pa(), ny()), phone(paOn, nyOn), selected = "OH", sheet = true)).sheet!!
        assertEquals("Add Ohio and update New York and Pennsylvania", two.title)
        assertEquals("New York and Pennsylvania on this phone have older road data, so they are updated in the same step.", two.lines[1])
        assertEquals("Your states keep working until the update is installed.", two.lines[3])
        assertEquals("The 4 states on this phone have older road data, so they are updated in the same step.",
            Texts.olderRoadData(listOf("Connecticut", "New York", "Ohio", "Pennsylvania")))
    }

    @Test
    fun addingAStateWithUpdatesOfflineShortOfSpaceAndWithoutHouseNumbers() {
        val list = catalog(oh(), pa())
        val phone = phone(paOn)
        val offline = present(input(list, phone, selected = "OH", sheet = true, network = NetworkState(connected = false, unmetered = false))).sheet!!
        assertEquals("You're offline. The download starts when you're connected.", offline.connectionLine)
        assertEquals(Action("Download when online", StatesEvent.Download(false)), offline.primary)
        assertEquals(Action("Cancel", StatesEvent.CloseSheet), offline.secondary)

        val need = spaceNeeded(listOf(PackChoice(oh(), JobKind.INSTALL, true), PackChoice(pa(), JobKind.UPDATE, true)), true, roads(phone), 0, margin)
        val short = present(input(list, phone, selected = "OH", sheet = true, free = 2_100_000_000)).sheet!!
        assertEquals("Needs about 3.7 GB free. This phone has 2.1 GB free.", short.spaceLine)
        assertEquals("Needs about 3.7 GB free. This phone is 2.0 MB short.",
            present(input(list, phone, selected = "OH", sheet = true, free = need - 2_000_000)).sheet!!.spaceLine, "both sizes would read 3.7 GB")
        assertNull(short.connectionLine)
        assertEquals(Action("Free up space", StatesEvent.FreeUpSpace(need)), short.primary)
        assertEquals(Action("Cancel", StatesEvent.CloseSheet), short.secondary)

        // a new state whose pack has no house-number part: no box, as on today's sheet of such a state
        val bare = entry("us-oh", "OH", "Ohio", houseNumbers = false)
        val s = present(input(catalog(bare, pa()), phone, selected = "OH", sheet = true)).sheet!!
        assertEquals("Add Ohio and update Pennsylvania", s.title)
        assertEquals("Pennsylvania on this phone has older road data, so it is updated in the same step.", s.lines[1])
        assertNull(s.houseNumbers)
        assertEquals(Action("Download", StatesEvent.Download(false)), s.primary)
    }

    @Test
    fun aStateThatCantBeAddedThisWeek() {
        val cantAddSheet = SheetUi("OH", "Ohio", listOf("Ohio can't be added this week.",
            "Its road data is a different version from the one on this phone, and the two can't be mixed. Check the list again in a few days."),
            secondary = Action("Close", StatesEvent.CloseSheet))
        // Pennsylvania has nothing newer of Ohio's build (Ohio is behind, or Pennsylvania is kept back)
        val behind = catalog(oh(), pa(version = old, build = "P"))
        assertEquals(cantAddSheet, present(input(behind, phone(paOn), selected = "OH", sheet = true)).sheet)
        // one state on the phone has a newer pack of another build, or of none named
        for (nyEntry in listOf(ny(build = "Q"), ny(build = null))) {
            assertEquals(cantAddSheet, present(input(catalog(oh(), pa(), nyEntry), phone(paOn, nyOn), selected = "OH", sheet = true)).sheet, "$nyEntry")
        }
        // the row stays under Available with its size line
        val ui = present(input(behind, phone(paOn)))
        val row = ui.available.single { it.code == "OH" }
        assertEquals("579 MB download · data from Dec 1, 2026", row.line)
        assertEquals(StateStatus.AVAILABLE, row.status)
        // an add-with-updates sheet drawn again as this one when the list changes under it
        val opened = input(catalog(oh(), pa()), phone(paOn), selected = "OH", sheet = true, sheetPack = oh())
        assertEquals("Add Ohio and update Pennsylvania", present(opened).sheet!!.title)
        assertEquals(cantAddSheet, present(opened.copy(catalog = behind)).sheet)
    }

    @Test
    fun addingAStateAloneIsTodaysSheet() {
        // the phone's build, a list without the build, the first state, and an installer that takes one folder at a time
        val cases = listOf(
            catalog(oh(build = "P"), pa()) to phone(paOn),
            catalog(oh(build = null), pa()) to phone(paOn),
            catalog(oh(), pa()) to InstalledSet(scanned = true),
        )
        for ((list, phone) in cases) {
            val s = present(input(list, phone, selected = "OH", sheet = true)).sheet!!
            assertEquals(todaysSheet(list, phone), s, "$list")
            assertEquals("Ohio", s.title)
            assertEquals("House numbers", s.houseNumbers!!.label)
            assertEquals(Texts.PRIVACY, s.privacyLine)
        }
        val alone = catalog(oh(), pa())
        assertEquals("Ohio", present(input(alone, phone(paOn), together = false, selected = "OH", sheet = true)).sheet!!.title)
    }

    // ---------------------------------------------------------------- a job of several states

    @Test
    fun aJobOfTwoWhileItDownloads() {
        val list = catalog(oh(build = "P"), pa(build = "P"), ny(version = old, build = "P"))
        val nyNoNumbers = installed("us-ny", "NY", "New York", addresses = false)
        val phone = phone(ohOn, paOn, nyNoNumbers)
        val j = job(JobPhase.DOWNLOADING, ohUp, paUp, speed = 3_700_000)
        val i = input(list, phone, job = j)
        val ui = present(i)
        val card = ui.job!!
        assertEquals("Downloading Ohio and Pennsylvania", card.title)
        assertEquals("238 MB of 1.1 GB · about 4 min left", card.line)
        assertEquals("You can leave Beamline or lock your phone. The download keeps going.", card.hint)
        assertEquals(listOf("Pause", "Cancel"), labels(card.actions))
        assertTrue(card.bar)
        for (code in listOf("OH", "PA")) {
            val row = ui.onPhone.single { it.code == code }
            assertEquals("Downloading · 21 %", row.line, code)
            assertEquals(StateStatus.IN_PROGRESS, row.status, code)
            assertEquals(StateStatus.IN_PROGRESS, ui.mapStatus[code], code)
            assertEquals(" ↓", StatesPresenter.mapMark(ui.mapStatus[code]), code)
            assertFalse(row.note.orEmpty().contains("One download at a time"), "$code: ${row.note}")
            assertFalse(row.actions.single { it.label == "Remove" }.enabled, code)
        }
        assertEquals("Ohio is being updated. Cancel the update to remove it.", ui.onPhone.single { it.code == "OH" }.note)
        assertEquals("Pennsylvania is being updated. Cancel the update to remove it.", ui.onPhone.single { it.code == "PA" }.note)
        // a state outside the job: its greyed action says why
        val other = ui.onPhone.single { it.code == "NY" }
        assertEquals("One download at a time. Ohio and Pennsylvania are downloading.", other.note)
        assertFalse(other.houseNumbersAction!!.enabled)
        assertTrue(other.actions.single { it.label == "Remove" }.enabled)
        assertNull(ui.updateAll, "no card while a job is unfinished")
        assertEquals("Downloading Ohio and Pennsylvania · 21 %", StatesPresenter.chip(j, phone)!!.first)
        val n = StatesPresenter.notification(j)
        assertEquals("Downloading Ohio and Pennsylvania" to "238 MB of 1.1 GB", n.title to n.text)

        // paused: Remove says so on every member
        val paused = present(i.copy(job = job(JobPhase.PAUSED, ohUp, paUp, pause = PauseReason.USER)))
        assertEquals("The update of Ohio is paused. Cancel the update to remove it.", paused.onPhone.single { it.code == "OH" }.note)
        assertEquals("The update of Pennsylvania is paused. Cancel the update to remove it.", paused.onPhone.single { it.code == "PA" }.note)
        assertEquals(listOf("Paused · 21 %", "Paused · 21 %"), paused.onPhone.filter { it.code != "NY" }.map { it.line })

        // the sheet of a state not on the phone, and the file sheet
        val nyAdd = catalog(oh(build = "P"), pa(build = "P"), ny(build = "P"))
        val sheet = present(input(nyAdd, phone(ohOn, paOn), job = j, selected = "NY", sheet = true)).sheet!!
        assertEquals("One download at a time. Ohio and Pennsylvania are downloading.", sheet.connectionLine)
        assertFalse(sheet.primary!!.enabled)
        val file = FileChoice("us-ny.tar", "New York", "2026-11-14", 1_900_000_000, 80_000_000, emptyList(), "us-ny")
        assertEquals("One download at a time. Ohio and Pennsylvania are downloading.", present(i.copy(file = file)).fileSheet!!.connectionLine)
    }

    /** A state outside a running job: its greyed Update, and the greyed Update all of the sheet of all, say why. */
    @Test
    fun whatIsGreyedBesideAJobOfTwo() {
        val j = job(JobPhase.DOWNLOADING, ohUp, paUp)
        val why = "One download at a time. Ohio and Pennsylvania are downloading."
        val phone = phone(ohOn, paOn, nyOn)
        // New York's update of the phone's build, which can go alone
        val alone = present(input(catalog(oh(build = "P"), pa(build = "P"), ny(build = "P")), phone, job = j)).onPhone.single { it.code == "NY" }
        assertEquals(Action("Update", StatesEvent.Update("us-ny"), enabled = false), alone.actions.first())
        assertEquals(why, alone.note)
        // only together: the row's Update opens the sheet of all, greyed too
        val together = catalog(oh(), pa(), ny())
        val ny = present(input(together, phone, job = j)).onPhone.single { it.code == "NY" }
        assertEquals(Action("Update", StatesEvent.UpdateAll, enabled = false), ny.actions.first())
        assertEquals(why, ny.note)
        val sheet = present(input(together, phone, job = j, sheet = true, kind = SheetKind.UPDATE_ALL)).sheet!!
        assertEquals(Action("Update all", StatesEvent.Download(false), enabled = false), sheet.primary)
        assertEquals(why, sheet.connectionLine)
        assertEquals(Action("Not now", StatesEvent.CloseSheet), sheet.secondary)
    }

    @Test
    fun aJobOfTwoInEveryPhase() {
        val list = catalog(oh(), pa())
        val phone = phone(ohOn, paOn)
        val i = input(list, phone)
        fun card(j: DownloadJob) = StatesPresenter.jobUi(j, i).let { Triple(it.title, it.line, labels(it.actions)) }
        fun two(phase: JobPhase, wait: WaitReason? = null, pause: PauseReason? = null, fail: FailReason? = null, detail: String? = null) =
            job(phase, ohUp, paUp, wait = wait, pause = pause, fail = fail, detail = detail)

        assertEquals(Triple("Downloading Ohio and Pennsylvania", "Getting ready…", listOf("Pause", "Cancel")), card(two(JobPhase.CHECKING)))
        assertEquals("Downloading Ohio and Pennsylvania", StatesPresenter.notification(two(JobPhase.CHECKING)).title)
        assertEquals("Downloading Ohio and Pennsylvania", card(two(JobPhase.UNPACKING)).first)
        for (phase in listOf(JobPhase.INSTALLING, JobPhase.READY)) {
            assertEquals("Installing Ohio and Pennsylvania", card(two(phase)).first)
            assertEquals("Installing Ohio and Pennsylvania…", StatesPresenter.chip(two(phase), phone)!!.first)
            assertEquals("Installing Ohio and Pennsylvania", StatesPresenter.notification(two(phase)).title)
            assertEquals(listOf("Installing…", "Installing…"), present(i.copy(job = two(phase))).onPhone.map { it.line })
        }
        // Wi-Fi lost
        assertEquals(Triple("Waiting for Wi-Fi", "238 MB of 1.1 GB. The download goes on when you're on Wi-Fi.", listOf("Use mobile data", "Cancel")),
            card(two(JobPhase.WAITING, wait = WaitReason.NOT_UNMETERED)))
        assertEquals("Waiting for Wi-Fi · Ohio and Pennsylvania", StatesPresenter.chip(two(JobPhase.WAITING, wait = WaitReason.NOT_UNMETERED), phone)!!.first)
        assertEquals("Waiting for Wi-Fi · 21 %", present(i.copy(job = two(JobPhase.WAITING, wait = WaitReason.NOT_UNMETERED))).onPhone.first().line)
        // a trip, or another install
        val trip = two(JobPhase.WAITING, wait = WaitReason.TRIP_IN_PROGRESS)
        assertEquals(Triple("Ohio and Pennsylvania are downloaded", "They will be installed when your trip ends.", listOf("Cancel")), card(trip))
        assertEquals("Ohio and Pennsylvania are downloaded" to "They will be installed when your trip ends.", StatesPresenter.notification(trip).let { it.title to it.text })
        assertEquals("Installing Ohio and Pennsylvania…", StatesPresenter.chip(trip, phone)!!.first)
        val busy = two(JobPhase.WAITING, wait = WaitReason.INSTALLER_BUSY)
        assertEquals(Triple("Ohio and Pennsylvania are downloaded", "They will be installed when the other install has finished.", listOf("Cancel")), card(busy))
        assertEquals("Ohio and Pennsylvania are downloaded" to "They will be installed when the other install has finished.", StatesPresenter.notification(busy).let { it.title to it.text })
        for (w in listOf(WaitReason.NO_NETWORK, WaitReason.RETRYING)) assertEquals(card(job(JobPhase.WAITING, paUp, wait = w)).first, card(two(JobPhase.WAITING, wait = w)).first, "$w")
        // pauses
        assertEquals(Triple("Download paused", "238 MB of 1.1 GB. Your progress is kept.", listOf("Continue", "Cancel")), card(two(JobPhase.PAUSED, pause = PauseReason.USER)))
        assertEquals("Download paused · Ohio and Pennsylvania", StatesPresenter.chip(two(JobPhase.PAUSED, pause = PauseReason.USER), phone)!!.first)
        assertEquals(Triple("Not enough space", "Ohio and Pennsylvania need 4.9 GB free. This phone has 2.1 GB free.", listOf("Free up space", "Continue", "Cancel")),
            card(two(JobPhase.PAUSED, pause = PauseReason.NO_SPACE)))
        assertEquals(Triple("Download paused", "Beamline closed twice while working on Ohio and Pennsylvania.", listOf("Continue", "Cancel")),
            card(two(JobPhase.PAUSED, pause = PauseReason.KEEPS_STOPPING)))
        assertEquals("Part of Ohio and Pennsylvania arrived damaged twice. The parts that arrived whole are kept. Try again later.",
            card(two(JobPhase.PAUSED, pause = PauseReason.DAMAGED)).second)
        assertEquals("Continuing the download…", card(two(JobPhase.PAUSED, pause = PauseReason.APP_ENDED)).second)
        // refused, the list and the server disagree, a file gone from the server
        assertEquals(Triple("Ohio and Pennsylvania can't be installed", "Nothing was changed on this phone.", listOf("Details", "OK")),
            card(two(JobPhase.FAILED, fail = FailReason.REJECTED, detail = "manifest.json: bounds are not valid")))
        assertEquals("Ohio and Pennsylvania can't be installed", StatesPresenter.notification(two(JobPhase.FAILED, fail = FailReason.REJECTED)).title)
        assertEquals(Triple("Download failed", "The list of states and the download server disagree about Ohio and Pennsylvania. Check the list again later.", listOf("Check again", "OK")),
            card(two(JobPhase.FAILED, fail = FailReason.LIST_MISMATCH)))
        assertEquals(Triple("Download failed", "The list of states changed. Check the list again.", listOf("Check again", "OK")),
            card(two(JobPhase.FAILED, fail = FailReason.NO_LONGER_OFFERED)))
        assertEquals("Download failed", StatesPresenter.notification(two(JobPhase.FAILED, fail = FailReason.NO_LONGER_OFFERED)).title)
        for (f in listOf(FailReason.REJECTED, FailReason.LIST_MISMATCH, FailReason.NO_LONGER_OFFERED, FailReason.NEEDS_NEWER_APP)) {
            assertEquals("Ohio and Pennsylvania weren't installed", StatesPresenter.chip(two(JobPhase.FAILED, fail = f), phone)!!.first, "$f")
        }
        for (f in FailReason.entries) {
            val failed = present(i.copy(job = two(JobPhase.FAILED, fail = f)))
            assertFalse(failed.job!!.bar, "$f")
            assertEquals(listOf(StateStatus.UPDATE_AVAILABLE, StateStatus.UPDATE_AVAILABLE), failed.onPhone.map { it.status }, "$f: the states are as they were")
            assertEquals("Open Beamline to see what happened.", StatesPresenter.notification(two(JobPhase.FAILED, fail = f)).text, "$f")
        }
        // the notification at the end
        val done = StatesPresenter.notification(two(JobPhase.DONE))
        assertEquals("Ohio and Pennsylvania are ready" to "Tap to open the map.", done.title to done.text)
        assertTrue(done.opensMap)
    }

    @Test
    fun theCancelQuestions() {
        fun question(j: DownloadJob, phone: InstalledSet) = present(input(catalog(oh(), pa()), phone, job = j, dialog = Dialog.CancelJob)).dialog!!
        val all = question(job(JobPhase.DOWNLOADING, ohUp, paUp), phone(ohOn, paOn))
        assertEquals("Stop updating Ohio and Pennsylvania?", all.title)
        assertEquals("The 238 MB downloaded so far are deleted. Ohio and Pennsylvania stay on this phone as they are.", all.text)
        assertEquals(listOf("Stop and delete", "Keep downloading"), listOfNotNull(all.confirm.label, all.dismiss?.label))
        val adding = question(job(JobPhase.DOWNLOADING, ohAdd, paUp), phone(paOn))
        assertEquals("Stop downloading Ohio and Pennsylvania?", adding.title)
        assertEquals("The 238 MB downloaded so far are deleted. Pennsylvania stays on this phone as it is.", adding.text)
        // no Cancel while installing, as today
        assertNull(present(input(catalog(oh(), pa()), phone(ohOn, paOn), job = job(JobPhase.INSTALLING, ohUp, paUp), dialog = Dialog.CancelJob)).dialog)
    }

    @Test
    fun aStateAddedWithUpdatesShowsOnBothLists() {
        val j = job(JobPhase.DOWNLOADING, ohAdd, paUp)
        val ui = present(input(catalog(oh(), pa()), phone(paOn), job = j))
        assertEquals("Downloading Ohio and Pennsylvania", ui.job!!.title)
        assertEquals("Downloading · 21 %", ui.onPhone.single().line)
        assertEquals("Downloading · 21 %", ui.available.single { it.code == "OH" }.line)
        assertEquals(StateStatus.IN_PROGRESS, ui.mapStatus["OH"])
        assertEquals(StateStatus.IN_PROGRESS, ui.mapStatus["PA"])
    }

    @Test
    fun theReadyBanners() {
        val list = catalog(oh(), pa())
        val phone = phone(ohOn, paOn)
        val ok = Action("OK", StatesEvent.CloseBanner(ready = true))
        assertEquals(BannerUi("Ohio and Pennsylvania are ready.", secondary = ok),
            present(input(list, phone, readyPackId = "us-oh", readyNames = listOf("Ohio", "Pennsylvania"))).readyBanner)
        assertEquals(BannerUi("Ohio is ready.", action = Action("Show on map", StatesEvent.ShowOnMap("us-oh")), secondary = ok),
            present(input(list, phone, readyPackId = "us-oh")).readyBanner)
        assertNull(present(input(list, phone, readyNames = listOf("Ohio", "Pennsylvania"))).readyBanner)
    }

    /** Only an Update all names every state when it is ready; a state added with updates ends as a state added alone. */
    @Test
    fun theEndOfEachKindOfJob() {
        val list = catalog(oh(), pa())
        val phone = phone(ohOn, paOn)
        fun banner(s: ScreenState) = present(input(list, phone, readyPackId = s.readyPackId, readyNames = s.readyNames)).readyBanner!!

        val all = ScreenState().readyAfter(job(JobPhase.DONE, ohUp, paUp))
        assertEquals("us-oh" to listOf("Ohio", "Pennsylvania"), all.readyPackId to all.readyNames)
        assertEquals("Ohio and Pennsylvania are ready.", banner(all).text)

        val added = job(JobPhase.DONE, ohAdd, paUp)
        val addedState = ScreenState().readyAfter(added)
        assertEquals("us-oh" to emptyList<String>(), addedState.readyPackId to addedState.readyNames)
        assertEquals(BannerUi("Ohio is ready.", action = Action("Show on map", StatesEvent.ShowOnMap("us-oh")), secondary = Action("OK", StatesEvent.CloseBanner(ready = true))),
            banner(addedState))
        val n = StatesPresenter.notification(added)
        assertEquals("Ohio is ready" to "Tap to open the map.", n.title to n.text)
        assertTrue(n.opensMap)

        val one = ScreenState().readyAfter(job(JobPhase.DONE, paUp))
        assertEquals("us-pa" to emptyList<String>(), one.readyPackId to one.readyNames)
        assertEquals("Pennsylvania is ready.", banner(one).text)
    }

    /** The map chip reads the offer as the screen does: none while an update is kept back, one for all the updates. */
    @Test
    fun theMapChipReadsTheOfferAsTheScreenDoes() {
        val phone = phone(ohOn, paOn)
        val keptBack = catalog(oh(version = old, build = "P"), pa())
        assertNull(mapChipOf(null, phone, keptBack, emptyMap(), together = true))
        assertEquals("New map data for 2 states", mapChipOf(null, phone, catalog(oh(), pa()), emptyMap(), together = true)!!.text)
        // an installer that takes one state at a time: each update alone, as before
        assertEquals("Pennsylvania: new map data", mapChipOf(null, phone, keptBack, emptyMap(), together = false)!!.text)
        // a download's chip first
        assertEquals("Downloading Ohio and Pennsylvania · 21 %", mapChipOf(job(JobPhase.DOWNLOADING, ohUp, paUp), phone, keptBack, emptyMap(), together = true)!!.text)
        // the end kept whole on a narrow chip: the download's percent; the chip of new map data has none
        assertEquals(" · 21 %", mapChipOf(job(JobPhase.DOWNLOADING, ohUp, paUp), phone, keptBack, emptyMap(), together = true)!!.end)
        assertEquals("", mapChipOf(null, phone, catalog(oh(), pa()), emptyMap(), together = true)!!.end)
    }

    /** The map chip is one short line: a job of three states or more is counted there; its description names three as the card does. */
    @Test
    fun theChipCountsFromThreeStates() {
        val phone = phone(ohOn, paOn, nyOn)
        val nyUp = JobPack("us-ny", "New York", "NY", JobKind.UPDATE)
        fun three(phase: JobPhase, wait: WaitReason? = null, pause: PauseReason? = null, fail: FailReason? = null) =
            job(phase, nyUp, ohUp, paUp, wait = wait, pause = pause, fail = fail)
        fun assertChip(text: String, description: String, j: DownloadJob) {
            val chip = StatesPresenter.chip(j, phone)!!
            assertEquals(text to description, chip.first to chip.second)
        }
        val names = "New York, Ohio and Pennsylvania"
        assertChip("Downloading 3 states · 21 %", "Downloading $names · 21 %. Opens States", three(JobPhase.DOWNLOADING))
        assertChip("Waiting for Wi-Fi · 3 states", "Waiting for Wi-Fi · $names. Opens States", three(JobPhase.WAITING, wait = WaitReason.NOT_UNMETERED))
        assertChip("Download paused · 3 states", "Download paused · $names. Opens States", three(JobPhase.PAUSED, pause = PauseReason.USER))
        assertChip("Installing 3 states…", "Installing $names…. Opens States", three(JobPhase.INSTALLING))
        assertChip("Installing 3 states…", "Installing $names…. Opens States", three(JobPhase.WAITING, wait = WaitReason.TRIP_IN_PROGRESS))
        assertChip("3 states weren't installed", "$names weren't installed. Opens States", three(JobPhase.FAILED, fail = FailReason.REJECTED))
        // a job that adds a state names it first
        val deAdd = JobPack("us-de", "Delaware", "DE", JobKind.INSTALL)
        assertChip("Downloading 3 states · 21 %", "Downloading Delaware, Ohio and Pennsylvania · 21 %. Opens States", job(JobPhase.DOWNLOADING, deAdd, ohUp, paUp))
        // two states and four read as before
        assertChip("Downloading Ohio and Pennsylvania · 21 %", "Downloading Ohio and Pennsylvania · 21 %. Opens States", job(JobPhase.DOWNLOADING, ohUp, paUp))
        val four = job(JobPhase.DOWNLOADING, JobPack("us-ct", "Connecticut", "CT", JobKind.UPDATE), nyUp, ohUp, paUp)
        assertChip("Downloading 4 states · 21 %", "Downloading 4 states · 21 %. Opens States", four)
    }

    // ---------------------------------------------------------------- a job that ends on the road build

    @Test
    fun aJobThatEndsOnTheRoadBuild() {
        val phone = phone(ohOn, paOn)
        val i = input(catalog(oh(build = null), pa(build = null)), phone)
        fun check(j: DownloadJob, title: String, line: String) {
            val card = StatesPresenter.jobUi(j, i)
            assertEquals(Triple(title, line, listOf("Check again", "OK")), Triple(card.title, card.line, labels(card.actions)))
            assertEquals(listOf(StatesEvent.CheckAgain, StatesEvent.Dismiss), card.actions.map { it.event })
            assertFalse(card.bar)
            val n = StatesPresenter.notification(j)
            assertEquals(title to "Open Beamline to see what happened.", n.title to n.text)
            assertEquals(title, StatesPresenter.chip(j, phone)!!.first)
        }
        val why = "States on this phone are updated together, and new map data for Ohio isn't out yet."
        check(job(JobPhase.FAILED, ohUp, paUp, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("Ohio")), "The update is waiting for Ohio", why)
        // one Update of a list without builds
        check(job(JobPhase.FAILED, paUp, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("Ohio")), "The update is waiting for Ohio", why)
        // a record without names
        check(job(JobPhase.FAILED, ohUp, paUp, fail = FailReason.OTHER_ROAD_BUILD), "The update has to wait",
            "States on this phone are updated together, and new map data isn't out yet for all of them.")
        // a state added alone; the engine names the phone's states it would have to wait for
        val other = "Its road data is a different version from the one on this phone, and the two can't be mixed. Check the list again in a few days."
        check(job(JobPhase.FAILED, ohAdd, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("Pennsylvania")), "Ohio can't be added this week", other)
        check(job(JobPhase.FAILED, ohAdd, paUp, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("Pennsylvania")), "Ohio can't be added this week", other)
        val several = StatesPresenter.jobUi(job(JobPhase.FAILED, ohUp, paUp, fail = FailReason.OTHER_ROAD_BUILD, waitsFor = listOf("New York", "Ohio")), i)
        assertEquals("The update is waiting for New York and Ohio", several.title)
    }

    // ---------------------------------------------------------------- when the cards show

    @Test
    fun whenTheCardsShow() {
        val together = catalog(oh(), pa())
        val phone = phone(ohOn, paOn)
        val nyJob = job(JobPhase.DOWNLOADING, JobPack("us-ny", "New York", "NY", JobKind.INSTALL))
        assertNull(present(input(together, phone, query = "o")).updateAll, "search text")
        assertNull(present(input(together, phone, mode = StatesMode.FIRST_RUN)).updateAll, "first run")
        assertNull(present(input(together, phone, job = nyJob)).updateAll, "a job is unfinished")
        assertEquals("Update all", present(input(together, phone, job = nyJob.copy(phase = JobPhase.FAILED, fail = FailReason.REJECTED))).updateAll!!.action!!.label,
            "beside a failed job's card")
        val waits = catalog(oh(version = old, build = "P"), pa())
        assertNull(present(input(waits, phone, query = "o")).updateAll, "search text")
        assertNull(present(input(waits, phone, mode = StatesMode.FIRST_RUN)).updateAll, "first run")
        assertEquals("The update is waiting for Ohio.", present(input(waits, phone, job = nyJob)).updateAll!!.text, "while another state's job runs")
    }
}
