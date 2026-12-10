// FILE: core/download/src/main/kotlin/io/github/spysyweeb/beamline/download/UpdateRule.kt
package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo

/** An installed pack and the newer entry of the list. */
data class PackUpdate(val pack: PackInfo, val entry: CatalogPack)

/** What the list offers the states on this phone (section 1.3). */
sealed interface UpdateOffer {
    /** Nothing newer. */
    data object None : UpdateOffer

    /** Each of [updates] alone, by the Update sheet of 1.3: one state has a newer pack, or the installer takes one folder at a time. */
    data class Alone(val updates: List<PackUpdate>) : UpdateOffer

    /**
     * Two or more states with a newer pack, updated in one job (DownloadEngine.startAll); sorted by name.
     * [alsoAlone]: the newer packs are of the phone's own road build, so each state can still be updated
     * alone, as before; false: only together (another road build, or the list names none).
     */
    data class Together(val updates: List<PackUpdate>, val alsoAlone: Boolean) : UpdateOffer

    /** Newer packs exist ([held]) but none is offered: [waitsFor] (sorted by name) have no pack of the others' road build yet. */
    data class Waits(val waitsFor: List<PackInfo>, val held: List<PackUpdate>) : UpdateOffer
}

/** What Download starts for a state that is not on this phone. */
sealed interface AddOffer {
    /** The state alone, as before. */
    data object Alone : AddOffer

    /** The state and, in the same job, the newer pack of every state on this phone (sorted by name). */
    data class WithUpdates(val updates: List<PackUpdate>) : AddOffer

    /** Its road build is not the phone's, and the phone's states cannot move to it now: no download. */
    data object NotThisWeek : AddOffer
}

/** One pack of a job for [UpdateRule.waitsFor]; [build] is null when neither its manifest.json nor its entry names one. */
data class MemberBuild(val name: String, val packVersion: Long, val build: String?)

/**
 * Which states are updated, alone or together, and what adding a state takes: one rule for the States
 * screen and the engine. The routing set of a phone holds packs of one road build (graph_build), so a
 * state moves to another build only together with every other state in the set. A build is unknown
 * when a list entry does not carry graph_build (a list written before the key existed).
 */
object UpdateRule {
    /** A catalog entry newer than the installed pack (1.3): a higher pack_version; for a pack without one, a later osm_snapshot. */
    fun isNewer(entry: CatalogPack, pack: PackInfo): Boolean =
        pack.packVersion?.let { entry.packVersion > it } ?: (entry.osmSnapshot > pack.osmSnapshot)

    /**
     * [packs]: the list's usable entries. [together]: the installer takes several folders in one change
     * (PackHandoff.several); false gives what the app did before, every newer pack alone.
     */
    fun updates(packs: List<CatalogPack>, installed: InstalledSet, together: Boolean): UpdateOffer {
        val newer = installed.packs.mapNotNull { p ->
            packs.firstOrNull { it.state == p.state && it.id == p.packId }?.takeIf { isNewer(it, p) }?.let { PackUpdate(p, it) }
        }.sortedBy { it.pack.name }
        if (newer.isEmpty()) return UpdateOffer.None
        if (!together) return UpdateOffer.Alone(newer)
        // the build the phone would move to: that of the newest entry that names one
        val target = newer.filter { it.entry.graphBuild != null }.maxByOrNull { it.entry.packVersion }?.entry?.graphBuild
        val phone = installed.routing?.graphBuild
        val waits = if (target == null) emptyList() else installed.packs.filter { p ->
            val u = newer.firstOrNull { it.pack.packId == p.packId }
            // a newer pack of another build, or of none named beside one that is: not the others' build;
            // nothing newer: what it has must be the target already
            if (u != null) u.entry.graphBuild != target else p.inRoutingSet && phone != null && phone != target
        }.sortedBy { it.name }
        return when {
            waits.isNotEmpty() -> UpdateOffer.Waits(waits, newer)
            newer.size == 1 -> UpdateOffer.Alone(newer)
            // no state waits, so every newer entry names the target: on the phone's own build each could go alone
            else -> UpdateOffer.Together(newer, alsoAlone = target != null && target == phone)
        }
    }

    /**
     * [entry]: the list's entry of a state that is not on this phone. An unknown build is offered alone,
     * and so is every state when [together] is false (what the app did before): the engine looks at
     * CHECKING and refuses a mixed build before any part is fetched.
     */
    fun adding(entry: CatalogPack, packs: List<CatalogPack>, installed: InstalledSet, together: Boolean): AddOffer {
        val phone = installed.routing?.graphBuild
        val build = entry.graphBuild
        val beside = installed.packs.filter { it.inRoutingSet }
        if (!together || beside.isEmpty() || phone == null || build == null || build == phone) return AddOffer.Alone
        val updates = beside.map { p ->
            packs.firstOrNull { it.state == p.state && it.id == p.packId && it.graphBuild == build && isNewer(it, p) }?.let { PackUpdate(p, it) }
        }
        return if (updates.all { it != null }) AddOffer.WithUpdates(updates.filterNotNull().sortedBy { it.pack.name }) else AddOffer.NotThisWeek
    }

    /**
     * The engine's check at CHECKING, before any part is fetched, and again before the hand-off.
     * [members]: the job's packs; [phone]: the road build of the installed routing set, null without one;
     * [rest]: the names of the installed states in that set that the job does not replace. Returns the
     * names the job would have to wait for, sorted; empty when the builds allow the install (a pack
     * of unknown build is let through: the installer decides, as before).
     */
    fun waitsFor(members: List<MemberBuild>, phone: String?, rest: List<String>): List<String> {
        val known = members.filter { it.build != null }
        val target = known.maxByOrNull { it.packVersion }?.build ?: return emptyList()
        val behind = known.filter { it.build != target }.map { it.name }
        if (behind.isNotEmpty()) return behind.sorted()
        return if (phone != null && phone != target) rest.sorted() else emptyList()
    }
}
