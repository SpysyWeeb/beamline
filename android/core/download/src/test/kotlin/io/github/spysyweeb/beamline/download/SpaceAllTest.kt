package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.ArchiveInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Space.estimateAll and Space.exactAll (docs/architecture-downloads.md 2.6 and 6.3): for one pack they
 * are estimate and exact of a moving hand-off; for several the installer's share beyond each pack's
 * own parts and routing part (the set on the phone, its reserves, its margin) is counted once.
 */
class SpaceAllTest {

    /** A state of Pennsylvania's sizes (10.1 "Space formulas"), no manifest bytes; [addresses] adds an optional part. */
    private fun state(state: String, name: String, addresses: Boolean = false, routing: Boolean = true): CatalogPack {
        val id = "us-${state.lowercase()}"
        val dir = "../$id-$VERSION"
        return CatalogPack(
            id = id, state = state, name = name, packVersion = VERSION, manifestVersion = 3, osmSnapshot = "2026-11-14",
            credit = "© OpenStreetMap contributors", bounds = Bounds(-80.51985, 39.7198, -74.68956, 42.51607),
            manifest = TransferFile("$dir/manifest.json", "identity", 0, "0".repeat(64)),
            parts = listOfNotNull(
                CatalogPart("search", "search.sqlite", false, 154_705_920, "a".repeat(64), TransferFile("$dir/search.sqlite.gz", "gzip", 63_346_936, "b".repeat(64)), null),
                CatalogPart("routing", "routing.tar", false, ROUTING, "c".repeat(64), TransferFile("$dir/routing.tar.gz", "gzip", 240_430_789, "d".repeat(64)), null)
                    .takeIf { routing },
                CatalogPart("map", "map.pmtiles", false, 244_703_514, "e".repeat(64), TransferFile("$dir/map.pmtiles", "identity", 244_703_514, "e".repeat(64)), null),
                CatalogPart("addresses", "addresses.sqlite", true, ADDRESSES, "f".repeat(64), TransferFile("$dir/addresses.sqlite.gz", "gzip", 128_000_000, "1".repeat(64)), null)
                    .takeIf { addresses },
            ),
        )
    }

    /**
     * What the installer's inspect answers for [pack] beside a routing set of [setBytes]: every part of
     * the manifest, the manifest's reserve, the new set (the old one plus the routing part), the routing
     * merge's reserve and the installer's margin.
     */
    private fun inspected(pack: CatalogPack, setBytes: Long): ArchiveInfo {
        val routing = pack.parts.filter { it.name == "routing" }.sumOf { it.bytes }
        return ArchiveInfo(
            pack.id, pack.name, pack.state, pack.osmSnapshot,
            neededBytes = pack.parts.sumOf { it.bytes } + MANIFEST_RESERVE + setBytes + routing + ROUTING_RESERVE + INSTALLER_MARGIN,
            addressesBytes = pack.parts.firstOrNull { it.name == "addresses" }?.bytes,
            replacesInstalled = true, freeBytes = 0, problems = emptyList(),
        )
    }

    private val pa = state("PA", "Pennsylvania", addresses = true)
    private val oh = state("OH", "Ohio", addresses = true)

    @Test
    fun forOnePackTheyAreEstimateAndExactOfAMovingHandOff() {
        for (kind in listOf(JobKind.INSTALL, JobKind.UPDATE)) {
            for (optional in listOf(false, true)) {
                for (set in listOf(0L, ROUTING)) {
                    for (onDisk in listOf(0L, 500_000_000L)) {
                        val why = "kind $kind, optional $optional, set $set, on disk $onDisk"
                        val choice = listOf(PackChoice(pa, kind, optional))
                        val info = inspected(pa, set)
                        assertEquals(Space.estimate(pa, kind, optional, moves = true, set, onDisk, MARGIN), Space.estimateAll(choice, set, onDisk, MARGIN), why)
                        assertEquals(Space.exact(pa, kind, optional, moves = true, onDisk, MARGIN, info), Space.exactAll(choice, onDisk, MARGIN, listOf(info)), why)
                    }
                }
            }
        }
    }

    @Test
    fun forOnePackWithoutARoutingPartNoNewRoutingSetIsCounted() {
        val noRouting = state("PA", "Pennsylvania", routing = false)
        for (set in listOf(0L, ROUTING)) {
            val expected = Space.estimate(noRouting, JobKind.UPDATE, false, moves = true, set, 0, MARGIN)
            assertEquals(expected, Space.estimateAll(listOf(PackChoice(noRouting, JobKind.UPDATE, false)), set, 0, MARGIN), "set $set")
        }
        // R = map + search; the install's share is the margin alone
        assertEquals(154_705_920L + 244_703_514 + maxOf(63_346_936 + MARGIN, MARGIN), Space.estimateAll(listOf(PackChoice(noRouting, JobKind.UPDATE, false)), ROUTING, 0, MARGIN))
    }

