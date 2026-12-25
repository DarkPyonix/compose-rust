package dev.darkpyonix.composerust.test

import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Velocity
import dev.darkpyonix.composerust.foundation.clampNestedScrollAnswer
import dev.darkpyonix.composerust.foundation.nestedScrollAnswerX
import dev.darkpyonix.composerust.foundation.nestedScrollAnswerY
import dev.darkpyonix.composerust.foundation.nestedScrollPhaseBit
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.LocalZoom
import dev.darkpyonix.composerust.runtime.Zoom
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.receive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.win32SharedEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val OUTER = 1
private const val INNER = 2
private const val SCROLL = 3
private const val CONTENT = 4
private const val COVER = 5
private const val OUTER_HANDLER = 81L
private const val INNER_HANDLER = 82L
private const val SCROLL_HANDLER = 83L
private const val REPORT_HANDLER = 84L

/** Every scene is drawn at two pixels to the dp, so a length sent in dp would show. */
private const val SCALE = 2f

internal fun nestedKinds(vararg phases: NestedScrollPhase, flingScroll: Boolean = false): Long {
    var mask = phases.fold(0) { bits, phase -> bits or nestedScrollPhaseBit(phase) }
    if (flingScroll) mask = mask or (1 shl 5)
    return mask.toLong()
}

private val SCROLL_PHASES = nestedKinds(NestedScrollPhase.PreScroll, NestedScrollPhase.PostScroll)
private val EVERY_PHASE = nestedKinds(*NestedScrollPhase.entries.toTypedArray(), flingScroll = true)

/** The Host's answer that it took `x` and `y`: x in the low 32 bits, y in the high 32. */
internal fun took(x: Float, y: Float): Long =
    (y.toRawBits().toLong() shl 32) or (x.toRawBits().toLong() and 0xffff_ffffL)

private fun MutableList<Mutation>.node(
    id: Int,
    width: Float,
    height: Float,
    widget: WidgetKind = WidgetKind.Box,
    vararg more: ProtocolModifier,
) {
    add(Mutation.Create(id, widget))
    add(Mutation.SetModifier(id, 0, ProtocolModifier.RequiredSize(width, height)))
    more.forEachIndexed { index, modifier -> add(Mutation.SetModifier(id, index + 1, modifier)) }
}

internal fun MutableList<Mutation>.subscribeNested(id: Int, handler: Long, mask: Long) {
    add(Mutation.SetProp(id, PropertyKind.OnNestedScroll, PropertyValue.Integer(handler)))
    add(Mutation.SetProp(id, PropertyKind.NestedScrollKinds, PropertyValue.Integer(mask)))
}

/** A column of 100 by 100 dp that scrolls 400 dp of content, subscribed to `mask`. */
private fun scrollingColumn(mask: Long, widget: WidgetKind = WidgetKind.ScrollColumn) = buildList {
    node(SCROLL, 100f, 100f, widget)
    subscribeNested(SCROLL, SCROLL_HANDLER, mask)
    if (widget == WidgetKind.ScrollRow) node(CONTENT, 400f, 100f) else node(CONTENT, 100f, 400f)
    add(Mutation.Insert(SCROLL, CONTENT, 0))
}

/** A box of 100 by 100 dp subscribed to `mask`, around a column that scrolls 400 dp. */
private fun boxAroundColumn(mask: Long) = buildList {
    node(OUTER, 100f, 100f)
    subscribeNested(OUTER, OUTER_HANDLER, mask)
    node(SCROLL, 100f, 100f, WidgetKind.ScrollColumn)
    add(Mutation.SetProp(SCROLL, PropertyKind.OnScrollChanged, PropertyValue.Integer(REPORT_HANDLER)))
    node(CONTENT, 100f, 400f)
    add(Mutation.Insert(SCROLL, CONTENT, 0))
    add(Mutation.Insert(OUTER, SCROLL, 0))
}

private fun FakeHostConnection.nested(node: Int? = null): List<HostEvent.NestedScroll> =
    events.filterIsInstance<HostEvent.NestedScroll>().filter { node == null || it.nodeId == node }

private fun assertNear(expected: Float, actual: Float, what: String, within: Float = 1.5f) {
    assertTrue(abs(expected - actual) <= within, "$what: expected about $expected, got $actual")
}

/** An overscroll effect that keeps what reached it, which is what is left after the chain. */
private class RecordingOverscroll : OverscrollEffect {
    val reached = mutableListOf<Offset>()

    override fun applyToScroll(delta: Offset, source: ComposeSource, performScroll: (Offset) -> Offset): Offset {
        val consumed = performScroll(delta)
        val left = delta - consumed
        if (left != Offset.Zero) reached += left
        return consumed
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        performFling(velocity)
    }

    override val isInProgress: Boolean get() = false

    override val node: DelegatableNode = object : Modifier.Node() {}
}

private data class RecordingOverscrollFactory(val effect: RecordingOverscroll) : OverscrollFactory {
    override fun createOverscrollEffect(): OverscrollEffect = effect
}

