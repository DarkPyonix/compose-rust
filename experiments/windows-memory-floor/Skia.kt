// The runtime and Skia: forty lines of text and a few shapes, on the CPU.
@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlin.native.CName
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

private var font: Font? = null
private var size = 0 to 0
private var scale = 1f

@CName("floor_start")
fun start(run: Int, width: Int, height: Int, scaleOfWindow: Int): Int {
    size = width to height
    scale = scaleOfWindow.toFloat()
    val face = FontMgr.default.matchFamilyStyle("Segoe UI", FontStyle.NORMAL) ?: return 1
    font = Font(face, 12f * scale)
    return 0
}

@CName("floor_frame")
fun frame(pixels: COpaquePointer?, rowBytes: Int, frame: Int, changed: CPointer<IntVar>?): Int {
    val address = pixels?.rawValue ?: return 1
    val info = ImageInfo(size.first, size.second, ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
    val surface = Surface.makeRasterDirect(info, address, rowBytes)
    val canvas = surface.canvas
    val paint = Paint()
    canvas.clear(0xFFFFFFFF.toInt())
    paint.color = 0xFFDDE6F0.toInt()
    canvas.drawRect(Rect.makeXYWH(0f, 0f, 200f * scale, size.second.toFloat()), paint)
    paint.color = 0xFF202020.toInt()
    repeat(40) { line ->
        canvas.drawString("Line $line of frame $frame, drawn on the CPU", 210f * scale, (line + 1) * 14f * scale, font, paint)
    }
    paint.close()
    surface.close()
    return 0
}