    @Test
    fun twoPacksCountTheInstallersShareOnce() {
        val set = 2 * ROUTING
        val choices = listOf(PackChoice(pa, JobKind.UPDATE, false), PackChoice(oh, JobKind.UPDATE, false))
        val r = 2 * UNPACKED
        val share = set + MANIFEST_RESERVE + ROUTING_RESERVE + INSTALLER_MARGIN
        val both = Space.exactAll(choices, 0, MARGIN, listOf(inspected(pa, set), inspected(oh, set)))
        assertEquals(r + share + 2 * ROUTING, both)
        val apart = Space.exact(pa, JobKind.UPDATE, false, true, 0, MARGIN, inspected(pa, set)) + Space.exact(oh, JobKind.UPDATE, false, true, 0, MARGIN, inspected(oh, set))
        assertEquals(apart - share, both, "the share of the second pack is not counted again")
    }

    @Test
    fun twoStatesOfPennsylvaniasSizeNeedAbout4Point8GigabytesBeforeTheUpdate() {
        val choices = listOf(PackChoice(state("PA", "Pennsylvania"), JobKind.UPDATE, false), PackChoice(state("OH", "Ohio"), JobKind.UPDATE, false))
        // the set on the phone is as large as the two routing parts
        assertEquals(4_805_395_508, Space.estimateAll(choices, routingSetBytes = 1_268_858_880, onDiskBytes = 0, marginBytes = 200_000_000))
    }

    /** What the sheets ask for the same two states: neither one's old roads stay, so nothing of the set on the phone is counted. */
    @Test
    fun theSheetsAskAbout3Point5GigabytesForThem() {
        val ohio = state("OH", "Ohio")
        val pennsylvania = PackChoice(state("PA", "Pennsylvania"), JobKind.UPDATE, false)
        val both = RoadFile(2 * ROUTING, mapOf("OH" to ROUTING, "PA" to ROUTING))
        assertEquals(3_540_730_932, spaceNeeded(listOf(PackChoice(ohio, JobKind.UPDATE, false), pennsylvania), true, both, 0, 200_000_000), "Update all")
        val one = RoadFile(ROUTING, mapOf("PA" to ROUTING))
        assertEquals(3_540_730_932, spaceNeeded(listOf(PackChoice(ohio, JobKind.INSTALL, false), pennsylvania), true, one, 0, 200_000_000), "Ohio added")
    }

    @Test
    fun eachPackIsMeasuredWithItsOwnInspect() {
        // Ohio is half of Pennsylvania in every part, and the two inspects saw routing sets of different sizes
        val ohio = pa.copy(
            id = "us-oh", state = "OH", name = "Ohio",
            parts = pa.parts.map { it.copy(bytes = it.bytes / 2, transfer = it.transfer.copy(bytes = it.transfer.bytes / 2)) },
        )
        val choices = listOf(PackChoice(pa, JobKind.UPDATE, false), PackChoice(ohio, JobKind.UPDATE, false))
        val infos = listOf(inspected(pa, 100_000_000), inspected(ohio, 150_000_000))
        // the installer's share is the larger of the two; the routing parts add up
        val install = 150_000_000 + MANIFEST_RESERVE + ROUTING_RESERVE + INSTALLER_MARGIN + ROUTING + ROUTING / 2
        // a margin so large that the largest transfer file (Pennsylvania's routing part) comes close to that share
        val margin = 900_000_000L
        val largestGzip = 240_430_789L
        assertTrue(install > largestGzip + margin && install < largestGzip + largestGzip / 2 + margin)
        assertEquals(UNPACKED + UNPACKED / 2 + install, Space.exactAll(choices, 0, margin, infos))
    }

    @Test
    fun anOptionalPartCountsOnlyForThePackThatChoseIt() {
        val set = 2 * ROUTING
        val infos = listOf(inspected(pa, set), inspected(oh, set))
        fun estimate(paOptional: Boolean, ohOptional: Boolean) =
            Space.estimateAll(listOf(PackChoice(pa, JobKind.UPDATE, paOptional), PackChoice(oh, JobKind.UPDATE, ohOptional)), set, 0, MARGIN)
        fun exact(paOptional: Boolean, ohOptional: Boolean) =
            Space.exactAll(listOf(PackChoice(pa, JobKind.UPDATE, paOptional), PackChoice(oh, JobKind.UPDATE, ohOptional)), 0, MARGIN, infos)
        assertEquals(estimate(false, false) + ADDRESSES, estimate(true, false))
        assertEquals(estimate(false, false) + 2 * ADDRESSES, estimate(true, true))
        assertEquals(exact(false, false) + ADDRESSES, exact(false, true))
        assertEquals(exact(false, false) + 2 * ADDRESSES, exact(true, true))
    }

    private companion object {
        const val VERSION = 202611152241L
        const val ROUTING = 634_429_440L
        /** Pennsylvania unpacked without house numbers: search + routing + map. */
        const val UNPACKED = 1_033_838_874L
        /** A made-up house-number part (its transfer file is smaller than the routing part's). */
        const val ADDRESSES = 236_000_000L
        const val MARGIN = 200_000_000L
        /** The installer's reserves and margin as its inspect counts them (made-up margin). */
        const val MANIFEST_RESERVE = 64L * 1024
        const val ROUTING_RESERVE = 4L shl 20
        const val INSTALLER_MARGIN = 100_000_000L
    }
}
