package io.github.spysyweeb.beamline.app.ui

import kotlin.math.abs

/**
 * S9 (0.1.43): the pixel check of MapStyleSheetBarsTest (P41), kept here so a JVM test can prove it. A sample is
 * settled only when the navigation bar shows the sheet and the sheet is the expected surface colour; a frame in the
 * middle of a change (bar and sheet alike, both not yet the surface) is not. Colours are 0xRRGGBB (alpha ignored).
 */
internal object SheetBarCheck {
    const val TOLERANCE = 4

    fun near(x: Int, y: Int, tol: Int = TOLERANCE): Boolean =
        abs(r(x) - r(y)) <= tol && abs(g(x) - g(y)) <= tol && abs(b(x) - b(y)) <= tol

    /** The poll may stop: bar ≈ sheet and sheet ≈ [surface]. */
    fun settled(bar: Int, sheet: Int, surface: Int): Boolean = near(bar, sheet) && near(sheet, surface)

    /** Each channel's median of [colors] (an odd count; three pixels across the bar). */
    fun median(colors: List<Int>): Int {
        require(colors.isNotEmpty())
        fun mid(ch: (Int) -> Int) = colors.map(ch).sorted()[colors.size / 2]
        return (mid(::r) shl 16) or (mid(::g) shl 8) or mid(::b)
    }

    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF
}
