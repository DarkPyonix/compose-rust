package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.LastWindowClosed
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.ui.connectGraphics
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.NodeTable
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Graphics
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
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

/** How light the fine pattern of a picture [side] pixels wide is at a pixel, 0 to 255. */
private fun light(x: Int, y: Int, side: Int): Int {
    val wave = side / SIDE.toDouble() * 0.9
    return (127.5 + 127.5 * sin(x / wave) * sin(y / wave)).roundToInt()
}

/** A PNG of [light], which wavers too finely for a scaling that skips pixels. */
private fun finePng(side: Int): ByteArray {
    val pixels = ByteArray(side * side * 4)
    for (y in 0 until side) for (x in 0 until side) {
        val at = (y * side + x) * 4
        pixels.fill(light(x, y, side).toByte(), at, at + 3)
        pixels[at + 3] = -1
    }
    val info = ImageInfo(side, side, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    return Image.makeRaster(info, pixels, side * 4).encodeToData(EncodedImageFormat.PNG)!!.bytes
}

/** How far [icon] is from the average of the pixels under each of its own, out of 255. */
private fun distanceFromAverage(icon: androidx.compose.ui.graphics.ImageBitmap, side: Int): Double {
    val map = icon.toPixelMap()
    val step = side / SIDE.toDouble()
    var squares = 0.0
    for (y in 64 until 128) for (x in 64 until 128) {
        var sum = 0
        for (j in 0 until 8) for (i in 0 until 8) {
            sum += light(((x + (i + 0.5) / 8) * step).toInt(), ((y + (j + 0.5) / 8) * step).toInt(), side)
        }
        val off = map[x, y].red * 255 - sum / 64.0
        squares += off * off
    }
    return sqrt(squares / (64 * 64))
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
    init {
        // No scene is open here, as none is when an application's icon arrives.
        connectGraphics()
    }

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
        for (id in listOf(PICTURE, ICON)) {
            Graphics.purgeResourceCache()
            val picture = table(SIDE, id to file).raster(id).icon
            assertEquals(0, Graphics.resourceCacheTotalUsed, "asset $id")
            assertHalves(picture)
        }
    }

    /** Reading four pixels for each new one, whatever the size, is off by 4 to 6 here. */
    @Test
    fun nfr3_the_smaller_icon_is_made_of_every_pixel_of_the_picture() {
        for ((side, most) in listOf(512 to 1.0, 800 to 4.0, 1024 to 1.0, 2048 to 1.0)) {
            val off = distanceFromAverage(table(SIDE, ICON to finePng(side)).raster(ICON).icon, side)
            assertTrue(off < most, "from $side pixels it is off by $off")
        }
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
