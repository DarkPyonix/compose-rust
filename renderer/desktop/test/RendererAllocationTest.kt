package dev.darkpyonix.composerust.test

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.AnimatedProperty
import dev.darkpyonix.composerust.protocol.Animation
import dev.darkpyonix.composerust.protocol.ColorInterpolation
import dev.darkpyonix.composerust.protocol.FillMode
import dev.darkpyonix.composerust.protocol.Keyframe
import dev.darkpyonix.composerust.protocol.KeyframeValue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PlayState
import dev.darkpyonix.composerust.protocol.PlaybackDirection
import dev.darkpyonix.composerust.protocol.Timing
import dev.darkpyonix.composerust.protocol.TransformFunction
import dev.darkpyonix.composerust.protocol.TransformFunctionKind
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.ui.platform.FrameCallback
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.serveFrameRequests
import kotlin.math.PI
import kotlin.math.cos
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val ROOT = 1
private const val BAR = 2

/** The first of the hundred animated nodes of `renderer_played`. */
private const val PLAYED = 100
private const val PLAYED_COUNT = 100

private const val SCENE_WIDTH = 400f
private const val SCENE_HEIGHT = 400f

/** Width of the bar on frame [frame] of `driven`: a component writing a new width each frame. */
private fun drivenWidth(frame: Int): Float = 10f + (frame % 300)

/**
 * Width of the bar on frame [frame] of `css`: a transition of 300 frames eased in and out,
 * which the Host advances and sends as a width.
 */
private fun cssWidth(frame: Int): Float {
    val t = (frame % 300) / 300.0
    return (10.0 + 300.0 * (1 - cos(t * PI)) / 2).toFloat()
}

private fun barScene() = buildList {
    sceneRoot(ROOT, SCENE_WIDTH, SCENE_HEIGHT)
    sceneChild(BAR, ROOT, ProtocolModifier.Height(20f), ProtocolModifier.Width(drivenWidth(0)),
        ProtocolModifier.Background(Paint.Literal(SCENE_RED)))
}

/** Every frame of a width scene: one `SetModifier` of the bar's width. */
private fun widthFrames(width: (Int) -> Float) =
    scripted(WARM_UP_FRAMES + 2 * MEASURED_FRAMES) { listOf(Mutation.SetModifier(BAR, 1, ProtocolModifier.Width(width(it + 1)))) }

private fun keyframes(from: KeyframeValue, to: KeyframeValue) =
    listOf(Keyframe(0f, Timing.Linear, false, from), Keyframe(1f, Timing.Linear, false, to))

private fun infinite(node: Int, id: Int, property: AnimatedProperty, from: KeyframeValue, to: KeyframeValue) =
    Mutation.StartAnimation(
        Animation(
            nodeId = node,
            animationId = id,
            property = property,
            slot = 0,
            direction = PlaybackDirection.Alternate,
            fill = FillMode.None,
            playState = PlayState.Running,
            interpolation = if (property == AnimatedProperty.Background) ColorInterpolation.SrgbPremultiplied else null,
            startTimeNanos = 0L,
            delayMs = 0f,
            durationMs = 1000f,
            iterations = Float.POSITIVE_INFINITY,
            originX = 0.5f,
            originY = 0.5f,
            events = 0,
            keyframes = keyframes(from, to),
        ),
    )

private fun rotation(degrees: Float) =
    KeyframeValue.Transform(listOf(TransformFunction(TransformFunctionKind.Rotate, degrees, 0f, 0f, 0f, 0f, 0f)))

/** `renderer_played`: a hundred boxes, each with an opacity, a turn and a background playing. */
private fun playedScene() = buildList {
    sceneRoot(ROOT, SCENE_WIDTH, SCENE_HEIGHT)
    for (index in 0 until PLAYED_COUNT) {
        val node = PLAYED + index
        sceneChild(
            node,
            ROOT,
            ProtocolModifier.RequiredSize(20f, 20f),
            ProtocolModifier.Offset((index % 10) * 40f, (index / 10) * 40f),
            ProtocolModifier.Alpha(1f),
            ProtocolModifier.Transform(1f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0.5f),
            ProtocolModifier.Background(Paint.Literal(SCENE_RED)),
        )
        add(infinite(node, 3 * index + 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0.2f), KeyframeValue.Alpha(1f)))
        add(infinite(node, 3 * index + 2, AnimatedProperty.Transform, rotation(0f), rotation(180f)))
        add(infinite(node, 3 * index + 3, AnimatedProperty.Background,
            KeyframeValue.PaintValue(Paint.Literal(SCENE_RED)), KeyframeValue.PaintValue(Paint.Literal(SCENE_BLUE))))
    }
}

/** The first row and the first label of `quiet_rows`, and how many rows it has. */
private const val QUIET_ROW = 1000
private const val QUIET_LABEL = 3000
private const val QUIET_ROWS = 300

