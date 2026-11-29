package io.github.spysyweeb.beamline.app.online

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where "Add a missing place" is (batch O3). DUPLICATES: the duplicate warning before the summary. 0.1.43: the WAITING_*
 * phases say why the upload waits, as [EditPhase]'s do.
 */
enum class AddPhase { FORM, CHECKING, DUPLICATES, SUMMARY, UPLOADING, DONE, WAITING, WAITING_SIGN_IN, WAITING_BUSY, WAITING_NOT_SAVED, REFUSED }

/** The three answers to "Already on the map here" (docs/next-round.md item 25 b). */
enum class HereChoice { REPLACED, BOTH, SAME }

/**
 * "Add a missing place" at a pressed point (batch O3, docs/online-design.md 4.3; docs/next-round.md item
 * 25 b), from the form to the upload; Compose state, read on the main thread.
 *
 * When it opens it checks the spot: the installed pack at once ([packNear]), OSM's own map of the spot as
 * soon as it arrives ([OsmHttp.map], [SpotCheck.fromMap]; offline the pack alone). A business there
 * ([SpotCheck.here]) gives the line "Already on the map here" with [HereChoice]: one must be picked before
 * Next; with several, [hereFor] is the one the answer is about. Only an address there ([SpotCheck.bareAddress])
 * and no business: the new place's tags go onto it. Next runs the duplicate check ([SpotCheck.duplicates]);
 * a duplicate is shown with "Edit that one instead" and "It's a different place". The summary says what
 * happens; Upload puts it in the outbox (a new node, or for "My place replaced it" and an address an edit
 * with [EditData.replaceWith]) and sends it at once ([OutboxSender]). Nothing here logs.
 */
