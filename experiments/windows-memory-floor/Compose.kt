// The runtime, Skia and Compose: a scene of forty lines of text, composed and laid out (run 1)
// and drawn on the CPU as well (run 2). None of this project's renderer is in it.
@file:OptIn(
    kotlin.experimental.ExperimentalNativeApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.native.CName
import kotlinx.cinterop.COpaquePointer
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface

private var shown by mutableIntStateOf(0)
private var recomposer: FrameRecomposer? = null
private var scene: ComposeScene? = null
private var size = IntSize.Zero

@Composable
private fun Content() {
    Row(Modifier.fillMaxSize().background(Color.White)) {
        Box(Modifier.width(200.dp).fillMaxHeight().background(Color(0xFFDDE6F0)))
        Column {
            repeat(40) { line -> BasicText("Line $line of frame $shown, drawn on the CPU") }
        }
    }
}

@CName("floor_start")
fun start(run: Int, width: Int, height: Int, scale: Int): Int {
    registerSkikoComposeImplementation()
    size = IntSize(width, height)
    val frames = FrameRecomposer(kotlinx.coroutines.Dispatchers.Unconfined)
    val made = CanvasLayersComposeScene(frameRecomposer = frames, density = Density(scale.toFloat()), size = size)
    made.setContent { Content() }
    frames.performFrame(0L)
    made.measureAndLayout()
    recomposer = frames
    scene = made
    return 0
}

@CName("floor_frame")
fun frame(pixels: COpaquePointer?, rowBytes: Int, frame: Int): Int {
    val address = pixels?.rawValue ?: return 1
    val drawn = scene ?: return 2
    shown = frame
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    recomposer?.performFrame(frame * 16_666_667L)
    drawn.measureAndLayout()
    val info = ImageInfo(size.width, size.height, ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
    val surface = Surface.makeRasterDirect(info, address, rowBytes)
    drawn.draw(surface.canvas.asComposeCanvas())
    surface.close()
    return 0
}
