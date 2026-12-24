package io.github.spysyweeb.beamline.feature.states.model

import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.InstallStep
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.PackIssue
import io.github.spysyweeb.beamline.download.AddOffer
import io.github.spysyweeb.beamline.download.CatalogPack
import io.github.spysyweeb.beamline.download.CatalogProblem
import io.github.spysyweeb.beamline.download.CatalogState
import io.github.spysyweeb.beamline.download.CatalogView
import io.github.spysyweeb.beamline.download.DownloadJob
import io.github.spysyweeb.beamline.download.FailReason
import io.github.spysyweeb.beamline.download.JobKind
import io.github.spysyweeb.beamline.download.JobPhase
import io.github.spysyweeb.beamline.download.NetworkState
import io.github.spysyweeb.beamline.download.PackChoice
import io.github.spysyweeb.beamline.download.PackUpdate
import io.github.spysyweeb.beamline.download.PauseReason
import io.github.spysyweeb.beamline.download.RoadFile
import io.github.spysyweeb.beamline.download.Space
import io.github.spysyweeb.beamline.download.Unusable
import io.github.spysyweeb.beamline.download.UpdateOffer
import io.github.spysyweeb.beamline.download.UpdateRule
import io.github.spysyweeb.beamline.download.WaitReason
import io.github.spysyweeb.beamline.download.spaceNeeded
import io.github.spysyweeb.beamline.feature.states.StatesMode
import io.github.spysyweeb.beamline.units.UnitFormatter
import java.io.File
import java.time.ZoneId

/** Per-state status (6.7). */
enum class StateStatus { INSTALLED, UPDATE_AVAILABLE, IN_PROGRESS, AVAILABLE, NOT_AVAILABLE, NEEDS_NEWER_APP, LOADING, UNKNOWN }

/** What the user did; the screen sends these to GetPacks. */
sealed interface StatesEvent {
    /** [onMap]: picked on the map (a tap or the chooser), so it is outlined, not zoomed (P25); a row sends false. */
    data class Select(val code: String, val onMap: Boolean = false) : StatesEvent
    data class ChooseOne(val code: String) : StatesEvent
    data object CloseSheet : StatesEvent
    data class Query(val text: String) : StatesEvent
    data class HouseNumbers(val on: Boolean) : StatesEvent
    data class Download(val allowMetered: Boolean) : StatesEvent
    data object Pause : StatesEvent
    data object Continue : StatesEvent
    data object UseMobileData : StatesEvent
    data object Cancel : StatesEvent
    data object ConfirmCancel : StatesEvent
    data object Dismiss : StatesEvent
    /** [bytes]: the whole need (the bytes that must be free), the total Android's storage page is asked for. */
    data class FreeUpSpace(val bytes: Long) : StatesEvent
    data object CheckAgain : StatesEvent
    data class Remove(val packId: String) : StatesEvent
    data class ConfirmRemove(val packId: String) : StatesEvent
    data class Update(val packId: String) : StatesEvent
    data class AddHouseNumbers(val packId: String) : StatesEvent
    data class RemoveHouseNumbers(val packId: String) : StatesEvent
    data class ConfirmRemoveHouseNumbers(val packId: String) : StatesEvent
    /** Details of the job's card, the refused removal's banner or the refused file's banner: each shows its own words. */
    data class Details(val of: DetailsOf) : StatesEvent
    data object TurnOnNotifications : StatesEvent
    data object UseFile : StatesEvent
    data object NotNow : StatesEvent
    data object OpenMap : StatesEvent
    data object TapOutside : StatesEvent
    data object CloseDialog : StatesEvent
    data class ShowOnMap(val packId: String) : StatesEvent
    /** OK on "... is ready." ([ready]) or on a refused removal: it closes that banner only. */
    data class CloseBanner(val ready: Boolean) : StatesEvent
    data object InstallFile : StatesEvent
    /** OK on a file install the installer refused. */
    data object DismissFileProblem : StatesEvent
    /** "Update all" on the card above the states on this phone, or Update on a row that can only go with the others: the sheet of all. */
    data object UpdateAll : StatesEvent
    /** P13: the top bar's Back arrow. */
    data object Back : StatesEvent
}

/** Whose words a Details event shows. */
enum class DetailsOf { JOB, REMOVAL, FILE }

/** [destructive] (P62): Remove, Delete: drawn in red, apart from the other actions. */
data class Action(val label: String, val event: StatesEvent, val enabled: Boolean = true, val destructive: Boolean = false)

/** What kind of sheet is open; UPDATE_ALL: every state on this phone that has an update, in one job. */
enum class SheetKind { STATE, UPDATE, ADD_HOUSE_NUMBERS, UPDATE_ALL }

/** A dialog the screen shows over everything. */
sealed interface Dialog {
    data object CancelJob : Dialog
    data class Remove(val packId: String) : Dialog
    data class RemoveHouseNumbers(val packId: String) : Dialog
    /** The installer's own words (Details): shown on screen only, never logged (rule N3). */
    data class Details(val text: String) : Dialog
}

/** A file the user picked, read by the installer's inspect (1.4 "Using a file"). */
data class FileChoice(val fileName: String, val name: String, val snapshot: String, val neededBytes: Long, val addressesBytes: Long?, val problems: List<String>, val packId: String = "")

data class StatesInput(
    val mode: StatesMode,
    /** Every state the drawn map knows: USPS code -> name. */
    val names: Map<String, String>,
    /** USPS code -> neighbouring codes (the shapes' neighbours). */
    val neighbours: Map<String, List<String>> = emptyMap(),
    val catalog: CatalogState,
    val installed: InstalledSet,
    val install: InstallStatus = InstallStatus.Idle,
    val job: DownloadJob?,
    val network: NetworkState,
    val units: UnitFormatter,
    val nowMs: Long,
    val zone: ZoneId,
    val freeBytes: Long,
    val moves: Boolean,
    /** The road file on the phone: a download's need of free space depends on it. No default: without it the sheets ask for too little. */
    val roads: RoadFile,
    val marginBytes: Long = 200_000_000,
    val selected: String? = null,
    /** The catalog entry the open sheet started with: a refresh does not change it (1.1 step 4). */
    val sheetPack: CatalogPack? = null,
    val sheetKind: SheetKind = SheetKind.STATE,
    val sheetOpen: Boolean = false,
    val includeAddresses: Boolean = true,
    val query: String = "",
    val chooser: List<String>? = null,
    val dialog: Dialog? = null,
    val mapHint: Boolean = false,
    val notificationsOff: Boolean = false,
    /** The job was continued by onAppVisible after the process ended. */
    val continuing: Boolean = false,
    /** The job was switched to a newer build after a 404. */
    val switched: Boolean = false,
    /** Android refused the foreground service: GetPacks runs the engine itself. */
    val serviceRefused: Boolean = false,
    /** States screen: the pack just installed ("Ohio is ready."). */
    val readyPackId: String? = null,
    /** A removal the installer refused: pack id and the installer's words. */
    val removeProblem: Pair<String, String>? = null,
    /** InstalledData.changesOptionalParts. */
    val changesOptionalParts: Boolean = false,
    /** BuildConfig.DEBUG: the offline banner names the condition that failed. */
    val debug: Boolean = false,
    val file: FileChoice? = null,
    /** A file install started from a screen is running or waits for its result to be seen: the pack's name. */
    val fileInstallName: String? = null,
    /** A file install the installer refused: the pack's name and the installer's words (Details only). */
    val fileProblem: Pair<String, String>? = null,
    /** Audit F8: why the open sheet's download did not start. */
    val startProblem: String? = null,
    /** P25: [selected] was picked on the map (outlined, not zoomed). */
    val selectedOnMap: Boolean = false,
    /** F66: raised by every selection, the same state again included. */
    val selectedSeq: Int = 0,
    /** F70: the open Update sheet's own house-number choice; null: as the installed pack has them. */
    val sheetAddresses: Boolean? = null,
    /** The installer takes several states in one change (PackHandoff.several): the states on this phone are updated together. */
    val together: Boolean = false,
    /** With [readyPackId]: the states an Update all installed ("Ohio and Pennsylvania are ready."); empty for one state. */
    val readyNames: List<String> = emptyList(),
)

data class StateRowUi(
    val code: String,
    val name: String,
    val status: StateStatus,
    val line: String?,
    /** An installed pack: when it was built ([Texts.builtLine]); null for a pack without a build time and for a state not on this phone. */
    val builtLine: String? = null,
    val houseNumbersLine: String? = null,
    val houseNumbersAction: Action? = null,
    val note: String? = null,
    val actions: List<Action> = emptyList(),
    /** For TalkBack: the row's status in words. */
    val stateDescription: String,
    val progress: Float? = null,
    val packId: String? = null,
    val highlighted: Boolean = false,
)

data class HouseNumbersUi(val checked: Boolean, val label: String, val hint: String, val sourcesLine: String?)

