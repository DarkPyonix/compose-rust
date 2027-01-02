package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests

/*
 * What a test that counts per node needs: a Host that sends a batch made in advance on every
 * frame, and counters that allocate nothing while they count.
 */

/** Node ids the counters cover. Every scene here uses ids below it. */
internal const val MAX_NODE_ID = 8192

internal const val SCENE_WHITE = 0xFFFFFFFF.toInt()
internal const val SCENE_RED = 0xFFFF0000.toInt()
internal const val SCENE_BLUE = 0xFF0000FF.toInt()

/**
 * A Host whose every frame sends the next batch of [frames], each made before the test
 * starts. A frame past the end sends nothing.
 */
internal class ScriptedConnection(
    private val initial: List<Mutation>,
    private val frames: Array<Array<Mutation>>,
) : HostConnection {
    var frame = 0
        private set

    override fun init(onMutation: (Mutation) -> Unit) {
        for (index in initial.indices) onMutation(initial[index])
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0L

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
        if (frame >= frames.size) return
        val batch = frames[frame++]
        for (index in batch.indices) onMutation(batch[index])
    }

    override fun shutdown() {}
}

/** Counts per node id in a fixed array, so counting allocates nothing. */
internal class NodeCounts {
    val counts = IntArray(MAX_NODE_ID)

    fun count(id: Int) {
        if (id in counts.indices) counts[id]++
    }

    operator fun get(id: Int): Int = counts[id]

    fun clear() = counts.fill(0)

    /** The ids counted at least once, for a failure message. */
    fun nonZero(): List<Int> = counts.indices.filter { counts[it] != 0 }
}

/** The draws of each node, counted while installed and taken away after the test. */
internal class Observed {
    val draws = NodeCounts()

    fun install() {
        RenderNodeObserver.onDraw = draws::count
    }

    companion object {
        fun uninstall() {
            RenderNodeObserver.onDraw = null
        }
    }
}

/** A Material 3 light theme and a white root box of [width] by [height] to put a scene in. */
internal fun MutableList<Mutation>.sceneRoot(root: Int, width: Float, height: Float, widget: WidgetKind = WidgetKind.AbsoluteBox) {
    add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false)))
    add(Mutation.Create(root, widget))
    add(Mutation.SetModifier(root, 0, ProtocolModifier.RequiredSize(width, height)))
    add(Mutation.SetModifier(root, 1, ProtocolModifier.Background(Paint.Literal(SCENE_WHITE))))
}

/** One node of [widget] with [modifiers] in order, appended to [parent]. */
internal fun MutableList<Mutation>.sceneChild(
    id: Int,
    parent: Int,
    vararg modifiers: ProtocolModifier,
    widget: WidgetKind = WidgetKind.Box,
) {
    add(Mutation.Create(id, widget))
    modifiers.forEachIndexed { index, modifier -> add(Mutation.SetModifier(id, index, modifier)) }
    add(Mutation.Insert(parent, id, -1))
}

/** A text node holding [value], appended to [parent]. */
internal fun MutableList<Mutation>.sceneText(id: Int, parent: Int, value: String) {
    add(Mutation.Create(id, WidgetKind.Text))
    add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)))
    add(Mutation.Insert(parent, id, -1))
}

/** A frame's batch for each of [count] frames, made by [frame] from the frame's number. */
internal fun scripted(count: Int, frame: (Int) -> List<Mutation>): Array<Array<Mutation>> =
    Array(count) { frame(it).toTypedArray() }

/** A shown scene and the frame source its frames are asked for on. */
@OptIn(ExperimentalTestApi::class)
internal class ShownScene(val test: ComposeUiTest, val frames: FrameRequestSource) {
    /** One frame the Host is asked for, applied and drawn. */
    fun hostFrame() {
        frames.request()
        test.mainClock.advanceTimeByFrame()
    }

    /** One frame nobody asked the Host for: the renderer's own animations only. */
    fun rendererFrame() {
        test.mainClock.advanceTimeByFrame()
    }
}

/** Shows [connection] at a density of 1 with its own frame source, and waits until it is idle. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.showScene(connection: HostConnection): ShownScene {
    mainClock.autoAdvance = false
    val frames = FrameRequestSource()
    setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f), LocalFrameRequests provides frames) {
            ComposeRustContent(rememberComposeRustHost(connection))
        }
    }
    mainClock.advanceTimeByFrame()
    waitForIdle()
    return ShownScene(this, frames)
}
