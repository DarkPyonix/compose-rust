package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The room a scroll container reports to a wheel run is exactly what Compose lets it scroll, so
 * the run splits the step that crosses an edge where Compose's own run splits it and ends its
 * animation on that same frame. Checked against the scroll itself: the room one way is what a
 * scroll far past the edge actually moves.
 */
@OptIn(ExperimentalTestApi::class)
class WheelRoomTest {
    /** Ten items of 50 pixels in a 200 pixel list, scrolled to `start` pixels from its top. */
    private fun roomsOf(reversed: Boolean, padding: PaddingValues, start: Int): List<Pair<Float, Float>> {
        val found = mutableListOf<Pair<Float, Float>>()
        runComposeUiTest {
            val state = LazyListState()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Box(Modifier.requiredSize(100.dp, 200.dp)) {
                        LazyColumn(state = state, reverseLayout = reversed, contentPadding = padding) {
                            items(10) { Box(Modifier.requiredSize(100.dp, 50.dp)) }
                        }
                    }
                }
            }
            waitForIdle()
            runOnIdle { runBlocking { state.scrollBy(start.toFloat()) } }
            waitForIdle()
            for (forward in listOf(true, false)) {
                val room = runOnIdle { scrollRoom(state, vertical = true, forward = forward) }
                val moved = runOnIdle { runBlocking { state.scrollBy(if (forward) 10_000f else -10_000f) } }
                found += room to kotlin.math.abs(moved)
                // Back to where it was for the other way.
                runOnIdle { runBlocking { state.scrollBy(-moved) } }
                waitForIdle()
            }
        }
        return found
    }

    /**
     * The room toward the near edge is exact. Toward the far edge the edge item is not laid
     * out, so a lazy list cannot know how far it is (the items between were never measured),
     * and the room is infinite: more than any wheel step. There the list must really have more
     * than its whole 200 pixel viewport to go.
     */
    private fun assertExact(rooms: List<Pair<Float, Float>>, what: String) {
        assertTrue(rooms.any { it.first.isFinite() }, "$what: the near edge is laid out, so its room is known: $rooms")
        for ((room, moved) in rooms) {
            if (room.isInfinite()) {
                assertTrue(moved > 200f, "$what: an unknown room is only for an edge more than a viewport away, moved $moved")
            } else {
                assertEquals(moved, room, 0.5f, "$what: the room is what the list can scroll")
            }
        }
    }

    @Test
    fun fr80_wheel_room_honours_reverse_layout() {
        // Near each end of a reversed list: the room follows the layout's own direction.
        assertExact(roomsOf(reversed = true, padding = PaddingValues(0.dp), start = 280), "reversed, near the end")
        assertExact(roomsOf(reversed = true, padding = PaddingValues(0.dp), start = 20), "reversed, near the start")
        // A positive step on the screen scrolls a reversed vertical list forward, a plain one
        // backward, and a horizontal one the other way again right to left.
        assertTrue(positiveScrollsForward(reversed = true, vertical = true, direction = LayoutDirection.Ltr))
        assertFalse(positiveScrollsForward(reversed = false, vertical = true, direction = LayoutDirection.Ltr))
        assertTrue(positiveScrollsForward(reversed = false, vertical = false, direction = LayoutDirection.Rtl))
        assertFalse(positiveScrollsForward(reversed = true, vertical = false, direction = LayoutDirection.Rtl))
    }

    @Test
    fun fr80_wheel_room_honours_content_padding_at_both_ends() {
        val padding = PaddingValues(top = 30.dp, bottom = 40.dp)
        assertExact(roomsOf(reversed = false, padding = padding, start = 340), "padded, near the end")
        assertExact(roomsOf(reversed = false, padding = padding, start = 20), "padded, near the start")
        assertExact(roomsOf(reversed = true, padding = padding, start = 340), "padded and reversed, near the end")
    }
}