data class SheetUi(
    val code: String,
    val title: String,
    val lines: List<String>,
    val houseNumbers: HouseNumbersUi? = null,
    val connectionLine: String? = null,
    val spaceLine: String? = null,
    val primary: Action? = null,
    val secondary: Action? = null,
    val creditLine: String? = null,
    val privacyLine: String? = null,
    /** P14, P25: text actions. The screen draws the others with [primary] and [secondary], and a destructive one (Remove) apart at the far end (P62). */
    val actions: List<Action> = emptyList(),
    /** P14/P62: a state on this phone: "House numbers: included" and its action, drawn together as on the row (not the download sheet's [houseNumbers] box). */
    val houseNumbersLine: String? = null,
    val houseNumbersAction: Action? = null,
)

data class JobUi(
    val title: String,
    val line: String,
    val hint: String?,
    /** 0..1; null = indeterminate. */
    val progress: Float?,
    val actions: List<Action>,
    val notificationsLine: String? = null,
    val notificationsAction: Action? = null,
    val keepOpenLine: String? = null,
    val message: String? = null,
    /** False: no progress bar at all (a failed job). True with a null [progress]: a moving bar (work of unknown length). */
    val bar: Boolean = true,
)

data class BannerUi(val text: String, val detail: String? = null, val action: Action? = null, val secondary: Action? = null)

data class DialogUi(val title: String, val text: String?, val confirm: Action, val dismiss: Action?)

data class ChooserUi(val title: String, val rows: List<Pair<String, String>>)

data class StatesUi(
    val mode: StatesMode,
    val title: String,
    val intro: String?,
    val loadingLine: String?,
    val banner: BannerUi?,
    val job: JobUi?,
    val onPhoneTitle: String?,
    val onPhone: List<StateRowUi>,
    val addTitle: String?,
    val availableTitle: String?,
    val available: List<StateRowUi>,
    val notAvailableTitle: String?,
    val notAvailable: List<StateRowUi>,
    val needsNewerTitle: String?,
    val needsNewer: List<StateRowUi>,
    val mapStatus: Map<String, StateStatus>,
    val selected: String?,
    val sheet: SheetUi?,
    val dialog: DialogUi?,
    val chooser: ChooserUi?,
    val query: String,
    /** Null: no search field (nothing to search: the list of states to add is hidden while downloads are off). */
    val searchHint: String?,
    val checkedLine: String?,
    val checkAgain: Action?,
    val bottomBar: List<Action>,
    val mapHint: String?,
    val mapDescription: String,
    val readyBanner: BannerUi?,
    val fileSheet: SheetUi?,
    /** A file install in progress: "Installing Pennsylvania", its step line, 0..1, "Keep Beamline open until the install has finished." */
    val fileProgress: JobUi? = null,
    /** P12: "No state matches your search." when a search lists nothing; null otherwise. */
    val noMatch: String? = null,
    /** P25: [selected] was picked on the map: the map outlines it and does not zoom. */
    val selectedOnMap: Boolean = false,
    /** F66: a new value for each selection, the same state again included: the list and the map follow it each time. */
    val selectedSeq: Int = 0,
    /** Under "On this phone", before its rows: "New map data for 2 states · …" with Update all, or "The update is waiting for Ohio."; null for none. */
    val updateAll: BannerUi? = null,
)

/** Pure: every text of section 1 from the state of the world (6.7). */
object StatesPresenter {

    /**
     * 1.1 step 5: "Notifications are off, so Beamline can't tell you when it's done." only after a
     * refusal, not before the question nor while it is on screen. [enabled]: notifications can be
     * shown; [askable]: Android 13+ without POST_NOTIFICATIONS, so the question can come; [asked]: the
     * question was asked once (ui.json); [questionOpen]: asked and not yet answered. Notifications
     * turned off in the system settings (granted, not enabled) show the line at once.
     */
    fun notificationsOffShown(enabled: Boolean, askable: Boolean, asked: Boolean, questionOpen: Boolean): Boolean =
        !enabled && !questionOpen && !(askable && !asked)

    /**
     * F93 part 4 (1.1 step 5): the download asks for notifications only when Android can still ask ([askable]), this screen
     * has not asked yet ([askedHere]) and the question was not refused at Start ([refusedOnce]: Android says to
     * show a rationale). Otherwise the line [notificationsOffShown] says it instead.
     */
    fun asksNotifications(askable: Boolean, askedHere: Boolean, refusedOnce: Boolean): Boolean = askable && !askedHere && !refusedOnce

    /** The States map's mark after a state's code (audit F66 part 6): an installed state with an update is marked apart from one up to date. */
    fun mapMark(status: StateStatus?): String = when (status) {
        StateStatus.INSTALLED -> " ✓"
        StateStatus.UPDATE_AVAILABLE -> " ↻"
        StateStatus.IN_PROGRESS -> " ↓"
        else -> ""
    }

    /** F68: the phases whose card offers Cancel; READY and INSTALLING (the hand-off) and an ended job cannot be cancelled. */
    fun cancellable(phase: JobPhase): Boolean =
        phase == JobPhase.CHECKING || phase == JobPhase.DOWNLOADING || phase == JobPhase.UNPACKING || phase == JobPhase.WAITING || phase == JobPhase.PAUSED

    /** F93: the first-run bar's second button: Not now; during a first download the way to the map ("Look at the map" after it failed). */
    fun firstRunSecond(job: DownloadJob?): Action = when {
        job == null -> Action(Texts.NOT_NOW, StatesEvent.NotNow)
        job.phase == JobPhase.FAILED -> Action(Texts.LOOK_AT_MAP_PLAIN, StatesEvent.OpenMap)
        else -> Action(Texts.LOOK_AT_MAP, StatesEvent.OpenMap)
    }

    /** F93 part 1 (1.1): Back on the first-run screen is that bar's second button; it never leaves the app. */
    fun firstRunBack(job: DownloadJob?): StatesEvent = firstRunSecond(job).event

    private fun view(c: CatalogState): CatalogView? = when (c) {
        is CatalogState.Ready -> c.view
        is CatalogState.Loading -> c.cached
        is CatalogState.Failed -> c.cached
        else -> null
    }

    /** The list's entries the screen is drawn from (a fetched list, else the cached one); none without a list. The open sheet's button starts from the same. */
    internal fun listed(c: CatalogState): List<CatalogPack> = view(c)?.catalog?.packs ?: emptyList()

    /** What the list offers the states on this phone; [together]: PackHandoff.several. */
    private fun offer(input: StatesInput): UpdateOffer = UpdateRule.updates(listed(input.catalog), input.installed, input.together)

    /** The updates on offer: each alone or all together; none while one state is kept back ([UpdateOffer.Waits]). */
    private fun onOffer(offer: UpdateOffer): List<PackUpdate> = when (offer) {
        is UpdateOffer.Alone -> offer.updates
        is UpdateOffer.Together -> offer.updates
        else -> emptyList()
    }

    /** The newer pack of [pack] kept back by [offer] ([UpdateOffer.Waits]), and the states it waits for; null when it is not. */
    private fun keptBack(offer: UpdateOffer, pack: PackInfo): UpdateOffer.Waits? =
        (offer as? UpdateOffer.Waits)?.takeIf { w -> w.held.any { it.pack.packId == pack.packId } }

    /**
     * Item 40: the installed packs with an update on offer (1.3) above what the user has seen on the
     * States screen ([seen]: pack_id to pack_version), each with that entry; none without a list.
     * [together]: PackHandoff.several.
     */
    fun updates(catalog: CatalogState, installed: InstalledSet, seen: Map<String, Long>, together: Boolean = false): List<Pair<PackInfo, CatalogPack>> =
        onOffer(UpdateRule.updates(listed(catalog), installed, together))
            .filter { it.entry.packVersion > (seen[it.pack.packId] ?: Long.MIN_VALUE) }
            .map { it.pack to it.entry }

    /** Item 40: the map's chip for [updates] when no download or first-run chip shows; null for none. */
    fun updateChip(updates: List<Pair<PackInfo, CatalogPack>>): Pair<String, String>? {
        if (updates.isEmpty()) return null
        val text = Texts.chipUpdates(updates.map { it.first.name })
        return text to Texts.chipDescription(text)
    }

    /**
     * The map's notice for an issue that one damaged file of a state in use makes (its search or its house numbers are
     * off, its map and roads go on); null for any other issue.
     */
    fun damageNotice(issue: PackIssue, installed: InstalledSet): String? {
        val name = installed.packs.firstOrNull { File(it.folder).name == issue.folder }?.name ?: return null
        return damage(issue, Texts.searchDamagedNotice(name), Texts.houseNumbersDamagedNotice(name))
    }

    /** What the damaged files of [pack] switched off, in the words of its row and window; empty when none is damaged. */
    private fun damageLines(pack: PackInfo, installed: InstalledSet): List<String> =
        installed.issues.filter { it.folder == File(pack.folder).name }
            .mapNotNull { damage(it, Texts.searchDamaged(pack.name), Texts.houseNumbersDamaged(pack.name)) }

