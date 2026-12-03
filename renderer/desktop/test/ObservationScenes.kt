package dev.darkpyonix.composerust.test

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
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
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.NodeTestTags
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import java.lang.management.ManagementFactory
import kotlin.test.assertTrue
import kotlin.test.fail

/*
 * What the observation, allocation and draw invalidation tests share: a Host that sends a
 * batch made in advance on every frame, counters per node that allocate nothing while they
 * count, and the UI thread's allocation counter.
 */

/** Frames thrown away before a measurement, so caches and first compositions are done. */
internal const val WARM_UP_FRAMES = 120

/** Frames one measurement spans. */
internal const val MEASURED_FRAMES = 600

/** Node ids the counters cover. Every scene here uses ids below it. */
internal const val MAX_NODE_ID = 8192

internal const val SCENE_WHITE = 0xFFFFFFFF.toInt()
internal const val SCENE_RED = 0xFFFF0000.toInt()
internal const val SCENE_BLUE = 0xFF0000FF.toInt()

/**
 * A Host whose every frame sends the next batch of [frames], each made before the test
 * starts. Made in advance because the decoder of a real Host makes the records, and the
 * renderer's allocation is what is measured: what the renderer does with a record, not the
 * record. A frame past the end sends nothing.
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

    fun total(): Int = counts.sum()

    fun clear() = counts.fill(0)

    /** The ids counted at least once, for a failure message. */
    fun nonZero(): List<Int> = counts.indices.filter { counts[it] != 0 }
}

/**
 * The observer's counters, installed for one test and taken away after it. Chains are
 * counted per node and the last chain built for each node is kept for a test to look into.
 */
internal class Observed {
    val compositions = NodeCounts()
    val chains = NodeCounts()
    val draws = NodeCounts()
    val cacheBuilds = NodeCounts()
    val measures = NodeCounts()
    val lastChain = arrayOfNulls<Modifier>(MAX_NODE_ID)

    /** Each node's coordinates, kept from when it was last placed. */
    val placed = arrayOfNulls<LayoutCoordinates>(MAX_NODE_ID)

    fun install() {
        RenderNodeObserver.onCompose = compositions::count
        RenderNodeObserver.onMeasure = measures::count
        RenderNodeObserver.onDraw = draws::count
        RenderNodeObserver.onBuildDrawCache = cacheBuilds::count
        RenderNodeObserver.onModifierChain = { id, chain ->
            chains.count(id)
            if (id in lastChain.indices) lastChain[id] = chain
        }
        RenderNodeObserver.onPlaced = { id, coordinates -> if (id in placed.indices) placed[id] = coordinates }
    }

    /**
     * Where node [id] is drawn now, in the root's pixels, unclipped: its place after every
     * offset and layer in its chain. Read through the coordinates the node was placed with,
     * so it needs no test tag.
     */
    fun boundsOf(id: Int): Rect {
        val coordinates = placed[id] ?: fail("node $id was never placed")
        val origin = coordinates.positionInRoot()
        return Rect(origin, Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
    }

    fun clear() {
        compositions.clear()
        chains.clear()
        draws.clear()
        cacheBuilds.clear()
        measures.clear()
    }

    companion object {
        fun uninstall() {
            RenderNodeObserver.onCompose = null
            RenderNodeObserver.onMeasure = null
            RenderNodeObserver.onDraw = null
            RenderNodeObserver.onBuildDrawCache = null
            RenderNodeObserver.onModifierChain = null
            RenderNodeObserver.onPlaced = null
        }
    }
}

/**
 * Runs a test class the way a shipped renderer runs: with no per-node test tags. The frame
 * cost, allocation and accessibility tests measure what ships, and a tag on every node is a semantics node
 * on every node. The desktop test run turns tags on for every other test; a class that
 * calls [off] before each test and [restore] after it is measured without them.
 */
internal object ShippedTags {
    private var before: Boolean? = null

