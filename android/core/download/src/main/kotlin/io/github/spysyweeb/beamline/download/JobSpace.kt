package io.github.spysyweeb.beamline.download

import io.github.spysyweeb.beamline.api.data.InstalledSet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File

/**
 * The road file on this phone (the roads of every state in one file) as far as a job's free space depends on it.
 * [parts]: by USPS code, the size of the road part each state in it came with.
 */
data class RoadFile(val bytes: Long = 0, val parts: Map<String, Long> = emptyMap()) {

    /**
     * At most this much of the file is written again when [replaced] get new roads: the roads of the other states.
     * Neighbours share roads, which are in both their parts but in the file once, so never more than the whole file.
     */
    fun bytesKept(replaced: Set<String>): Long = minOf(bytes, parts.filterKeys { it !in replaced }.values.sum())

    companion object {
        /**
         * Read from the installer's routing folder (docs/pack-format.md, "Installed on the phone"). A list that cannot be
         * read counts nothing: the installer leaves that state's roads out of the next file.
         */
        fun of(installed: InstalledSet): RoadFile {
            val folder = File(installed.routing?.engineConfigFile ?: return RoadFile()).parentFile
            val lists = File(folder, "packs").listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            return RoadFile(File(folder, "routing.tar").length(), lists.associate { it.name.removeSuffix(".json").uppercase() to partBytes(it) })
        }

        private fun partBytes(list: File): Long = try {
            Json.parseToJsonElement(list.readText(Charsets.UTF_8)).jsonObject.getValue("tar_bytes").jsonPrimitive.long
        } catch (_: Exception) {
            0
        }
    }
}

/** Room for the road lists the installer writes beside the new road file (RoutingPackManager.STAGING_RESERVE). */
private const val ROAD_LISTS_BYTES = 4L shl 20

/**
 * How many more bytes a job of [packs] needs, from now until its states are installed: the one sum of the sheets and of
 * the engine. The worst moment is the end of the installer's merge. The old states and the old road file are still there
 * (they take no free space, so they are not counted); beside them lie every new part and the new road file, which holds
 * the new road parts and the roads of the states the job leaves as they are.
 *
 * Before it moves a part the installer checks the same sum without the parts, which are on the phone by then
 * (RoutingPackManager.bytesForInstall). No module holds code that both could call (docs/architecture.md 1.1), so one table
 * of cases, space-cases.json in the tests of this module, holds the sheets, the engine and the installer to the same bytes.
 */
fun spaceNeeded(packs: List<PackChoice>, moves: Boolean, roads: RoadFile, onDiskBytes: Long, marginBytes: Long): Long {
    val beside = roads.bytesKept(packs.map { it.pack.state }.toSet()) + ROAD_LISTS_BYTES
    val one = packs.singleOrNull() ?: return Space.estimateAll(packs, beside, onDiskBytes, marginBytes)
    return Space.estimate(one.pack, one.kind, one.includeOptional, moves, beside, onDiskBytes, marginBytes)
}
