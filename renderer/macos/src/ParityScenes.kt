package dev.darkpyonix.composerust.ui.platform

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.framePhases
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import java.lang.System
import kotlin.math.PI
import kotlin.math.cos
import org.thisisthepy.compose.window.macos.MacosWindow
import platform.AppKit.NSApplication

/*
 * The scenes the parity harness measures (scripts/parity/scenes.sh), on the Kotlin/Native
 * macOS renderer, and their twins written in Compose.
 *
 * `DXC_PARITY_SCENE` names the scene. The application draws it through the Host; with
 * `DXC_PARITY_TWIN=1` the renderer draws the same screen written in Compose instead, and
 * the Host's tree is not shown. Either way the renderer throws away the first
 * [SCENE_WARM_UP_FRAMES] frames, measures [SCENE_MEASURED_FRAMES], measures as many again,
 * and quits, printing one `parity scene` line per measurement:
 *
 *   compose-rust: parity scene scene=<name> kind=<renderer|compose> run=<1|2> frames=<n>
 *     alloc_bytes_per_frame=<b> gc_collections=<c> valid=<0|1> recompositions=<r>
 *     compose_p99_ns=<ns> draw_p99_ns=<ns>
 *
 * The phase times come from a renderer built with framePhases and are -1 otherwise.
 * The scenes and their shapes match the Host's side in the consumer fixture's
 * `--parity-scene`, and the JVM tests' scenes.
 */

internal const val SCENE_WARM_UP_FRAMES = 120
internal const val SCENE_MEASURED_FRAMES = 600

/** How many times a measurement that a collection cut into is taken again. */
private const val SCENE_RETRIES = 3

/** The scene the harness asked for, or null outside a parity scene run. */
internal val parityScene: String? = System.getenv("DXC_PARITY_SCENE")?.takeIf { it.isNotEmpty() }

/** Whether the renderer draws the scene's Compose twin instead of the Host's tree. */
internal val parityTwin: Boolean = parityScene != null && System.getenv("DXC_PARITY_TWIN") == "1"

/** The Compose twin of [parityScene], when one is asked for and the scene has one. */
internal fun parityTwinContent(): (@Composable () -> Unit)? {
    if (!parityTwin) return null
    return when (parityScene) {
        "driven", "driven_raw" -> { { WidthTwin(::drivenWidth) } }
        "css" -> { { WidthTwin(::cssWidth) } }
        "renderer_played" -> { { PlayedTwin() } }
        "column" -> { { ListTwin(lazy = false) } }
        "lazy_column" -> { { ListTwin(lazy = true) } }
        "offsets" -> { { OffsetsTwin() } }
        else -> null
    }
}

/** Width of the bar on frame [frame] of `driven`, as the Host's scene writes it. */
internal fun drivenWidth(frame: Int): Float = 10f + (frame % 300)

/** Width of the bar on frame [frame] of `css`: a 300 frame transition eased in and out. */
internal fun cssWidth(frame: Int): Float {
    val t = (frame % 300) / 300.0
    return (10.0 + 300.0 * (1 - cos(t * PI)) / 2).toFloat()
}

/** Frames as the frame clock counts them, for the twins that change on each one. */
@Composable
private fun frameCounter(onFrame: (Int) -> Unit) {
    LaunchedEffect(Unit) {
        var frame = 0
        while (true) withFrameNanos { onFrame(++frame) }
    }
}

@Composable
private fun WidthTwin(width: (Int) -> Float) {
    val state = remember { mutableFloatStateOf(width(0)) }
    frameCounter { state.floatValue = width(it) }
    Box(Modifier.requiredSize(400.dp, 400.dp).background(Color.White)) {
        Box(Modifier.height(20.dp).width(state.floatValue.dp).background(Color.Red))
    }
}

@Composable
private fun PlayedTwin() {
    val transition = rememberInfiniteTransition()
    Box(Modifier.requiredSize(400.dp, 400.dp).background(Color.White)) {
        repeat(100) { index ->
            val alpha = transition.animateFloat(0.2f, 1f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Reverse))
            val turn = transition.animateFloat(0f, 180f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Reverse))
            val colour = transition.animateColor(
                Color.Red,
                Color.Blue,
                infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Reverse),
            )
            Box(
                Modifier
                    .offset(((index % 10) * 40).dp, ((index / 10) * 40).dp)
                    .requiredSize(20.dp)
                    .graphicsLayer {
                        this.alpha = alpha.value
                        rotationZ = turn.value
                    }
                    .drawBehind { drawRect(colour.value) },
            )
        }
    }
}

