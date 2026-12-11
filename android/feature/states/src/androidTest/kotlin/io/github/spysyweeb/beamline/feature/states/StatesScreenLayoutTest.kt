package io.github.spysyweeb.beamline.feature.states

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.download.CatalogState
import io.github.spysyweeb.beamline.download.DownloadJob
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.downloading
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.fourInstalled
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.newer
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.newerFour
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.paInstalled
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.shapes
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.twoInstalled
import io.github.spysyweeb.beamline.feature.states.StatesTestInputs.ui
import io.github.spysyweeb.beamline.feature.states.model.SheetKind
import io.github.spysyweeb.beamline.feature.states.model.SheetUi
import io.github.spysyweeb.beamline.feature.states.model.StatesEvent
import io.github.spysyweeb.beamline.feature.states.model.StatesUi
import io.github.spysyweeb.beamline.feature.states.model.Texts
import io.github.spysyweeb.beamline.ui.theme.BeamlineTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The States screen's layout (states.md P11, P12, P13, P14, P62): one scrolling list, the top bar
 * with Back, the search field going to the top, Remove apart from "Remove house numbers". Every case
 * passes landscape and imeVisible itself, so the result does not depend on how the emulator is held;
 * a case in a box of its own size has the window's bars consumed, so its height is the box's.
 * Run: sh tools/round/gradle.sh g :feature:states:connectedDebugAndroidTest (emulator beamline_g up).
 */
