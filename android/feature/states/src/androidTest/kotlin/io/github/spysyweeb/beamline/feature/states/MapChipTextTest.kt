package io.github.spysyweeb.beamline.feature.states

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.spysyweeb.beamline.feature.states.model.Texts
import io.github.spysyweeb.beamline.ui.theme.BeamlineTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The map chip's line (1.5): a download's percent stays whole when the chip is too narrow for the names, a line that
 * fits is drawn as before, and the line is one text for a screen reader. Each chip is drawn twice: in the room its
 * words get on a 360 dp wide phone ([CHIP_ROOM]) and in a box wide enough for any line. 262 dp is that phone's width
 * less the map's 8 dp margins at both sides, the 8 dp gap and the 46 dp buttons beside the chip, and the chip's own
 * 14 dp padding at both sides.
 * Run: sh tools/round/gradle.sh g :feature:states:connectedDebugAndroidTest (emulator beamline_g up).
 */
@RunWith(AndroidJUnit4::class)
class MapChipTextTest {
    @get:Rule
    val compose = createComposeRule()

    /** [chips] at [fontScale], each in a box of [CHIP_ROOM] ("narrow-<i>") and in a wide one ("wide-<i>"). */
    private fun show(fontScale: Float, vararg chips: MapChip) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                BeamlineTheme(night = false) {
                    Column {
                        chips.forEachIndexed { i, chip ->
                            Box(Modifier.width(CHIP_ROOM).testTag("narrow-$i")) { MapChipText(chip) }
                            Box(Modifier.requiredWidth(WIDE).testTag("wide-$i")) { MapChipText(chip) }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun box(tag: String): SemanticsNode = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()

    /** The node that holds [chip]'s whole line in the box [tag]. */
    private fun line(chip: MapChip, tag: String): SemanticsNode =
        compose.onNode(hasText(chip.text) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNode()

    /** The end part of the line in the box [tag]. */
    private fun end(tag: String): SemanticsNode =
        compose.onNode(hasTestTag(MAP_CHIP_END_TAG) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNode()

    /** Chip [i]'s end in the narrow box: as wide and as tall (one line) as in the wide box, inside the box, after the names. */
    private fun assertTheEndIsWhole(i: Int, chip: MapChip) {
        val room = box("narrow-$i")
        val end = end("narrow-$i")
        val wide = end("wide-$i")
        assertEquals("the end of \"${chip.text}\" is whole", wide.size.width, end.size.width)
        assertEquals("the end of \"${chip.text}\" is one line", wide.size.height, end.size.height)
        val left = end.positionInRoot.x
        val right = left + end.size.width
        val roomRight = room.positionInRoot.x + room.size.width
        assertTrue("the end of \"${chip.text}\" ends at $right px, the room at $roomRight px", right <= roomRight + 0.5f)
        assertTrue("the end of \"${chip.text}\" starts at $left px, the room at ${room.positionInRoot.x} px", left > room.positionInRoot.x)
    }

    /** Chip [i]'s whole line is wider than the room: the case really has to shorten it. */
    private fun assertTooLongForTheRoom(i: Int, chip: MapChip) {
        val needs = line(chip, "wide-$i").size.width
        assertTrue("\"${chip.text}\" needs $needs px, the room is ${box("narrow-$i").size.width} px", needs > box("narrow-$i").size.width)
    }

    private fun downloading(names: String, percent: Int) = MapChip("Downloading $names · $percent %", "Downloading $names · $percent %. Opens States", " · $percent %")

    @Test
    fun thePercentIsWholeOnANarrowPhone() {
        val chips = arrayOf(downloading("Connecticut and Rhode Island", 34), downloading("North Carolina and South Carolina", 34))
        show(1f, *chips)
        chips.forEachIndexed { i, chip ->
            assertTooLongForTheRoom(i, chip)
            assertTheEndIsWhole(i, chip)
        }
    }

    @Test
    fun thePercentIsWholeWithLargerText() {
        val chips = arrayOf(downloading("Connecticut and Rhode Island", 100), downloading("Pennsylvania", 43), downloading("12 states", 100))
        show(LARGE_FONT, *chips)
        assertTooLongForTheRoom(0, chips[0])
        chips.forEachIndexed { i, chip -> assertTheEndIsWhole(i, chip) }
    }

    /** A line that fits is drawn as one line of its own width (not stretched to the room) and as tall as a chip without an end. */
    @Test
    fun aLineThatFitsIsNotShortened() {
        val fits = downloading("3 states", 34)
        val choose = MapChip(Texts.CHIP_CHOOSE, "${Texts.CHIP_CHOOSE}. Opens States")
        show(1f, fits, choose)
        val narrow = line(fits, "narrow-0")
        assertTrue("\"${fits.text}\" is ${narrow.size.width} px wide, the room ${box("narrow-0").size.width} px", narrow.size.width < box("narrow-0").size.width)
        assertEquals("\"${fits.text}\" is not shortened", line(fits, "wide-0").size.width, narrow.size.width)
        assertEquals("the chip keeps its height", line(choose, "narrow-1").size.height, narrow.size.height)
    }

    /**
     * Under a parent that folds its children's words into its own node, as the app's chip button does, the line is the
     * one whole text, not two pieces; and no node of the unfolded tree holds only a part of it.
     */
    @Test
    fun theLineIsOneTextForAScreenReader() {
        val chip = downloading("Connecticut and Rhode Island", 34)
        compose.setContent {
            BeamlineTheme(night = false) {
                Box(Modifier.width(CHIP_ROOM).semantics(mergeDescendants = true) { }.testTag("folded")) { MapChipText(chip) }
            }
        }
        compose.waitForIdle()
        val folded = compose.onNodeWithTag("folded").fetchSemanticsNode()
        assertEquals(listOf(chip.text), folded.config[SemanticsProperties.Text].map { it.text })
        val words = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            .map { n -> n.config[SemanticsProperties.Text].joinToString("") { it.text } }
        assertEquals(listOf(chip.text), words)
    }

    /** A chip without an end ("Choose your state", a long text) is one text, shortened at its end as before. */
    @Test
    fun aChipWithoutAnEndIsShortenedAtItsEnd() {
        val chips = arrayOf(
            MapChip(Texts.CHIP_CHOOSE, "${Texts.CHIP_CHOOSE}. Opens States"),
            MapChip("Connecticut and Rhode Island weren't installed", "Connecticut and Rhode Island weren't installed. Opens States"),
        )
        show(1f, *chips)
        assertTooLongForTheRoom(1, chips[1])
        chips.forEachIndexed { i, chip ->
            val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag("narrow-$i")), useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals("\"${chip.text}\" is one text", listOf(chip.text), nodes.map { n -> n.config[SemanticsProperties.Text].joinToString("") { it.text } })
            assertTrue("\"${chip.text}\" is ${nodes[0].size.width} px wide", nodes[0].size.width <= box("narrow-$i").size.width)
            compose.onNode(hasTestTag(MAP_CHIP_END_TAG) and hasAnyAncestor(hasTestTag("narrow-$i")), useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private companion object {
        /** The room the chip's words get on a 360 dp wide phone (see the class comment). */
        val CHIP_ROOM = 262.dp

        /** Wide enough for any chip's line. */
        val WIDE = 1200.dp

        /** The large font of the layout tests. */
        const val LARGE_FONT = 1.3f
    }
}