/** Row [index] of the list scenes: a bar with a background and a border beside a text. */
@Composable
private fun ListRow(index: Int, width: Float) {
    Row(Modifier.height(2.dp)) {
        Box(Modifier.height(2.dp).width(width.dp).background(Color.Red).border(0.5.dp, Color.Blue))
        BasicText("row $index")
    }
}

/** The list scenes: 300 rows, the bar of row 150 growing every frame. */
@Composable
private fun ListTwin(lazy: Boolean) {
    val grown = remember { mutableFloatStateOf(30f) }
    frameCounter { grown.floatValue = 30f + it % 300 }
    Box(Modifier.requiredSize(400.dp, 700.dp).background(Color.White)) {
        if (lazy) {
            LazyColumn(Modifier.size(400.dp, 600.dp)) {
                items(300) { index -> ListRow(index, if (index == 150) grown.floatValue else 20f + index % 50) }
            }
        } else {
            Column {
                repeat(300) { index -> ListRow(index, if (index == 150) grown.floatValue else 20f + index % 50) }
            }
        }
    }
}

/** A hundred boxes moved every frame, the screen the Host's `offsets` scene sends. */
@Composable
private fun OffsetsTwin() {
    val frame = remember { mutableFloatStateOf(0f) }
    frameCounter { frame.floatValue = it.toFloat() }
    Box(Modifier.requiredSize(400.dp, 400.dp).background(Color.White)) {
        repeat(100) {
            Box(
                Modifier
                    .offset { androidx.compose.ui.unit.IntOffset((frame.floatValue % 300).toInt(), (frame.floatValue % 200).toInt()) }
                    .requiredSize(10.dp)
                    .background(Color.Red),
            )
        }
    }
}

/**
 * Measures the scene from the window's frames and quits after the second measurement.
 * Does nothing outside a parity scene run.
 */
internal fun startSceneMeasurement(window: MacosWindow) {
    val scene = parityScene ?: return
    val kind = if (parityTwin) "compose" else "renderer"
    val counter = AllocationCounter()
    val composeNanos = LongArray(SCENE_MEASURED_FRAMES)
    val drawNanos = LongArray(SCENE_MEASURED_FRAMES)
    var recompositions = 0L
    RenderNodeObserver.onCompose = { recompositions++ }
    var frame = 0
    var measured = 0
    var run = 1
    var retries = 0
    val previous = window.onFrameRendered
    window.onFrameRendered = { nanos ->
        previous?.invoke(nanos)
        frame++
        if (frame == SCENE_WARM_UP_FRAMES) {
            counter.begin()
            recompositions = 0
            measured = 0
        } else if (frame > SCENE_WARM_UP_FRAMES) {
            if (FRAME_PHASES) {
                framePhases?.let { phases ->
                    if (phases.written > 0) {
                        val record = phases.record(phases.written - 1)
                        composeNanos[measured] = record.composeNanos.toLong()
                        drawNanos[measured] = record.drawNanos.toLong()
                    }
                }
            }
            measured++
            if (measured == SCENE_MEASURED_FRAMES) {
                val span = counter.end()
                if (!span.valid && retries < SCENE_RETRIES) {
                    retries++
                    counter.begin()
                    recompositions = 0
                    measured = 0
                } else {
                    printSceneLine(scene, kind, run, span, recompositions, composeNanos, drawNanos)
                    if (run == 2) {
                        NSApplication.sharedApplication().terminate(null)
                    } else {
                        run = 2
                        retries = 0
                        counter.begin()
                        recompositions = 0
                        measured = 0
                    }
                }
            }
        }
    }
}

private fun p99(values: LongArray): Long {
    if (!FRAME_PHASES) return -1
    val sorted = values.copyOf().also { it.sort() }
    return sorted[(sorted.size * 99 / 100).coerceAtMost(sorted.size - 1)]
}

private fun printSceneLine(
    scene: String,
    kind: String,
    run: Int,
    span: AllocationSpan,
    recompositions: Long,
    composeNanos: LongArray,
    drawNanos: LongArray,
) {
    val line = "compose-rust: parity scene scene=$scene kind=$kind run=$run frames=$SCENE_MEASURED_FRAMES " +
        "alloc_bytes_per_frame=${if (span.bytes < 0) -1 else span.bytes / SCENE_MEASURED_FRAMES} " +
        "gc_collections=${span.collections} valid=${if (span.valid) 1 else 0} recompositions=$recompositions " +
        "compose_p99_ns=${p99(composeNanos)} draw_p99_ns=${p99(drawNanos)}"
    platform.posix.fputs(line + "\n", platform.posix.stderr)
    platform.posix.fflush(platform.posix.stderr)
}
