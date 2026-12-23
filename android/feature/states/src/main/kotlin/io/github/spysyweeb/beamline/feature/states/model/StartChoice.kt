package io.github.spysyweeb.beamline.feature.states.model

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.download.AddOffer
import io.github.spysyweeb.beamline.download.CatalogPack
import io.github.spysyweeb.beamline.download.JobKind
import io.github.spysyweeb.beamline.download.PackChoice
import io.github.spysyweeb.beamline.download.PackUpdate
import io.github.spysyweeb.beamline.download.UpdateOffer
import io.github.spysyweeb.beamline.download.UpdateRule
import java.io.File

/** What the open sheet's main button starts: nothing, one state, or several states in one job (DownloadEngine.startAll). */
internal sealed interface StartChoice {
    data object None : StartChoice
    data class One(val pack: CatalogPack, val kind: JobKind, val includeOptional: Boolean) : StartChoice
    data class Several(val packs: List<PackChoice>) : StartChoice
}

/**
 * Whether an update of [pack] brings house numbers: when the state has them, and when their file is damaged. The
 * pack then has no usable file although the driver did not leave it out, and the installer names the state's folder
 * among the issues of [installed]. A pack built without house numbers and without damage has no issue: its update leaves them out.
 */
internal fun keepsHouseNumbers(pack: PackInfo, installed: InstalledSet): Boolean =
    pack.addressesFile != null || (!pack.addressesSkipped && installed.issues.any { it.folder == File(pack.folder).name })

/** Update all: every update of the states of [installed], each keeping house numbers as it has them ([keepsHouseNumbers]). */
internal fun updateAllChoices(updates: List<PackUpdate>, installed: InstalledSet): List<PackChoice> =
    updates.map { PackChoice(it.entry, JobKind.UPDATE, keepsHouseNumbers(it.pack, installed)) }

/** A state added with the updates it needs: the new state first, with [includeAddresses], then the updates as [updateAllChoices]. */
internal fun addChoices(entry: CatalogPack, includeAddresses: Boolean, updates: List<PackUpdate>, installed: InstalledSet): List<PackChoice> =
    listOf(PackChoice(entry, JobKind.INSTALL, includeAddresses)) + updateAllChoices(updates, installed)

/** A state can still be updated by its own Update sheet: none is kept back, and the states need not go together. */
internal fun updatesAlone(offer: UpdateOffer): Boolean =
    offer !is UpdateOffer.Waits && !(offer is UpdateOffer.Together && !offer.alsoAlone)

/**
 * The engine call [choice] makes, with the sheet's one metered choice: [start] (DownloadEngine.start) for one state,
 * [startAll] (DownloadEngine.startAll) for several; null for none. It is made later, on the engine's thread.
 */
internal fun <R> startCall(
    choice: StartChoice, allowMetered: Boolean, firstRun: Boolean,
    start: (CatalogPack, JobKind, Boolean, Boolean, Boolean) -> R, startAll: (List<PackChoice>, Boolean) -> R,
): (() -> R)? = when (choice) {
    StartChoice.None -> null
    is StartChoice.One -> { -> start(choice.pack, choice.kind, choice.includeOptional, allowMetered, firstRun) }
    is StartChoice.Several -> { -> startAll(choice.packs, allowMetered) }
}

/**
 * [packs]: the list the open sheet is drawn from (StatesPresenter.listed). [includeAddresses]: the house-number setting.
 * The rules of the sheets, in order: the sheet of all; the sheet's entry (none: nothing); a new state alone, with the
 * updates it needs, or not this week; an update only while the state can go alone; house numbers added.
 */
internal fun startChoice(
    sheetKind: SheetKind, selected: String?, sheetPack: CatalogPack?, sheetAddresses: Boolean?,
    packs: List<CatalogPack>, installed: InstalledSet, together: Boolean, includeAddresses: Boolean,
): StartChoice {
    // decided before any entry is looked up: the sheet of all has none, and a selection left from before is not its own
    if (sheetKind == SheetKind.UPDATE_ALL) {
        val offer = UpdateRule.updates(packs, installed, together)
        return if (offer is UpdateOffer.Together) StartChoice.Several(updateAllChoices(offer.updates, installed)) else StartChoice.None
    }
    val entry = sheetPack ?: selected?.let { code -> packs.firstOrNull { it.state == code } } ?: return StartChoice.None
    val inst = installed.packs.firstOrNull { it.packId == entry.id }
    val kind = when (sheetKind) {
        SheetKind.ADD_HOUSE_NUMBERS -> JobKind.ADD_OPTIONAL
        SheetKind.UPDATE, SheetKind.UPDATE_ALL -> JobKind.UPDATE
        SheetKind.STATE -> if (inst != null) JobKind.UPDATE else JobKind.INSTALL
    }
    return when (kind) {
        JobKind.ADD_OPTIONAL -> StartChoice.One(entry, kind, true)
        // F70: as the state has them, or this sheet's box
        JobKind.UPDATE -> if (updatesAlone(UpdateRule.updates(packs, installed, together))) StartChoice.One(entry, kind, sheetAddresses ?: (inst != null && keepsHouseNumbers(inst, installed))) else StartChoice.None
        JobKind.INSTALL -> when (val add = UpdateRule.adding(entry, packs, installed, together)) {
            AddOffer.Alone -> StartChoice.One(entry, kind, includeAddresses)
            is AddOffer.WithUpdates -> StartChoice.Several(addChoices(entry, includeAddresses, add.updates, installed))
            AddOffer.NotThisWeek -> StartChoice.None
        }
    }
}
