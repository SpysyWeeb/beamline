// FILE: core/download/src/main/kotlin/io/github/spysyweeb/beamline/download/Space.kt
package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.ArchiveInfo

/**
 * How many more bytes a download needs, from now until its install has finished (section 2.6 of
 * docs/architecture-downloads.md). R = the manifest plus the parts the job fetches, unpacked; G = the
 * largest gzip transfer file among them (kept while it is unpacked); D = what is already in the job
 * folder; M = space_margin_bytes. The download's own peak is R + G + M; the install's is what the
 * installer needs beyond the parts when it moves them, or its whole need when it copies them.
 */
object Space {
    /** The parts a job fetches: ADD_OPTIONAL only the optional ones. */
    fun parts(pack: CatalogPack, kind: JobKind, includeOptional: Boolean): List<CatalogPart> =
        if (kind == JobKind.ADD_OPTIONAL) pack.parts.filter { it.optional } else pack.chosenParts(includeOptional)

    /**
     * Before the manifest is fetched (the sheets). [routingSetBytes] is the merged routing tile set
     * on the phone now: the installer writes a new one beside it, as large as it plus the new
     * routing part (an upper bound for an update, whose old tiles leave the new set).
     */
    fun estimate(pack: CatalogPack, kind: JobKind, includeOptional: Boolean, moves: Boolean, routingSetBytes: Long, onDiskBytes: Long, marginBytes: Long): Long {
        val parts = parts(pack, kind, includeOptional)
        val r = pack.manifest.bytes + parts.sumOf { it.bytes }
        val routing = parts.filter { it.name == "routing" }.sumOf { it.bytes }
        val newRoutingSet = if (routing > 0) routingSetBytes + routing else 0
        val install = (if (moves) 0 else r) + newRoutingSet + marginBytes
        return need(r, largestGzip(parts), onDiskBytes, marginBytes, install)
    }

    /** At CHECKING, with the installer's own figure ([info] from PackHandoff.inspect, which includes the routing merge's peak). */
    fun exact(pack: CatalogPack, kind: JobKind, includeOptional: Boolean, moves: Boolean, onDiskBytes: Long, marginBytes: Long, info: ArchiveInfo): Long {
        val parts = parts(pack, kind, includeOptional)
        val r = pack.manifest.bytes + parts.sumOf { it.bytes }
        val install = if (kind == JobKind.ADD_OPTIONAL) marginBytes else {
            val installerNeed = info.neededBytes - if (includeOptional) 0 else (info.addressesBytes ?: 0)
            if (moves) maxOf(0, installerNeed - r) else installerNeed
        }
        return need(r, largestGzip(parts), onDiskBytes, marginBytes, install)
    }

    /**
     * [estimate] for a job of several packs (the parts are moved): every pack's parts beside the old
     * packs until the switch, and one new routing set as large as the one on the phone plus every
     * new routing part (an upper bound, as for one update).
     */
    fun estimateAll(packs: List<PackChoice>, routingSetBytes: Long, onDiskBytes: Long, marginBytes: Long): Long {
        val parts = packs.map { parts(it.pack, it.kind, it.includeOptional) }
        val r = packs.sumOf { it.pack.manifest.bytes } + parts.sumOf { p -> p.sumOf { it.bytes } }
        val routing = parts.sumOf { p -> p.filter { it.name == "routing" }.sumOf { it.bytes } }
        // as [estimate]: a new routing set is written only when a routing part is fetched
        val newRoutingSet = if (routing > 0) routingSetBytes + routing else 0
        return need(r, parts.maxOfOrNull { largestGzip(it) } ?: 0, onDiskBytes, marginBytes, newRoutingSet + marginBytes)
    }

    /**
     * [exact] for a job of several packs, each INSTALL or UPDATE: [infos] holds one entry per pack, in
     * the order of [packs]. What the installer needs beyond one pack's own parts and routing part (the
     * set on the phone, its reserves, its margin) is the same for every pack and is counted once.
     */
    fun exactAll(packs: List<PackChoice>, onDiskBytes: Long, marginBytes: Long, infos: List<ArchiveInfo>): Long {
        val parts = packs.map { parts(it.pack, it.kind, it.includeOptional) }
        val each = packs.indices.map { i -> packs[i].pack.manifest.bytes + parts[i].sumOf { it.bytes } }
        val routing = parts.map { p -> p.filter { it.name == "routing" }.sumOf { it.bytes } }
        val beyond = packs.indices.maxOfOrNull { i ->
            val installerNeed = infos[i].neededBytes - if (packs[i].includeOptional) 0 else (infos[i].addressesBytes ?: 0)
            maxOf(0, installerNeed - each[i] - routing[i])
        } ?: 0
        return need(each.sum(), parts.maxOfOrNull { largestGzip(it) } ?: 0, onDiskBytes, marginBytes, beyond + routing.sum())
    }

    private fun largestGzip(parts: List<CatalogPart>): Long =
        parts.filter { it.transfer.encoding == "gzip" }.maxOfOrNull { it.transfer.bytes } ?: 0

    private fun need(r: Long, g: Long, d: Long, m: Long, install: Long): Long =
        maxOf(0, r - d) + maxOf(g + m, install)
}
