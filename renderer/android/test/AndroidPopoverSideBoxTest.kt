package dev.darkpyonix.composerust.test

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.foundation.popoverPosition
import dev.darkpyonix.composerust.protocol.PopoverAlign
import dev.darkpyonix.composerust.protocol.PopoverPlacement
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A popover's side box, as the Android build of the shared placement code places it.
 *
 * The rule is the one file every renderer compiles, so these are the desktop cases run
 * again on this platform's compiler and runtime: a composer's menu below its card at the
 * chip's edge, the same menu flipped above the card, and no side box at all.
 */
class AndroidPopoverSideBoxTest {
    private val window = IntSize(800, 600)
    private val content = IntSize(200, 120)

    private fun at(anchor: IntRect, sideBox: IntRect?) = popoverPosition(
        anchor, window, content, PopoverPlacement.Bottom, PopoverAlign.Start,
        offset = 8, margin = 8, LayoutDirection.Ltr, sideBox = sideBox,
    )

    @Test
    fun fr77_1_popover_side_box_placement_on_android() {
        // Below the card, at the chip's leading edge.
        val card = IntRect(left = 40, top = 300, right = 760, bottom = 420)
        val chip = IntRect(left = 60, top = 380, right = 140, bottom = 404)
        assertEquals(IntOffset(60, 420 + 8), at(chip, card))

        // No room below the card: above it, at the same x.
        val lowCard = IntRect(left = 40, top = 420, right = 760, bottom = 540)
        val lowChip = IntRect(left = 60, top = 500, right = 140, bottom = 524)
        assertEquals(IntOffset(60, 420 - 8 - 120), at(lowChip, lowCard))

        // No side box: the anchor decides, as before.
        assertEquals(IntOffset(60, 404 + 8), at(chip, null))
    }
}
