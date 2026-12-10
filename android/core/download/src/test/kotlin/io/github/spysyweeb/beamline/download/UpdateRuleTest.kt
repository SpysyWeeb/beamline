package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.data.RoutingSet
import io.github.spysyweeb.beamline.api.model.Bounds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * UpdateRule (docs/architecture-downloads.md 6.3): which states are updated, alone or together, what
 * adding a state takes, and the engine's check of the road builds. Every case fixes the pack_version
 * of each entry, so the newest entry, and with it the build the phone would move to, is never in doubt.
 */
class UpdateRuleTest {

    // ------------------------------------------------------------------ fixtures

    private val names = mapOf("PA" to "Pennsylvania", "OH" to "Ohio", "NY" to "New York")

    /** An installed pack of [state] at [version] (null: a pack without a pack_version). */
    private fun pack(state: String, version: Long? = INSTALLED, snapshot: String = "2026-11-14", inRoutingSet: Boolean = true): PackInfo {
        val id = "us-${state.lowercase()}"
        return PackInfo(
            packId = id, name = names.getValue(state), state = state, osmSnapshot = snapshot, bounds = Bounds(-80.5, 39.7, -74.7, 42.5),
            attribution = "© OpenStreetMap contributors", folder = "/packs/$id", mapFile = "/packs/$id/map.pmtiles", mapMinZoom = 0, mapMaxZoom = 14,
            searchFile = null, addressesFile = null, addressesSkipped = true, searchProblem = null, searchRankingSha256 = null,
            inRoutingSet = inRoutingSet, verified = true, bytesOnDisk = 1, packVersion = version,
        )
    }

    /** The phone: [packs] with a routing set of [build] (null: no routing set). */
    private fun phone(vararg packs: PackInfo, build: String? = P) = InstalledSet(
        scanned = true,
        packs = packs.toList(),
        routing = build?.let { b -> RoutingSet("/routing/valhalla.json", b, "3.5.1", packs.filter { it.inRoutingSet }.map { it.state }, emptySet()) },
    )

    /** The list's entry of [state] at [version], cut from road build [build] (null: the entry does not say). */
    private fun entry(state: String, version: Long, build: String?, snapshot: String = "2026-12-01"): CatalogPack {
        val id = "us-${state.lowercase()}"
        return CatalogPack(
            id = id, state = state, name = names.getValue(state), packVersion = version, manifestVersion = 3, osmSnapshot = snapshot,
            credit = "© OpenStreetMap contributors", bounds = Bounds(-80.5, 39.7, -74.7, 42.5),
            manifest = TransferFile("../$id-$version/manifest.json", "identity", 2_000, "0".repeat(64)),
            parts = emptyList(),
            graphBuild = build,
        )
    }

    private fun updates(vararg u: Pair<PackInfo, CatalogPack>) = u.map { PackUpdate(it.first, it.second) }

    private val pa = pack("PA")
    private val oh = pack("OH")
    private val ny = pack("NY")

    // ------------------------------------------------------------------ isNewer

    @Test
    fun aHigherPackVersionIsNewer() {
        assertTrue(UpdateRule.isNewer(entry("PA", NEWER, T), pa))
        assertFalse(UpdateRule.isNewer(entry("PA", INSTALLED, T), pa))
        assertFalse(UpdateRule.isNewer(entry("PA", 202611010600, T), pa))
        // the version decides, not the map date
        assertFalse(UpdateRule.isNewer(entry("PA", INSTALLED, T, snapshot = "2026-12-01"), pa))
    }

    @Test
    fun aPackWithoutAPackVersionIsComparedByItsMapDate() {
        val old = pack("PA", version = null, snapshot = "2026-11-14")
        assertTrue(UpdateRule.isNewer(entry("PA", NEWER, T, snapshot = "2026-12-01"), old))
        assertFalse(UpdateRule.isNewer(entry("PA", NEWER, T, snapshot = "2026-11-14"), old))
        assertFalse(UpdateRule.isNewer(entry("PA", NEWER, T, snapshot = "2026-11-01"), old))
    }

    // ------------------------------------------------------------------ updates

    @Test
    fun nothingNewerIsNone() {
        val list = listOf(entry("PA", INSTALLED, P), entry("OH", INSTALLED, P))
        assertEquals(UpdateOffer.None, UpdateRule.updates(list, phone(pa, oh), together = true))
    }

    @Test
    fun oneStateWithANewerPackIsAloneWhateverItsBuild() {
        for (build in listOf(P, T, null)) {
            val list = listOf(entry("PA", NEWER, build))
            assertEquals(UpdateOffer.Alone(updates(pa to list[0])), UpdateRule.updates(list, phone(pa), together = true), "build $build")
        }
    }