/** Nested scroll, from Compose's scrolling to the records the Host is sent and its answers. */
@OptIn(ExperimentalTestApi::class)
class NestedScrollTest {
    /** The touch slop of the scene, in pixels, read from inside it. */
    private var slop = 0f

    private fun ComposeUiTest.show(
        connection: FakeHostConnection,
        overscroll: RecordingOverscroll? = null,
    ): ComposeRustHost {
        lateinit var shown: ComposeRustHost
        setContent {
            CompositionLocalProvider(
                LocalZoom provides remember { Zoom() },
                LocalDensity provides Density(SCALE),
            ) {
                slop = LocalViewConfiguration.current.touchSlop
                val host = rememberComposeRustHost(connection)
                shown = host
                if (overscroll != null) {
                    CompositionLocalProvider(LocalOverscrollFactory provides RecordingOverscrollFactory(overscroll)) {
                        ComposeRustContent(host)
                    }
                } else {
                    ComposeRustContent(host)
                }
            }
        }
        waitForIdle()
        // The Host's tree arrives once the Host starts, after the first composition, and is
        // composed on the next frame. Compose's test clock runs no frame while it is frozen,
        // so a test that froze it plays that one frame itself.
        if (!mainClock.autoAdvance) mainClock.advanceTimeByFrame()
        return shown
    }

    private fun ComposeUiTest.top(id: Int): Float = onNodeWithTag(nodeTestTag(id)).fetchSemanticsNode().positionInRoot.y

    /** A finger put down at the middle of `id` and moved `steps` times by `step` pixels. */
    private fun ComposeUiTest.drag(id: Int, step: Offset, steps: Int, lift: Boolean = true) {
        onNodeWithTag(nodeTestTag(id)).performTouchInput {
            down(center)
            repeat(steps) { moveBy(step) }
            if (lift) up()
        }
        waitForIdle()
    }

    /** A trackpad's two fingers over the middle of `id`: a pan start, `steps` moves, a pan end. */
    @OptIn(InternalComposeUiApi::class)
    private fun ComposeUiTest.pan(id: Int, step: Offset, steps: Int) {
        val at = onNodeWithTag(nodeTestTag(id)).fetchSemanticsNode().boundsInRoot.center
        runOnIdle {
            val scene = (this as SkikoComposeUiTest).scene
            scene.sendPointerEvent(PointerEventType.PanStart, at)
            repeat(steps) { scene.sendPointerEvent(PointerEventType.PanMove, at, panGestureOffset = step) }
            scene.sendPointerEvent(PointerEventType.PanEnd, at)
        }
        waitForIdle()
    }