    fun off() {
        if (before == null) before = NodeTestTags.enabled
        NodeTestTags.enabled = false
    }

    fun restore() {
        before?.let { NodeTestTags.enabled = it }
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

/** A literal colour as the Host sends it in an integer property. */
internal fun sceneColor(argb: Int) = PropertyValue.Integer((2L shl 32) or (argb.toLong() and 0xFFFFFFFFL))

/** A frame's batch for each of [count] frames, made by [frame] from the frame's number. */
internal fun scripted(count: Int, frame: (Int) -> List<Mutation>): Array<Array<Mutation>> =
    Array(count) { frame(it).toTypedArray() }

/**
 * A shown scene: the Host, the frame source its frames are asked for on, and the thread
 * its composition runs on, which is the thread whose allocation is measured.
 */
@OptIn(ExperimentalTestApi::class)
internal class ShownScene(val test: ComposeUiTest, val host: ComposeRustHost, val frames: FrameRequestSource) {
    lateinit var uiThread: Thread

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
    lateinit var host: ComposeRustHost
    var thread: Thread? = null
    setContent {
        SideEffect { thread = Thread.currentThread() }
        CompositionLocalProvider(LocalDensity provides Density(1f), LocalFrameRequests provides frames) {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
    }
    mainClock.advanceTimeByFrame()
    waitForIdle()
    return ShownScene(this, host, frames).also { it.uiThread = thread ?: Thread.currentThread() }
}

/**
 * Shows a pure Compose [content] the same way [showScene] shows a Host's, and gives the
 * thread its composition runs on.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.showTwin(content: @Composable () -> Unit): Thread {
    mainClock.autoAdvance = false
    var thread: Thread? = null
    setContent {
        SideEffect { thread = Thread.currentThread() }
        CompositionLocalProvider(LocalDensity provides Density(1f)) { content() }
    }
    mainClock.advanceTimeByFrame()
    waitForIdle()
    return thread ?: Thread.currentThread()
}

/**
 * The bytes [thread] has allocated so far, read from the JVM's per-thread counter. A JVM
 * that does not count is a failure, not a skip: a measurement that cannot be taken must not
 * read as one that passed.
 */
internal fun allocatedBytes(thread: Thread): Long {
    val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        ?: fail("this JVM has no com.sun.management.ThreadMXBean, so allocation cannot be counted")
    if (!bean.isThreadAllocatedMemorySupported) fail("this JVM cannot count the bytes a thread allocates")
    if (!bean.isThreadAllocatedMemoryEnabled) fail("counting the bytes a thread allocates is turned off in this JVM")
    return if (thread === Thread.currentThread()) bean.currentThreadAllocatedBytes else bean.getThreadAllocatedBytes(thread.id)
}

/** The bytes [thread] allocated per frame over [frames] runs of [frame], after [WARM_UP_FRAMES] unmeasured ones. */
internal fun bytesPerFrame(thread: Thread, frames: Int = MEASURED_FRAMES, warmUp: Int = WARM_UP_FRAMES, frame: () -> Unit): Long {
    repeat(warmUp) { frame() }
    val before = allocatedBytes(thread)
    repeat(frames) { frame() }
    return (allocatedBytes(thread) - before) / frames
}

/**
 * The allocation ceiling against a pure Compose twin: the twin's bytes per frame plus the
 * larger of a tenth of it and one kilobyte.
 */
internal fun allocationCeiling(baseline: Long): Long = maxOf(baseline + baseline / 10, baseline + 1024)

internal fun assertWithinTwin(scene: String, renderer: Long, baseline: Long) {
    val ceiling = allocationCeiling(baseline)
    assertTrue(
        renderer <= ceiling,
        "$scene: the renderer allocated $renderer bytes per frame on the UI thread, over the ceiling of " +
            "$ceiling against $baseline for the same screen written in Compose",
    )
}