/**
 * `quiet_rows`: three hundred rows in a column, each a box with every modifier an animation
 * can play on (a background, an opacity, a turn and a border) holding a text, and nothing
 * playing on any of them.
 */
private fun quietRowsScene() = buildList {
    sceneRoot(ROOT, SCENE_WIDTH, SCENE_HEIGHT, widget = WidgetKind.Column)
    for (index in 0 until QUIET_ROWS) {
        val row = QUIET_ROW + index
        sceneChild(
            row,
            ROOT,
            ProtocolModifier.Height(4f),
            ProtocolModifier.Width(drivenWidth(index)),
            ProtocolModifier.Background(Paint.Literal(SCENE_RED)),
            ProtocolModifier.Alpha(1f),
            ProtocolModifier.Transform(1f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0.5f),
            ProtocolModifier.Border(1f, Paint.Literal(SCENE_BLUE)),
        )
        sceneText(QUIET_LABEL + index, row, "row")
    }
}

/** Every frame of `quiet_rows`: the first row's width, so the Host's frames keep coming. */
private fun quietFrames(count: Int, extra: (Int) -> List<Mutation> = { emptyList() }) =
    scripted(count) { listOf(Mutation.SetModifier(QUIET_ROW, 1, ProtocolModifier.Width(drivenWidth(it + 1)))) + extra(it) }

/**
 * A frame clock that answers at once with [nanos], made before a measurement. A class
 * rather than a suspend lambda: calling a suspend lambda makes a new instance of it each
 * time, and that would be this test's allocation, not the renderer's.
 */
private class ImmediateClock : suspend (FrameCallback) -> Unit {
    var nanos = 0L

    override suspend fun invoke(onFrame: FrameCallback) = onFrame(nanos)
}

/**
 * The renderer's steady-state allocation, on the JVM's UI thread, against the same screen
 * written in Compose: the Host-driven width scenes, the scene of animations the renderer
 * plays, a frame with no records, two measurements in a row, and no node recomposed while
 * any of it runs.
 */
@OptIn(ExperimentalTestApi::class)
class RendererAllocationTest {
    private val observed = Observed()

    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun clear() {
        Observed.uninstall()
        ShippedTags.restore()
    }

    /** The bar of `driven` and `css` written in Compose, its width a state changed every frame. */
    private fun twinWidthBytes(width: (Int) -> Float): Long {
        var bytes = 0L
        runComposeUiTest {
            val state = mutableFloatStateOf(width(0))
            val thread = showTwin {
                Box(Modifier.requiredSize(SCENE_WIDTH.dp, SCENE_HEIGHT.dp).background(Color.White)) {
                    Box(Modifier.height(20.dp).width(state.floatValue.dp).background(Color.Red))
                }
            }
            var frame = 0
            bytes = bytesPerFrame(thread) {
                state.floatValue = width(++frame)
                mainClock.advanceTimeByFrame()
            }
        }
        return bytes
    }

    private fun rendererWidthBytes(width: (Int) -> Float): Long {
        var bytes = 0L
        runComposeUiTest {
            val scene = showScene(ScriptedConnection(barScene(), widthFrames(width)))
            bytes = bytesPerFrame(scene.uiThread) { scene.hostFrame() }
        }
        return bytes
    }

    @Test
    fun nfr9_renderer_allocation_driven_matches_compose_on_the_jvm() {
        val baseline = twinWidthBytes(::drivenWidth)
        assertWithinTwin("driven", rendererWidthBytes(::drivenWidth), baseline)
    }

    @Test
    fun nfr9_renderer_allocation_css_matches_compose_on_the_jvm() {
        val baseline = twinWidthBytes(::cssWidth)
        assertWithinTwin("css", rendererWidthBytes(::cssWidth), baseline)
    }

