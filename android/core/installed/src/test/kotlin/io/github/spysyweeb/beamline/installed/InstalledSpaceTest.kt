package io.github.spysyweeb.beamline.installed

import io.github.spysyweeb.beamline.api.data.FolderInstall
import io.github.spysyweeb.beamline.api.data.InstallStatus
import io.github.spysyweeb.beamline.api.data.PackFolder
import io.github.spysyweeb.beamline.packs.InstallRules
import io.github.spysyweeb.beamline.routing.packs.RoutingPackManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** The free space the installer asks for: the shared cases, and whole installs on a phone with a small disk. */
class InstalledSpaceTest {
    @TempDir
    lateinit var tmp: File

    private var scope: CoroutineScope? = null

    /** A library on the folders of [phone]; the one before is ended first, as a new process would. */
    private fun library(phone: File, marginMb: Long, free: () -> Long): InstalledLibrary {
        stop()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        return InstalledLibrary(File(phone, "packs"), File(phone, "routing"), MiniStates.READERS, InstallRules(freeSpaceMarginMb = marginMb), s, Dispatchers.IO) { free() }
            .also { runBlocking { it.refresh() } }
    }

    @AfterEach
    fun stop() = runBlocking { scope?.coroutineContext?.job?.cancelAndJoin() ?: Unit }

    private fun InstalledLibrary.result(): InstallStatus = runBlocking {
        withTimeout(60_000) { install.first { it !is InstallStatus.Running && it !is InstallStatus.Idle } }
    }.also { dismissInstallResult() }

    private fun InstalledLibrary.update(folders: List<PackFolder>): InstallStatus {
        assertTrue(startInstallFromFolders(folders.map { FolderInstall(it, true) }))
        return result()
    }

    private fun pack(state: String, version: Long, salt: Int, build: String = MiniStates.BUILD) =
        MiniStates.pack(state, version, salt, routingTmp = File(tmp, "work"), build = build)

    private fun edit(file: File, change: (JsonObject) -> Map<String, JsonElement>) =
        file.writeText(JsonObject(change(Json.parseToJsonElement(file.readText()).jsonObject)).toString())

    /**
     * The installer is held to the numbers of the sheets and the downloads: a byte less is refused, the exact number goes on
     * to the first part, where the test ends it. Only the sizes on the lists and of the road file are those of the case.
     */
    @Test
    fun `the installer asks for the bytes of the shared cases`() {
        val table = Json.parseToJsonElement(File("../download/src/test/resources/space-cases.json").readText()).jsonObject
        val marginMb = table.getValue("margin_bytes").jsonPrimitive.long / 1_000_000
        for ((i, c) in table.getValue("cases").jsonArray.map { it.jsonObject }.withIndex()) {
            val name = c.getValue("name").jsonPrimitive.content
            val phone = File(tmp, "phone-$i")
            var free = Long.MAX_VALUE / 4
            val lib = library(phone, marginMb) { free }
            val onPhone = c.getValue("on_phone").jsonObject
            for (state in onPhone.keys) {
                assertTrue(lib.startInstall(pack(state.lowercase(), V1, 0).archiveSource(), true))
                assertTrue(lib.result() is InstallStatus.Done, name)
            }
            // found as the downloads find them (RoadFile.of in :core:download): the road file and its lists lie beside the
            // engine's config, one list for each state, with the size of its road part
            val routing = lib.installed.value.routing?.let { File(it.engineConfigFile).parentFile }
            assertEquals(onPhone.keys.map { "${it.lowercase()}.json" }.sorted(), routing?.let { File(it, "packs").list().orEmpty().sorted() }.orEmpty(), name)
            for ((state, bytes) in onPhone) {
                // the state's folder holds the same list: that is how the installer knows whose roads they are
                for (list in listOf(File(routing, "packs/${state.lowercase()}.json"), File(phone, "packs/us-${state.lowercase()}/routing.json"))) {
                    edit(list) { assertTrue("tar_bytes" in it, name); it + ("tar_bytes" to bytes) }
                }
            }
            val roadFile = File(routing ?: phone, "routing.tar")
            val roadBytes = c.getValue("road_file").jsonPrimitive.long
            if (onPhone.isNotEmpty()) RandomAccessFile(roadFile, "rw").use { it.setLength(roadBytes) }
            val folders = c.getValue("job").jsonObject.map { (state, p) ->
                val dir = File(phone, "downloads/$state")
                val folder = pack(state.lowercase(), V2, 1).folder(dir)
                edit(File(dir, "manifest.json")) { m ->
                    val parts = m.getValue("parts").jsonObject
                    m + ("parts" to JsonObject(parts + ("routing" to JsonObject(parts.getValue("routing").jsonObject + ("bytes" to p.jsonObject.getValue("roads"))))))
                }
                folder
            }
            lib.core.faultHook = { if (it == "before-move") throw IOException("the space check is passed") }
            free = c.getValue("needs_at_install").jsonPrimitive.long - 1
            assertTrue((lib.update(folders) as InstallStatus.Failed).message.contains("of free space, the phone has"), name)
            free++
            assertTrue((lib.update(folders) as InstallStatus.Failed).message.startsWith("Reading "), name)
            assertEquals(roadBytes, roadFile.length(), "$name: the old roads were on the phone all the time")
        }
    }

    /**
     * Real installs on a made-up disk that has exactly the bytes asked for: at the worst moment, the old road file, every new
     * part and the new road file all on the phone, the margin is still there. A byte less is refused with nothing moved.
     */
    @Test
    fun `an update that starts with the bytes asked for never uses the margin`() {
        val seven = listOf("de", "md", "nj", "ny", "oh", "pa", "wv")
        for ((i, updated) in listOf(seven, listOf("oh", "pa"), listOf("wv")).withIndex()) {
            val phone = File(tmp, "phone-$i")
            fun used() = phone.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            var disk = Long.MAX_VALUE / 4
            val lib = library(phone, 1) { disk - used() }
            for (state in seven) {
                assertTrue(lib.startInstall(pack(state, V1, 500_000).archiveSource(), true))
                assertTrue(lib.result() is InstallStatus.Done)
            }
            val roadFile = File(phone, "routing/routing.tar")
            val old = roadFile.length()
            val part = pack("pa", V1, 500_000).files.getValue("routing.tar").size.toLong() // every state's is this long
            // states that stay need the build of the new ones
            val folders = updated.map { pack(it, V2, 600_000, if (updated == seven) "new" else MiniStates.BUILD).folder(File(phone, "downloads/$it")) }
            val roads = updated.sumOf { File(phone, "downloads/$it/routing.tar").length() }
            val asked = minOf(old, (7 - updated.size) * part) + roads + RoutingPackManager.STAGING_RESERVE + 1_000_000

            disk = used() + asked - 1
            assertTrue((lib.update(folders) as InstallStatus.Failed).message.contains("of free space, the phone has"), "$updated")
            assertTrue(updated.all { File(phone, "downloads/$it/routing.tar").isFile }, "nothing was moved")

            disk++
            var beforeMerge = 0L
            lib.core.faultHook = { if (it == "staged") beforeMerge = disk - used() }
            val r = lib.update(folders)
            assertTrue(r is InstallStatus.Done, r.toString())
            val lists = File(phone, "routing/packs").listFiles()!!.sumOf { it.length() }
            val least = beforeMerge - roadFile.length() - lists
            assertTrue(least >= 1_000_000, "$updated: $least bytes were left at the worst moment")
            assertTrue(disk - used() >= asked, "the old road file and the old states are gone")
        }
    }

    private companion object {
        const val V1 = 202611160400
        const val V2 = 202611230400
    }
}