    /**
     * The same two fingers as a window of our own hears them: the pointer moved over the middle
     * of `id`, then the window's PAN_START, `steps` PAN_MOVE records and PAN_END, handed to the
     * scene the way the macOS and Windows windows hand them. `win32` passes each record through
     * the fork's `win32SharedEvent` first, which is what the Windows window does before it hands
     * a record over, so the Windows path reaches the scene in the shared numbering.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun ComposeUiTest.windowPan(id: Int, step: Offset, steps: Int, win32: Boolean = false) {
        val at = onNodeWithTag(nodeTestTag(id)).fetchSemanticsNode().boundsInRoot.center
        fun record(kind: Int, x: Float, y: Float) = WindowEvent(kind, x, y, 0, 0, 0, 0, "")
            .let { if (win32) win32SharedEvent(it) else it }
        runOnIdle {
            val scene = (this as SkikoComposeUiTest).scene
            scene.receive(record(WindowEvent.POINTER_MOVE, at.x, at.y))
            scene.receive(record(WindowEvent.PAN_START, 0f, 0f))
            repeat(steps) { scene.receive(record(WindowEvent.PAN_MOVE, step.x, step.y)) }
            scene.receive(record(WindowEvent.PAN_END, 0f, 0f))
        }
        waitForIdle()
    }

    @Test
    fun fr80_post_scroll_reports_the_pull_past_the_start_edge() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(SCROLL_PHASES))
        show(connection)
        val before = top(CONTENT)
        // 120 pixels down, at the top: the column has nothing to scroll that way.
        drag(SCROLL, Offset(0f, 10f), 12)
        val posts = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PostScroll && it.source != NestedScrollSource.Fling }
        assertTrue(posts.isNotEmpty(), "the pull reaches PostScroll")
        assertTrue(posts.all { it.source == NestedScrollSource.Drag && it.pointerType == NestedScrollPointer.Touch }, "$posts")
        assertTrue(posts.all { it.availableY >= 0f }, "a pull down is positive: $posts")
        assertNear(120f - slop, posts.sumOf { it.availableY.toDouble() }.toFloat(), "the pull is the drag less the slop")
        assertEquals(before, top(CONTENT), "the content does not move")
    }

    @Test
    fun fr80_post_scroll_reports_the_push_past_the_end_edge() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(SCROLL_PHASES))
        show(connection)
        // 300 dp of travel is 600 pixels. 800 pixels up goes past the end.
        drag(SCROLL, Offset(0f, -20f), 40, lift = false)
        val posts = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PostScroll }
        val past = posts.filter { it.availableY < 0f }
        assertTrue(past.isNotEmpty(), "the push past the end reaches PostScroll: $posts")
        assertTrue(posts.none { it.availableY > 0f }, "nothing past the end is positive")
        assertNear(800f - slop - 600f, -past.sumOf { it.availableY.toDouble() }.toFloat(), "what is left past the end", within = 3f)
    }

    @Test
    fun fr80_post_scroll_reports_on_the_cross_axis_container() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(SCROLL_PHASES, WidgetKind.ScrollRow))
        show(connection)
        drag(SCROLL, Offset(-20f, 0f), 40, lift = false)
        val posts = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PostScroll }
        assertTrue(posts.any { it.availableX < 0f }, "a row reports the push past its end on x: $posts")
        assertTrue(posts.all { it.availableY == 0f }, "and nothing on y")
    }

    @Test
    fun fr80_pre_scroll_consumed_by_an_ancestor_does_not_scroll_the_child() = runComposeUiTest {
        val connection = FakeHostConnection(boxAroundColumn(nestedKinds(NestedScrollPhase.PreScroll)))
        connection.respondWith { event ->
            if (event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PreScroll) {
                HostResponse(result = took(event.availableX, event.availableY))
            } else {
                HostResponse()
            }
        }
        show(connection)
        val before = top(CONTENT)
        val reportsBefore = connection.events.count { it is HostEvent.ScrollChanged }
        // Held down: a fling's steps are not in the mask, and would move the column.
        drag(SCROLL, Offset(0f, -10f), 10, lift = false)
        assertTrue(connection.nested(OUTER).any { it.phase == NestedScrollPhase.PreScroll }, "the box was asked first")
        assertEquals(before, top(CONTENT), "everything was taken before the column")
        assertEquals(reportsBefore, connection.events.count { it is HostEvent.ScrollChanged }, "the column did not move, so it reports nothing")
    }

    @Test
    fun fr80_partial_consumption_passes_the_rest_on() = runComposeUiTest {
        val connection = FakeHostConnection(boxAroundColumn(nestedKinds(NestedScrollPhase.PreScroll)))
        connection.respondWith { event ->
            if (event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PreScroll) {
                HostResponse(result = took(0f, event.availableY / 2f))
            } else {
                HostResponse()
            }
        }
        show(connection)
        val before = top(CONTENT)
        drag(SCROLL, Offset(0f, -10f), 10, lift = false)
        assertNear(-(100f - slop) / 2f, top(CONTENT) - before, "the column moves by the half it was left", within = 2f)
    }

    @Test
    fun fr80_pre_goes_outermost_first_post_goes_innermost_first() = runComposeUiTest {
        val tree = buildList {
            node(OUTER, 100f, 100f)
            subscribeNested(OUTER, OUTER_HANDLER, SCROLL_PHASES)
            node(INNER, 100f, 100f)
            subscribeNested(INNER, INNER_HANDLER, SCROLL_PHASES)
            node(SCROLL, 100f, 100f, WidgetKind.ScrollColumn)
            node(CONTENT, 100f, 400f)
            add(Mutation.Insert(SCROLL, CONTENT, 0))
            add(Mutation.Insert(INNER, SCROLL, 0))
            add(Mutation.Insert(OUTER, INNER, 0))
        }
        val connection = FakeHostConnection(tree)
        connection.respondWith { event ->
            if (event !is HostEvent.NestedScroll || event.availableY == 0f) return@respondWith HostResponse()
            val sign = if (event.availableY > 0f) 1f else -1f
            when {
                event.nodeId == OUTER && event.phase == NestedScrollPhase.PreScroll -> HostResponse(result = took(0f, sign))
                event.nodeId == INNER && event.phase == NestedScrollPhase.PostScroll -> HostResponse(result = took(0f, 2f * sign))
                else -> HostResponse()
            }
        }
        show(connection)
        // Down at the top: the column scrolls none of it, so every step reaches both phases.
        drag(SCROLL, Offset(0f, 10f), 6, lift = false)
        val first = connection.nested().take(4)
        assertEquals(
            listOf(
                OUTER to NestedScrollPhase.PreScroll,
                INNER to NestedScrollPhase.PreScroll,
                INNER to NestedScrollPhase.PostScroll,
                OUTER to NestedScrollPhase.PostScroll,
            ),
            first.map { it.nodeId to it.phase },
        )
        // The values from the last step, a whole 10 pixels: the first is what is left of the
        // drag past the touch slop, which can be smaller than the 3 pixels the two nodes take.
        val (outerPre, innerPre, innerPost, outerPost) = connection.nested().takeLast(4)
        assertEquals(first.map { it.nodeId to it.phase }, listOf(outerPre, innerPre, innerPost, outerPost).map { it.nodeId to it.phase })
        assertNear(10f, outerPre.availableY, "the last step is a whole move", within = 0.01f)
        assertNear(outerPre.availableY - 1f, innerPre.availableY, "the inner node gets what the outer one left", within = 0.01f)
        assertNear(innerPost.availableY - 2f, outerPost.availableY, "the outer node gets what the inner one left", within = 0.01f)
        assertNear(innerPost.consumedY + 2f, outerPost.consumedY, "and what the inner one took counts as consumed", within = 0.01f)
    }

    @Test
    fun fr80_handler_on_the_container_hears_its_own_scroll() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(SCROLL_PHASES))
        show(connection)
        val before = top(CONTENT)
        drag(SCROLL, Offset(0f, -10f), 10, lift = false)
        assertTrue(top(CONTENT) < before, "the column scrolled")
        val own = connection.nested(SCROLL)
        assertTrue(own.any { it.phase == NestedScrollPhase.PreScroll && it.availableY < 0f }, "its own steps, before: $own")
        assertTrue(own.any { it.phase == NestedScrollPhase.PostScroll && it.consumedY < 0f }, "and after, with what it took: $own")
    }

    @Test
    fun fr80_code_editor_scroll_feeds_the_chain() = runComposeUiTest {
        val tree = buildList {
            node(OUTER, 320f, 200f)
            subscribeNested(OUTER, OUTER_HANDLER, nestedKinds(NestedScrollPhase.PostScroll))
            add(Mutation.Create(SCROLL, WidgetKind.CodeEditor))
            add(Mutation.SetModifier(SCROLL, 0, ProtocolModifier.Size(320f, 200f)))
            add(Mutation.SetProp(SCROLL, PropertyKind.Text, PropertyValue.Text((1..200).joinToString("\n") { "line $it" })))
            add(Mutation.SetProp(SCROLL, PropertyKind.FontSize, PropertyValue.Float(13f)))
            add(Mutation.SetProp(SCROLL, PropertyKind.LineHeight, PropertyValue.Float(20f)))
            add(Mutation.Insert(OUTER, SCROLL, 0))
        }
        val connection = FakeHostConnection(tree)
        show(connection)
        // Down at the top of the document: the editor has nothing to scroll that way.
        drag(SCROLL, Offset(0f, 10f), 10, lift = false)
        val posts = connection.nested(OUTER).filter { it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f }
        assertTrue(posts.isNotEmpty(), "the pull past the editor's top reaches the box around it")
    }

    @Test
    fun fr80_answer_is_clamped_to_what_was_available() = runComposeUiTest {
        assertEquals(0f, clampNestedScrollAnswer(Float.NaN, 10f))
        assertEquals(10f, clampNestedScrollAnswer(1000f, 10f))
        assertEquals(0f, clampNestedScrollAnswer(-4f, 10f))
        assertEquals(-10f, clampNestedScrollAnswer(-1000f, -10f))
        assertEquals(0f, clampNestedScrollAnswer(4f, -10f))
        assertEquals(0f, clampNestedScrollAnswer(4f, 0f))
        val bits = took(3.5f, -12f)
        assertEquals(3.5f, nestedScrollAnswerX(bits))
        assertEquals(-12f, nestedScrollAnswerY(bits))

        var answer: (HostEvent.NestedScroll) -> Long = { took(Float.NaN, it.availableY * 10f) }
        val connection = FakeHostConnection(boxAroundColumn(nestedKinds(NestedScrollPhase.PreScroll)))
        connection.respondWith { event ->
            if (event is HostEvent.NestedScroll) HostResponse(result = answer(event)) else HostResponse()
        }
        val host = show(connection)
        val before = top(CONTENT)
        // Ten times too much on y and NaN on x: all of y, none of x, and no error.
        drag(SCROLL, Offset(0f, -10f), 10, lift = false)
        assertEquals(before, top(CONTENT), "taking more than there was takes all of it")
        // The wrong way, on the same finger: none of it, so the column scrolls the rest.
        answer = { took(0f, -it.availableY) }
        onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput { repeat(10) { moveBy(Offset(0f, -10f)) } }
        waitForIdle()
        assertNear(-100f, top(CONTENT) - before, "taking the wrong way takes nothing", within = 2f)
        assertEquals(emptyList(), host.table.drainErrors(), "a cut answer is not an error")
        assertTrue(connection.events.none { it is HostEvent.ProtocolError })
    }

    @Test
    fun fr80_release_sends_pre_fling_post_fling_then_settled() {
        fun run(takeFling: Boolean): Pair<List<NestedScrollPhase>, Float> {
            var moved = 0f
            var phases = emptyList<NestedScrollPhase>()
            runComposeUiTest {
                val connection = FakeHostConnection(
                    scrollingColumn(
                        nestedKinds(NestedScrollPhase.PreFling, NestedScrollPhase.PostFling, NestedScrollPhase.Settled),
                    ),
                )
                connection.respondWith { event ->
                    if (takeFling && event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PreFling) {
                        HostResponse(result = took(event.availableX, event.availableY))
                    } else {
                        HostResponse()
                    }
                }
                show(connection)
                val before = top(CONTENT)
                // A quick flick up: a fling follows the release.
                drag(SCROLL, Offset(0f, -40f), 4)
                mainClock.advanceTimeBy(3_000)
                waitForIdle()
                moved = before - top(CONTENT)
                phases = connection.nested(SCROLL).map { it.phase }
                assertTrue(
                    connection.nested(SCROLL).all { it.pointerType == NestedScrollPointer.Touch },
                    "a fling and its Settled carry the input that started it",
                )
            }
            return phases to moved
        }
        val (phases, flung) = run(takeFling = false)
        assertEquals(listOf(NestedScrollPhase.PreFling, NestedScrollPhase.PostFling, NestedScrollPhase.Settled), phases)
        val (_, held) = run(takeFling = true)
        assertNear(160f - slop, held, "the drag moved the content and nothing flung it further", within = 3f)
        assertTrue(flung > held + 10f, "without the Host taking the velocity the column flings: $flung against $held")
    }

    @Test
    fun fr80_kinds_mask_limits_what_is_sent() {
        fun flingSteps(mask: Long): List<HostEvent.NestedScroll> {
            var seen = emptyList<HostEvent.NestedScroll>()
            runComposeUiTest {
                val connection = FakeHostConnection(scrollingColumn(mask))
                show(connection)
                drag(SCROLL, Offset(0f, -40f), 4)
                mainClock.advanceTimeBy(3_000)
                waitForIdle()
                seen = connection.nested(SCROLL)
            }
            return seen
        }
        val withoutFling = flingSteps(SCROLL_PHASES)
        assertTrue(withoutFling.isNotEmpty(), "the drag's own steps are sent")
        assertTrue(withoutFling.none { it.source == NestedScrollSource.Fling }, "a fling's steps are not, unless asked for")
        assertTrue(withoutFling.none { it.phase == NestedScrollPhase.PreFling || it.phase == NestedScrollPhase.Settled }, "nor phases not in the mask")
        val withFling = flingSteps(SCROLL_PHASES or nestedKinds(flingScroll = true))
        assertTrue(withFling.any { it.source == NestedScrollSource.Fling }, "with FLING_SCROLL a fling's steps are sent")
    }

    @Test
    fun fr80_consumed_post_scroll_leaves_nothing_for_the_overscroll_effect() {
        fun reached(take: Boolean): List<Offset> {
            val effect = RecordingOverscroll()
            runComposeUiTest {
                val connection = FakeHostConnection(scrollingColumn(nestedKinds(NestedScrollPhase.PostScroll)))
                connection.respondWith { event ->
                    if (take && event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll) {
                        HostResponse(result = took(event.availableX, event.availableY))
                    } else {
                        HostResponse()
                    }
                }
                show(connection, overscroll = effect)
                drag(SCROLL, Offset(0f, 10f), 12, lift = false)
            }
            return effect.reached
        }
        assertEquals(emptyList(), reached(take = true), "what the Host took never reaches the effect")
        assertTrue(reached(take = false).any { it.y > 0f }, "what it left does")
    }

    @Test
    fun fr80_wheel_past_the_edge_is_reported_as_post_scroll() = runComposeUiTest {
        // A column inside a taller page that scrolls too.
        val tree = buildList {
            node(OUTER, 100f, 100f, WidgetKind.ScrollColumn)
            node(INNER, 100f, 400f)
            add(Mutation.Insert(OUTER, INNER, 0))
            addAll(scrollingColumn(SCROLL_PHASES))
            add(Mutation.Insert(INNER, SCROLL, 0))
        }
        val connection = FakeHostConnection(tree)
        connection.respondWith { event ->
            if (event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll) {
                HostResponse(result = took(event.availableX, event.availableY))
            } else {
                HostResponse()
            }
        }
        show(connection)
        // Up at the top: the column cannot go that way, and the wheel is a pull.
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(-1f)
        }
        waitForIdle()
        val pulls = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f }
        assertTrue(pulls.isNotEmpty(), "a wheel up at the top is a pull past the edge")
        assertTrue(pulls.all { it.source == NestedScrollSource.Wheel && it.pointerType == NestedScrollPointer.Mouse }, "$pulls")
        // Down to the end of the column, and then further: the page around it could scroll
        // down, and does not, because the handler took the wheel.
        repeat(20) {
            onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput { scroll(5f) }
            waitForIdle()
        }
        val pageAt = top(INNER)
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput { scroll(1f) }
        waitForIdle()
        assertTrue(
            connection.nested(SCROLL).any { it.phase == NestedScrollPhase.PostScroll && it.availableY < 0f },
            "a wheel down at the end is a push past it",
        )
        assertEquals(pageAt, top(INNER), "a wheel the handler took moves no column further out")
    }

    @Test
    fun fr80_wheel_step_matches_the_containers_own_scroll() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(SCROLL_PHASES))
        show(connection)
        val before = top(CONTENT)
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        waitForIdle()
        val step = before - top(CONTENT)
        assertTrue(step > 0f, "one wheel step down scrolls the column")
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput { scroll(-1f) }
        waitForIdle()
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput { scroll(-1f) }
        waitForIdle()
        val pull = connection.nested(SCROLL)
            .filter { it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f }
            .sumOf { it.availableY.toDouble() }.toFloat()
        assertNear(step, pull, "the pull of one wheel step is the distance it scrolls inside the column")
    }

    @Test
    fun fr80_wheel_settles_when_compose_ends_the_wheel_scroll() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(nestedKinds(NestedScrollPhase.PostScroll, NestedScrollPhase.Settled)))
        show(connection)
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(-1f)
            scroll(-1f)
        }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        val settled = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.Settled }
        assertEquals(1, settled.size, "one Settled for the run")
        assertEquals(NestedScrollSource.Wheel, settled.single().source)
        assertEquals(NestedScrollPointer.Mouse, settled.single().pointerType)
    }

    @Test
    fun fr80_wheel_settles_only_after_compose_stops_the_run() = runComposeUiTest {
        mainClock.autoAdvance = false
        val connection = FakeHostConnection(scrollingColumn(nestedKinds(NestedScrollPhase.PreScroll, NestedScrollPhase.Settled)))
        show(connection)
        // Down, inside the column: the column scrolls, and Compose's run is still going one
        // frame later, so nothing may say it settled yet.
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        mainClock.advanceTimeByFrame()
        assertEquals(0, connection.nested(SCROLL).count { it.phase == NestedScrollPhase.Settled }, "not while the run goes on")
        // Another wheel in the run keeps it going: still one run, still one Settled at its end.
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput { scroll(1f) }
        mainClock.advanceTimeBy(2_000)
        assertEquals(1, connection.nested(SCROLL).count { it.phase == NestedScrollPhase.Settled }, "one Settled once the run stopped")
    }

    @Test
    fun fr80_trackpad_pull_past_the_edge_is_post_scroll() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(EVERY_PHASE))
        show(connection)
        val before = top(CONTENT)
        // Two fingers moving down: Compose scrolls by the opposite of the pan, which pulls
        // the content down past its top.
        pan(SCROLL, Offset(0f, -12f), 6)
        // The fling after the pan end pulls too, and is reported as a fling.
        val posts = connection.nested(SCROLL).filter {
            it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f && it.source != NestedScrollSource.Fling
        }
        assertTrue(posts.isNotEmpty(), "the trackpad's pull reaches PostScroll")
        assertTrue(posts.all { it.source == NestedScrollSource.Drag && it.pointerType == NestedScrollPointer.Trackpad }, "$posts")
        assertEquals(before, top(CONTENT))
    }

    @Test
    fun fr80_trackpad_release_flings_and_settles() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(EVERY_PHASE))
        show(connection)
        pan(SCROLL, Offset(0f, 15f), 6)
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        val events = connection.nested(SCROLL)
        val flingAt = events.indexOfFirst { it.phase == NestedScrollPhase.PreFling }
        assertTrue(flingAt >= 0, "the pan's end flings: ${events.map { it.phase }}")
        assertEquals(
            listOf(NestedScrollPhase.PreFling, NestedScrollPhase.PostFling, NestedScrollPhase.Settled),
            events.map { it.phase }.filter { it != NestedScrollPhase.PreScroll && it != NestedScrollPhase.PostScroll },
        )
        assertTrue(
            // The steps: the fling phases and Settled carry the source of the gesture that
            // flung, which is the pan's Drag.
            events.drop(flingAt)
                .filter { it.phase == NestedScrollPhase.PreScroll || it.phase == NestedScrollPhase.PostScroll }
                .none { it.source != NestedScrollSource.Fling },
            "after the fingers lift nothing but the fling moves the content",
        )
        assertTrue(events.all { it.pointerType == NestedScrollPointer.Trackpad })
    }

    @Test
    fun fr80_trackpad_window_pan_pull_past_the_edge_is_post_scroll() {
        for (win32 in listOf(false, true)) runComposeUiTest {
            val connection = FakeHostConnection(scrollingColumn(EVERY_PHASE))
            show(connection)
            val before = top(CONTENT)
            // The window's pan has the sign of a scroll: a negative y asks for what is above,
            // which at the top pulls the content down past its edge.
            windowPan(SCROLL, Offset(0f, -12f), 6, win32)
            val posts = connection.nested(SCROLL).filter {
                it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f && it.source != NestedScrollSource.Fling
            }
            assertTrue(posts.isNotEmpty(), "the window's pan reaches PostScroll (win32 $win32)")
            assertTrue(posts.all { it.source == NestedScrollSource.Drag && it.pointerType == NestedScrollPointer.Trackpad }, "$posts")
            assertEquals(before, top(CONTENT))
        }
    }

    @Test
    fun fr80_trackpad_window_pan_scrolls_the_way_a_scroll_does() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(EVERY_PHASE))
        show(connection)
        val before = top(CONTENT)
        // A positive y asks for what is below, as WindowEvent.SCROLL's does: the content moves up.
        windowPan(SCROLL, Offset(0f, 12f), 6)
        val steps = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PreScroll && it.source == NestedScrollSource.Drag }
        assertTrue(steps.any { it.availableY < 0f }, "the window's pan scrolls through the chain: $steps")
        // The pan's end comes through as a step of nothing, which Compose sends and the chain
        // passes on as it is. No step asks for what is above.
        assertTrue(steps.all { it.availableY <= 0f && it.pointerType == NestedScrollPointer.Trackpad }, "$steps")
        assertTrue(top(CONTENT) < before, "the content moved up")
    }

    @Test
    fun fr80_trackpad_window_pan_release_flings_and_settles() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(EVERY_PHASE))
        show(connection)
        windowPan(SCROLL, Offset(0f, 15f), 6)
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        val events = connection.nested(SCROLL)
        assertTrue(events.any { it.phase == NestedScrollPhase.PreFling }, "the window pan's end flings: ${events.map { it.phase }}")
        assertEquals(
            listOf(NestedScrollPhase.PreFling, NestedScrollPhase.PostFling, NestedScrollPhase.Settled),
            events.map { it.phase }.filter { it != NestedScrollPhase.PreScroll && it != NestedScrollPhase.PostScroll },
        )
        assertTrue(events.all { it.pointerType == NestedScrollPointer.Trackpad })
    }

    @Test
    fun fr80_linux_x11_trackpad_behaves_as_a_wheel() = runComposeUiTest {
        val connection = FakeHostConnection(scrollingColumn(nestedKinds(NestedScrollPhase.PreScroll, NestedScrollPhase.Settled)))
        show(connection)
        // An X11 window hands a trackpad over as wheel travel, with no pan start or end.
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(0.4f)
            scroll(0.4f)
            scroll(0.4f)
        }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        val steps = connection.nested(SCROLL).filter { it.phase == NestedScrollPhase.PreScroll }
        assertTrue(steps.isNotEmpty(), "the wheel travel scrolls the column through the chain")
        assertTrue(steps.all { it.source == NestedScrollSource.Wheel && it.pointerType == NestedScrollPointer.Mouse }, "$steps")
        assertEquals(1, connection.nested(SCROLL).count { it.phase == NestedScrollPhase.Settled }, "settled by the mouse wheel's rule")
    }

    /** The pull-to-reveal of the issue, as a fake Host that keeps the pull and moves a cover. */
    private class RevealHost {
        /** How far the cover is pulled open, in dp. */
        var pull = 0f