    @Test
    fun nfr9_renderer_allocation_renderer_played_matches_compose_on_the_jvm() {
        var baseline = 0L
        runComposeUiTest {
            val thread = showTwin {
                val transition = rememberInfiniteTransition()
                Box(Modifier.requiredSize(SCENE_WIDTH.dp, SCENE_HEIGHT.dp).background(Color.White)) {
                    repeat(PLAYED_COUNT) { index ->
                        val spec = infiniteRepeatable<Float>(tween(1000, easing = LinearEasing), RepeatMode.Reverse)
                        val alpha = transition.animateFloat(0.2f, 1f, spec)
                        val turn = transition.animateFloat(0f, 180f, spec)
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
            baseline = bytesPerFrame(thread) { mainClock.advanceTimeByFrame() }
        }
        var renderer = 0L
        runComposeUiTest {
            val scene = showScene(ScriptedConnection(playedScene(), emptyArray()))
            renderer = bytesPerFrame(scene.uiThread) { scene.rendererFrame() }
        }
        assertWithinTwin("renderer_played", renderer, baseline)
    }

    /**
     * A frame with no records allocates nothing, from the frame request being served to the
     * end of applying the empty batch.
     */
    @Test
    fun nfr9_renderer_allocation_empty_frame_allocates_nothing() = runBlocking {
        val frames = FrameRequestSource()
        val connection = ScriptedConnection(barScene(), emptyArray())
        val host = ComposeRustHost(connection)
        host.start(frames)
        val clock = ImmediateClock()
        var served = 0
        val loop = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            serveFrameRequests(
                frames.counter,
                awaitFrame = clock,
                serve = { time ->
                    host.renderFrame(time)
                    served++
                },
            )
        }
        val thread = Thread.currentThread()
        val perFrame = bytesPerFrame(thread) {
            clock.nanos += 16_666_667L
            frames.request()
        }
        withTimeout(FRAME_LOOP_DEADLINE_MILLIS) { loop.cancelAndJoin() }
        assertEquals(WARM_UP_FRAMES + MEASURED_FRAMES, served, "every request was served on this thread")
        assertEquals(0L, perFrame, "a frame with no records allocated $perFrame bytes")
    }

    /** A second measurement right after the first allocates no more per frame than the first. */
    @Test
    fun nfr9_renderer_allocation_does_not_grow_across_runs() = runComposeUiTest {
        val scene = showScene(ScriptedConnection(barScene(), widthFrames(::drivenWidth)))
        val first = bytesPerFrame(scene.uiThread) { scene.hostFrame() }
        val second = bytesPerFrame(scene.uiThread, warmUp = 0) { scene.hostFrame() }
        assertTrue(
            second <= first,
            "the second run allocated $second bytes per frame against $first in the first, so something grows",
        )
    }

    /** No node the renderer made is recomposed while any of the three scenes runs. */
    @Test
    fun nfr9_renderer_allocation_animation_does_not_recompose_nodes() {
        for ((name, width) in listOf<Pair<String, (Int) -> Float>>("driven" to ::drivenWidth, "css" to ::cssWidth)) {
            runComposeUiTest {
                observed.install()
                val scene = showScene(ScriptedConnection(barScene(), widthFrames(width)))
                repeat(WARM_UP_FRAMES) { scene.hostFrame() }
                observed.clear()
                repeat(MEASURED_FRAMES) { scene.hostFrame() }
                assertEquals(emptyList(), observed.compositions.nonZero(), "$name: nodes recomposed")
            }
        }
        runComposeUiTest {
            observed.install()
            val scene = showScene(ScriptedConnection(playedScene(), emptyArray()))
            repeat(WARM_UP_FRAMES) { scene.rendererFrame() }
            observed.clear()
            repeat(MEASURED_FRAMES) { scene.rendererFrame() }
            assertEquals(emptyList(), observed.compositions.nonZero(), "renderer_played: nodes recomposed")
        }
    }

    /**
     * A node no animation has started on is given nothing to hold an animation's values:
     * three hundred rows that carry every modifier an animation can play on, and their
     * texts, composed and drawn for a while, make no holder at all.
     */
    @Test
    fun nfr9_renderer_allocation_nodes_without_animation_have_no_holder() = runComposeUiTest {
        val scene = showScene(ScriptedConnection(quietRowsScene(), quietFrames(WARM_UP_FRAMES)))
        repeat(WARM_UP_FRAMES) { scene.hostFrame() }
        assertEquals(0, scene.host.table.animations.holderCount, "holders made for rows nothing animates")
    }

    /**
     * An animation that starts on a node composed without a holder still plays: the node is
     * given one, its chain is built once more to read it, and the value it shows is written.
     * Only that node gets a holder.
     */
    @Test
    fun nfr9_renderer_allocation_animation_started_later_reaches_its_node() = runComposeUiTest {
        observed.install()
        val target = QUIET_ROW + 7
        val startAt = 10
        val scene = showScene(
            ScriptedConnection(
                quietRowsScene(),
                quietFrames(startAt + 1) {
                    if (it == startAt) {
                        listOf(infinite(target, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0.2f), KeyframeValue.Alpha(1f)))
                    } else {
                        emptyList()
                    }
                },
            ),
        )
        repeat(startAt) { scene.hostFrame() }
        assertEquals(0, scene.host.table.animations.holderCount, "a holder before anything started")
        observed.clear()
        scene.hostFrame()
        repeat(5) { scene.rendererFrame() }
        assertEquals(1, scene.host.table.animations.holderCount, "holders after one node started playing")
        val holder = assertNotNull(scene.host.table.animations.holder(target), "the playing node has no holder")
        assertTrue(!holder.alpha.floatValue.isNaN(), "the playing node shows no animated opacity")
        assertTrue(observed.chains[target] >= 1, "the playing node's chain was not built again to read its holder")
        assertEquals(0, observed.chains[QUIET_ROW + 8], "a row nothing started on had its chain built again")
    }
}
