package io.github.spysyweeb.beamline.feature.search

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.map.MapPoi
import io.github.spysyweeb.beamline.api.model.GeoPoint
import io.github.spysyweeb.beamline.api.model.Place
import io.github.spysyweeb.beamline.api.model.PlaceSource
import io.github.spysyweeb.beamline.api.model.SavedKind
import io.github.spysyweeb.beamline.api.model.SavedPlace
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.AIRPORT
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.MALL
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.MUSEUM
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.PITTSBURGH
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.ZOO
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.gps
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.mallPlace
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.museumPlace
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.units
import io.github.spysyweeb.beamline.feature.search.SearchFeatureTest.Companion.withMaps
import io.github.spysyweeb.beamline.search.RecentPlaces
import io.github.spysyweeb.beamline.search.awaitStoreWrites
import io.github.spysyweeb.beamline.search.saved.SaveResult
import io.github.spysyweeb.beamline.search.saved.SavedPlaces
import io.github.spysyweeb.beamline.search.saved.SavedRules
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** SavedPlacesFeature (docs/architecture-saved-places.md 2.2-2.6 and 10.1 :feature:search items 5 and 7). Made-up places. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedPlacesFeatureTest {
    @TempDir
    lateinit var dir: File

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val installed = MutableStateFlow(withMaps())
    private lateinit var recents: RecentPlaces
    private lateinit var store: SavedPlaces
    private lateinit var f: SavedPlacesFeature

    @BeforeEach
    fun setUp() {
        recents = RecentPlaces(File(dir, "recents.json"))
        store = SavedPlaces(File(dir, "saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        f = SavedPlacesFeature(store, recents, installed, MutableStateFlow(units), scope)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        awaitStoreWrites()
    }

    private val ui get() = f.ui.value
    private val list get() = ui.list!!

    private fun done(r: SaveResult) = (r as SaveResult.Done).place!!
    private fun home(p: Place = museumPlace) = done(store.save(p, SavedKind.HOME))
    private fun other(name: String, p: Place) = done(store.save(p, SavedKind.OTHER, name))
    private fun pin(p: GeoPoint) = Place("Point on the map", p, PlaceSource.MAP_PIN)

    // ---------------------------------------------------------------- the list (2.6)
    @Test
    fun listRowsAndTexts() {
        f.openList(null, gps)
        scope.runCurrent()
        assertEquals(listOf("Set home", "Set work"), list.rows.map { it.title })
        assertEquals("Places you save from search or the map show here.", list.hint)
        assertTrue(list.canAdd)
        assertTrue(list.showOnMap)
        assertNull(list.notice)
        assertFalse(list.pickOnly)
        val h = home()
        val mom = other("Mom's", Place("Erie Art Museum", GeoPoint(42.13108, -80.08557), PlaceSource.SEARCH, "20 East 5th Street, Erie"))
        val quokka = other("Quokka Shop", mallPlace)
        scope.runCurrent()
        assertEquals(listOf("Home", "Set work", "Mom's", "Quokka Shop"), list.rows.map { it.title })
        val row = list.rows[0]
        assertEquals(h.id, row.savedId)
        assertEquals("Erie Maritime Museum, 100 East Front Street, Erie", row.subtitle)
        assertEquals("Edit Home", row.editLabel)
        assertTrue(row.distanceText!!.endsWith("mi"))
        assertEquals("Edit Mom's", list.rows[2].editLabel)
        assertEquals(quokka.id, list.rows[3].savedId)
        assertNull(list.rows[1].editLabel)
        assertNull(list.hint)
        // outside the routing tiles: the note
        other("Point State Park", Place("Point State Park", PITTSBURGH, PlaceSource.SEARCH))
        scope.runCurrent()
        assertEquals("Outside the installed maps", list.rows.first { it.title == "Point State Park" }.note)
        assertTrue(mom.id.isNotEmpty())
    }

    @Test
    fun atTheLimit() {
        for (i in 0 until 100) other("Place $i", Place("P$i", GeoPoint(41.0 + i * 0.01, -78.0), PlaceSource.SEARCH))
        f.openList(null, gps)
        assertFalse(list.canAdd)
        assertEquals("You can save 100 places besides Home and Work. Remove one to add another.", list.hint)
        assertNull(f.onEvent(SavedEvent.AddTapped))
    }

    @Test
    fun pickOnlyLists() {
        val h = home()
        other("Quokka Shop", mallPlace)
        for (m in listOf(SearchMode.ADD_STOP, SearchMode.SET_START)) {
            f.openList(m, gps, destination = h.toPlace())
            assertTrue(list.pickOnly)
            assertFalse(list.canAdd)
            assertNull(list.hint)
            assertEquals(listOf("Home", "Quokka Shop"), list.rows.map { it.title })   // no Set rows
            assertTrue(list.rows.all { it.editLabel == null })
        }
        assertEquals("Already your destination", list.rows[0].note)
        assertNull(f.onEvent(SavedEvent.RowTapped(h.id)))                              // SET_START: the destination does nothing
    }

    @Test
    fun notices() {
        File(dir, "saved-places.json").writeText("{")
        val broken = SavedPlaces(File(dir, "saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        val g = SavedPlacesFeature(broken, recents, installed, MutableStateFlow(units), scope)
        g.openList(null, gps)
        assertEquals(Texts.BROKEN_NOTICE, g.ui.value.list!!.notice)
        g.onEvent(SavedEvent.NoticeDismissed)
        assertNull(g.ui.value.list!!.notice)
        File(dir, "n").mkdirs()
        File(dir, "n/saved-places.json").writeText("""{"format":"beamline-saved-places/2","places":[]}""")
        val newer = SavedPlaces(File(dir, "n/saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        val n = SavedPlacesFeature(newer, recents, installed, MutableStateFlow(units), scope)
        n.openList(null, gps)
        assertEquals(Texts.NEWER_NOTICE, n.ui.value.list!!.notice)
        assertEquals(emptyList<SavedRowUi>(), n.ui.value.list!!.rows)
        assertFalse(n.ui.value.list!!.canAdd)
        assertNull(n.ui.value.list!!.hint)
        // audit F97 part 4 (0.1.44): OK takes the card away; its sentence stays as the list's line
        n.onEvent(SavedEvent.NoticeDismissed)
        assertNull(n.ui.value.list!!.notice)
        assertEquals(Texts.NEWER_NOTICE, n.ui.value.list!!.hint)
        // a failed write
        File(dir, "w").mkdirs()
        val wf = SavedPlaces(File(dir, "w/saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        File(dir, "w/saved-places.json.tmp").mkdirs()
        File(dir, "w/saved-places.json.tmp/x").writeText("x")
        val w = SavedPlacesFeature(wf, recents, installed, MutableStateFlow(units), scope)
        w.openList(null, gps)
        wf.save(museumPlace, SavedKind.HOME)
        scope.runCurrent()
        assertEquals("Could not save. The phone may be out of space.", w.ui.value.list!!.notice)
    }

    @Test
    fun rowTapsForEachOpening() {
        val h = home()
        val far = other("Point State Park", Place("Point State Park", PITTSBURGH, PlaceSource.SEARCH))
        f.openList(SearchMode.GO_TO, gps)
        assertEquals(SavedOutput.PlanTrip(h.toPlace()), f.onEvent(SavedEvent.RowTapped(h.id)))
        assertNull(ui.list)                                         // closed after a pick
        f.openList(SearchMode.GO_TO, gps)
        assertEquals(SavedOutput.ShowPlace(far.toPlace()), f.onEvent(SavedEvent.RowTapped(far.id)))
        f.openList(SearchMode.ADD_STOP, gps)
        assertEquals(SavedOutput.Picked(h.toPlace(), SearchMode.ADD_STOP), f.onEvent(SavedEvent.RowTapped(h.id)))
        f.openList(SearchMode.SET_START, gps)
        assertEquals(SavedOutput.Picked(h.toPlace(), SearchMode.SET_START), f.onEvent(SavedEvent.RowTapped(h.id)))
        f.openList(null, gps)                                       // from Settings: the row's Edit menu over the list (audit F97)
        assertNull(f.onEvent(SavedEvent.RowTapped(h.id)))
        assertEquals("Home", (ui.dialog as SavedDialogUi.Menu).title)
        assertTrue(ui.list != null)
        f.onEvent(SavedEvent.DialogDismiss)
        f.openList(null, gps)
        assertEquals(SavedOutput.SearchToSave(SaveTarget.Work), f.onEvent(SavedEvent.SlotTapped(SavedKind.WORK)))
        assertEquals(SavedOutput.SearchToSave(SaveTarget.NewPlace), f.onEvent(SavedEvent.AddTapped))
        assertEquals(SavedOutput.Closed, f.onEvent(SavedEvent.Back))
        assertNull(ui.list)
        assertNull(f.onEvent(SavedEvent.RowTapped("s00000000000000ff")))
    }

    @Test
    fun switchWritesShowOnMap() {
        f.openList(null, gps)
        f.onEvent(SavedEvent.ShowOnMapChanged(false))
        assertFalse(store.showOnMap.value)
        assertFalse(list.showOnMap)
        assertTrue(File(dir, "saved-places.json").readText().contains("\"show_on_map\":false"))
    }

    // ---------------------------------------------------------------- the Edit menu and its dialogs
    @Test
    fun menusPerKind() {
        val h = home()
        val w = done(store.save(pin(AIRPORT), SavedKind.WORK))
        val q = other("Quokka Shop", mallPlace)
        f.openEdit(h.id)
        assertEquals(SavedDialogUi.Menu("Home", listOf(MenuItemUi(EditAction.MOVE, "Change location"), MenuItemUi(EditAction.DELETE, "Remove home"))), ui.dialog)
        f.openEdit(w.id)
        assertEquals(listOf("Change location", "Remove work"), (ui.dialog as SavedDialogUi.Menu).items.map { it.label })
        f.openEdit(q.id)
        assertEquals(SavedDialogUi.Menu("Quokka Shop", listOf("Rename", "Change location", "Make home", "Make work", "Remove")
            .zip(listOf(EditAction.RENAME, EditAction.MOVE, EditAction.MAKE_HOME, EditAction.MAKE_WORK, EditAction.DELETE)) { l, a -> MenuItemUi(a, l) }), ui.dialog)
        // Change location -> search in SAVE mode for Move
        assertEquals(SavedOutput.SearchToSave(SaveTarget.Move(q.id)), f.onEvent(SavedEvent.MenuChosen(EditAction.MOVE)))
        assertNull(ui.dialog)
    }

    @Test
    fun confirmTexts() {
        val h = home()
        val q = other("Quokka Shop", mallPlace)
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        // P58: Remove's confirm is red, as the menu's Remove
        assertEquals(SavedDialogUi.Confirm("Remove Quokka Shop?", null, "Remove", destructive = true), ui.dialog)
        f.onEvent(SavedEvent.DialogDismiss)
        f.openEdit(h.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        assertEquals(SavedDialogUi.Confirm("Remove your home?", null, "Remove", destructive = true), ui.dialog)
        f.onEvent(SavedEvent.DialogDismiss)
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.MAKE_HOME))
        assertEquals(SavedDialogUi.Confirm("Make Quokka Shop your home?",
            "Your current home (Erie Maritime Museum, 100 East Front Street, Erie) will be removed. It will be called Home.", "Make home"), ui.dialog)
        f.onEvent(SavedEvent.DialogConfirm)
        assertEquals(SavedKind.HOME, store.byId(q.id)!!.kind)
        assertNull(store.byId(h.id))
        assertNull(ui.dialog)
        val r = other("Mom's", Place("Erie Art Museum", GeoPoint(42.13108, -80.08557), PlaceSource.SEARCH))
        f.openEdit(r.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.MAKE_WORK))
        assertEquals(SavedDialogUi.Confirm("Make Mom's your work?", "It will be called Work.", "Make work"), ui.dialog)
    }

    @Test
    fun renameDialog() {
        home()
        val q = other("Quokka Shop", mallPlace)
        other("Mom's", Place("Erie Art Museum", GeoPoint(42.13108, -80.08557), PlaceSource.SEARCH))
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.RENAME))
        assertEquals(SavedDialogUi.Rename("Quokka Shop", null, true), ui.dialog)
        for ((text, problem) in listOf(
            "" to "Type a name.", "***" to "Use at least one letter or number.", "x".repeat(41) to "Up to 40 characters.",
            "moms" to "You already have a place called Mom's.", "home" to "Use Make home to make this your home.",
            "Work!" to "Use Make work to make this your work.",
        )) {
            f.onEvent(SavedEvent.NameChanged(text))
            val d = ui.dialog as SavedDialogUi.Rename
            assertEquals(problem, d.problem, text)
            assertFalse(d.canConfirm)
            assertNull(f.onEvent(SavedEvent.DialogConfirm))
        }
        f.onEvent(SavedEvent.NameChanged("QUOKKA SHOP"))   // its own name in another case is fine
        assertTrue((ui.dialog as SavedDialogUi.Rename).canConfirm)
        f.onEvent(SavedEvent.NameChanged("Quokka Mall"))
        assertNull(f.onEvent(SavedEvent.DialogConfirm))
        assertEquals("Quokka Mall", store.byId(q.id)!!.name)
        assertNull(ui.dialog)
    }

    @Test
    fun saveDialogDefaultsProblemsAndReplace() {
        // a search result: its own name, "Other" chosen, "Save"
        f.openSave(mallPlace)
        var d = ui.dialog as SavedDialogUi.Save
        assertEquals("Millcreek Mall", d.placeTitle)
        assertEquals("5800 Peach Street, Erie", d.placeSubtitle)
        assertEquals("Millcreek Mall", d.name)
        assertEquals(listOf("Home", "Work", "Other"), d.kinds.map { it.label })
        assertEquals(listOf(false, false, true), d.kinds.map { it.selected })
        assertEquals("Save", d.confirmText)
        assertTrue(d.canConfirm)
        assertNull(d.problem)
        // a point: empty name, no problem line yet, Save on (P57): a tap says what is needed and saves nothing
        f.openSave(Place("Dropped pin", ZOO, PlaceSource.MAP_PIN, "42.09710, -80.07578"))
        d = ui.dialog as SavedDialogUi.Save
        assertEquals("", d.name)
        assertTrue(d.canConfirm)
        assertNull(d.problem)
        assertNull(f.onEvent(SavedEvent.DialogConfirm))
        d = ui.dialog as SavedDialogUi.Save
        assertEquals("Type a name.", d.problem)
        assertFalse(d.canConfirm)
        assertTrue(store.places.value.isEmpty())
        f.onEvent(SavedEvent.NameChanged("Zoo gate"))
        d = ui.dialog as SavedDialogUi.Save
        assertTrue(d.canConfirm)
        assertNull(d.problem)
        f.onEvent(SavedEvent.NameChanged("x"))
        f.onEvent(SavedEvent.NameChanged(""))
        assertEquals("Type a name.", (ui.dialog as SavedDialogUi.Save).problem)
        // a long name is cut to 40 characters as the eye counts them
        f.openSave(Place("A".repeat(60), MALL, PlaceSource.MAP_POI))
        assertEquals("A".repeat(40), (ui.dialog as SavedDialogUi.Save).name)
        // reserved and taken names, and "Choose Home above"
        val h = home()
        other("Quokka Shop", Place("Erie Art Museum", GeoPoint(42.13108, -80.08557), PlaceSource.SEARCH))
        f.openSave(mallPlace)
        for ((text, problem) in listOf("Home" to "Choose Home above to save your home.", "work" to "Choose Work above to save your work.",
            "quokka shop" to "You already have a place called Quokka Shop.")) {
            f.onEvent(SavedEvent.NameChanged(text))
            assertEquals(problem, (ui.dialog as SavedDialogUi.Save).problem)
        }
        // the place is already saved: "This place is already saved as Home."
        f.openSave(museumPlace)
        assertEquals("This place is already saved as Home.", (ui.dialog as SavedDialogUi.Save).problem)
        // Home chosen with a Home: the replace line and "Replace"; the name field hidden
        f.openSave(mallPlace)
        f.onEvent(SavedEvent.KindChosen(SavedKind.HOME))
        d = ui.dialog as SavedDialogUi.Save
        assertNull(d.name)
        assertEquals("This replaces your home: Erie Maritime Museum, 100 East Front Street, Erie.", d.replaceText)
        assertEquals("Replace", d.confirmText)
        assertTrue(d.canConfirm)
        val out = f.onEvent(SavedEvent.DialogConfirm) as SavedOutput.Saved
        assertEquals(SavedKind.HOME, out.place.kind)
        assertNull(store.byId(h.id))
        assertEquals(MALL, store.home()!!.point)
        // Work chosen with no Work: "Save", no replace line
        f.openSave(Place("Erie International Airport", AIRPORT, PlaceSource.MAP_POI))
        f.onEvent(SavedEvent.KindChosen(SavedKind.WORK))
        d = ui.dialog as SavedDialogUi.Save
        assertNull(d.replaceText)
        assertEquals("Save", d.confirmText)
        // the limit, only with "Other"
        for (i in 0 until 99) other("Place $i", Place("P$i", GeoPoint(41.0 + i * 0.01, -78.0), PlaceSource.SEARCH))
        f.openSave(Place("Erie Zoo", ZOO, PlaceSource.SEARCH))
        assertEquals("You can save 100 places besides Home and Work. Remove one to save another.", (ui.dialog as SavedDialogUi.Save).problem)
        f.onEvent(SavedEvent.KindChosen(SavedKind.WORK))
        assertTrue((ui.dialog as SavedDialogUi.Save).canConfirm)
        // the problem shown after a failed write
        f.onEvent(SavedEvent.DialogDismiss)
        assertNull(ui.dialog)
    }

    // ---------------------------------------------------------------- SP30: removing a place removes its recents
    @Test
    fun removingHomeForgetsItsRecents() {
        recents.add(Place("Erie Maritime Museum", GeoPoint(MUSEUM.lat + 0.0002, MUSEUM.lon), PlaceSource.SEARCH, "Erie"))
        recents.add(mallPlace)
        val h = home()
        f.openEdit(h.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        f.onEvent(SavedEvent.DialogConfirm)
        assertNull(store.home())
        assertEquals(listOf("Millcreek Mall"), recents.places.value.map { it.name })
        // replacing Home through "Replace" forgets the old Home's recents too
        recents.add(museumPlace)
        home()
        f.openSave(mallPlace)
        f.onEvent(SavedEvent.KindChosen(SavedKind.HOME))
        f.onEvent(SavedEvent.DialogConfirm)
        assertEquals(listOf("Millcreek Mall"), recents.places.value.map { it.name })
    }

    // ---------------------------------------------------------------- the map pick (SP16, SP24, SP25)
    @Test
    fun mapPick() {
        val prompts = mapOf(SaveTarget.Home to ("Tap the map at your home" to "Set home"), SaveTarget.Work to ("Tap the map at your work" to "Set work"),
            SaveTarget.NewPlace to ("Tap the map at the place" to "Save"), SaveTarget.Move("s0000000000000001") to ("Tap the map at the new location" to "Use this point"),
            SaveTarget.Start to ("Tap the map where the trip starts" to "Use as start"))
        for ((t, texts) in prompts) {
            f.startMapPick(t)
            val p = ui.mapPick!!
            assertEquals(texts.first, p.prompt)
            assertEquals(texts.second, p.confirmText)
            assertEquals("No point chosen yet", p.title)
            assertNull(p.place)
            assertFalse(p.canConfirm)
        }
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(GeoPoint(42.136459, -80.087181), null, 17.0)
        var p = ui.mapPick!!
        assertEquals("Point on the map", p.title)
        assertEquals("42.13646, -80.08718", p.subtitle)
        assertTrue(p.canConfirm)
        assertNull(p.problem)
        f.onMapTap(GeoPoint(42.136459, -80.087181), null, 14.0)
        p = ui.mapPick!!
        assertEquals("Zoom in to choose the exact spot.", p.problem)
        assertFalse(p.canConfirm)
        assertNull(f.onEvent(SavedEvent.PickConfirm))
        // a POI label is exact at any zoom
        f.onMapTap(MUSEUM, MapPoi("Erie Maritime Museum", "museum", MUSEUM), 12.0)
        p = ui.mapPick!!
        assertEquals("Erie Maritime Museum", p.title)
        assertTrue(p.canConfirm)
        // outside every pack box
        f.onMapTap(GeoPoint(41.4993, -81.6944), null, 17.0)
        assertEquals("Add this state to choose a point here.", ui.mapPick!!.problem)
        // inside the pack box but outside the routing tiles: the note, confirm on
        f.onMapTap(PITTSBURGH, null, 17.0)
        assertEquals("Outside the installed maps", ui.mapPick!!.note)
        assertTrue(ui.mapPick!!.canConfirm)
        // confirm for Home
        f.onMapTap(ZOO, null, 17.0)
        val ended = f.onEvent(SavedEvent.PickConfirm) as SavedOutput.PickEnded
        assertEquals(SavedKind.HOME, ended.place!!.kind)
        assertEquals("42.09710, -80.07578", ended.place!!.placeName)
        assertNull(ui.mapPick)
        // Work, Move and cancel
        f.startMapPick(SaveTarget.Work)
        f.onMapTap(AIRPORT, null, 16.0)
        assertEquals(SavedKind.WORK, (f.onEvent(SavedEvent.PickConfirm) as SavedOutput.PickEnded).place!!.kind)
        val q = other("Quokka Shop", mallPlace)
        f.startMapPick(SaveTarget.Move(q.id))
        f.onMapTap(MUSEUM, null, 18.0)
        val moved = (f.onEvent(SavedEvent.PickConfirm) as SavedOutput.PickEnded).place!!
        assertEquals(q.id, moved.id)
        assertEquals("42.13646, -80.08718", moved.placeName)
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(MALL, null, 17.0)
        assertEquals(SavedOutput.PickEnded(null), f.onEvent(SavedEvent.PickCancel))
        assertNull(ui.mapPick)
        // NewPlace: the save dialog over the map; Cancel returns to the pick; Save ends it
        f.startMapPick(SaveTarget.NewPlace)
        f.onMapTap(ZOO, null, 17.0)
        assertNull(f.onEvent(SavedEvent.PickConfirm))
        assertTrue(ui.dialog is SavedDialogUi.Save)
        f.onEvent(SavedEvent.DialogDismiss)
        assertTrue(ui.mapPick != null && ui.dialog == null)
        f.onEvent(SavedEvent.PickConfirm)
        f.onEvent(SavedEvent.NameChanged("Zoo gate"))
        val saved = f.onEvent(SavedEvent.DialogConfirm) as SavedOutput.PickEnded
        assertEquals("Zoo gate", saved.place!!.name)
        assertNull(ui.mapPick)
    }

    /** P22: Change start's "Choose on the map": the point is the trip's start; nothing is saved. */
    @Test
    fun startChosenOnTheMapIsPickedNotSaved() {
        f.startMapPick(SaveTarget.Start)
        assertNull(f.onEvent(SavedEvent.PickConfirm))                 // no point yet
        f.onMapTap(ZOO, null, 17.0)
        val out = f.onEvent(SavedEvent.PickConfirm) as SavedOutput.Picked
        assertEquals(SearchMode.SET_START, out.mode)
        assertEquals(ZOO, out.place.point)
        assertEquals(PlaceSource.MAP_PIN, out.place.source)
        assertNull(ui.mapPick)
        assertTrue(store.places.value.isEmpty())
        // a POI label is the start as it is; the pick's rules stay (zoom in for a point)
        f.startMapPick(SaveTarget.Start)
        f.onMapTap(MUSEUM, MapPoi("Erie Maritime Museum", "museum", MUSEUM), 12.0)
        assertEquals(SavedOutput.Picked(Place("Erie Maritime Museum", MUSEUM, PlaceSource.MAP_POI), SearchMode.SET_START), f.onEvent(SavedEvent.PickConfirm))
        f.startMapPick(SaveTarget.Start)
        f.onMapTap(ZOO, null, 14.0)
        assertNull(f.onEvent(SavedEvent.PickConfirm))
        assertTrue(store.places.value.isEmpty())
    }

    /** P58 (0.1.40): Remove gives Removed (the app's Undo bar); Undo puts the place back once. */
    @Test
    fun removeOffersUndo() {
        val q = other("Quokka Shop", mallPlace)
        val h = home()
        f.openList(null, gps)
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        assertEquals(SavedDialogUi.Confirm("Remove Quokka Shop?", null, "Remove", destructive = true), ui.dialog)
        assertEquals(SavedOutput.Removed(q), f.onEvent(SavedEvent.DialogConfirm))
        assertNull(store.byId(q.id))
        assertNull(ui.dialog)
        scope.runCurrent()
        assertEquals(listOf("Home", "Set work"), list.rows.map { it.title })
        assertNull(f.onEvent(SavedEvent.UndoRemove(q.id)))
        assertEquals(q, store.byId(q.id))
        scope.runCurrent()
        assertEquals(listOf("Home", "Set work", "Quokka Shop"), list.rows.map { it.title })
        // a second Undo, or an Undo of another id, changes nothing
        f.onEvent(SavedEvent.UndoRemove(q.id))
        f.onEvent(SavedEvent.UndoRemove("s00000000000000ff"))
        assertEquals(2, store.places.value.size)
        // Home: its Undo too; a removal that finds the place already gone gives nothing
        f.openEdit(h.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        assertEquals(SavedOutput.Removed(h), f.onEvent(SavedEvent.DialogConfirm))
        f.onEvent(SavedEvent.UndoRemove(h.id))
        assertEquals(h, store.home())
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        store.delete(q.id)
        assertNull(f.onEvent(SavedEvent.DialogConfirm))
    }

    /** P18 (0.1.40): the map pick's point shows its street once the app found it, and is saved with it. */
    @Test
    fun mapPickShowsAndKeepsTheStreet() {
        f.startMapPick(SaveTarget.Work)
        f.onMapTap(AIRPORT, null, 17.0)
        assertEquals("42.08418, -80.17321", ui.mapPick!!.subtitle)
        f.streetFound(AIRPORT, "Near West 12th Street, Erie")
        assertEquals("Near West 12th Street, Erie", ui.mapPick!!.subtitle)
        assertEquals("Point on the map", ui.mapPick!!.title)
        assertEquals("Near West 12th Street, Erie", ui.mapPick!!.place!!.subtitle)
        // another point's answer, or a blank line, changes nothing
        f.streetFound(MALL, "Near Peach Street, Erie")
        f.streetFound(AIRPORT, " ")
        assertEquals("Near West 12th Street, Erie", ui.mapPick!!.subtitle)
        val ended = f.onEvent(SavedEvent.PickConfirm) as SavedOutput.PickEnded
        assertEquals("Near West 12th Street, Erie", ended.place!!.placeName)
        assertEquals("Near West 12th Street, Erie", ended.place!!.description)
        f.openList(null, gps)
        scope.runCurrent()
        assertEquals("Near West 12th Street, Erie", list.rows.first { it.title == "Work" }.subtitle)
        // a late answer for the first point after a second tap: the second point keeps its coordinates
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(AIRPORT, null, 17.0)
        f.onMapTap(ZOO, null, 17.0)
        f.streetFound(AIRPORT, "Near West 12th Street, Erie")
        assertEquals("42.09710, -80.07578", ui.mapPick!!.subtitle)
        // a POI label keeps its own name and its coordinates line
        f.onMapTap(MUSEUM, MapPoi("Erie Maritime Museum", "museum", MUSEUM), 12.0)
        f.streetFound(MUSEUM, "Near East Front Street, Erie")
        assertEquals("Erie Maritime Museum", ui.mapPick!!.title)
        assertEquals("42.13646, -80.08718", ui.mapPick!!.subtitle)
    }

    /** P18: a save dialog over a point takes the street that arrives while it is open. */
    @Test
    fun aSaveDialogOverAPointTakesTheStreet() {
        f.openSave(Place("Dropped pin", ZOO, PlaceSource.MAP_PIN, "42.09710, -80.07578"))
        f.streetFound(ZOO, "Near West 38th Street, Erie")
        assertEquals("Near West 38th Street, Erie", (ui.dialog as SavedDialogUi.Save).placeSubtitle)
        assertEquals("Dropped pin", (ui.dialog as SavedDialogUi.Save).placeTitle)
        f.onEvent(SavedEvent.NameChanged("Zoo gate"))
        val saved = f.onEvent(SavedEvent.DialogConfirm) as SavedOutput.Saved
        assertEquals("Zoo gate", saved.place.name)
        assertEquals("Near West 38th Street, Erie", saved.place.placeName)
        // a dialog over a named place, or over another point, is left as it is
        f.openSave(mallPlace)
        f.streetFound(MALL, "Near Peach Street, Erie")
        assertEquals("5800 Peach Street, Erie", (ui.dialog as SavedDialogUi.Save).placeSubtitle)
        f.openSave(Place("Dropped pin", AIRPORT, PlaceSource.MAP_PIN, "42.08418, -80.17321"))
        f.streetFound(ZOO, "Near West 38th Street, Erie")
        assertEquals("42.08418, -80.17321", (ui.dialog as SavedDialogUi.Save).placeSubtitle)
    }

    /**
     * Plan 6.2 (0.1.40), as audit F97 (0.1.44) leaves it (rule SP16): a point saved in an earlier run of the app keeps its
     * coordinates when a street is found at it (a pin or a link opened at that same point); only a point saved or moved in
     * this run takes the line (aConfirmBeforeTheStreetAnswerStillGetsTheStreet). A street for another point changes nothing.
     */
    @Test
    fun aSavedPointKeepsItsCoordinatesWhenAStreetIsFound() {
        val w = done(store.save(pin(AIRPORT), SavedKind.WORK))
        assertEquals("42.08418, -80.17321", w.placeName)
        // the next run of the app: the same file, a new store and feature
        val again = SavedPlaces(File(dir, "saved-places.json"), SavedRules.bundled(), Executor { it.run() })
        val next = SavedPlacesFeature(again, recents, installed, MutableStateFlow(units), scope)
        assertEquals(w, again.work())
        next.streetFound(AIRPORT, "Near West 12th Street, Erie")
        assertEquals(w, again.work())
        next.streetFound(ZOO, "Near West 38th Street, Erie")
        assertEquals(w, again.work())
    }

    /**
     * Audit F97 part 3: a point picked or found at full precision ("Use my position", a map tap) is saved at its point
     * rounded to 6 decimals but named by the text of the unrounded point; the street found for the saved point still
     * names it, whichever way the fifth decimal rounds.
     */
    @Test
    fun aConfirmWithAFullPrecisionPointStillGetsTheStreet() {
        val p = GeoPoint(42.1293449, -80.0851)
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(p, null, 17.0)
        f.onEvent(SavedEvent.PickConfirm)
        val h = store.home()!!
        assertEquals("42.12934, -80.08510", h.placeName)
        assertEquals(GeoPoint(42.129345, -80.0851), h.point)
        f.streetFound(h.point, "Near State Street, Erie")
        assertEquals("Near State Street, Erie", store.home()!!.placeName)
        assertEquals(h.id, store.home()!!.id)
    }

    /** Audit F97 part 3 (0.1.44): "Set home" tapped before the street answer came: Home takes the street when it comes. */
    @Test
    fun aConfirmBeforeTheStreetAnswerStillGetsTheStreet() {
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(ZOO, null, 17.0)
        val ended = f.onEvent(SavedEvent.PickConfirm) as SavedOutput.PickEnded
        assertEquals("42.09710, -80.07578", ended.place!!.placeName)
        f.streetFound(ZOO, "Near West 38th Street, Erie")
        val h = store.home()!!
        assertEquals("Near West 38th Street, Erie", h.placeName)
        assertEquals(ended.place!!.id, h.id)
        assertEquals(SavedKind.HOME, h.kind)
        assertEquals(ZOO, h.point)
        // a place named by the user keeps its name; a named place is never rewritten
        val q = other("Quokka Shop", pin(AIRPORT))
        f.streetFound(AIRPORT, "Near West 12th Street, Erie")
        assertEquals("Quokka Shop", store.byId(q.id)!!.name)
        assertEquals("Near West 12th Street, Erie", store.byId(q.id)!!.placeName)
        val m = other("Mall", mallPlace)
        f.streetFound(MALL, "Near Peach Street, Erie")
        assertEquals(m, store.byId(m.id))
    }

    /** Audit F97 part 1 (0.1.44): zooming in after the tap turns the confirm on; zooming out again never turns it off. */
    @Test
    fun zoomingInAfterTheTapTurnsTheButtonOn() {
        f.startMapPick(SaveTarget.Home)
        f.onMapZoom(17.0)                                            // no point yet: nothing
        assertFalse(ui.mapPick!!.canConfirm)
        f.onMapTap(ZOO, null, 14.0)
        assertEquals("Zoom in to choose the exact spot.", ui.mapPick!!.problem)
        assertFalse(ui.mapPick!!.canConfirm)
        f.onMapZoom(17.0)
        assertNull(ui.mapPick!!.problem)
        assertTrue(ui.mapPick!!.canConfirm)
        f.onMapZoom(12.0)
        assertTrue(ui.mapPick!!.canConfirm)
    }

    /** Audit F97 part 2 (0.1.44): a point outside every state says only "Add this state ..."; one off the routing tiles the note. */
    @Test
    fun aPointOutsideEveryStateShowsOneLine() {
        f.startMapPick(SaveTarget.Home)
        f.onMapTap(GeoPoint(41.4993, -81.6944), null, 17.0)
        assertEquals("Add this state to choose a point here.", ui.mapPick!!.problem)
        assertNull(ui.mapPick!!.note)
        f.onMapTap(PITTSBURGH, null, 17.0)
        assertNull(ui.mapPick!!.problem)
        assertEquals("Outside the installed maps", ui.mapPick!!.note)
    }

    /** Audit F46 (0.1.44): a tap outside closes the Edit menu and a question, never Save place or Rename. */
    @Test
    fun onlyTheMenuAndAQuestionCloseOnATapOutside() {
        val q = other("Quokka Shop", mallPlace)
        f.openEdit(q.id)
        assertTrue(scrimDismisses(ui.dialog as SavedDialogUi.Menu))
        f.onEvent(SavedEvent.MenuChosen(EditAction.RENAME))
        assertFalse(scrimDismisses(ui.dialog as SavedDialogUi.Rename))
        f.openEdit(q.id)
        f.onEvent(SavedEvent.MenuChosen(EditAction.DELETE))
        assertTrue(scrimDismisses(ui.dialog as SavedDialogUi.Confirm))
        f.openSave(museumPlace)
        assertFalse(scrimDismisses(ui.dialog as SavedDialogUi.Save))
    }

    @Test
    fun aSavedPlaceOpensItsEditMenuNotTheSaveDialog() {
        val h = home()
        f.openSave(h.toPlace())
        assertTrue(ui.dialog is SavedDialogUi.Menu)
        assertTrue(store.places.value.all { it.kind != SavedKind.OTHER })
        assertTrue(h.id.startsWith("s"))
    }

    @Suppress("unused")
    private fun SavedPlace.dummy() = this
}
