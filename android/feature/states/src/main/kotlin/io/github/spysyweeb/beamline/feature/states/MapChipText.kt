package io.github.spysyweeb.beamline.feature.states

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/** The tag of the end part of the chip's line, for the device tests. */
internal const val MAP_CHIP_END_TAG = "map-chip-end"

/**
 * The map chip's words on one line (1.5). A chip with an end ([MapChip.end], a download's percent): when the line
 * does not fit, the words before the end are shortened with an ellipsis and the end stays whole ("Downloading
 * Connecticut and R… · 34 %"; a Row measures the end first). Any other chip is one text shortened at its end. For a
 * screen reader the line is one text either way: the Row carries the whole [MapChip.text] and its two parts are
 * cleared, so the app's chip button, which folds its children's words into its own node, reads one line.
 */
@Composable
fun MapChipText(chip: MapChip, modifier: Modifier = Modifier) {
    if (chip.end.isEmpty() || !chip.text.endsWith(chip.end)) {
        Text(chip.text, modifier, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    Row(modifier.semantics { text = AnnotatedString(chip.text) }) {
        Text(
            chip.text.removeSuffix(chip.end), Modifier.weight(1f, fill = false).clearAndSetSemantics { },
            fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        // the tag before the clearing: a clearing drops what comes after it on the node, not what stands before it
        Text(
            chip.end, Modifier.testTag(MAP_CHIP_END_TAG).clearAndSetSemantics { },
            fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
        )
    }
}
