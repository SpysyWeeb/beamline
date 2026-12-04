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
}