    @Test
    fun twoStatesNewerOnAnotherBuildGoTogetherOnly() {
        val list = listOf(entry("PA", NEWER, T), entry("OH", NEWER, T))
        assertEquals(
            UpdateOffer.Together(updates(oh to list[1], pa to list[0]), alsoAlone = false),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun twoStatesNewerOnThePhonesOwnBuildGoTogetherOrAlone() {
        val list = listOf(entry("PA", NEWER, P), entry("OH", NEWER, P))
        assertEquals(
            UpdateOffer.Together(updates(oh to list[1], pa to list[0]), alsoAlone = true),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun oneStateNewerOnThePhonesOwnBuildBesideOneWithNothingNewerIsAlone() {
        val list = listOf(entry("PA", NEWER, P), entry("OH", INSTALLED, P))
        assertEquals(UpdateOffer.Alone(updates(pa to list[0])), UpdateRule.updates(list, phone(pa, oh), together = true))
    }

    @Test
    fun oneStateNewerOnAnotherBuildWaitsForTheStateWithNothingNewer() {
        val list = listOf(entry("PA", NEWER, T), entry("OH", INSTALLED, P))
        assertEquals(UpdateOffer.Waits(listOf(oh), updates(pa to list[0])), UpdateRule.updates(list, phone(pa, oh), together = true))
    }

    @Test
    fun aNewerPackOfAnotherBuildThanTheNewestEntryWaits() {
        // Pennsylvania's entry is the newest: its build is the one the phone would move to
        val list = listOf(entry("PA", NEWER, T), entry("OH", OLDER_NEWER, X))
        assertEquals(
            UpdateOffer.Waits(listOf(oh), updates(oh to list[1], pa to list[0])),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun theNewestEntryDecidesTheBuildSoTheOtherStateWaits() {
        // Ohio's entry is the newest: its build is the one the phone would move to
        val list = listOf(entry("PA", OLDER_NEWER, T), entry("OH", NEWER, X))
        assertEquals(
            UpdateOffer.Waits(listOf(pa), updates(oh to list[1], pa to list[0])),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun aNewerPackWithoutABuildBesideOneWithABuildWaits() {
        val list = listOf(entry("PA", NEWER, T), entry("OH", NEWER, null))
        assertEquals(
            UpdateOffer.Waits(listOf(oh), updates(oh to list[1], pa to list[0])),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun newerPacksWithoutAnyBuildGoTogetherOnly() {
        val list = listOf(entry("PA", NEWER, null), entry("OH", NEWER, null))
        assertEquals(
            UpdateOffer.Together(updates(oh to list[1], pa to list[0]), alsoAlone = false),
            UpdateRule.updates(list, phone(pa, oh), together = true),
        )
    }

    @Test
    fun aThirdStateWithNothingNewerStaysBesideAnUpdateOnThePhonesOwnBuild() {
        val list = listOf(entry("PA", NEWER, P), entry("OH", NEWER, P), entry("NY", INSTALLED, P))
        assertEquals(
            UpdateOffer.Together(updates(oh to list[1], pa to list[0]), alsoAlone = true),
            UpdateRule.updates(list, phone(pa, oh, ny), together = true),
        )
    }

    @Test
    fun aThirdStateWithNothingNewerHoldsBackAnUpdateToAnotherBuild() {
        val list = listOf(entry("PA", NEWER, T), entry("OH", NEWER, T), entry("NY", INSTALLED, P))
        assertEquals(
            UpdateOffer.Waits(listOf(ny), updates(oh to list[1], pa to list[0])),
            UpdateRule.updates(list, phone(pa, oh, ny), together = true),
        )
    }

    @Test
    fun twoWaitingStatesAreNamedInAlphabeticalOrder() {
        // installed in the order Pennsylvania, Ohio, New York; Ohio and New York have nothing of the new build
        val list = listOf(entry("PA", NEWER, T), entry("OH", INSTALLED, P), entry("NY", INSTALLED, P))
        assertEquals(UpdateOffer.Waits(listOf(ny, oh), updates(pa to list[0])), UpdateRule.updates(list, phone(pa, oh, ny), together = true))
    }

    @Test
    fun aStateOutsideTheRoutingSetDoesNotHoldBackAnUpdateToAnotherBuild() {
        val nyOutside = pack("NY", inRoutingSet = false)
        val list = listOf(entry("PA", NEWER, T), entry("NY", INSTALLED, P))
        assertEquals(UpdateOffer.Alone(updates(pa to list[0])), UpdateRule.updates(list, phone(pa, nyOutside), together = true))
    }

    @Test
    fun aStateMissingFromTheListHoldsBackOnlyAnUpdateToAnotherBuild() {
        // Ohio is on the phone and not in the list at all
        val other = listOf(entry("PA", NEWER, T))
        assertEquals(UpdateOffer.Waits(listOf(oh), updates(pa to other[0])), UpdateRule.updates(other, phone(pa, oh), together = true))
        val own = listOf(entry("PA", NEWER, P))
        assertEquals(UpdateOffer.Alone(updates(pa to own[0])), UpdateRule.updates(own, phone(pa, oh), together = true))
    }

    @Test
    fun withoutTogetherEveryNewerPackIsAloneAsBefore() {
        val onAnotherBuild = listOf(entry("PA", NEWER, T), entry("OH", NEWER, T))
        assertEquals(UpdateOffer.Alone(updates(oh to onAnotherBuild[1], pa to onAnotherBuild[0])), UpdateRule.updates(onAnotherBuild, phone(pa, oh), together = false))
        val keptBack = listOf(entry("PA", NEWER, T), entry("OH", INSTALLED, P))
        assertEquals(UpdateOffer.Alone(updates(pa to keptBack[0])), UpdateRule.updates(keptBack, phone(pa, oh), together = false))
    }

    // ------------------------------------------------------------------ adding

    @Test
    fun theFirstStateOrAPhoneWithoutARoutingSetAddsAlone() {
        val n = entry("NY", NEWER, T)
        assertEquals(AddOffer.Alone, UpdateRule.adding(n, listOf(n), phone(build = null), together = true))
        val list = listOf(n, entry("PA", NEWER, T))
        assertEquals(AddOffer.Alone, UpdateRule.adding(n, list, phone(pack("PA", inRoutingSet = false), build = null), together = true))
    }

    @Test
    fun aStateOfThePhonesBuildOrOfAnUnknownBuildAddsAlone() {
        val same = entry("NY", NEWER, P)
        assertEquals(AddOffer.Alone, UpdateRule.adding(same, listOf(same, entry("PA", INSTALLED, P)), phone(pa), together = true))
        val unknown = entry("NY", NEWER, null)
        assertEquals(AddOffer.Alone, UpdateRule.adding(unknown, listOf(unknown, entry("PA", INSTALLED, P)), phone(pa), together = true))
    }

    @Test
    fun aStateOfANewerBuildAddsWithTheUpdatesOfThePhonesStates() {
        val n = entry("NY", NEWER, T)
        val paNew = entry("PA", NEWER, T)
        assertEquals(AddOffer.WithUpdates(updates(pa to paNew)), UpdateRule.adding(n, listOf(n, paNew), phone(pa), together = true))
    }

    @Test
    fun aStateOfAnotherBuildCannotBeAddedWhenThePhonesStateHasNothingNewer() {
        // the new state is behind the phone
        val behind = entry("NY", 202611070600, OLD)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(behind, listOf(behind, entry("PA", INSTALLED, P)), phone(pa), together = true))
        // or the phone's state was kept back
        val ahead = entry("NY", NEWER, T)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(ahead, listOf(ahead, entry("PA", INSTALLED, P)), phone(pa), together = true))
    }

    @Test
    fun aStateOfANewerBuildCannotBeAddedWhenAnotherStateHasNoPackOfThatBuild() {
        val n = entry("NY", NEWER, T)
        val paNew = entry("PA", NEWER, T)
        val ohOther = entry("OH", NEWER, X)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(n, listOf(n, paNew, ohOther), phone(pa, oh), together = true))
        val ohUnknown = entry("OH", NEWER, null)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(n, listOf(n, paNew, ohUnknown), phone(pa, oh), together = true))
    }

    @Test
    fun theUpdatesThatComeWithANewStateAreInAlphabeticalOrder() {
        // installed in the order Pennsylvania, Ohio
        val n = entry("NY", NEWER, T)
        val paNew = entry("PA", NEWER, T)
        val ohNew = entry("OH", NEWER, T)
        assertEquals(AddOffer.WithUpdates(updates(oh to ohNew, pa to paNew)), UpdateRule.adding(n, listOf(n, paNew, ohNew), phone(pa, oh), together = true))
    }

    @Test
    fun aStateOutsideTheRoutingSetNeedsNoPackOfTheNewBuild() {
        // Ohio's entry is of another known build, but Ohio has no part in the routing set
        val ohOutside = pack("OH", inRoutingSet = false)
        val n = entry("NY", NEWER, T)
        val paNew = entry("PA", NEWER, T)
        assertEquals(AddOffer.WithUpdates(updates(pa to paNew)), UpdateRule.adding(n, listOf(n, paNew, entry("OH", NEWER, X)), phone(pa, ohOutside), together = true))
    }

    @Test
    fun anEntryOfTheNewBuildThatIsNotNewerDoesNotCount() {
        // Pennsylvania's entry is of the new build, at the version the phone has
        val n = entry("NY", NEWER, T)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(n, listOf(n, entry("PA", INSTALLED, T)), phone(pa), together = true))
    }

    @Test
    fun aPhoneStateMissingFromTheListKeepsAStateOfAnotherBuildOut() {
        // Ohio is on the phone and not in the list at all
        val n = entry("NY", NEWER, T)
        assertEquals(AddOffer.NotThisWeek, UpdateRule.adding(n, listOf(n, entry("PA", NEWER, T)), phone(pa, oh), together = true))
    }

    @Test
    fun withoutTogetherEveryStateAddsAloneAsBefore() {
        val n = entry("NY", NEWER, T)
        assertEquals(AddOffer.Alone, UpdateRule.adding(n, listOf(n, entry("PA", NEWER, T)), phone(pa), together = false))
    }

    // ------------------------------------------------------------------ waitsFor

    @Test
    fun membersOfTwoBuildsWaitForTheOnesBehindSorted() {
        val members = listOf(MemberBuild("Pennsylvania", NEWER, T), MemberBuild("Ohio", OLDER_NEWER, X), MemberBuild("New York", OLDER_NEWER, X))
        assertEquals(listOf("New York", "Ohio"), UpdateRule.waitsFor(members, phone = P, rest = listOf("Delaware")))
    }

    @Test
    fun membersOfOneBuildBesideAPhoneOnAnotherWaitForTheRest() {
        val members = listOf(MemberBuild("Pennsylvania", NEWER, T), MemberBuild("Ohio", NEWER, T))
        assertEquals(listOf("Delaware", "New York"), UpdateRule.waitsFor(members, phone = P, rest = listOf("New York", "Delaware")))
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(members, phone = T, rest = listOf("New York")))
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(members, phone = null, rest = emptyList()))
    }

    @Test
    fun aMemberOfUnknownBuildIsLetThrough() {
        val members = listOf(MemberBuild("Pennsylvania", NEWER, T), MemberBuild("Ohio", OLDER_NEWER, null))
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(members, phone = T, rest = emptyList()))
        assertEquals(listOf("New York"), UpdateRule.waitsFor(members, phone = P, rest = listOf("New York")))
    }

    @Test
    fun oneMemberOfAnotherBuildThanThePhoneWaitsForEveryStateOfThePhone() {
        // a new state ahead of the phone
        val ahead = listOf(MemberBuild("New York", NEWER, T))
        assertEquals(listOf("Ohio", "Pennsylvania"), UpdateRule.waitsFor(ahead, phone = P, rest = listOf("Pennsylvania", "Ohio")))
        // and one behind it
        val behind = listOf(MemberBuild("New York", 202611070600, OLD))
        assertEquals(listOf("Ohio", "Pennsylvania"), UpdateRule.waitsFor(behind, phone = P, rest = listOf("Pennsylvania", "Ohio")))
        // one of the phone's own build goes on
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(listOf(MemberBuild("New York", NEWER, P)), phone = P, rest = listOf("Pennsylvania")))
    }

    @Test
    fun noMemberWaitsForNothing() {
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(emptyList(), phone = P, rest = listOf("Pennsylvania")))
    }

    @Test
    fun noBuildKnownAnywhereLetsTheJobThrough() {
        val members = listOf(MemberBuild("Pennsylvania", NEWER, null), MemberBuild("Ohio", NEWER, null))
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(members, phone = P, rest = listOf("New York")))
        assertEquals(emptyList<String>(), UpdateRule.waitsFor(members, phone = null, rest = emptyList()))
    }

    private companion object {
        /** The road build of the phone's routing set. */
        const val P = "261114-us4-v3.9.1-b100"
        /** A newer road build. */
        const val T = "261201-us4-v3.9.1-b200"
        /** Another road build, neither the phone's nor [T]. */
        const val X = "261124-us4-v3.9.1-b150"
        /** A road build older than the phone's. */
        const val OLD = "261107-us4-v3.9.1-b50"

        const val INSTALLED = 202611142241L
        const val NEWER = 202612010600L
        /** Newer than [INSTALLED], older than [NEWER]. */
        const val OLDER_NEWER = 202611280600L
    }
}
