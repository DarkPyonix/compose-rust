package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.LastWindowClosed
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.NodeTable
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Graphics
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val ICON = 7
private const val PICTURE = 8
private const val PNG_KIND = 1
private const val SIDE = 256
private const val RED = 0xFFFF0000.toInt()
private const val BLUE = 0xFF0000FF.toInt()

/** A PNG whose left half is red and whose right half is blue. */
private fun png(width: Int, height: Int): ByteArray {
    val surface = Surface.makeRasterN32Premul(width, height)
    surface.canvas.clear(RED)
    surface.canvas.drawRect(Rect.makeLTRB(width / 2f, 0f, width.toFloat(), height.toFloat()), Paint().apply { color = BLUE })
    return surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
}

/** The table of an application whose window names [ICON], as its first batch fills it. */
private fun table(side: Int, vararg pictures: Pair<Int, ByteArray>) = NodeTable().apply {
    assets.iconSide = side
    apply(
        Mutation.SetWindow(
            Window(
                title = "app", width = 640, height = 480, minWidth = 0, minHeight = 0, resizable = true,
                chrome = Chrome.Modern, titleBar = TitleBar.Normal, icon = ICON, zoomLevel = null,
                mode = WindowMode.Windows, lastWindowClosed = LastWindowClosed.Exit,
            ),
        ),
    )
    for ((id, bytes) in pictures) apply(Mutation.RegisterAsset(id, PNG_KIND, bytes))
    assertEquals(emptyList(), buildList { drainErrors(this) })
}

private fun NodeTable.raster(id: Int) = assertIs<Asset.Raster>(assets.asset(id))

private fun assertHalves(picture: androidx.compose.ui.graphics.ImageBitmap) {
    val map = picture.toPixelMap()
    fun near(a: Color, b: Color) = abs(a.red - b.red) < 0.02f && abs(a.blue - b.blue) < 0.02f && a.alpha > 0.98f
    assertTrue(near(map[map.width / 4, map.height / 2], Color.Red), "the left half is red")
    assertTrue(near(map[map.width * 3 / 4, map.height / 2], Color.Blue), "the right half is blue")
}

/**
 * The picture an application shows on the Dock.
 *
 * Kept at the size it was drawn at, a 1024 pixel icon held 4 MiB here for the life of the
 * process, and the Dock's own copies of it another 12.
 */
class ApplicationIconTest {
    @Test
    fun nfr3_the_application_icon_is_decoded_once_and_kept_at_the_size_it_is_shown() {
        val icon = table(SIDE, ICON to png(1024, 1024)).raster(ICON)
        val shown = icon.icon
        assertEquals(SIDE to SIDE, shown.width to shown.height)
        assertHalves(shown)
        assertSame(shown, icon.icon, "asked for again, it is the same picture")
        assertEquals(1, icon.decodes)
        assertFalse(icon.holdsWhole, "the full size is not kept beside it")
    }

    @Test
    fun nfr3_a_decoded_picture_leaves_no_copy_in_skias_cache() {
        val file = png(1024, 1024)
        Graphics.purgeResourceCache()
        val picture = table(0, PICTURE to file).raster(PICTURE).bitmap
        assertEquals(0, Graphics.resourceCacheTotalUsed)
        assertHalves(picture)
    }

    @Test
    fun nfr3_an_icon_a_window_draws_too_is_drawn_at_its_full_size() {
        val icon = table(SIDE, ICON to png(1024, 1024)).raster(ICON)
        val whole = icon.bitmap
        assertEquals(1024 to 1024, whole.width to whole.height)
        assertHalves(whole)
        assertSame(whole, icon.bitmap)
        assertEquals(2, icon.decodes, "decoded again for the first drawing, and not for the next")
    }

    @Test
    fun nfr3_an_icon_that_is_not_square_keeps_its_shape() {
        val shown = table(SIDE, ICON to png(1024, 512)).raster(ICON).icon
        assertEquals(SIDE to SIDE / 2, shown.width to shown.height)
    }

    @Test
    fun nfr3_only_the_icon_is_made_smaller_and_only_a_large_one() {
        val table = table(SIDE, ICON to png(128, 128), PICTURE to png(1024, 1024))
        val small = table.raster(ICON)
        assertSame(small.bitmap, small.icon)
        assertEquals(1024, table.raster(PICTURE).icon.width, "another picture is kept as it came")
        assertEquals(1024, table(0, ICON to png(1024, 1024)).raster(ICON).icon.width, "a platform that names no size keeps the icon as it came")
    }
}