@RunWith(AndroidJUnit4::class)
class StatesScreenLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    /** Portrait, the whole window, no keyboard. */
    private fun show(ui: StatesUi, on: (StatesEvent) -> Unit = {}) {
        compose.setContent { BeamlineTheme(night = false) { StatesBody(ui, shapes, on = on, onMapTap = {}, landscape = false, imeVisible = false) } }
        compose.waitForIdle()
    }

    /** In a [width] x [height] box without the window's bars. */
    private fun showIn(width: Dp, height: Dp, ui: StatesUi, landscape: Boolean, imeVisible: Boolean = false) {
        compose.setContent {
            BeamlineTheme(night = false) {
                Box(Modifier.size(width, height).consumeWindowInsets(WindowInsets.safeDrawing)) {
                    StatesBody(ui, shapes, on = {}, onMapTap = {}, landscape = landscape, imeVisible = imeVisible)
                }
            }
        }
        compose.waitForIdle()
    }

    /** P13: a Back arrow as Settings has; it closes the screen. */
    @Test
    fun theStatesScreenHasABackArrow() {
        val events = ArrayList<StatesEvent>()
        show(ui(StatesMode.MANAGE, installed = paInstalled()), on = { events += it })
        compose.onNodeWithContentDescription(Texts.BACK).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf<StatesEvent>(StatesEvent.Back), events) }
    }

    /** P11: during a download in a short window the list is still reachable (before: the fixed part left it 0 dp). */
    @Test
    fun aShortWindowStillReachesTheList() {
        showIn(360.dp, 420.dp, ui(StatesMode.MANAGE, job = downloading), landscape = false)
        // first the list's own height: on the old layout it was 0 dp, and scrolling it never ended
        val list = compose.onNode(hasScrollAction()).getBoundsInRoot()
        assertTrue("the list is ${list.bottom - list.top} tall", list.bottom - list.top >= 100.dp)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(Texts.ADD_A_STATE))
        compose.onNodeWithText(Texts.ADD_A_STATE).assertIsDisplayed()
    }

    /** P11, P15: in portrait a drag that starts on the map at the whole country scrolls the list. */
    @Test
    fun aDragOnTheMapScrollsTheList() {
        show(ui(StatesMode.MANAGE, installed = paInstalled()))
        val before = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        compose.onNode(hasContentDescription(Texts.MAP_DESCRIPTION)).performTouchInput { swipeUp(startY = bottom - 10f, endY = top + 10f) }
        compose.waitForIdle()
        val after = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        assertTrue("the field moved from $before to $after", before - after >= 100.dp)
    }

    /** P11: a focused search goes to the top, so the rows fill the rest above the keyboard. */
    @Test
    fun focusingTheSearchTakesItToTheTop() {
        show(ui(StatesMode.MANAGE, installed = paInstalled()))
        compose.onNode(hasSetTextAction()).performClick()
        compose.waitForIdle()
        val top = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        assertTrue("the field's top is at $top", top < FIELD_AT_TOP)
    }

    /** P11: typing a search that leaves few rows keeps the field at the top (the list does not clamp it down). */
    @Test
    fun typingKeepsTheFieldAtTheTop() {
        var q by mutableStateOf("")
        compose.setContent {
            BeamlineTheme(night = false) {
                StatesBody(
                    ui(StatesMode.MANAGE, installed = paInstalled(), query = q), shapes, on = { if (it is StatesEvent.Query) q = it.text }, onMapTap = {},
                    landscape = false, imeVisible = false,
                )
            }
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("zz")
        compose.waitForIdle()
        val top = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        assertTrue("the field's top is at $top", top < FIELD_AT_TOP)
    }

    /** P11, P25, F66 (landscape): a selected row off screen is scrolled to just under the pinned search field. */
    @Test
    fun aSelectedRowScrollsToJustUnderTheSearch() {
        showIn(800.dp, 360.dp, ui(StatesMode.MANAGE, installed = paInstalled(), selected = "OH"), landscape = true)
        val field = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val row = compose.onNodeWithText("Ohio").getBoundsInRoot()
        // the field's own 8 dp bottom padding is part of the pinned header
        assertTrue("the field ends at ${field.bottom}, Ohio's row starts at ${row.top}", row.top >= field.bottom - 1.dp && row.top <= field.bottom + 10.dp)
    }

    /** [name]'s row starts just under the pinned search field (its own 8 dp bottom padding is part of the pinned header). */
    private fun assertJustUnderTheSearch(name: String) {
        val field = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val row = compose.onNodeWithText(name).assertIsDisplayed().getBoundsInRoot()
        assertTrue("the field ends at ${field.bottom}, $name's row starts at ${row.top}", row.top >= field.bottom - 1.dp && row.top <= field.bottom + 10.dp)
    }

    /**
     * F66 part 1 (landscape): with a tall download card above it the search field was never laid out, and the
     * selection waited for its height forever. Now the row comes to just under the field.
     */
    @Test
    fun aSelectedRowScrollsUnderTheSearchWhenTheFieldWasNeverOnScreen() {
        showIn(800.dp, 200.dp, ui(StatesMode.MANAGE, job = downloading, selected = "OH"), landscape = true)
        assertJustUnderTheSearch("Ohio")
    }

    /** F66 part 2 (landscape): the same state picked again (on the map, or its row once more) is scrolled to again. */
    @Test
    fun selectingTheSameStateAgainScrollsToItAgain() {
        var shown by mutableStateOf(ui(StatesMode.MANAGE, installed = paInstalled(), selected = "OH").copy(selectedSeq = 1))
        compose.setContent {
            BeamlineTheme(night = false) {
                Box(Modifier.size(800.dp, 360.dp).consumeWindowInsets(WindowInsets.safeDrawing)) {
                    StatesBody(shown, shapes, on = {}, onMapTap = {}, landscape = true, imeVisible = false)
                }
            }
        }
        compose.waitForIdle()
        assertJustUnderTheSearch("Ohio")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.runOnIdle { shown = shown.copy(selectedSeq = 2) }
        compose.waitForIdle()
        assertJustUnderTheSearch("Ohio")
    }

    /**
     * F65 part 3: every tap on the search brings it to the top, not only the first. The keyboard going drops the
     * field's focus, so the next tap is a new focus (before: the field kept it, and the second tap did nothing).
     */
    @Test
    fun theSearchGoesToTheTopOnEveryTap() {
        var ime by mutableStateOf(false)
        compose.setContent {
            BeamlineTheme(night = false) {
                StatesBody(ui(StatesMode.MANAGE, installed = paInstalled()), shapes, on = {}, onMapTap = {}, landscape = false, imeVisible = ime)
            }
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performClick()
        compose.runOnIdle { ime = true }
        compose.runOnIdle { ime = false } // the keyboard went (Back)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performClick()
        compose.runOnIdle { ime = true }
        compose.waitForIdle()
        val top = compose.onNode(hasSetTextAction()).getBoundsInRoot().top
        assertTrue("the field's top is at $top", top < FIELD_AT_TOP)
    }

    /** P11 (landscape, keyboard up): the field and at least one row still show (before: 19 dp of list). */
    @Test
    fun aLandscapeWindowWithTheKeyboardUpShowsTheFieldAndARow() {
        showIn(800.dp, 200.dp, ui(StatesMode.MANAGE, installed = paInstalled(), query = "oh"), landscape = true, imeVisible = true)
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText("Ohio").assertIsDisplayed()
        compose.onNodeWithText(Texts.USE_FILE).assertDoesNotExist() // the bar is hidden while typing
        compose.onNodeWithContentDescription(Texts.BACK).assertIsDisplayed() // Back stays, over the map
    }

    /**
     * P12: nothing matches: the line says so, no empty "Add a state", and Clear empties the field. Its X is
     * "Clear text", as the place search field's (P44); "Clear search" is the map pill's, which ends the results.
     */
    @Test
    fun aSearchThatMatchesNothingSaysSo() {
        val events = ArrayList<StatesEvent>()
        show(ui(StatesMode.MANAGE, installed = paInstalled(), query = "zz"), on = { events += it })
        compose.onNodeWithText(Texts.NO_MATCH).assertIsDisplayed()
        compose.onNodeWithText(Texts.ADD_A_STATE).assertDoesNotExist()
        compose.onNodeWithText("Pennsylvania").assertDoesNotExist()
        compose.onAllNodesWithContentDescription("Clear search").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Clear text").assertCountEquals(1)
        compose.onNodeWithContentDescription("Clear text").performClick()
        compose.runOnIdle { assertEquals(listOf<StatesEvent>(StatesEvent.Query("")), events) }
    }

    /** P14: the window of a state on this phone has the row's information and actions. */
    @Test
    fun theInstalledSheetShowsItsActions() {
        val events = ArrayList<StatesEvent>()
        val sheet = ui(StatesMode.MANAGE, installed = paInstalled(addresses = true), selected = "PA", sheetOpen = true, changesOptionalParts = true).sheet!!
        compose.setContent { BeamlineTheme(night = false) { SheetView(sheet, on = { events += it }) } }
        compose.waitForIdle()
        compose.onNodeWithText(Texts.HOUSE_NUMBERS_INCLUDED).assertIsDisplayed()
        compose.onNodeWithText(Texts.REMOVE_HOUSE_NUMBERS).assertIsDisplayed()
        compose.onNodeWithText(Texts.CLOSE).assertIsDisplayed()
        compose.onNodeWithText(Texts.REMOVE).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf<StatesEvent>(StatesEvent.Remove("us-pa")), events) }
    }

    /** P14, P62: in the window, Remove sits alone at the far end, below the house-number line. */
    @Test
    fun removeSitsApartInTheWindow() {
        val sheet = ui(StatesMode.MANAGE, installed = paInstalled(addresses = true), selected = "PA", sheetOpen = true, changesOptionalParts = true).sheet!!
        compose.setContent { BeamlineTheme(night = false) { SheetView(sheet, on = {}) } }
        compose.waitForIdle()
        val remove = compose.onNodeWithText(Texts.REMOVE).getBoundsInRoot()
        val close = compose.onNodeWithText(Texts.CLOSE).getBoundsInRoot()
        val houseNumbers = compose.onNodeWithText(Texts.REMOVE_HOUSE_NUMBERS).getBoundsInRoot()
        assertTrue("Remove at $remove, Close at $close", remove.left >= close.right + 16.dp)
        assertTrue("Remove at $remove, Remove house numbers at $houseNumbers", remove.top >= houseNumbers.bottom)
    }

    /** P62: Remove is not beside "Remove house numbers" (the play test's mis-tap). */
    @Test
    fun removeSitsApartFromRemoveHouseNumbers() {
        show(ui(StatesMode.MANAGE, installed = paInstalled(addresses = true), changesOptionalParts = true))
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(Texts.REMOVE))
        val remove = compose.onNodeWithText(Texts.REMOVE).getBoundsInRoot()
        val houseNumbers = compose.onNodeWithText(Texts.REMOVE_HOUSE_NUMBERS).getBoundsInRoot()
        assertTrue("Remove at $remove, Remove house numbers at $houseNumbers", remove.top >= houseNumbers.bottom)
    }

    /**
     * The card of the states updated together, under "On this phone": its text and its Update all button show whole
     * (no parent clips them) at the large font the other screens' layout tests use ([LARGE_FONT]).
     */
    @Test
    fun theUpdateAllCardShowsWholeAtALargeFont() {
        val events = ArrayList<StatesEvent>()
        val ui = ui(StatesMode.MANAGE, installed = twoInstalled(), list = newer, together = true)
        val text = ui.updateAll!!.text
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, LARGE_FONT)) {
                BeamlineTheme(night = false) { StatesBody(ui, shapes, on = { events += it }, onMapTap = {}, landscape = false, imeVisible = false) }
            }
        }
        compose.waitForIdle()
        // the search field at the top: the card comes under it, not under the pinned field
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.waitForIdle()
        for (label in listOf(text, Texts.UPDATE_ALL)) {
            val node = compose.onNodeWithText(label).assertIsDisplayed()
            assertEquals("$label is shown whole", node.getUnclippedBoundsInRoot(), node.getBoundsInRoot())
        }
        val field = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        val card = compose.onNodeWithText(text).getBoundsInRoot()
        val button = compose.onNodeWithText(Texts.UPDATE_ALL).getBoundsInRoot()
        assertTrue("the field ends at ${field.bottom}, the card's text starts at ${card.top}", card.top >= field.bottom)
        assertTrue("the text ends at ${card.bottom}, the button starts at ${button.top}", button.top >= card.bottom)
        compose.onNodeWithText(Texts.UPDATE_ALL).performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(listOf<StatesEvent>(StatesEvent.UpdateAll), events) }
    }

    /** What a case changes while the screen shows: the job, the search text, the jobs a tap started, how the phone is held. */
    private class Screen(val mode: StatesMode, val installed: InstalledSet) {
        var job by mutableStateOf<DownloadJob?>(null)
        var query by mutableStateOf("")
        var started by mutableIntStateOf(0)
        var landscape by mutableStateOf(false)
    }

    /** [s] in the whole window, or in a [width] x [height] box without the window's bars; the search field types into [Screen.query]. */
    private fun show(s: Screen, width: Dp? = null, height: Dp? = null) {
        compose.setContent {
            BeamlineTheme(night = false) {
                Box(if (width != null && height != null) Modifier.size(width, height).consumeWindowInsets(WindowInsets.safeDrawing) else Modifier) {
                    StatesBody(
                        ui(s.mode, job = s.job, installed = s.installed, query = s.query), shapes, on = { if (it is StatesEvent.Query) s.query = it.text },
                        onMapTap = {}, landscape = s.landscape, imeVisible = false, jobStarted = s.started,
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    /** A job the driver's tap started: the screen gets the job and one more start. */
    private fun startJob(s: Screen) {
        compose.runOnIdle {
            s.job = downloading
            s.started++
        }
        compose.waitForIdle()
    }

    private fun scrollToTheEnd() {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(Texts.CHECK_AGAIN))
        compose.waitForIdle()
        compose.onNodeWithText(Texts.CHECK_AGAIN).assertIsDisplayed()
    }

    /**
     * The job's card is in view, its top at the top of the list: its title and its Pause show, and the title is the
     * card's inset under the list's top (shown alone also holds for a card cut at the top, or one under the intro).
     */
    private fun assertTheCardShows() {
        val title = compose.onNodeWithText(JOB_TITLE).assertIsDisplayed().getBoundsInRoot()
        compose.onNodeWithText(Texts.PAUSE).assertIsDisplayed()
        val list = compose.onNode(hasScrollToIndexAction()).getBoundsInRoot()
        assertTrue(
            "the list starts at ${list.top}, the card's title at ${title.top}",
            title.top >= list.top + CARD_TITLE_INSET - 2.dp && title.top <= list.top + CARD_TITLE_INSET + 2.dp,
        )
    }

    /** A list item out of view may not be composed at all: [text] is either not there or not displayed. */
    private fun assertNotInView(text: String) {
        if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText(text).assertIsNotDisplayed()
    }

    /**
     * A job started from the end of the list: its card comes in above the entry in view (a keyed list keeps that
     * entry in place), so the list goes to the card (before: the driver saw an unchanged list).
     */
    @Test
    fun aJobStartedFromTheEndOfTheListBringsItsCardIntoView() {
        val s = Screen(StatesMode.MANAGE, fourInstalled())
        show(s)
        scrollToTheEnd()
        startJob(s)
        assertTheCardShows()
    }

    /** The same from the untouched top of the list: the card came in above the map card, out of view. */
    @Test
    fun aJobStartedAtTheTopOfTheListShowsItsCard() {
        val s = Screen(StatesMode.MANAGE, fourInstalled())
        show(s)
        startJob(s)
        assertTheCardShows()
    }

    /** A job started from a search result: the field had the focus and stood at the top; the card shows and the words stay. */
    @Test
    fun aJobStartedFromASearchResultShowsItsCardAndKeepsTheWords() {
        val s = Screen(StatesMode.MANAGE, fourInstalled())
        show(s)
        compose.onNode(hasSetTextAction()).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("new")
        compose.waitForIdle()
        assertTrue("the field's top is at ${compose.onNode(hasSetTextAction()).getBoundsInRoot().top}", compose.onNode(hasSetTextAction()).getBoundsInRoot().top < FIELD_AT_TOP)
        startJob(s)
        assertTheCardShows()
        compose.onNode(hasSetTextAction()).assert(hasText("new"))
    }

    /** A card that comes without a tap (a job found when the screen opens, a change while the driver is elsewhere): the list stays. */
    @Test
    fun aCardThatComesWithoutATapLeavesTheListInPlace() {
        val s = Screen(StatesMode.MANAGE, fourInstalled())
        show(s)
        scrollToTheEnd()
        compose.runOnIdle { s.job = downloading }
        compose.waitForIdle()
        compose.onNodeWithText(Texts.CHECK_AGAIN).assertIsDisplayed()
        assertNotInView(JOB_TITLE)
    }

    /** One move per start: the driver scrolls away from the card, and the job's progress does not pull the list back. */
    @Test
    fun progressLeavesTheListWhereTheDriverScrolledIt() {
        val s = Screen(StatesMode.MANAGE, fourInstalled())
        show(s)
        startJob(s)
        scrollToTheEnd()
        for (done in listOf(300_000_000L, 360_000_000L)) {
            compose.runOnIdle { s.job = downloading.copy(progress = downloading.progress.copy(doneBytes = done)) }
            compose.waitForIdle()
            compose.onNodeWithText(Texts.CHECK_AGAIN).assertIsDisplayed()
        }
    }

    /**
     * A turn of the phone makes the list again (the screen calls it from two places), but not the count of starts: the
     * new list stands at its top and does not take the earlier start for a new one. The first-run screen, whose intro
     * stands above the card.
     */
    @Test
    fun aTurnOfThePhoneDoesNotMoveTheListToTheCard() {
        val s = Screen(StatesMode.FIRST_RUN, InstalledSet(scanned = true))
        show(s, 400.dp, 640.dp)
        startJob(s)
        assertTheCardShows()
        compose.runOnIdle { s.landscape = true }
        compose.waitForIdle()
        compose.onNodeWithText(Texts.CHOOSE_INTRO).assertIsDisplayed()
    }

    /**
     * [content] in a view of its own whose resources have [fontScale] as the system's font size. The sheet is a
     * window of its own that takes its density from its context, not from the caller's [LocalDensity], so only
     * this way does it show at that font.
     */
    @Composable
    private fun AtFontScale(fontScale: Float, content: @Composable () -> Unit) {
        AndroidView(factory = { context ->
            val scaled = ContextThemeWrapper(context, context.theme).apply { applyOverrideConfiguration(Configuration().apply { this.fontScale = fontScale }) }
            ComposeView(scaled).apply { setContent(content) }
        })
    }

    /**
     * Shows [sheet] at [fontScale] and returns where the navigation bar starts on the screen (px), after checking
     * that the font reached the sheet's context and that the window has a navigation bar (else every "above the
     * bar" would hold).
     */
    private fun showSheet(sheet: SheetUi, fontScale: Float): Int {
        var view: android.view.View? = null
        var scale = 0f
        compose.setContent {
            view = LocalView.current
            AtFontScale(fontScale) {
                scale = LocalDensity.current.fontScale
                BeamlineTheme(night = false) { SheetView(sheet, on = {}) }
            }
        }
        compose.waitForIdle()
        assertEquals("the sheet's font scale", fontScale, scale, 0.001f)
        var bar = 0
        var barTop = 0
        compose.runOnIdle {
            val root = view!!.rootView
            bar = ViewCompat.getRootWindowInsets(root)!!.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val at = IntArray(2).also { root.getLocationOnScreen(it) }
            barTop = at[1] + root.height - bar
        }
        assertTrue("the window has a navigation bar (its inset: $bar px)", bar > 0)
        return barTop
    }

    /** The button [label] is shown whole, and ends above the navigation bar starting at [barTop]. */
    private fun assertAboveTheBar(label: String, barTop: Int) {
        val button = compose.onNodeWithText(label).assertIsDisplayed()
        assertEquals("$label is shown whole", button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
        val node = button.fetchSemanticsNode()
        val bottom = node.positionOnScreen.y + node.size.height
        assertTrue("$label ends at $bottom px, the navigation bar starts at $barTop px", bottom <= barTop + 0.5f)
    }

    private fun updateAllSheet(installed: InstalledSet, list: CatalogState): SheetUi =
        ui(StatesMode.MANAGE, installed = installed, list = list, together = true, sheetOpen = true, sheetKind = SheetKind.UPDATE_ALL).sheet!!

    /** The sheet of all the updates: its main button (Update all) is above the navigation bar. */
    @Test
    fun theUpdateAllSheetShowsItsButtonAboveTheNavigationBar() {
        val sheet = updateAllSheet(twoInstalled(), newer)
        assertEquals(Texts.UPDATE_ALL, sheet.primary!!.label)
        assertAboveTheBar(Texts.UPDATE_ALL, showSheet(sheet, 1f))
    }

    /** The same at the large font. */
    @Test
    fun theUpdateAllSheetShowsItsButtonAboveTheNavigationBarAtALargeFont() {
        val sheet = updateAllSheet(twoInstalled(), newer)
        assertAboveTheBar(Texts.UPDATE_ALL, showSheet(sheet, LARGE_FONT))
    }

    /**
     * A sheet of four states at the largest font: it is taller than the window and scrolls; at its end both buttons
     * are shown whole above the navigation bar.
     */
    @Test
    fun aSheetOfFourStatesScrollsToItsButtons() {
        val sheet = updateAllSheet(fourInstalled(), newerFour)
        assertEquals("Update 4 states", sheet.title)
        assertEquals(4, sheet.lines.count { it.contains(" · data from ") })
        val barTop = showSheet(sheet, LARGEST_FONT)
        val scroller = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText(Texts.UPDATE_ALL)))
        val range = scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("the sheet scrolls (its range: ${range.maxValue()} px)", range.maxValue() > 0f)
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, range.maxValue()) }
        compose.waitForIdle()
        for (label in listOf(Texts.UPDATE_ALL, Texts.NOT_NOW)) assertAboveTheBar(label, barTop)
    }

    private companion object {
        /** Just under the top bar (states.md: 120 dp; the status bar and the 56 dp top bar are above it). */
        val FIELD_AT_TOP = 120.dp

        /** The large font of the layout tests (the drive and search screens' font scale). */
        const val LARGE_FONT = 1.3f

        /** The largest font size Android's settings offer. */
        const val LARGEST_FONT = 2f

        /** The card's title of [downloading]. */
        const val JOB_TITLE = "Downloading Pennsylvania"

        /** How far the job card's title sits under the card's top: the card's 6 dp margin and its 12 dp padding. */
        val CARD_TITLE_INSET = 18.dp
    }
}