    /** [search] or [houseNumbers] for the installer's issue about that part's file ("search part search.sqlite: ..."); null for another issue. */
    private fun damage(issue: PackIssue, search: String, houseNumbers: String): String? = when {
        issue.reason.startsWith("search part ") -> search
        issue.reason.startsWith("addresses part ") -> houseNumbers
        else -> null
    }

    fun status(code: String, input: StatesInput): StateStatus = status(code, input, offer(input))

    private fun status(code: String, input: StatesInput, offer: UpdateOffer): StateStatus {
        // every state of the job; F70: a failed job (its card stays until OK) leaves the states as they are
        if (unfinished(input)?.members?.any { it.state == code } == true) return StateStatus.IN_PROGRESS
        val v = view(input.catalog)
        val pack = input.installed.packs.firstOrNull { it.state == code }
        val entry = v?.catalog?.packs?.firstOrNull { it.state == code }
        if (pack != null) return if (onOffer(offer).any { it.pack.packId == pack.packId }) StateStatus.UPDATE_AVAILABLE else StateStatus.INSTALLED
        if (v == null) return if (input.catalog is CatalogState.Loading) StateStatus.LOADING else StateStatus.UNKNOWN
        if (entry != null) return StateStatus.AVAILABLE
        val unusable = v.catalog.unusable.firstOrNull { it.state == code }
        if (unusable?.reason == Unusable.NEEDS_NEWER_APP) return StateStatus.NEEDS_NEWER_APP
        return StateStatus.NOT_AVAILABLE
    }

    /** 1.1 step 2: a state is listed for the search [query] when its name contains it or its postal code is it. */
    fun matches(code: String, name: String, query: String): Boolean {
        val q = query.trim()
        return q.isEmpty() || name.contains(q, ignoreCase = true) || code.equals(q, ignoreCase = true)
    }

    private fun optionalBytes(p: CatalogPack) = p.parts.filter { it.optional }.sumOf { it.bytes }

    private fun optionalCredit(p: CatalogPack) = p.parts.firstOrNull { it.optional }?.credit

    fun present(input: StatesInput): StatesUi {
        val v = view(input.catalog)
        val codes = (input.names.keys + (v?.catalog?.packs?.map { it.state } ?: emptyList()) + input.installed.packs.map { it.state }).toSortedSet()
        fun name(code: String) = input.names[code] ?: v?.catalog?.packs?.firstOrNull { it.state == code }?.name
            ?: input.installed.packs.firstOrNull { it.state == code }?.name ?: code
        val offer = offer(input)
        val statuses = codes.associateWith { status(it, input, offer) }
        val q = input.query.trim()
        fun matches(code: String) = matches(code, name(code), input.query)

        val job = input.job?.takeIf { it.phase != JobPhase.DONE || input.mode == StatesMode.FIRST_RUN }
        val listKnown = v != null
        // Managing with downloads off (the owner, 2026-11-21): no list of 49 states that cannot be added here; the
        // banner says so and "Use a file instead" stays. The first-run screen keeps its list (the map's own index).
        val addHidden = input.catalog is CatalogState.Off && input.mode == StatesMode.MANAGE

        // rows
        // P12: the search lists the states on this phone too (before: Pennsylvania stayed whatever was typed)
        val onPhone = if (input.mode == StatesMode.MANAGE) {
            (input.installed.packs.filter { matches(it.state) }.map { installedRow(it, input, v, offer) } +
                codes.filter(::matches).mapNotNull { refusedRow(it, name(it), statuses.getValue(it), input) }).sortedBy { it.name }
        } else emptyList()
        val installedCodes = input.installed.packs.map { it.state }.toSet()
        val addCodes = codes.filter { it !in installedCodes || input.mode == StatesMode.FIRST_RUN }.filter(::matches).sortedBy { name(it) }
        fun row(code: String): StateRowUi {
            val st = statuses.getValue(code)
            val entry = v?.catalog?.packs?.firstOrNull { it.state == code }
            val line = when (st) {
                StateStatus.AVAILABLE -> entry?.let { Texts.availableLine(it.downloadBytes(input.includeAddresses), it.osmSnapshot) }
                // P63: "Not available yet" and "Needs a newer..." are the section headings; the rows do not repeat them
                StateStatus.IN_PROGRESS -> job?.let { progressLine(it) }
                else -> null
            }
            // what TalkBack hears as the row's state: the line, else the heading's words (status is never told by colour alone)
            val said = line ?: when (st) {
                StateStatus.NOT_AVAILABLE -> Texts.NOT_AVAILABLE
                StateStatus.NEEDS_NEWER_APP -> Texts.NEEDS_NEWER_LINE
                else -> name(code)
            }
            return StateRowUi(code, name(code), st, line, stateDescription = said, packId = entry?.id, highlighted = code == input.selected,
                progress = if (st == StateStatus.IN_PROGRESS && job != null) fraction(job) else null)
        }
        val available: List<StateRowUi>
        val notAvailable: List<StateRowUi>
        val needsNewer: List<StateRowUi>
        if (listKnown) {
            available = addCodes.filter { statuses[it] == StateStatus.AVAILABLE || statuses[it] == StateStatus.IN_PROGRESS || (input.mode == StatesMode.FIRST_RUN && statuses[it] in setOf(StateStatus.INSTALLED, StateStatus.UPDATE_AVAILABLE)) }.map(::row)
            notAvailable = addCodes.filter { statuses[it] == StateStatus.NOT_AVAILABLE }.map(::row)
            needsNewer = addCodes.filter { statuses[it] == StateStatus.NEEDS_NEWER_APP }.map(::row)
        } else {
            available = if (addHidden) emptyList() else addCodes.map(::row) // neutral, without a size line
            notAvailable = emptyList()
            needsNewer = emptyList()
        }
        val anyToAdd = available.isNotEmpty() || notAvailable.isNotEmpty() || needsNewer.isNotEmpty()
        // P12: a search that matches nothing says so (before: a blank list, or an empty "Add a state")
        val noMatch = if (q.isNotEmpty() && onPhone.isEmpty() && !anyToAdd) Texts.NO_MATCH else null

        val banner = banner(input, v)
        val loading = if (input.catalog is CatalogState.Loading && v == null) Texts.LOADING else null
        val checked = when (val c = input.catalog) {
            is CatalogState.Failed -> c.cached?.let { Texts.listFrom(Texts.date(it.checkedAtMs, input.zone)) }
            is CatalogState.Ready -> if (input.mode == StatesMode.MANAGE) Texts.listChecked(c.view.checkedAtMs, input.nowMs, input.zone, input.units) else null
            // F70: Check again shows that it runs
            is CatalogState.Loading -> if (c.cached != null && input.mode == StatesMode.MANAGE) Texts.CHECKING else null
            else -> null
        }
        val bottom = when (input.mode) {
            StatesMode.FIRST_RUN -> listOf(Action(Texts.USE_FILE, StatesEvent.UseFile), firstRunSecond(job))
            StatesMode.MANAGE -> listOf(Action(Texts.USE_FILE, StatesEvent.UseFile))
        }
        val readyBanner = input.readyPackId?.let { id ->
            input.installed.packs.firstOrNull { it.packId == id }?.let {
                val ok = Action(Texts.OK, StatesEvent.CloseBanner(ready = true))
                // after Update all: every state, and OK only
                if (input.readyNames.isNotEmpty()) BannerUi(Texts.readyAll(Texts.states(input.readyNames)), secondary = ok)
                else BannerUi(Texts.ready(it.name), action = Action(Texts.SHOW_ON_MAP, StatesEvent.ShowOnMap(id)), secondary = ok)
            }
        } ?: input.removeProblem?.let { (id, _) ->
            BannerUi(Texts.couldNotRemove(packName(id, input)), action = Action(Texts.DETAILS, StatesEvent.Details(DetailsOf.REMOVAL)), secondary = Action(Texts.OK, StatesEvent.CloseBanner(ready = false)))
        } ?: input.fileProblem?.let { (n, _) ->
            // 1.4 "The installer rejects the pack", for a file: the installer's words only under Details.
            BannerUi(Texts.cantInstall(n), detail = Texts.NOTHING_CHANGED, action = Action(Texts.DETAILS, StatesEvent.Details(DetailsOf.FILE)), secondary = Action(Texts.OK, StatesEvent.DismissFileProblem))
        }

        return StatesUi(
            mode = input.mode,
            title = if (input.mode == StatesMode.FIRST_RUN) Texts.CHOOSE_TITLE else Texts.STATES_TITLE,
            intro = if (input.mode == StatesMode.FIRST_RUN) Texts.CHOOSE_INTRO else null,
            loadingLine = loading,
            banner = banner,
            job = job?.let { jobUi(it, input) },
            onPhoneTitle = if (input.mode == StatesMode.MANAGE && onPhone.isNotEmpty()) Texts.ON_THIS_PHONE else null,
            onPhone = onPhone,
            addTitle = if (input.mode == StatesMode.MANAGE && !addHidden && (q.isEmpty() || anyToAdd)) Texts.ADD_A_STATE else null,
            availableTitle = if (listKnown && available.isNotEmpty()) Texts.AVAILABLE else null,
            available = available,
            notAvailableTitle = if (notAvailable.isNotEmpty()) Texts.NOT_AVAILABLE else null,
            notAvailable = notAvailable,
            needsNewerTitle = if (needsNewer.isNotEmpty()) Texts.NEEDS_NEWER_SECTION else null,
            needsNewer = needsNewer,
            mapStatus = statuses,
            selected = input.selected,
            sheet = when {
                !input.sheetOpen -> null
                // it needs no selected state; one left from before does not change it
                input.sheetKind == SheetKind.UPDATE_ALL -> updateAllSheet(input, v, offer)
                input.selected != null -> sheet(input.selected, input, v, statuses.getValue(input.selected), offer)
                else -> null
            }?.let { s -> input.startProblem?.let { s.copy(lines = s.lines + it) } ?: s },
            dialog = dialog(input),
            chooser = input.chooser?.let { c -> ChooserUi(Texts.WHICH_ONE, c.map { it to name(it) }) },
            query = input.query,
            searchHint = if (addHidden) null else Texts.SEARCH,
            checkedLine = checked,
            checkAgain = if (input.mode == StatesMode.MANAGE && input.catalog !is CatalogState.Off) {
                Action(Texts.CHECK_AGAIN, StatesEvent.CheckAgain, enabled = input.catalog !is CatalogState.Loading)
            } else null,
            bottomBar = bottom,
            mapHint = if (input.mapHint) Texts.MAP_HINT else null,
            mapDescription = if (addHidden) Texts.MAP_DESCRIPTION_NO_LIST else Texts.MAP_DESCRIPTION,
            readyBanner = readyBanner,
            fileSheet = input.file?.let { fileSheet(it, input) },
            fileProgress = fileProgress(input),
            noMatch = noMatch,
            selectedOnMap = input.selectedOnMap,
            selectedSeq = input.selectedSeq,
            updateAll = if (input.mode == StatesMode.MANAGE && q.isEmpty()) updateAllCard(input, offer) else null,
        )
    }

