// The runtime, Skia and Compose: a scene of forty lines of text, composed and laid out (run 1)
// and drawn on the CPU as well (run 2), a long list that scrolls (run 3), and one line that
// changes, drawn alone (run 4). None of this project's renderer is in it.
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.native.CName
import kotlin.math.ceil
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.set
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface

private var shown by mutableIntStateOf(0)
private var recomposer: FrameRecomposer? = null
private var scene: ComposeScene? = null
private var size = IntSize.Zero

private val list = LazyListState()
private var changing = Rect.Zero
private var running = 0

/** Ten thousand rows of text of one to three lines, on rounded cards: a conversation's shape. */
@Composable
private fun LongList() {
    LazyColumn(Modifier.fillMaxSize().background(Color.White), list) {
        items(10_000) { row ->
            Column(
                Modifier.padding(8.dp).fillMaxWidth()
                    .background(Color(0xFFDDE6F0), RoundedCornerShape(10.dp)).padding(12.dp),
            ) {
                BasicText("Row $row")
                BasicText("The words of row $row, which are long enough to wrap in a window. ".repeat(row % 3 + 1))
            }
        }
    }
}

/** Forty lines of which one changes, and says where it is. */
@Composable
private fun OneLine() {
    Column(Modifier.fillMaxSize().background(Color.White)) {
        repeat(39) { line -> BasicText("Line $line, which never changes") }
        Box(Modifier.width(300.dp).onGloballyPositioned { changing = it.boundsInRoot() }) {
            BasicText("Frame $shown, drawn alone")
        }
    }
}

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
    running = run
    made.setContent {
        when (run) {
            3 -> LongList()
            4 -> OneLine()
            else -> Content()
        }
    }
    frames.performFrame(0L)
    made.measureAndLayout()
    recomposer = frames
    scene = made
    return 0
}

@CName("floor_frame")
fun frame(pixels: COpaquePointer?, rowBytes: Int, frame: Int, changed: CPointer<IntVar>?): Int {
    val address = pixels?.rawValue ?: return 1
    val drawn = scene ?: return 2
    shown = frame
    if (running == 3 && frame > 0) list.dispatchRawDelta(24f * drawn.density.density)
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    recomposer?.performFrame(frame * 16_666_667L)
    drawn.measureAndLayout()
    val info = ImageInfo(size.width, size.height, ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
    val surface = Surface.makeRasterDirect(info, address, rowBytes)
    val alone = running == 4 && frame > 0 && !changing.isEmpty && changed != null
    if (alone) {
        val left = changing.left.toInt()
        val top = changing.top.toInt()
        val width = ceil(changing.right).toInt() - left
        val height = ceil(changing.bottom).toInt() - top
        changed!![0] = left
        changed[1] = top
        changed[2] = width
        changed[3] = height
        surface.canvas.save()
        surface.canvas.clipRect(org.jetbrains.skia.Rect.makeXYWH(left.toFloat(), top.toFloat(), width.toFloat(), height.toFloat()))
    }
    drawn.draw(surface.canvas.asComposeCanvas())
    if (alone) surface.canvas.restore()
    surface.close()
    return 0
}