        fun tree() = buildList {
            add(Mutation.Create(OUTER, WidgetKind.Box))
            add(Mutation.SetModifier(OUTER, 0, ProtocolModifier.RequiredSize(100f, 200f)))
            node(SCROLL, 100f, 150f, WidgetKind.ScrollColumn)
            subscribeNested(SCROLL, SCROLL_HANDLER, nestedKinds(NestedScrollPhase.PreScroll, NestedScrollPhase.PostScroll, NestedScrollPhase.Settled))
            node(CONTENT, 100f, 600f)
            add(Mutation.Insert(SCROLL, CONTENT, 0))
            add(Mutation.Insert(OUTER, SCROLL, 0))
            node(COVER, 100f, 50f, WidgetKind.Box, ProtocolModifier.Offset(0f, 0f))
            add(Mutation.Insert(OUTER, COVER, 1))
        }

        private fun moved(taken: Float): HostResponse {
            pull += taken / SCALE
            return HostResponse(
                mutations = listOf(Mutation.SetModifier(COVER, 1, ProtocolModifier.Offset(0f, pull))),
                result = took(0f, taken),
            )
        }

        fun answer(event: HostEvent): HostResponse {
            if (event !is HostEvent.NestedScroll) return HostResponse()
            return when (event.phase) {
                NestedScrollPhase.PreScroll ->
                    if (pull > 0f && event.availableY < 0f) moved(maxOf(event.availableY, -pull * SCALE)) else HostResponse()
                NestedScrollPhase.PostScroll ->
                    if (event.availableY > 0f) moved(event.availableY) else HostResponse()
                else -> HostResponse()
            }
        }
    }

