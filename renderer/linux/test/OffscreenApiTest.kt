@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.OffscreenApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

/** What the Host gets back from the drawing entry point, the same on macOS, Linux and Windows. */
class OffscreenApiTest {
    private val width = 40
    private val height = 30

    /** A batch of no records: an envelope of twelve bytes, its length, and a count of none. */
    private val emptyTree = byteArrayOf(0, 0, 12, 0, 12, 0, 0, 0, 0, 0, 0, 0)

    private fun draw(
        batch: ByteArray = emptyTree,
        rgba: ByteArray = ByteArray(width * height * 4),
        scale: Float = 1f,
        atMillis: Long = -1,
    ): Int = batch.usePinned { from ->
        rgba.usePinned { into ->
            OffscreenApi.draw(
                from.addressOf(0), batch.size, width, height, scale, atMillis, into.addressOf(0), rgba.size,
            )
        }
    }

    @Test
    fun fr54_the_picture_lands_in_the_callers_memory() {
        val first = ByteArray(width * height * 4)
        val second = ByteArray(first.size)
        assertEquals(0, draw(rgba = first), "a tree with nothing moving is drawn at the start")
        assertEquals(250, draw(rgba = second, atMillis = 250), "the moment named is the moment drawn")
        assertTrue(first.any { it.toInt() != 0 }, "the window's background is in it")
        assertContentEquals(first, second)
    }

    @Test
    fun pr2_a_call_that_does_not_fit_is_refused_and_writes_nothing() {
        val short = ByteArray(width * height * 4 - 4)
        assertEquals(-1, draw(rgba = short))
        assertEquals(-1, draw(scale = 0f))
        assertEquals(-1, draw(scale = Float.NaN))
        assertEquals(-1, draw(atMillis = -2))
        assertEquals(-1, OffscreenApi.draw(null, 12, width, height, 1f, -1, null, 0))
        assertTrue(short.all { it.toInt() == 0 })
    }

    @Test
    fun pr2_a_batch_that_cannot_be_read_is_an_answer_and_not_a_crash() {
        val broken = emptyTree.copyOf().also { it[0] = 99 }
        assertEquals(-2, draw(batch = broken))
        assertEquals(0, draw(), "and the next call draws")
    }
}
