package dev.darkpyonix.composerust.test

import androidx.compose.ui.input.pointer.PointerIcon
import dev.darkpyonix.composerust.foundation.platformResizeCursor
import dev.darkpyonix.composerust.ui.installResizeCursor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/** The split pane's divider asks for the left and right resize pointer of the window it is in. */
class ResizeCursorTest {
    @AfterTest
    fun forget() {
        platformResizeCursor = null
    }

    @Test
    fun fr15_2_12_the_divider_pointer_is_the_shells_resize_shape() {
        installResizeCursor()
        val cursor = assertNotNull(platformResizeCursor, "the desktop installed no resize pointer")
        assertNotEquals(PointerIcon.Default, cursor)
    }
}