class AddSession(
    val lat: Double,
    val lon: Double,
    /** An outbox item looked at again (REVIEW, WAITING, REFUSED), or null. */
    private val itemId: String?,
    private val http: OsmHttp,
    private val outbox: OutboxStore,
    private val sender: OutboxSender,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    /** The installed pack's named POIs within the given metres of the point (SearchFeature.poisNear). */
    private val packNear: suspend (Double) -> List<NearbyPlace>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    var phase by mutableStateOf(AddPhase.FORM)
        private set
    val f = FormFields()
    /** OSM's map of the spot was read (false: offline or still coming; the pack alone so far). */
    var osmRead by mutableStateOf(false)
        private set
    var checking by mutableStateOf(true)
        private set
    var here by mutableStateOf<List<NearbyPlace>>(emptyList())
        private set
    var bare by mutableStateOf<NearbyPlace?>(null)
        private set
    var hereFor by mutableStateOf<NearbyPlace?>(null)
    var choice by mutableStateOf<HereChoice?>(null)
    var duplicates by mutableStateOf<List<NearbyPlace>>(emptyList())
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var lines by mutableStateOf<List<String>>(emptyList())
        private set
    var link by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<Int?>(null)
        private set
    /** 0.1.41 (OP-4): "My place replaced it" went and OpenStreetMap already had every value: nothing was uploaded. */
    var already by mutableStateOf(false)
        private set

    /** 0.1.43 (audit F74): OSM answered the map request with an error (busy), not "No connection". */
    var osmBusy by mutableStateOf(false)
        private set

    /** The line about the spot check: checking, offline, OSM busy (0.1.43, F74), or null once OSM's map was read. */
    val spotNotice: String? get() = when {
        checking -> OnlineTexts.ADD_CHECKING
        !osmRead && osmBusy -> OnlineTexts.ADD_BUSY
        !osmRead -> OnlineTexts.ADD_OFFLINE
        else -> null
    }
    /** 0.1.43 (audit F72c): Upload could not save the item ([OnlineTexts.OUTBOX_NOT_SAVED]); the summary stays. */
    var saveProblem by mutableStateOf<String?>(null)
        private set
    /**
     * 0.1.43 (audit F80): the screen was closed while the new place uploaded (AppFlows.closeAdd; main thread). One that
     * comes back then is not checked against OSM's map again for a form nobody sees: it lands on FORM.
     */
    var left = false
    private var places: List<NearbyPlace> = emptyList()
    private var decided: Set<String> = emptySet()
    private val id: String = itemId ?: java.util.UUID.randomUUID().toString()

    val isItem: Boolean get() = itemId != null
    val dirty: Boolean get() = (phase == AddPhase.FORM && (f.anyChanged || choice != null)) || phase == AddPhase.SUMMARY || phase == AddPhase.DUPLICATES

    /** Fills the form from an item looked at again, and checks the spot. */
    fun load() {
        outbox.byId(id)?.add?.let { a ->
            val am = MoreHours.of(a.tags)
            f.setValues(FormValues(a.tags["name"], a.tags["opening_hours"], a.tags["phone"], a.tags["website"], a.typeCode, am?.key, am?.let { a.tags[it.key] }))
            decided = a.decided
        }
        scope.launch {
            val pack = try { packNear(SpotCheck.BOX_M) } catch (_: Exception) { emptyList() }
            update(pack, null)
            osmBusy = false
            val osm = try {
                withContext(io) { SpotCheck.fromMap(http.map(box), lat, lon) }
            } catch (_: OsmError) {
                osmBusy = true   // 0.1.43 (F74): OSM answered with an error: busy, the pack alone for now
                null
            } catch (_: Exception) {
                null   // offline or refused: the pack alone (the outbox checks again before it goes)
            }
            if (osm != null) osmRead = true
            update(pack, osm)
            checking = false
        }
    }

    /** The box OSM's map of the spot is read for (0.1.43, F75: a pack node in it that OSM did not return is gone). */
    private val box: DoubleArray get() = SpotCheck.box(lat, lon)

    private fun update(pack: List<NearbyPlace>, osm: List<NearbyPlace>?) {
        places = SpotCheck.merge(pack, osm, box)
        here = SpotCheck.here(places)
        bare = if (here.isEmpty()) SpotCheck.bareAddress(places) else null
        // the answer stays about the same place when OSM's version of it arrives
        hereFor = hereFor?.let { h -> here.firstOrNull { it.osm != null && it.osm == h.osm } } ?: here.firstOrNull().takeIf { here.size == 1 }
    }

    /** "Next": checks the form and the spot, then the duplicates or the summary. [onSame]: "It's the same place" opens its edit form. */
    fun next(onSame: (NearbyPlace) -> Unit) {
        val type = f.type
        problem = when {
            type == null -> OnlineTexts.TYPE_NEEDED
            type.named && f.name.isBlank() -> OnlineTexts.NAME_NEEDED
            // 0.1.43 (F77): nothing longer than OSM takes
            f.nameProblem != null -> f.nameProblem
            f.phoneProblem != null -> f.phoneProblem
            f.websiteProblem != null -> f.websiteProblem
            f.hoursChanged && !f.hours.check() -> OnlineTexts.HOURS_CANNOT_WRITE
            EditSession.moreProblem(f) -> OnlineTexts.HOURS_CANNOT_WRITE
            f.hoursTooLong -> OnlineTexts.HOURS_CANNOT_WRITE
            here.isNotEmpty() && (choice == null || (choice != HereChoice.BOTH && hereFor == null)) -> OnlineTexts.HERE_NEEDED
            else -> null
        }
        if (problem != null || type == null) return
        if (choice == HereChoice.SAME) {
            hereFor?.let(onSame)
            return
        }
        // "My place replaced it": that object becomes the new place, so it is no duplicate of it. "Both are
        // here" leaves the others in the check: one of the same name there is still worth a warning.
        val about = if (choice == HereChoice.REPLACED) listOfNotNull(hereFor?.osm) else emptyList()
        decided = decided + about
        duplicates = SpotCheck.duplicates(type, f.name, places, decided)
        if (duplicates.isNotEmpty()) {
            phase = AddPhase.DUPLICATES
            return
        }
        toSummary()
    }

    /** "It's a different place: add mine" on the duplicate warning. */
    fun notDuplicates() {
        decided = decided + duplicates.mapNotNull { it.osm }
        duplicates = emptyList()
        toSummary()
    }

    /** The object the new place goes onto ("My place replaced it", or an address alone), or null for a new point. */
    private val onto: NearbyPlace?
        get() = when {
            choice == HereChoice.REPLACED -> hereFor
            here.isEmpty() -> bare
            else -> null
        }

    private fun toSummary() {
        val type = f.type ?: return
        val tags = EditSession.newTags(f)
        val o = onto
        lines = if (o == null) OnlineTexts.addLines(type, tags) else OnlineTexts.replaceLines(o.tags.ifEmpty { packTags(o) }, tags,
            BusinessTags.replace(o.tags.ifEmpty { packTags(o) }, tags), o.name)
        phase = AddPhase.SUMMARY
    }

    private fun packTags(o: NearbyPlace): Map<String, String> = buildMap {
        o.name?.let { put("name", it) }
        o.packHours?.let { put("opening_hours", it) }
        o.packPhone?.let { put("phone", it) }
        o.packWebsite?.let { put("website", it) }
    }

    fun backToForm() {
        phase = AddPhase.FORM
    }

    /** The changeset's comment the summary names ("Added restaurant Joe's", "Replaced Primo Tailoring with restaurant Joe's"). */
    fun commentPreview(): String {
        val type = f.type ?: return ""
        val tags = EditSession.newTags(f)
        val o = onto
        return if (o?.osm != null) OnlineTexts.replaceComment(o.name ?: o.typeWords ?: "a place", tags) else OnlineTexts.addComment(type, tags["name"])
    }

    /** 0.1.41 (53e, OP-6): the outbox item looked at again, as it is now (its [OutboxItem.atPlace]); null for a new place. */
    val stored: OutboxItem? get() = itemId?.let { outbox.byId(it) }

    /** 0.1.41 (53e, OP-6): what the summary's Upload would put in the outbox: a new place's tags, or the changes onto the place here. */
    val pendingChanges: Map<String, String?>
        get() {
            if (f.type == null) return emptyMap()
            val tags = EditSession.newTags(f)
            val o = onto
            return if (o?.osm != null) BusinessTags.replace(o.tags.ifEmpty { packTags(o) }, tags) else tags
        }

    /**
     * "Upload": into the outbox and sent at once when it can be (4.5). 0.1.41: [atPlace] (53e, decided at the tap) is
     * kept with the item; "My place replaced it" on a place read from OSM keeps its kind tags (OP-2) and, for a node,
     * its point (53a's move check).
     */
    fun upload(atPlace: Boolean = false) {
        val type = f.type ?: return
        val tags = EditSession.newTags(f)
        val o = onto
        val item = if (o?.osm != null) {
            val base = o.tags.ifEmpty { packTags(o) }
            val changes = BusinessTags.replace(base, tags)
            val node = o.fromOsm && OsmRef.parse(o.osm)?.type == OsmType.NODE
            OutboxItem(
                id = id, lat = o.lat, lon = o.lon, text = lines.joinToString("\n"), placeName = o.name ?: o.typeWords,
                createdMs = now(),
                edit = EditData(
                    o.osm, o.version, changes.keys.mapNotNull { k -> base[k]?.let { k to it } }.toMap(), changes,
                    OnlineTexts.replaceComment(o.name ?: o.typeWords ?: "a place", tags), replaceWith = tags, packOsm = o.packOsm ?: o.osm,
                    nodeLat = o.lat.takeIf { node }, nodeLon = o.lon.takeIf { node },
                    kind = if (o.fromOsm) EditPlans.kindOf(base) else null,
                ),
                atPlace = atPlace,
            )
        } else {
            OutboxItem(
                id = id, lat = lat, lon = lon, text = lines.joinToString("\n"), placeName = tags["name"] ?: type.label, createdMs = now(),
                add = AddData(type.code, tags, OnlineTexts.addComment(type, tags["name"]), decided), atPlace = atPlace,
            )
        }
        // 0.1.43 (F72c): a file that cannot be written leaves the summary as it is, and says so
        if (outbox.put(item) == PutResult.NOT_SAVED) {
            saveProblem = OnlineTexts.OUTBOX_NOT_SAVED
            return
        }
        saveProblem = null
        already = false
        phase = AddPhase.UPLOADING
        scope.launch {
            // 0.1.43 (the fixer's review of F5, F72): the pass's result says why the new place still waits
            val r = sender.sendWaiting()
            val now = outbox.byId(id)
            when (now?.state) {
                OutboxState.SENT -> {
                    link = now.link
                    already = now.edit != null && now.edit.changeset == null
                    phase = AddPhase.DONE
                }
                OutboxState.REVIEW -> {
                    // a duplicate appeared on OSM meanwhile (or the place changed): look again (F80: not for a closed screen)
                    phase = AddPhase.FORM
                    problem = OnlineTexts.ADD_REVIEW
                    if (!left) {
                        checking = true
                        load()
                    }
                }
                OutboxState.REFUSED -> {
                    status = now.status
                    phase = AddPhase.REFUSED
                }
                else -> phase = when (r.waitWhy) {
                    WaitWhy.SIGN_IN -> AddPhase.WAITING_SIGN_IN
                    WaitWhy.BUSY -> AddPhase.WAITING_BUSY
                    WaitWhy.NOT_SAVED -> AddPhase.WAITING_NOT_SAVED
                    WaitWhy.OFFLINE -> AddPhase.WAITING
                }
            }
        }
    }

    fun delete() {
        itemId?.let { outbox.delete(it) }
    }
}
