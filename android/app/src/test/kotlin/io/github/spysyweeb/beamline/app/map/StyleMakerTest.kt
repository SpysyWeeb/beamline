package io.github.spysyweeb.beamline.app.map

import io.github.spysyweeb.beamline.api.data.InstalledSet
import io.github.spysyweeb.beamline.api.map.MapTheme
import io.github.spysyweeb.beamline.app.MapStyleState
import io.github.spysyweeb.beamline.packs.ComposedMap
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Audit F23 part 4 (0.1.44): Try again makes the map once more from what the last attempt was given. */
class StyleMakerTest {
    @Test
    fun tryAgainMakesTheSameMapAgain() = runTest {
        val asked = mutableListOf<Pair<InstalledSet, Boolean>>()
        val map = ComposedMap("{}", emptyList(), emptyList(), emptyList(), hasOverview = true)
        val maker = StyleMaker { set, night ->
            asked += set to night
            if (asked.size == 1) null else MapStyleState.Ready(map, MapTheme.DAY, set.generation)
        }
        assertNull(maker.again(), "nothing made yet")
        val set = InstalledSet(generation = 7, scanned = true)
        assertEquals(MapStyleState.Failed(1), maker.make(set, night = false))
        assertEquals(MapStyleState.Ready(map, MapTheme.DAY, 7), maker.again())
        assertEquals(listOf(set to false, set to false), asked, "the same set and theme")
    }

    /**
     * Audit F23 part 3: OK hides the failed-map card until the map's state changes. A style that fails again (a state
     * installed, the theme changed, Try again) must be a new state, or the app's StateFlow keeps the old one and the card
     * stays hidden.
     */
    @Test
    fun eachFailureIsANewStateSoTheCardShowsAgain() = runTest {
        val maker = StyleMaker { _, _ -> null }   // the style cannot be made
        val shown = kotlinx.coroutines.flow.MutableStateFlow<MapStyleState>(MapStyleState.Loading)
        val set = InstalledSet(generation = 7, scanned = true)
        shown.value = maker.make(set, night = false)
        val first = shown.value
        shown.value = maker.make(set, night = true)
        assertNotEquals(first, shown.value, "the theme changed and it failed again")
        val second = shown.value
        shown.value = maker.again()!!
        assertNotEquals(second, shown.value, "Try again failed again")
    }
}