    /**
     * The card under "On this phone": the updates of all with Update all (not while a job is
     * unfinished), or the state the update waits for, without a button.
     */
    private fun updateAllCard(input: StatesInput, offer: UpdateOffer): BannerUi? = when (offer) {
        is UpdateOffer.Together -> if (unfinished(input) != null) null else updateAllChoices(offer.updates, input.installed).let {
            BannerUi(Texts.updatesTogether(it.size, downloadOf(it)), action = Action(Texts.UPDATE_ALL, StatesEvent.UpdateAll))
        }
        is UpdateOffer.Waits -> offer.waitsFor.map { it.name }.let { BannerUi(Texts.updateWaits(it), detail = Texts.updateWaitsWhy(it)) }
        else -> null
    }

    /** What [choices] download in all. */
    private fun downloadOf(choices: List<PackChoice>): Long = choices.sumOf { it.pack.downloadBytes(it.includeOptional) }

    /** The free space a job of [choices] needs, nothing downloaded yet: what the engine asks for when it starts. */
    private fun needOf(choices: List<PackChoice>, input: StatesInput): Long = spaceNeeded(choices, input.moves, input.roads, 0, input.marginBytes)

    /** The installer's progress for a file install (1.4 "Using a file"), with the keep-open line of docs/architecture.md 4. */
    private fun fileProgress(input: StatesInput): JobUi? {
        val st = input.install as? InstallStatus.Running ?: return null
        val name = input.fileInstallName ?: return null
        val line = when (st.step) {
            InstallStep.MERGING_ROUTING -> Texts.COMBINING
            InstallStep.FINISHING -> Texts.FINISHING
            else -> Texts.CHECKING_FILES
        }
        val progress = if (st.totalBytes > 0) (st.doneBytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else null
        return JobUi(Texts.installing(name), line, Texts.KEEP_OPEN_INSTALL, progress, emptyList())
    }

    private fun banner(input: StatesInput, v: CatalogView?): BannerUi? {
        val retry = Action(Texts.TRY_AGAIN, StatesEvent.CheckAgain)
        return when (val c = input.catalog) {
            CatalogState.Off -> BannerUi(Texts.DOWNLOADS_OFF)
            is CatalogState.Failed -> when {
                c.problem == CatalogProblem.CLOCK -> BannerUi(Texts.CLOCK_BANNER, action = retry)
                c.problem == CatalogProblem.NEWER_FORMAT -> BannerUi(Texts.NEWER_FORMAT_BANNER)
                v != null -> null // the cached list is used; the footer says so
                c.problem == CatalogProblem.NO_NETWORK -> BannerUi(Texts.OFFLINE_BANNER, detail = if (input.debug) input.network.detail.ifEmpty { null } else null, action = retry)
                else -> BannerUi(Texts.CANT_LOAD_BANNER, action = retry)
            }
            else -> null
        }
    }

    private fun fraction(job: DownloadJob): Float? = when (job.phase) {
        JobPhase.CHECKING -> null
        JobPhase.INSTALLING -> if (job.installTotalBytes > 0) job.installDoneBytes.toFloat() / job.installTotalBytes else null
        else -> if (job.progress.totalBytes > 0) job.progress.doneBytes.toFloat() / job.progress.totalBytes else null
    }

    /** The row line of a state with a job (1.2). */
    fun progressLine(job: DownloadJob): String {
        val p = Texts.percent(job.progress.doneBytes, job.progress.totalBytes)
        return when (job.phase) {
            JobPhase.INSTALLING, JobPhase.READY -> Texts.PROGRESS_INSTALLING
            JobPhase.WAITING -> if (job.wait == WaitReason.NOT_UNMETERED) Texts.progressWaitingWifi(p) else if (job.wait == WaitReason.TRIP_IN_PROGRESS || job.wait == WaitReason.INSTALLER_BUSY) Texts.PROGRESS_INSTALLING else Texts.progressDownloading(p)
            JobPhase.PAUSED -> Texts.progressPaused(p)
            // Section 1 has no row line for a failed job; its files are gone, so not "Paused · 0 %": 1.4's own title.
            JobPhase.FAILED -> Texts.DOWNLOAD_FAILED
            else -> Texts.progressDownloading(p)
        }
    }

    /** A sheet's lines for a state on this phone: what it holds, and when it was built. */
    private fun installedLines(pack: PackInfo): List<String> =
        listOfNotNull(Texts.installedLine(pack.osmSnapshot, pack.bytesOnDisk), pack.packVersion?.let { Texts.builtLine(it) })

    private fun installedRow(pack: PackInfo, input: StatesInput, v: CatalogView?, offer: UpdateOffer): StateRowUi {
        val entry = v?.catalog?.packs?.firstOrNull { it.id == pack.packId }
        // the unfinished job this state is one of; F70: a failed update leaves a normal installed row (its card stays until OK)
        val running = unfinished(input)
        val job = running?.takeIf { j -> j.members.any { it.packId == pack.packId } }
        val held = input.installed.changesHeldBy != null
        val offered = onOffer(offer).firstOrNull { it.pack.packId == pack.packId }
        val update = offered != null
        val line = when {
            job != null -> progressLine(job)
            offered != null -> Texts.updateLine(offered.entry.osmSnapshot, offered.entry.downloadBytes(keepsHouseNumbers(pack, input.installed)))
            // P63: under the heading "On this phone", which the line does not repeat
            else -> Texts.installedRowLine(pack.osmSnapshot, pack.bytesOnDisk)
        }
        // of the pack on this phone, also while an update of it is offered or runs
        val built = pack.packVersion?.let { Texts.builtLine(it) }
        val hasPart = pack.addressesFile != null || pack.addressesSkipped
        val hn = when {
            !hasPart -> null
            pack.addressesFile != null -> Texts.HOUSE_NUMBERS_INCLUDED
            else -> Texts.HOUSE_NUMBERS_NOT_INCLUDED
        }
        var note: String? = if (!pack.verified) Texts.NOT_CHECKED else null
        var hnAction: Action? = null
        if (hasPart && pack.addressesFile == null && job == null) {
            val same = entry != null && entry.packVersion == pack.packVersion && entry.parts.any { it.optional }
            when {
                same && input.changesOptionalParts -> hnAction = Action(Texts.addHouseNumbers(entry.optionalDownloadBytes()), StatesEvent.AddHouseNumbers(pack.packId), enabled = running == null)
                // the Update sheet's box does both; a newer pack kept back comes with the next update
                update || keptBack(offer, pack) != null -> Unit
                else -> note = Texts.removeAndDownloadAgain(pack.name)
            }
        }
        if (pack.addressesFile != null && input.changesOptionalParts && job == null) {
            hnAction = Action(Texts.REMOVE_HOUSE_NUMBERS, StatesEvent.RemoveHouseNumbers(pack.packId), enabled = !held)
        }
        // not while the state's own job runs: an update brings the file back
        val damage = if (job == null) damageLines(pack, input.installed) else emptyList()
        val removeBlock = when {
            held -> Texts.NO_REMOVE_DURING_TRIP
            job?.phase == JobPhase.PAUSED -> Texts.updatePaused(pack.name) // audit F70 part 2
            job != null -> Texts.beingUpdated(pack.name)
            else -> null
        }
        val actions = buildList {
            // a state that can only go with the others opens the sheet of all
            val opens = if (offer is UpdateOffer.Together && !offer.alsoAlone) StatesEvent.UpdateAll else StatesEvent.Update(pack.packId)
            if (update && job == null) add(Action(Texts.UPDATE, opens, enabled = running == null))
            add(Action(Texts.REMOVE, StatesEvent.Remove(pack.packId), enabled = removeBlock == null, destructive = true))
        }
        // F71: a greyed Update or "Add house numbers" says why, in the sheets' words; never about the row's own job
        val other = running?.takeIf { j -> j.members.none { it.packId == pack.packId } }
        val oneAtATime = if (other != null && (actions.any { it.event is StatesEvent.Update || it.event == StatesEvent.UpdateAll } || hnAction?.event is StatesEvent.AddHouseNumbers)) oneAtATime(other) else null
        return StateRowUi(
            code = pack.state, name = pack.name, status = if (job != null) StateStatus.IN_PROGRESS else if (update) StateStatus.UPDATE_AVAILABLE else StateStatus.INSTALLED,
            line = line, builtLine = built, houseNumbersLine = hn, houseNumbersAction = hnAction, note = (damage + listOfNotNull(note, removeBlock, oneAtATime)).joinToString("\n").ifEmpty { null },
            actions = actions, stateDescription = listOfNotNull(line, built, hn, damage.joinToString(" ").ifEmpty { null }).joinToString(". "), progress = job?.let { fraction(it) }, packId = pack.packId,
            highlighted = pack.state == input.selected,
        )
    }

    /** The pack_id of the state [code], which names its folder: "us-" and the code, as the list of states requires it. */
    private fun packIdOf(code: String): String = "us-" + code.lowercase()

    /** The name in a sentence about the removal of [packId]: the installed pack's, else (a state [refusedRow] shows) the state's. */
    private fun packName(packId: String, input: StatesInput): String = input.installed.packs.firstOrNull { it.packId == packId }?.name
        ?: input.names.entries.firstOrNull { packIdOf(it.key) == packId }?.value
        ?: listed(input.catalog).firstOrNull { it.id == packId }?.name ?: packId

    /**
     * A state on this phone the installer cannot use (its map, manifest or install record is damaged): it is among the
     * issues, not the packs, but its folder and its roads still take room. What to do and Remove (the installer's
     * reasons stay in the issues, which the notice on the map shows); its download stays among the states to add, and
     * does not stop Remove, which can make the room for it. Null for any other state.
     */
    private fun refusedRow(code: String, name: String, status: StateStatus, input: StatesInput): StateRowUi? {
        if (input.installed.packs.any { it.state == code }) return null
        val id = packIdOf(code)
        if (input.installed.issues.none { it.folder == id }) return null
        val says = Texts.cantUse(name)
        val held = input.installed.changesHeldBy != null
        return StateRowUi(
            code = code, name = name, status = status, line = null,
            note = if (held) says + "\n" + Texts.NO_REMOVE_DURING_TRIP else says,
            actions = listOf(Action(Texts.REMOVE, StatesEvent.Remove(id), enabled = !held, destructive = true)),
            stateDescription = says, packId = id, highlighted = code == input.selected,
        )
    }

    /**
     * The job that makes it "one state at a time" (1.4 "Other transitions"): one not finished. The
     * engine keeps a DONE job (and a FAILED one until dismissed) as its current job, and starts a new
     * one over it, so neither may disable Update or Add house numbers (found on the device: after a
     * download, Update stayed off for the rest of the session).
     */
    private fun unfinished(input: StatesInput): DownloadJob? = input.job?.takeIf { it.phase != JobPhase.DONE && it.phase != JobPhase.FAILED }

    /** A job of several states (DownloadEngine.startAll). */
    private fun several(job: DownloadJob): Boolean = job.members.size > 1

    /**
     * The states an Update all installs, named together when it is ready (banner, notification); empty for any
     * other job: one state's, or a state added with the updates it needs (that one is the added state's).
     */
    fun readyNames(job: DownloadJob): List<String> = if (job.kind == JobKind.UPDATE && several(job)) job.members.map { it.name } else emptyList()

    /** The states of [job] as its texts name them: its own name, or every member in the job's order ([Texts.states]). */
    private fun jobName(job: DownloadJob): String = if (several(job)) Texts.states(job.members.map { it.name }) else job.name

    /** 1.4 "Other transitions": why nothing else starts while [job] runs. */
    private fun oneAtATime(job: DownloadJob): String = if (several(job)) Texts.othersDownloading(jobName(job)) else Texts.oneAtATime(job.name)

    private fun sheet(code: String, input: StatesInput, v: CatalogView?, status: StateStatus, offer: UpdateOffer): SheetUi {
        val name = input.names[code] ?: input.sheetPack?.name ?: input.installed.packs.firstOrNull { it.state == code }?.name ?: code
        val installed = input.installed.packs.firstOrNull { it.state == code }
        // P14: a state on this phone opens with what its row shows and the row's actions (any list state, downloads off too)
        if (installed != null && input.sheetKind == SheetKind.STATE && input.mode == StatesMode.MANAGE) return installedSheet(installed, input, v, offer)
        val close = Action(Texts.CLOSE, StatesEvent.CloseSheet)
        val useFile = Action(Texts.USE_FILE, StatesEvent.UseFile)
        val retry = Action(Texts.TRY_AGAIN, StatesEvent.CheckAgain)
        // downloads off: a file is the only way to add a state here, so it stays the main button
        if (input.catalog is CatalogState.Off) return SheetUi(code, name, listOf(Texts.DOWNLOADS_OFF), primary = useFile, secondary = close)
        val pack = input.sheetPack ?: v?.catalog?.packs?.firstOrNull { it.state == code }
        if (pack == null) {
            if (v == null) {
                return when (val c = input.catalog) {
                    is CatalogState.Loading, CatalogState.NotLoaded -> SheetUi(code, name, listOf(Texts.LOADING))
                    is CatalogState.Failed -> if (c.problem == CatalogProblem.NO_NETWORK) SheetUi(code, name, listOf(Texts.connectToSee(name)), primary = retry, secondary = useFile)
                    else SheetUi(code, name, listOf(Texts.CANT_LOAD_SHORT), primary = retry, secondary = useFile)
                    else -> SheetUi(code, name, emptyList(), secondary = close)
                }
            }
            if (installed != null) return SheetUi(code, name, installedLines(installed), secondary = close)
            // P25: "Use a file instead" is a text action here, not the main button of a state without a download
            if (status == StateStatus.NEEDS_NEWER_APP) return SheetUi(code, name, listOf(Texts.NEEDS_NEWER_SHEET), actions = listOf(useFile), secondary = close)
            val near = (input.neighbours[code] ?: emptyList()).filter { n -> v.catalog.packs.any { it.state == n } }.map { input.names[it] ?: it }.sorted()
            return SheetUi(code, name, listOfNotNull(Texts.noDownload(name), near.takeIf { it.isNotEmpty() }?.let { Texts.nearby(it) }, Texts.FILE_HINT),
                actions = listOf(useFile), secondary = close)
        }
        if (installed != null && input.sheetKind == SheetKind.STATE && !UpdateRule.isNewer(pack, installed)) {
            return SheetUi(code, name, installedLines(installed), secondary = close)
        }
        val kind = when (input.sheetKind) {
            SheetKind.ADD_HOUSE_NUMBERS -> JobKind.ADD_OPTIONAL
            SheetKind.UPDATE -> JobKind.UPDATE
            SheetKind.STATE -> if (installed != null) JobKind.UPDATE else JobKind.INSTALL
            SheetKind.UPDATE_ALL -> JobKind.UPDATE // not reached: present draws the sheet of all itself
        }
        // the offer drawn at every present: a state that can no longer go alone, or a new state that now needs the others
        if (kind == JobKind.UPDATE && !updatesAlone(offer)) return listChanged(code, Texts.updateTitle(pack.name))
        if (kind == JobKind.INSTALL) {
            when (val add = UpdateRule.adding(pack, listed(input.catalog), input.installed, input.together)) {
                AddOffer.Alone -> Unit
                is AddOffer.WithUpdates -> return addWithUpdatesSheet(code, pack, add.updates, input, v)
                AddOffer.NotThisWeek -> return SheetUi(code, pack.name, listOf(Texts.cantAddThisWeek(pack.name), Texts.OTHER_ROAD_DATA), secondary = close)
            }
        }
        // F70: an update starts with house numbers as the state has them, and its box is that update's alone
        val include = when (kind) {
            JobKind.ADD_OPTIONAL -> true
            JobKind.UPDATE -> input.sheetAddresses ?: (installed != null && keepsHouseNumbers(installed, input.installed))
            JobKind.INSTALL -> input.includeAddresses
        }
        val parts = Space.parts(pack, kind, include)
        val download = pack.manifest.bytes + parts.sumOf { it.transfer.bytes }
        val unpacked = pack.manifest.bytes + parts.sumOf { it.bytes }
        val need = needOf(listOf(PackChoice(pack, kind, include)), input)
        val optional = pack.parts.any { it.optional }
        val lines = mutableListOf<String>()
        val title: String
        var houseNumbers: HouseNumbersUi? = null
        val primaryLabel: String
        val secondary: Action
        when (kind) {
            JobKind.ADD_OPTIONAL -> {
                title = Texts.addHouseNumbersTitle(pack.name)
                lines += Texts.ADD_HOUSE_NUMBERS_TEXT
                lines += Texts.addHouseNumbersSizes(download - pack.manifest.bytes, optionalBytes(pack))
                optionalCredit(pack)?.let { lines += Texts.sources(it) }
                primaryLabel = Texts.ADD
                secondary = Action(Texts.CANCEL, StatesEvent.CloseSheet)
            }
            JobKind.UPDATE -> {
                title = Texts.updateTitle(pack.name)
                lines += Texts.updateIntro(pack.osmSnapshot, installed?.osmSnapshot ?: pack.osmSnapshot)
                lines += Texts.downloadLine(download)
                lines += Texts.keepsWorking(pack.name)
                if (optional) houseNumbers = HouseNumbersUi(include, Texts.HOUSE_NUMBERS, Texts.houseNumbersAdds(pack.optionalDownloadBytes()), optionalCredit(pack)?.let { Texts.sources(it) })
                primaryLabel = Texts.UPDATE
                secondary = Action(Texts.NOT_NOW, StatesEvent.CloseSheet)
            }
            JobKind.INSTALL -> {
                title = pack.name
                lines += Texts.sheetIntro(pack.name, pack.osmSnapshot)
                lines += Texts.downloadLine(download)
                if (optional) houseNumbers = HouseNumbersUi(include, Texts.HOUSE_NUMBERS, Texts.houseNumbersHint(pack.optionalDownloadBytes()), optionalCredit(pack)?.let { Texts.sources(it) })
                primaryLabel = Texts.DOWNLOAD
                secondary = Action(Texts.CANCEL, StatesEvent.CloseSheet)
            }
        }
        return downloadSheet(
            code, title, lines, houseNumbers, need, download, if (kind == JobKind.INSTALL) Texts.onPhoneLine(unpacked, input.freeBytes) else null,
            primaryLabel, secondary, Texts.PRIVACY, input, v,
        )
    }

    /**
     * The end of every download sheet (1.1 step 4): the space line ([room] when there is room), and the main
     * button by the job that runs, the space, the connection; [download] is what the connection line counts.
     */
    private fun downloadSheet(
        code: String, title: String, lines: List<String>, houseNumbers: HouseNumbersUi?, need: Long, download: Long, room: String?,
        primaryLabel: String, secondary: Action, privacy: String, input: StatesInput, v: CatalogView?,
    ): SheetUi {
        val short = need > input.freeBytes
        val other = unfinished(input)
        val connection: String?
        val primary: Action
        var second: Action = secondary
        when {
            other != null -> {
                connection = oneAtATime(other)
                primary = Action(primaryLabel, StatesEvent.Download(false), enabled = false)
            }
            short -> {
                connection = null
                primary = Action(Texts.FREE_UP_SPACE, StatesEvent.FreeUpSpace(need))
                second = Action(Texts.CANCEL, StatesEvent.CloseSheet)
            }
            !input.network.connected -> {
                connection = Texts.OFFLINE_SHEET
                primary = Action(Texts.WHEN_ONLINE, StatesEvent.Download(false))
            }
            !input.network.unmetered -> {
                connection = Texts.mobileData(download)
                primary = Action(Texts.WIFI_ONLY, StatesEvent.Download(false))
                second = Action(Texts.USE_MOBILE_DATA, StatesEvent.Download(true))
            }
            else -> {
                connection = null
                primary = Action(primaryLabel, StatesEvent.Download(false))
            }
        }
        return SheetUi(
            code = code, title = title, lines = lines, houseNumbers = houseNumbers, connectionLine = connection,
            spaceLine = if (short) Texts.needsSpace(need, input.freeBytes) else room,
            primary = primary, secondary = second, creditLine = v?.catalog?.licence?.notice, privacyLine = privacy,
        )
    }

    /**
     * An offer gone while its sheet was open (the sheet of all, or a state's Update sheet that can no longer go alone):
     * nothing to start, under the sheet's own [title] (nothing was downloaded).
     */
    private fun listChanged(code: String, title: String) = SheetUi(code, title, listOf(Texts.LIST_CHANGED), secondary = Action(Texts.CLOSE, StatesEvent.CloseSheet))

    /** The sheet of all the updates, without a house-number box (each state keeps them as it has them). */
    private fun updateAllSheet(input: StatesInput, v: CatalogView?, offer: UpdateOffer): SheetUi {
        val together = offer as? UpdateOffer.Together ?: return listChanged("", Texts.UPDATE_ALL)
        val choices = updateAllChoices(together.updates, input.installed)
        val download = downloadOf(choices)
        val need = needOf(choices, input)
        val lines = listOf(Texts.UPDATED_TOGETHER) +
            choices.map { Texts.updateEach(it.pack.name, it.pack.osmSnapshot, it.pack.downloadBytes(it.includeOptional)) } +
            listOf(Texts.downloadLine(download), Texts.KEEP_WORKING_ALL)
        return downloadSheet(
            "", Texts.updateTitle(Texts.states(choices.map { it.pack.name })), lines, null, need, download,
            Texts.spaceForAll(need, input.freeBytes), Texts.UPDATE_ALL, Action(Texts.NOT_NOW, StatesEvent.CloseSheet), Texts.PRIVACY_ALL, input, v,
        )
    }

    /** A state whose road build is ahead of the phone's, added together with the update of every state on the phone. */
    private fun addWithUpdatesSheet(code: String, pack: CatalogPack, updates: List<PackUpdate>, input: StatesInput, v: CatalogView?): SheetUi {
        val choices = addChoices(pack, input.includeAddresses, updates, input.installed)
        val download = downloadOf(choices)
        val need = needOf(choices, input)
        val updated = updates.map { it.pack.name }
        val lines = listOf(
            Texts.sheetIntro(pack.name, pack.osmSnapshot),
            Texts.olderRoadData(updated),
            Texts.downloadLine(download),
            if (updated.size == 1) Texts.keepsWorking(updated[0]) else Texts.KEEP_WORKING_ALL,
        )
        val box = if (pack.parts.any { it.optional }) {
            HouseNumbersUi(input.includeAddresses, Texts.houseNumbersFor(pack.name), Texts.houseNumbersHint(pack.optionalDownloadBytes()), optionalCredit(pack)?.let { Texts.sources(it) })
        } else null
        return downloadSheet(
            code, Texts.addAndUpdate(pack.name, updated), lines, box, need, download, Texts.spaceForAll(need, input.freeBytes),
            Texts.DOWNLOAD, Action(Texts.CANCEL, StatesEvent.CloseSheet), Texts.PRIVACY_ALL, input, v,
        )
    }

    /**
     * P14: the window of a state on this phone: the row's lines (the first keeps "On this phone", which the
     * row leaves to its heading, P63), "Up to date. List checked ..." when the fetched list has nothing newer
     * and no file of the state is damaged (its note says that one; "The update is waiting for Ohio." when its newer
     * pack is kept back), the house-number line with its action beside it, and the row's actions. Laid out as the row
     * is (P62): Remove apart from the others.
     * Before: the first line, the build date and Close.
     */
    private fun installedSheet(pack: PackInfo, input: StatesInput, v: CatalogView?, offer: UpdateOffer): SheetUi {
        val row = installedRow(pack, input, v, offer)
        val ready = input.catalog as? CatalogState.Ready
        val waits = keptBack(offer, pack)
        val upToDate = when {
            waits != null -> Texts.updateWaits(waits.waitsFor.map { it.name })
            damageLines(pack, input.installed).isNotEmpty() -> null
            row.status == StateStatus.INSTALLED && ready != null && ready.view.catalog.packs.any { it.id == pack.packId } -> Texts.upToDate(Texts.date(ready.view.checkedAtMs, input.zone))
            else -> null
        }
        val lines = listOfNotNull(
            Texts.installedLine(pack.osmSnapshot, pack.bytesOnDisk),
            row.line.takeIf { row.status != StateStatus.INSTALLED }, // "Update available · ..." or the job's "Downloading · 43 %"
            row.builtLine, upToDate,
        ) + (row.note?.split("\n") ?: emptyList())
        return SheetUi(pack.state, pack.name, lines, actions = row.actions, houseNumbersLine = row.houseNumbersLine,
            houseNumbersAction = row.houseNumbersAction, secondary = Action(Texts.CLOSE, StatesEvent.CloseSheet))
    }

    private fun fileSheet(f: FileChoice, input: StatesInput): SheetUi {
        val other = unfinished(input)
        return SheetUi(
            code = "", title = f.name,
            lines = listOf(Texts.fromFile(f.fileName, f.snapshot), Texts.fileNeeds(f.neededBytes - if (input.includeAddresses) 0 else (f.addressesBytes ?: 0), input.freeBytes)) + f.problems,
            houseNumbers = f.addressesBytes?.let { HouseNumbersUi(input.includeAddresses, Texts.HOUSE_NUMBERS, Texts.houseNumbersHint(it), null) },
            connectionLine = other?.let { oneAtATime(it) },
            primary = Action(Texts.INSTALL, StatesEvent.InstallFile, enabled = f.problems.isEmpty() && other == null && input.install !is InstallStatus.Running),
            secondary = Action(Texts.CANCEL, StatesEvent.CloseSheet),
        )
    }

    private fun dialog(input: StatesInput): DialogUi? {
        return when (val d = input.dialog) {
            null -> null
            // F68: the question goes when the job can no longer be cancelled (it finished behind it)
            Dialog.CancelJob -> input.job?.takeIf { cancellable(it.phase) }?.let { j ->
                // F70: cancelling an update (or added house numbers) keeps those states as they are
                val kept = j.members.filter { it.kind == JobKind.UPDATE || it.kind == JobKind.ADD_OPTIONAL }.map { it.name }
                val stays = when (kept.size) {
                    0 -> ""
                    1 -> " " + Texts.staysAsItIs(kept[0])
                    else -> " " + Texts.stayAsTheyAre(Texts.states(kept))
                }
                DialogUi(
                    if (kept.size == j.members.size) Texts.stopUpdating(jobName(j)) else Texts.stopDownloading(jobName(j)),
                    Texts.deletedSoFar(j.progress.doneBytes) + stays,
                    Action(Texts.STOP_AND_DELETE, StatesEvent.ConfirmCancel, destructive = true), Action(Texts.KEEP_DOWNLOADING, StatesEvent.CloseDialog),
                )
            }
            // P62: the confirm buttons of what deletes are red; Remove says what it frees
            is Dialog.Remove -> DialogUi(
                Texts.removeTitle(packName(d.packId, input)), Texts.removeText(input.installed.packs.firstOrNull { it.packId == d.packId }?.bytesOnDisk),
                Action(Texts.REMOVE, StatesEvent.ConfirmRemove(d.packId), destructive = true), Action(Texts.KEEP, StatesEvent.CloseDialog),
            )
            is Dialog.RemoveHouseNumbers -> {
                val frees = input.installed.packs.firstOrNull { it.packId == d.packId }?.let { p ->
                    (view(input.catalog)?.catalog?.packs?.firstOrNull { it.id == p.packId }?.let { optionalBytes(it) })
                } ?: 0L
                DialogUi(Texts.removeHouseNumbersTitle(packName(d.packId, input)), Texts.removeHouseNumbersText(frees), Action(Texts.REMOVE, StatesEvent.ConfirmRemoveHouseNumbers(d.packId), destructive = true), Action(Texts.KEEP, StatesEvent.CloseDialog))
            }
            is Dialog.Details -> DialogUi(Texts.DETAILS, d.text, Action(Texts.OK, StatesEvent.CloseDialog), null)
        }
    }

    /** The progress view (1.1 step 5) and the texts of 1.4 in it. */
    fun jobUi(job: DownloadJob, input: StatesInput): JobUi {
        val name = jobName(job)
        val done = job.progress.doneBytes
        val total = job.progress.totalBytes
        val pause = Action(Texts.PAUSE, StatesEvent.Pause)
        val cancel = Action(Texts.CANCEL, StatesEvent.Cancel)
        val cont = Action(Texts.CONTINUE, StatesEvent.Continue)
        val title = when (job.kind) {
            JobKind.ADD_OPTIONAL -> Texts.addingHouseNumbers(name)
            else -> Texts.downloading(name)
        }
        val notif = if (input.notificationsOff) Texts.NOTIFICATIONS_OFF else null
        val notifAction = if (input.notificationsOff) Action(Texts.TURN_ON, StatesEvent.TurnOnNotifications) else null
        val keepOpen = if (input.serviceRefused) Texts.KEEP_OPEN_DOWNLOAD else null
        val message = if (input.switched) Texts.switched(name) else null
        fun moving(line: String, progress: Float?) = JobUi(title, line, Texts.KEEPS_GOING, progress, listOf(pause, cancel), notif, notifAction, keepOpen, message)
        return when (job.phase) {
            JobPhase.CHECKING -> moving(if (input.continuing) Texts.CONTINUING else Texts.GETTING_READY, null)
            JobPhase.DOWNLOADING -> if (input.continuing) moving(Texts.CONTINUING, fraction(job)) else {
                val speed = job.progress.bytesPerSecond
                val eta = if (speed != null && speed > 0) {
                    val s = (total - done).toDouble() / speed
                    if (s < 60) Texts.LESS_THAN_A_MINUTE else Texts.left(input.units.duration(s))
                } else ""
                moving(Texts.ofTotal(done, total) + eta, fraction(job))
            }
            JobPhase.UNPACKING -> moving(
                when (job.progress.part) {
                    "search" -> Texts.UNPACKING_SEARCH
                    "addresses" -> Texts.UNPACKING_HOUSE_NUMBERS
                    else -> Texts.UNPACKING_ROUTING
                },
                fraction(job),
            )
            JobPhase.READY, JobPhase.INSTALLING -> JobUi(
                Texts.installing(name),
                when (job.installStep) {
                    InstallStep.MERGING_ROUTING -> Texts.COMBINING
                    InstallStep.FINISHING -> Texts.FINISHING
                    else -> Texts.CHECKING_FILES
                },
                null, fraction(job), emptyList(), notif, notifAction, keepOpen, message,
            )
            JobPhase.WAITING -> when (job.wait) {
                WaitReason.NOT_UNMETERED -> JobUi(Texts.WAITING_WIFI, Texts.waitingWifiLine(done, total), null, fraction(job),
                    listOf(Action(Texts.USE_MOBILE_DATA, StatesEvent.UseMobileData), cancel), notif, notifAction, keepOpen, message)
                WaitReason.NO_NETWORK -> JobUi(Texts.WAITING_CONNECTION, Texts.waitingConnectionLine(done, total), null, fraction(job), listOf(pause, cancel), notif, notifAction, keepOpen, message)
                WaitReason.RETRYING -> JobUi(Texts.CONNECTION_LOST, Texts.TRYING_AGAIN, null, fraction(job), listOf(pause, cancel), notif, notifAction, keepOpen, message)
                WaitReason.TRIP_IN_PROGRESS, WaitReason.INSTALLER_BUSY, null -> downloaded(job).let { (t, line) ->
                    JobUi(t, line, null, 1f, listOf(cancel), notif, notifAction, keepOpen, message)
                }
            }
            JobPhase.PAUSED -> when (job.pause) {
                PauseReason.NO_SPACE -> JobUi(Texts.NOT_ENOUGH_SPACE,
                    (job.needBytes ?: 0).let { need -> (job.freeBytes ?: input.freeBytes).let { free -> if (several(job)) Texts.needFree(name, need, free) else Texts.needsFree(name, need, free) } },
                    null, fraction(job),
                    listOf(Action(Texts.FREE_UP_SPACE, StatesEvent.FreeUpSpace(job.needBytes ?: 0L)), cont, cancel))
                PauseReason.SERVER_UNREACHABLE -> JobUi(Texts.UNREACHABLE, Texts.progressKept(done, total), null, fraction(job), listOf(cont, cancel))
                PauseReason.CLOCK -> JobUi(Texts.DOWNLOAD_PAUSED, Texts.CLOCK_DOWNLOAD, null, fraction(job), listOf(cont, cancel))
                PauseReason.KEEPS_STOPPING -> JobUi(Texts.DOWNLOAD_PAUSED, Texts.closedTwice(name), null, fraction(job), listOf(cont, cancel))
                PauseReason.DAMAGED -> JobUi(Texts.DOWNLOAD_STOPPED, Texts.damaged(name), null, fraction(job), listOf(Action(Texts.TRY_AGAIN, StatesEvent.Continue), cancel))
                PauseReason.BAD_RESPONSE -> JobUi(Texts.DOWNLOAD_PAUSED, Texts.BAD_RESPONSE, null, fraction(job), listOf(cont, cancel))
                PauseReason.APP_ENDED -> moving(Texts.CONTINUING, fraction(job))
                else -> JobUi(Texts.DOWNLOAD_PAUSED, Texts.progressKept(done, total), null, fraction(job), listOf(cont, cancel), notif, notifAction)
            }
            // A failed job shows no progress bar (an empty progress was drawn as a moving, indeterminate bar).
            JobPhase.FAILED -> {
                val (t, line) = failed(job)
                val ok = Action(Texts.OK, StatesEvent.Dismiss)
                val actions = when (job.fail) {
                    FailReason.REJECTED -> listOfNotNull(job.detail?.let { Action(Texts.DETAILS, StatesEvent.Details(DetailsOf.JOB)) }, ok)
                    FailReason.NEEDS_NEWER_APP, null -> listOf(Action(Texts.USE_FILE, StatesEvent.UseFile), ok)
                    FailReason.NO_LONGER_OFFERED, FailReason.LIST_MISMATCH, FailReason.OTHER_ROAD_BUILD -> listOf(Action(Texts.CHECK_AGAIN, StatesEvent.CheckAgain), ok)
                }
                JobUi(t, line, null, null, actions, bar = false)
            }
            JobPhase.DONE -> JobUi(if (readyNames(job).isNotEmpty()) Texts.readyAll(name) else Texts.ready(job.name), "", null, 1f, emptyList())
        }
    }

    /** A downloaded job held by a trip or another install (WAITING): title and line, for the card and the notification. */
    private fun downloaded(job: DownloadJob): Pair<String, String> {
        val trip = job.wait == WaitReason.TRIP_IN_PROGRESS
        return if (several(job)) Texts.downloadedAll(jobName(job)) to (if (trip) Texts.AFTER_TRIP_ALL else Texts.AFTER_OTHER_INSTALL_ALL)
        else Texts.downloaded(job.name) to (if (trip) Texts.AFTER_TRIP else Texts.AFTER_OTHER_INSTALL)
    }

    /**
     * A failed job's title and line (1.4); the notification's title is the card's. A job
     * that ended on the road build goes by its kind: one that adds a state cannot be added this week ([DownloadJob.waitsFor]
     * then names the phone's own states); an update waits for the states it names.
     */
    private fun failed(job: DownloadJob): Pair<String, String> {
        val name = jobName(job)
        return when (job.fail) {
            FailReason.NO_LONGER_OFFERED -> (if (several(job)) Texts.DOWNLOAD_FAILED else Texts.noLongerOffered(name)) to Texts.LIST_CHANGED
            FailReason.LIST_MISMATCH -> Texts.DOWNLOAD_FAILED to Texts.disagree(name)
            FailReason.REJECTED -> Texts.cantInstall(name) to Texts.NOTHING_CHANGED
            FailReason.OTHER_ROAD_BUILD -> when {
                job.kind == JobKind.INSTALL -> Texts.cantAddTitle(job.name) to Texts.OTHER_ROAD_DATA
                job.waitsFor.isNotEmpty() -> Texts.updateWaitsTitle(job.waitsFor) to Texts.updateWaitsWhy(job.waitsFor)
                else -> Texts.UPDATE_WAITS_TITLE to Texts.UPDATE_WAITS_WHY
            }
            FailReason.NEEDS_NEWER_APP, null -> Texts.DOWNLOAD_FAILED to Texts.NEEDS_NEWER_SHEET
        }
    }

    /**
     * The map chip (1.5): its text, the description for TalkBack, and the end of the text kept whole on a narrow
     * chip ("" for none); null with a state installed and no job. The text counts a job of three states or more
     * ([Texts.chipStates]); the description names them as the card does.
     */
    fun chip(job: DownloadJob?, installed: InstalledSet): Triple<String, String, String>? {
        if (job == null || job.phase == JobPhase.DONE) {
            return if (installed.packs.isEmpty()) Triple(Texts.CHIP_CHOOSE, Texts.chipDescription(Texts.CHIP_CHOOSE), "") else null
        }
        val p = Texts.percent(job.progress.doneBytes, job.progress.totalBytes)
        // the chip's words and their end for the job named [name]
        fun said(name: String): Pair<String, String> = when {
            // a job that ended on the road build: its card's title
            job.phase == JobPhase.FAILED -> (if (job.fail == FailReason.OTHER_ROAD_BUILD) failed(job).first else if (several(job)) Texts.chipFailedAll(name) else Texts.chipFailed(name)) to ""
            job.phase == JobPhase.INSTALLING || job.phase == JobPhase.READY -> Texts.chipInstalling(name) to ""
            job.phase == JobPhase.PAUSED && job.pause != PauseReason.APP_ENDED -> Texts.chipPaused(name) to ""
            job.phase == JobPhase.WAITING && job.wait == WaitReason.NOT_UNMETERED -> Texts.chipWaitingWifi(name) to ""
            job.phase == JobPhase.WAITING && (job.wait == WaitReason.TRIP_IN_PROGRESS || job.wait == WaitReason.INSTALLER_BUSY) -> Texts.chipInstalling(name) to ""
            else -> Texts.chipDownloading(name, p) to Texts.chipPercent(p)
        }
        val (text, end) = said(if (several(job)) Texts.chipStates(job.members.map { it.name }) else job.name)
        return Triple(text, Texts.chipDescription(said(jobName(job)).first), end)
    }

    /** The download notification (1.1 step 7, 1.4): title, text, progress 0..100 (null = none, -1 = indeterminate), ongoing, actions. */
    data class NotificationUi(val title: String, val text: String, val progress: Int?, val ongoing: Boolean, val pause: Boolean, val useMobileData: Boolean, val opensMap: Boolean)

    fun notification(job: DownloadJob): NotificationUi {
        val name = jobName(job)
        val p = Texts.percent(job.progress.doneBytes, job.progress.totalBytes)
        val ofTotal = Texts.ofTotal(job.progress.doneBytes, job.progress.totalBytes)
        return when (job.phase) {
            JobPhase.CHECKING -> NotificationUi(Texts.downloading(name), Texts.GETTING_READY, -1, true, pause = true, useMobileData = false, opensMap = false)
            JobPhase.DOWNLOADING, JobPhase.UNPACKING -> NotificationUi(if (job.kind == JobKind.ADD_OPTIONAL) Texts.addingHouseNumbers(name) else Texts.downloading(name), ofTotal, p, true, pause = true, useMobileData = false, opensMap = false)
            JobPhase.READY, JobPhase.INSTALLING -> NotificationUi(Texts.installing(name), Texts.CHECKING_FILES, -1, true, pause = false, useMobileData = false, opensMap = false)
            JobPhase.WAITING -> when (job.wait) {
                WaitReason.NOT_UNMETERED -> NotificationUi(Texts.WAITING_WIFI, Texts.waitingWifiLine(job.progress.doneBytes, job.progress.totalBytes), p, true, pause = true, useMobileData = true, opensMap = false)
                WaitReason.NO_NETWORK -> NotificationUi(Texts.WAITING_CONNECTION, Texts.waitingConnectionLine(job.progress.doneBytes, job.progress.totalBytes), p, true, pause = true, useMobileData = false, opensMap = false)
                WaitReason.RETRYING -> NotificationUi(Texts.CONNECTION_LOST, Texts.TRYING_AGAIN, p, true, pause = true, useMobileData = false, opensMap = false)
                WaitReason.TRIP_IN_PROGRESS, WaitReason.INSTALLER_BUSY, null -> downloaded(job).let { (t, line) ->
                    NotificationUi(t, line, null, false, pause = false, useMobileData = false, opensMap = false)
                }
            }
            JobPhase.PAUSED -> NotificationUi(
                Texts.DOWNLOAD_PAUSED.takeIf { job.pause == PauseReason.NO_SPACE || job.pause == PauseReason.SERVER_UNREACHABLE || job.pause == PauseReason.SYSTEM_STOPPED } ?: Texts.pausedPercent(p),
                when (job.pause) {
                    PauseReason.NO_SPACE -> Texts.NO_SPACE_NOTIFICATION
                    PauseReason.SERVER_UNREACHABLE -> Texts.UNREACHABLE_NOTIFICATION
                    else -> Texts.OPEN_TO_CONTINUE
                },
                null, false, pause = false, useMobileData = false, opensMap = false,
            )
            // F71: nothing to continue
            JobPhase.FAILED -> NotificationUi(failed(job).first, Texts.OPEN_TO_SEE, null, false, pause = false, useMobileData = false, opensMap = false)
            JobPhase.DONE -> NotificationUi(if (readyNames(job).isNotEmpty()) Texts.readyNotificationAll(name) else Texts.readyNotification(job.name), Texts.TAP_TO_OPEN_MAP, null, false,
                pause = false, useMobileData = false, opensMap = true)
        }
    }
}