    @Test
    fun fr80_nested_pull_to_reveal_opens_on_a_pull_past_the_top() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        val contentAt = top(CONTENT)
        drag(SCROLL, Offset(0f, 10f), 10, lift = false)
        assertTrue(reveal.pull > 0f, "the pull opened the cover")
        assertNear(reveal.pull * SCALE, top(COVER) - coverAt, "the cover is where the pull put it, in the same frame")
        assertEquals(contentAt, top(CONTENT), "the column did not move")
        assertNear((100f - slop) / SCALE, reveal.pull, "the pull is the drag past the top")
    }

    @Test
    fun fr80_nested_pull_to_reveal_opens_on_a_trackpad_pull() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        val contentAt = top(CONTENT)
        pan(SCROLL, Offset(0f, -10f), 6)
        assertTrue(reveal.pull > 0f, "the trackpad's pull opened the cover")
        assertNear(reveal.pull * SCALE, top(COVER) - coverAt, "the cover follows the trackpad")
        assertEquals(contentAt, top(CONTENT))
    }

    @Test
    fun fr80_nested_pull_to_reveal_opens_on_a_window_trackpad_pan() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        val contentAt = top(CONTENT)
        windowPan(SCROLL, Offset(0f, -10f), 6)
        assertTrue(reveal.pull > 0f, "the window's trackpad pan opened the cover")
        assertNear(reveal.pull * SCALE, top(COVER) - coverAt, "the cover follows the trackpad")
        assertEquals(contentAt, top(CONTENT))
    }

    @Test
    fun fr80_nested_pull_to_reveal_opens_on_a_wheel_pull() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        onNodeWithTag(nodeTestTag(SCROLL)).performMouseInput {
            moveTo(center)
            scroll(-1f)
        }
        waitForIdle()
        assertTrue(reveal.pull > 0f, "a wheel up at the top opened the cover")
        assertNear(reveal.pull * SCALE, top(COVER) - coverAt, "the cover follows the wheel")
    }

    @Test
    fun fr80_nested_pull_to_reveal_closes_before_the_content_scrolls() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        val contentAt = top(CONTENT)
        onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset(0f, 10f)) }
        }
        waitForIdle()
        val opened = reveal.pull
        assertTrue(opened > 0f)
        // Back up by less than the pull: the cover closes by that much and the content stays.
        onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput { moveBy(Offset(0f, -10f)) }
        waitForIdle()
        assertNear(opened - 5f, reveal.pull, "ten pixels up closed five dp of cover")
        assertEquals(contentAt, top(CONTENT), "the content waits for the cover")
        // Further up than the cover is open: it closes, and only the rest scrolls the content.
        onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput {
            repeat(8) { moveBy(Offset(0f, -20f)) }
            up()
        }
        waitForIdle()
        assertEquals(0f, reveal.pull, "the cover is closed")
        assertNear(0f, top(COVER) - coverAt, "and back where it was")
        assertTrue(top(CONTENT) < contentAt, "the rest of the push scrolled the content")
    }

    @Test
    fun fr80_scrolling_down_never_reveals() = runComposeUiTest {
        val reveal = RevealHost()
        val connection = FakeHostConnection(reveal.tree())
        connection.respondWith(reveal::answer)
        show(connection)
        val coverAt = top(COVER)
        drag(SCROLL, Offset(0f, -20f), 30)
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        assertEquals(0f, reveal.pull, "scrolling down past the bottom is no pull")
        assertEquals(coverAt, top(COVER))
    }

    @Test
    fun fr80_only_subscribed_nodes_get_a_nested_scroll_modifier() {
        val plain = buildList {
            node(SCROLL, 100f, 100f, WidgetKind.ScrollColumn)
            node(CONTENT, 100f, 400f)
            add(Mutation.Insert(SCROLL, CONTENT, 0))
        }
        val handlerOnly = plain + Mutation.SetProp(SCROLL, PropertyKind.OnNestedScroll, PropertyValue.Integer(SCROLL_HANDLER))
        val emptyMask = scrollingColumn(0)
        listOf(plain, handlerOnly, emptyMask).forEachIndexed { index, tree ->
            runComposeUiTest {
                val connection = FakeHostConnection(tree)
                val host = show(connection)
                assertEquals(0, host.table.nestedScroll.connections, "tree $index")
                assertEquals(0, host.table.nestedScroll.edgeWheels, "tree $index")
                drag(SCROLL, Offset(0f, 10f), 8)
                assertEquals(emptyList(), connection.nested(), "tree $index")
            }
        }
        runComposeUiTest {
            val host = show(FakeHostConnection(scrollingColumn(SCROLL_PHASES)))
            assertEquals(1, host.table.nestedScroll.connections)
            assertEquals(1, host.table.nestedScroll.edgeWheels, "the column under a subscriber carries the edge wheel")
        }
        // A widget that cannot hold a scroll refuses both properties.
        val table = NodeTable()
        table.apply(Mutation.Create(OUTER, WidgetKind.Text))
        table.apply(Mutation.SetProp(OUTER, PropertyKind.OnNestedScroll, PropertyValue.Integer(OUTER_HANDLER)))
        table.apply(Mutation.SetProp(OUTER, PropertyKind.NestedScrollKinds, PropertyValue.Integer(1)))
        assertEquals(
            listOf(TableError.UNSUPPORTED_PROPERTY, TableError.UNSUPPORTED_PROPERTY),
            table.drainErrors().map { it.code },
        )
        for (widget in NodeTable.NESTED_SCROLL_LISTENERS) {
            assertTrue(NodeTable.supportsProperty(widget, PropertyKind.OnNestedScroll), "$widget")
            assertTrue(NodeTable.supportsProperty(widget, PropertyKind.NestedScrollKinds), "$widget")
        }
    }
}
