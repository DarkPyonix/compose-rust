package dev.darkpyonix.composerust.test

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Past the JVM's cache of small boxed integers, as a real tree's ids are, so a lookup that
// boxes one shows up as an allocation.
private const val NODE = 1001
private const val HANDLER = 9001L
private const val EDITOR = 1002

/**
 * A Host that answers every event with at most one prepared mutation and a fixed result, and
 * keeps nothing, so it adds no allocation of its own to what is measured around it.
 *
 * When [answers] holds two mutations it alternates between them, so every call really changes
 * the node: the same value twice would be a write that changes nothing.
 */
private class QuietHost(private val withEditor: Boolean = false) : HostConnection {
    var answers: Array<Mutation> = emptyArray()
    var result = 0L
    private var next = 0

    /** Run inside every dispatch, before the answer; null for a Host that does nothing there. */
    var during: (() -> Unit)? = null

    override fun init(onMutation: (Mutation) -> Unit) {
        onMutation(Mutation.Create(NODE, WidgetKind.Box))
        if (withEditor) onMutation(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        during?.invoke()
        if (answers.isNotEmpty()) {
            onMutation(answers[next])
            next = (next + 1) % answers.size
        }
        return result
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

    override fun shutdown() = Unit
}

/**
 * What the Renderer allocates to send one event to the Host and take its answer, and to run a
 * frame with nothing to do.
 *
 * Every event and every frame is a boundary call wrapped in a batch: a snapshot for its
 * mutations, a list of what went wrong in it, the editor events it left. Made afresh per call,
 * that is a handful of objects for every pointer move and every scroll step, whether or not the
 * Host changes anything, which is what steady state is not allowed to cost.
 *
 * Measured the way `BoundaryCostTest` measures, in bytes this thread allocates, averaged over
 * enough calls after a warm-up that the measurement's own cost and the interpreter's are gone.
 */
class DispatchCostTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private val event = HostEvent.ValueChanged(nodeId = NODE, handlerId = HANDLER, value = 0.5)

    private fun started(connection: HostConnection): ComposeRustHost {
        val host = ComposeRustHost(connection)
        host.start()
        return host
    }

    /** Bytes per call of [call], once it is warm. */
    private inline fun bytesPerCall(call: () -> Unit): Long {
        repeat(WARMUP) { call() }
        val before = threads.currentThreadAllocatedBytes
        repeat(MEASURED) { call() }
        return (threads.currentThreadAllocatedBytes - before) / MEASURED
    }

    @Test
    fun nfr9_a_dispatch_with_no_mutation_allocates_nothing() {
        val connection = QuietHost()
        val host = started(connection)
        var consumed = 0L
        val bytes = bytesPerCall { consumed += host.dispatchForResult(event) }
        println("nfr9 dispatch with no mutation: ${bytes}B per call")
        assertEquals(0L, consumed, "the Host answered every event with 0")
        assertEquals(
            0L,
            bytes,
            "an event the Host answers with no mutation cost $bytes bytes per call. Nothing in " +
                "it has to be built: no snapshot is needed when nothing is written, and the " +
                "lists a batch collects into are kept from one call to the next.",
        )
    }

    /**
     * A code editor is asked at the end of every batch what it has to report. One nobody is
     * typing in has nothing, and asking it must cost nothing, or every event in an
     * application with an editor on screen allocates.
     */
    @Test
    fun nfr9_a_dispatch_with_an_idle_code_editor_allocates_nothing() {
        val host = started(QuietHost(withEditor = true))
        assertTrue(host.table.node(EDITOR)?.code != null, "the scene holds a code editor")
        val bytes = bytesPerCall { host.dispatchForResult(event) }
        println("nfr9 dispatch with an idle code editor: ${bytes}B per call")
        assertEquals(
            0L,
            bytes,
            "an event cost $bytes bytes per call while a code editor nobody touched was on " +
                "screen. Asking an editor with nothing queued what it has to report builds nothing.",
        )
    }

    @Test
    fun nfr9_a_dispatch_with_one_set_prop_allocates_only_its_value() {
        val connection = QuietHost()
        val host = started(connection)
        val wheel = PropertyValue.Integer(1L shl 6)
        val press = PropertyValue.Integer(1L shl 3)
        val changes = arrayOf<Mutation>(
            Mutation.SetProp(NODE, PropertyKind.PointerKinds, wheel),
            Mutation.SetProp(NODE, PropertyKind.PointerKinds, press),
        )

        // The allowance: the same two changes applied to the same table straight, each in a
        // mutable snapshot of its own, with no boundary call around them. That is what writing
        // the value into Compose's state costs (the snapshot, the state record, the map entry)
        // and it is the least a change can cost. The value itself is built by the decoder
        // before the Renderer sees it, which `BoundaryCostTest` measures.
        var index = 0
        val direct = bytesPerCall {
            val change = changes[index]
            index = (index + 1) % changes.size
            Snapshot.withMutableSnapshot { host.table.apply(change) }
        }

        connection.answers = changes
        connection.result = 1L
        var consumed = 0L
        val dispatched = bytesPerCall { consumed += host.dispatchForResult(event) }
        println(
            "nfr9 dispatch with one SetProp: ${dispatched}B per call, the same change applied " +
                "straight ${direct}B",
        )
        assertEquals((WARMUP + MEASURED).toLong(), consumed, "every call came back consumed")
        assertTrue(
            host.table.node(NODE)!!.props[PropertyKind.PointerKinds] == wheel ||
                host.table.node(NODE)!!.props[PropertyKind.PointerKinds] == press,
            "the change reached the node",
        )
        assertTrue(
            dispatched <= direct + ROUNDING,
            "an event answered with one SetProp cost $dispatched bytes per call, and applying " +
                "the same change straight costs $direct. The difference is the boundary call " +
                "and its batch, which are meant to cost nothing.",
        )
    }

    @Test
    fun nfr9_an_idle_frame_allocates_nothing() {
        val host = started(QuietHost())
        var frame = 0L
        val bytes = bytesPerCall {
            frame += FRAME_NANOS
            host.renderFrame(frame)
        }
        println("nfr9 idle frame: ${bytes}B per frame")
        assertEquals(
            0L,
            bytes,
            "a frame with nothing to do cost $bytes bytes. Nothing is waiting in any queue " +
                "and the Host sends no mutation, so nothing in it has to be built.",
        )
    }

    /**
     * A batch's errors are handed to the Host after the batch, and the Host may answer one of
     * those reports by dispatching again. That second batch must not touch the first one's
     * errors, which are still being reported, nor its result.
     */
    @Test
    fun nfr9_a_nested_dispatch_keeps_the_outer_result_and_errors() {
        val outerEvent = HostEvent.ValueChanged(nodeId = NODE, handlerId = HANDLER, value = 1.0)
        val innerEvent = HostEvent.ValueChanged(nodeId = NODE, handlerId = HANDLER, value = 2.0)
        val reported = mutableListOf<String>()
        var innerResult = -1L
        lateinit var host: ComposeRustHost

        // Every SetProp below names a node that does not exist, so each one is an error
        // the batch reports once it is over, and the node id says which batch it came from.
        fun missing(id: Int) = Mutation.SetProp(id, PropertyKind.PointerKinds, PropertyValue.Integer(1))

        val connection = object : HostConnection {
            override fun init(onMutation: (Mutation) -> Unit) {
                onMutation(Mutation.Create(NODE, WidgetKind.Box))
            }

            override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = when {
                event === outerEvent -> {
                    onMutation(missing(2001))
                    onMutation(missing(2002))
                    42L
                }
                event === innerEvent -> {
                    onMutation(missing(3001))
                    onMutation(missing(3002))
                    7L
                }
                event is HostEvent.ProtocolError -> {
                    reported += event.message
                    // The first report of the outer batch is answered with a dispatch, while
                    // the outer batch still has its second error to report.
                    if (innerResult == -1L && "2001" in event.message) {
                        innerResult = host.dispatchForResult(innerEvent)
                    }
                    0L
                }
                else -> 0L
            }

            override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

            override fun shutdown() = Unit
        }
        host = started(connection)
        reported.clear()

        val outerResult = host.dispatchForResult(outerEvent)

        assertEquals(42L, outerResult, "the outer dispatch keeps its own result")
        assertEquals(7L, innerResult, "the nested dispatch has its own result")
        assertEquals(
            listOf(2001, 3001, 3002, 2002),
            reported.map { message -> listOf(2001, 2002, 3001, 3002).single { "$it" in message } },
            "each batch reports its own errors once: the nested one's while the outer one is " +
                "reporting, and the outer one's second after it",
        )

        // And the slots are left clean: the next batch reports nothing it did not cause.
        reported.clear()
        assertEquals(0L, host.dispatchForResult(event))
        assertEquals(emptyList(), reported, "a batch with no error reports none")
    }

    /**
     * A state the composition reads, written outside any snapshot and then followed by an
     * event the Host answers with no mutation, shows on screen by the next frame, whether it
     * was written before the call ([writeInside] false) or during it.
     *
     * Every batch used to apply a snapshot, and applying one also tells Compose about what
     * was written to the global state since. A batch with no mutation no longer opens one, so
     * this is what shows that nothing it used to deliver now waits.
     */
    @OptIn(ExperimentalTestApi::class)
    private fun globalWriteReachesTheNextFrame(writeInside: Boolean) = runComposeUiTest {
        mainClock.autoAdvance = false
        val label = mutableStateOf("before")
        val connection = QuietHost()
        var host: ComposeRustHost? = null
        setContent {
            val remembered = rememberComposeRustHost(connection)
            host = remembered
            ComposeRustContent(remembered)
            BasicText(label.value, Modifier.testTag(LABEL))
        }
        mainClock.advanceTimeByFrame()
        onNodeWithTag(LABEL).assertTextEquals("before")

        runOnUiThread {
            assertTrue(!Snapshot.isInSnapshot, "the write is outside any snapshot")
            if (writeInside) {
                connection.during = { label.value = "written" }
            } else {
                label.value = "written"
            }
            assertEquals(0L, host!!.dispatchForResult(event), "the Host answered with nothing")
            connection.during = null
        }
        mainClock.advanceTimeByFrame()
        onNodeWithTag(LABEL).assertTextEquals("written")
    }

    @Test
    fun nfr9_a_global_state_write_without_a_mutation_reaches_the_ui_by_the_next_frame() {
        globalWriteReachesTheNextFrame(writeInside = false)
    }

    @Test
    fun nfr9_a_global_state_write_inside_a_dispatch_without_a_mutation_reaches_the_ui_by_the_next_frame() {
        globalWriteReachesTheNextFrame(writeInside = true)
    }

    /**
     * A batch that opens no snapshot announces a global write made while it was open, and
     * costs nothing otherwise: not when nothing was written, and not when a write someone
     * else made is still pending, which is how a scroll container leaves its position
     * between the two phases of a nested scroll step.
     */
    @Test
    fun nfr9_a_dispatch_announces_a_global_write_made_inside_it_and_allocates_nothing_without_one() {
        val connection = QuietHost()
        val host = started(connection)
        val state = mutableStateOf(0)
        // Read inside the callback: the set Compose hands an observer is only valid there.
        var announced = false
        val handle = Snapshot.registerApplyObserver { changed, _ -> if (state in changed) announced = true }
        try {
            connection.during = { state.value = 1 }
            host.dispatchForResult(event)
            connection.during = null
            assertTrue(announced, "the write was announced by the time the dispatch returned")

            announced = false
            state.value = 2
            host.dispatchForResult(event)
            assertTrue(!announced, "a write pending before the dispatch is left to the frame")
        } finally {
            handle.dispose()
        }
        Snapshot.sendApplyNotifications()
        val bytes = bytesPerCall { host.dispatchForResult(event) }
        assertEquals(0L, bytes, "with no write of its own, a dispatch cost $bytes bytes per call")
    }

    private companion object {
        const val LABEL = "label"
        const val WARMUP = 20_000
        const val MEASURED = 20_000
        const val FRAME_NANOS = 16_666_667L

        /** One object's worth of slack, for the size the runtime rounds an object up to. */
        const val ROUNDING = 8
    }
}
