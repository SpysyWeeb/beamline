package io.github.spysyweeb.beamline.feature.states

import io.github.spysyweeb.beamline.feature.states.model.SheetKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** states.md P12: a search that hides the selected state clears the selection (its outline and zoom go). */
class ScreenStateTest {
    private val names = mapOf("OH" to "Ohio")::get

    @Test
    fun aSearchThatHidesTheSelectionClearsIt() {
        val s = ScreenState(selected = "OH", selectedOnMap = true)
        assertEquals("OH", s.typed("ohi", names).selected)
        assertEquals("OH", s.typed("oh", names).selected)
        assertTrue(s.typed("oh", names).selectedOnMap, "still the map's pick")
        val hidden = s.typed("zz", names)
        assertNull(hidden.selected)
        assertEquals("zz", hidden.query)
        assertFalse(hidden.selectedOnMap)
        // nothing selected: only the query changes
        assertEquals(ScreenState(query = "pa"), ScreenState().typed("pa", names))
    }

    /** F66 parts 1, 2: the same state selected again is a new selection, so the list and the map follow it again. */
    @Test
    fun selectingTheSameStateAgainIsANewSelection() {
        val once = ScreenState().select("OH", entry = null, kind = SheetKind.STATE, onMap = false)
        val again = once.copy(sheetOpen = false).select("OH", entry = null, kind = SheetKind.STATE, onMap = false)
        assertEquals("OH", once.selected)
        assertEquals("OH", again.selected)
        assertEquals(1, once.selectedSeq)
        assertEquals(2, again.selectedSeq)
        assertTrue(again.sheetOpen)
    }

    /**
     * P25, audit F66: Update or "Add house numbers" in the window of the state already selected keeps that
     * selection: one picked on the map stays the map's pick and is not a new selection, so the map does not zoom
     * behind the next sheet. Another state's Update is a new selection, as a row tap is.
     */
    @Test
    fun anotherSheetOfTheSelectedStateKeepsItsSelection() {
        val picked = ScreenState().select("PA", entry = null, kind = SheetKind.STATE, onMap = true)
        for (kind in listOf(SheetKind.UPDATE, SheetKind.ADD_HOUSE_NUMBERS)) {
            val next = picked.select("PA", entry = null, kind = kind, onMap = false)
            assertTrue(next.selectedOnMap, "$kind: still the map's pick")
            assertEquals(picked.selectedSeq, next.selectedSeq, "$kind: not a new selection")
            assertEquals(kind, next.sheetKind)
            assertTrue(next.sheetOpen)
        }
        val other = picked.select("OH", entry = null, kind = SheetKind.UPDATE, onMap = false)
        assertFalse(other.selectedOnMap)
        assertEquals(picked.selectedSeq + 1, other.selectedSeq)
    }

    /** F70 parts 3, 4: the house-number box of an Update sheet is that update's alone; any other sheet's box is the setting for new states. */
    @Test
    fun theUpdateSheetsBoxIsItsOwn() {
        val update = ScreenState(selected = "PA", sheetOpen = true, sheetKind = SheetKind.UPDATE)
        val (u, writeU) = update.houseNumbers(false, update = true)
        assertEquals(false, u.sheetAddresses)
        assertFalse(writeU, "the setting is not written")
        val install = ScreenState(selected = "OH", sheetOpen = true)
        val (i, writeI) = install.houseNumbers(false, update = false)
        assertNull(i.sheetAddresses)
        assertTrue(writeI, "the setting for new states is written")
        // a new selection forgets it
        assertNull(u.select("PA", entry = null, kind = SheetKind.UPDATE, onMap = false).sheetAddresses)
    }

    /** F68 part 3: OK on "Ohio is ready." closes that banner only; a refused removal shows next. */
    @Test
    fun closingTheReadyBannerKeepsARefusedRemoval() {
        val both = ScreenState(readyPackId = "us-oh", removeProblem = "us-pa" to "files are in use")
        val afterReady = both.closeBanner(ready = true)
        assertNull(afterReady.readyPackId)
        assertEquals("us-pa" to "files are in use", afterReady.removeProblem)
        assertNull(afterReady.closeBanner(ready = false).removeProblem)
    }

    /** Update all opens the sheet of all; the selection stays as it was made, the rest of an earlier sheet goes. */
    @Test
    fun updateAllOpensTheSheetOfAll() {
        val before = ScreenState(selected = "PA", selectedOnMap = true, selectedSeq = 3, sheetAddresses = false, startProblem = "x", chooser = listOf("OH"), mapHint = true)
        val s = before.openUpdateAll()
        assertTrue(s.sheetOpen)
        assertEquals(SheetKind.UPDATE_ALL, s.sheetKind)
        assertEquals("PA", s.selected)
        assertTrue(s.selectedOnMap)
        assertEquals(3, s.selectedSeq)
        assertNull(s.sheetPack)
        assertNull(s.sheetAddresses)
        assertNull(s.startProblem)
        assertNull(s.chooser)
        assertFalse(s.mapHint)
    }

    /** The ready banner's two fields are written together: a later banner of one state never keeps an earlier banner's names. */
    @Test
    fun theReadyBannerIsWrittenWhole() {
        val all = ScreenState().ready("us-oh", listOf("Ohio", "Pennsylvania"))
        assertEquals("us-oh", all.readyPackId)
        assertEquals(listOf("Ohio", "Pennsylvania"), all.readyNames)
        // a file install's end after an Update-all banner that was not closed
        val file = all.ready("us-de")
        assertEquals("us-de", file.readyPackId)
        assertEquals(emptyList<String>(), file.readyNames)
        for (closed in listOf(all.closeBanner(ready = true), all.ready(null), all.ready(null, listOf("Ohio")))) {
            assertNull(closed.readyPackId)
            assertEquals(emptyList<String>(), closed.readyNames)
        }
    }
}
