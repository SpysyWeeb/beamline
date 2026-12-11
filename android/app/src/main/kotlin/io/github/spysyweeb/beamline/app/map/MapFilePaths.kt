package io.github.spysyweeb.beamline.app.map

import io.github.spysyweeb.beamline.api.data.PackInfo

/**
 * Item 61 (docs/architecture.md 2.2 rule 5): the address at which the style reads each pack's map file. MapLibre keeps
 * what it has read of a pmtiles file (its header and tile directories) under the file's address for as long as the
 * process lives, also across a style load, and an updated pack keeps its path; read through what was kept, the new
 * file's tiles fail. So each further build of a pack's map file seen in this process is read at an address of its
 * own: the same path with one more `./` before the file name, the same file to the system and a new address to
 * MapLibre. The first build keeps the plain path, a build seen before gets the address it had, and nothing seen is
 * forgotten while the process lives (a state removed and added again at another build gets an address of its own
 * too). One per process. Plain Kotlin.
 */
class MapFilePaths {
    /** For each plain map file path, the builds seen at it (pack version and data date), in the order first seen. */
    private val seen = HashMap<String, MutableList<Pair<Long?, String>>>()

    /** [packs] with each map file at the address for its build; only the style reads them. */
    @Synchronized
    fun of(packs: List<PackInfo>): List<PackInfo> = packs.map { p ->
        val builds = seen.getOrPut(p.mapFile) { ArrayList() }
        val build = p.packVersion to p.osmSnapshot
        if (build !in builds) builds += build
        val n = builds.indexOf(build)
        if (n == 0) p else p.copy(mapFile = spelled(p.mapFile, n))
    }

    /** [path] with `./` [n] times before its file name: `…/us-ri/././map.pmtiles` for 2. */
    private fun spelled(path: String, n: Int): String {
        val cut = path.lastIndexOf('/') + 1
        return path.substring(0, cut) + "./".repeat(n) + path.substring(cut)
    }
}
