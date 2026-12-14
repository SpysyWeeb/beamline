package io.github.spysyweeb.beamline.search.bench

import io.github.spysyweeb.beamline.api.data.PackInfo
import io.github.spysyweeb.beamline.api.model.Bounds
import io.github.spysyweeb.beamline.search.ListRule
import io.github.spysyweeb.beamline.search.MultiPackSearch
import io.github.spysyweeb.beamline.search.MultiSearchResponse
import io.github.spysyweeb.beamline.search.SearchAppRules
import io.github.spysyweeb.beamline.search.SearchService
import java.io.File
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The address gauge's way into the app's own search code, through the bench task
 * (`:core:search-bench:bench --args="gauge ..."`):
 *
 *  - `gauge run <search.sqlite> <addresses.sqlite> <cases.jsonl> <out.jsonl>`: one case per line in
 *    (`{"id", "text", "lat", "lon"}`, lat and lon may be null), and for each what the app does for one pack: the
 *    pack opened once and warmed up as [io.github.spysyweeb.beamline.search.SearchHub] does it; the search with the
 *    limit the search screen asks (the larger of merge.limit and on_map.candidates); [MultiPackSearch.merge] of that
 *    one answer with the same limit; the answer filled as SearchHub fills it; the screen's list rule
 *    ([ListRule.shaped], [ListRule.noneIn]). One line out per case: `id`, `ms`, `house_number`, `named_place`,
 *    `none_in` and the first [ROWS] rows as the screen orders them (`km` is the engine's distance from the case's
 *    position; `lead` is the row's [io.github.spysyweeb.beamline.search.SearchResult.lead]: 1, 2, 3, -1 for the row
 *    kept last, or null).
 *  - `gauge keep <dir>`: copies the running class path into `<dir>/lib/` (in its order, each entry numbered: jars as
 *    files, class folders as folders) and writes `classpath.txt` (the copies' absolute paths, one a line, in order),
 *    `java-home.txt` and `jvm-args.txt` (the bench task's flags, one a line), so this build can be run again later
 *    without Gradle. A folder that exists and is not empty is refused: a kept copy is never written over.
 *
 * Every path must be absolute (the task runs in this module's folder): a relative one is refused with exit code 2.
 * Prints counts only, never a case's text, a row or a position (an error names only the case's line number).
 */
object GaugeMain {
    /** The rows written per case. */
    const val ROWS = 10

    /** The bench task's JVM flags (its maxHeapSize and jvmArgs), for a kept copy. */
    val JVM_ARGS = listOf("-Xmx1g", "--enable-native-access=ALL-UNNAMED")

    private const val USAGE =
        "usage: gauge run <search.sqlite> <addresses.sqlite> <cases.jsonl> <out.jsonl> | gauge keep <dir> (absolute paths)"

    fun run(args: List<String>) {
        when {
            args.size == 5 && args[0] == "run" -> runCases(args[1], args[2], args[3], args[4])
            args.size == 2 && args[0] == "keep" -> keep(args[1])
            else -> refuse(USAGE)
        }
    }

    private fun refuse(why: String): Nothing {
        System.err.println(why)
        exitProcess(2)
    }

    private fun absolute(paths: List<String>) {
        if (paths.any { !File(it).isAbsolute }) refuse("gauge: every path must be absolute (the task runs in its module's folder)")
    }

    private class Case(val id: String, val text: String, val lat: Double?, val lon: Double?)

    private fun runCases(searchDb: String, addressesDb: String, casesFile: String, outFile: String) {
        absolute(listOf(searchDb, addressesDb, casesFile, outFile))
        val rules = SearchAppRules.bundled()
        // the search screen asks for on_map.candidates rows (a category's nearest are not always the engine's first few)
        val limit = maxOf(rules.mergeLimit, rules.mapCandidates)
        val pack = packOf(searchDb, addressesDb)
        val t0 = System.nanoTime()
        var lineNo = 0
        var n = 0
        try {
            SearchService.open(searchDb, addressesDb).use { s ->
                runCatching { s.warmUp() }
                File(outFile).absoluteFile.parentFile?.mkdirs()
                File(outFile).bufferedWriter().use { out ->
                    File(casesFile).useLines { lines ->
                        for (line in lines) {
                            lineNo++
                            if (line.isBlank()) continue
                            val c = caseOf(line)
                            val shaped = ListRule.shaped(answer(s, pack, c, rules, limit), rules)
                            out.write(lineOf(c.id, shaped))
                            out.newLine()
                            n++
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // the exception's own text may hold a case's words: only its kind and the line number are said
            System.err.println("gauge: stopped at case line $lineNo (${e.javaClass.simpleName})")
            exitProcess(1)
        }
        println("gauge: $n cases in ${(System.nanoTime() - t0) / 1_000_000} ms")
    }

    /** The one pack the gauge asks (only its id is read when one answer is merged). */
    private fun packOf(searchDb: String, addressesDb: String) = PackInfo(
        packId = "gauge", name = "gauge", state = "", osmSnapshot = "", bounds = Bounds(-180.0, -90.0, 180.0, 90.0),
        attribution = "", folder = "", mapFile = "", mapMinZoom = 0, mapMaxZoom = 0,
        searchFile = searchDb, addressesFile = addressesDb, addressesSkipped = false, searchProblem = null,
        searchRankingSha256 = null, inRoutingSet = false, verified = false, bytesOnDisk = 0,
    )

    private fun caseOf(line: String): Case {
        val o = Json.parseToJsonElement(line).jsonObject
        fun num(k: String): Double? = o[k]?.takeIf { it !is JsonNull }?.jsonPrimitive?.double
        val lat = num("lat")
        val lon = num("lon")
        val at = lat != null && lon != null   // the app has a position or none
        return Case(o.getValue("id").jsonPrimitive.content, o.getValue("text").jsonPrimitive.content,
            lat.takeIf { at }, lon.takeIf { at })
    }

    /** What SearchHub.search answers for [c] when [pack] is the one pack asked. */
    private fun answer(s: SearchService, pack: PackInfo, c: Case, rules: SearchAppRules, limit: Int): MultiSearchResponse {
        val t0 = System.nanoTime()
        val a = s.search(c.text, c.lat, c.lon, limit)
        val (rows, byScore) = MultiPackSearch.merge(listOf(pack to a), rules.dedupeM, limit)
        return MultiSearchResponse(
            query = a.query,
            results = rows,
            packsAsked = listOf(pack.packId),
            mergedByScore = byScore,
            houseNumber = a.houseNumber,
            outOfCoverage = a.outOfCoverage,
            ms = Math.round((System.nanoTime() - t0) / 1e4) / 100.0,
            namedPlace = a.namedPlace,
        )
    }

    private fun lineOf(id: String, r: MultiSearchResponse): String = buildJsonObject {
        put("id", id)
        put("ms", r.ms)
        put("house_number", r.houseNumber)
        put("named_place", r.namedPlace != null)
        put("none_in", ListRule.noneIn(r))
        put("rows", buildJsonArray {
            for (pr in r.results.take(ROWS)) {
                val x = pr.result
                add(buildJsonObject {
                    put("title", x.title)
                    put("subtitle", x.subtitle)
                    put("kind", x.kind.code)
                    put("accuracy", x.address?.accuracy?.code)
                    put("locality_match", x.address?.localityMatch)
                    put("state_mismatch", x.address?.stateMismatch)
                    put("in_place", x.inPlace)
                    put("lead", x.lead)
                    put("lat", x.lat)
                    put("lon", x.lon)
                    put("km", x.distanceKm)
                })
            }
        })
    }.toString()

    private fun keep(dir: String) {
        absolute(listOf(dir))
        val root = File(dir)
        if (root.exists() && root.list()?.isEmpty() != true) refuse("gauge: that folder exists and is not empty; a kept copy is never written over")
        val lib = File(root, "lib")
        if (!lib.mkdirs()) refuse("gauge: the folder could not be made")
        val kept = ArrayList<String>()
        for (entry in System.getProperty("java.class.path").split(File.pathSeparator)) {
            val from = File(entry)
            if (entry.isEmpty() || !from.exists()) continue   // a folder Gradle names but the module lacks: nothing in it
            val n = kept.size.toString().padStart(2, '0')
            val to = File(lib, if (from.isDirectory) n else "$n-${from.name}")
            from.copyRecursively(to)
            kept += to.absolutePath
        }
        File(root, "classpath.txt").writeText(kept.joinToString("") { "$it\n" })
        File(root, "java-home.txt").writeText(System.getProperty("java.home") + "\n")
        File(root, "jvm-args.txt").writeText(JVM_ARGS.joinToString("") { "$it\n" })
        println("gauge: kept ${kept.size} class path entries")
    }
}
