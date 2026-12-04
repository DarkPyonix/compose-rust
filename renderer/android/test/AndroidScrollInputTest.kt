package dev.darkpyonix.composerust.android

import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource as ComposeSource
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Velocity
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PointerKind
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import org.junit.Rule
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val OUTER = 1
private const val SCROLL = 3
private const val CONTENT = 4
private const val OUTER_HANDLER = 81L
private const val SCROLL_HANDLER = 83L

/** The Host's answer that it took `x` and `y`: x in the low 32 bits, y in the high 32. */
private fun took(x: Float, y: Float): Long =
    (y.toRawBits().toLong() shl 32) or (x.toRawBits().toLong() and 0xffff_ffffL)

/**
 * A Host held in memory, as the desktop tests' fake is: the first batch on start, every event
 * recorded in order, and an answer scripted per event.
 */
internal class RecordingHost(private val initial: List<Mutation>) : HostConnection {
    val events = mutableListOf<HostEvent>()
    var answer: (HostEvent) -> Long = { 0L }

    override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        events += event
        return answer(event)
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

    override fun shutdown() = Unit
}

/** The platform's own overscroll effect, with a note of everything that reached it. */
private class WatchedOverscroll(private val platform: OverscrollEffect) : OverscrollEffect by platform {
    val reached = mutableListOf<Offset>()

    override fun applyToScroll(delta: Offset, source: ComposeSource, performScroll: (Offset) -> Offset): Offset =
        platform.applyToScroll(delta, source) { offered ->
            val consumed = performScroll(offered)
            val left = offered - consumed
            if (left != Offset.Zero) reached += left
            consumed
        }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) =
        platform.applyToFling(velocity, performFling)
}

private class WatchedFactory(private val platform: OverscrollFactory?) : OverscrollFactory {
    val effects = mutableListOf<WatchedOverscroll>()

    override fun createOverscrollEffect(): OverscrollEffect {
        val inner = platform?.createOverscrollEffect() ?: return NoOverscroll
        return WatchedOverscroll(inner).also { effects += it }
    }

    override fun hashCode(): Int = System.identityHashCode(this)

    override fun equals(other: Any?): Boolean = this === other
}

private object NoOverscroll : OverscrollEffect {
    override fun applyToScroll(delta: Offset, source: ComposeSource, performScroll: (Offset) -> Offset) = performScroll(delta)

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        performFling(velocity)
    }

    override val isInProgress: Boolean get() = false
}

private fun scrollingColumn(): List<Mutation> = listOf(
    Mutation.Create(SCROLL, WidgetKind.ScrollColumn),
    Mutation.SetModifier(SCROLL, 0, ProtocolModifier.RequiredSize(200f, 200f)),
    Mutation.SetProp(SCROLL, PropertyKind.OnNestedScroll, PropertyValue.Integer(SCROLL_HANDLER)),
    Mutation.SetProp(SCROLL, PropertyKind.NestedScrollKinds, PropertyValue.Integer(1L or 2L or 16L)),
    Mutation.Create(CONTENT, WidgetKind.Box),
    Mutation.SetModifier(CONTENT, 0, ProtocolModifier.RequiredSize(200f, 800f)),
    Mutation.Insert(SCROLL, CONTENT, 0),
)

/** Scrolling on Android's real touch path, run on the JVM under Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidScrollInputTest {
    val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ComposeActivityRegistered()).around(compose)

    @Test
    fun fr80_android_touch_pull_reaches_post_scroll() {
        val host = RecordingHost(scrollingColumn())
        host.answer = { event ->
            if (event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll) {
                took(event.availableX, event.availableY)
            } else {
                0L
            }
        }
        lateinit var factory: WatchedFactory
        compose.setContent {
            factory = WatchedFactory(LocalOverscrollFactory.current)
            CompositionLocalProvider(LocalOverscrollFactory provides factory) {
                ComposeRustContent(rememberComposeRustHost(host))
            }
        }
        compose.waitForIdle()
        val before = compose.onNodeWithTag(nodeTestTag(CONTENT)).fetchSemanticsNode().positionInRoot.y
        // A finger pulling down at the top of the column.
        compose.onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput {
            down(center)
            repeat(12) { moveBy(Offset(0f, 20f)) }
        }
        compose.waitForIdle()
        val pulls = host.events.filterIsInstance<HostEvent.NestedScroll>()
            .filter { it.phase == NestedScrollPhase.PostScroll && it.availableY > 0f }
        assertTrue(pulls.isNotEmpty(), "the pull reaches PostScroll on Android's touch path")
        assertTrue(pulls.all { it.source == NestedScrollSource.Drag && it.pointerType == NestedScrollPointer.Touch }, "$pulls")
        assertEquals(before, compose.onNodeWithTag(nodeTestTag(CONTENT)).fetchSemanticsNode().positionInRoot.y)
        // What the Host took never reached the stretch, so no stretch shows.
        assertTrue(factory.effects.isNotEmpty(), "the column uses the platform's overscroll effect")
        assertTrue(factory.effects.all { it.reached.isEmpty() && !it.isInProgress }, "the stretch got nothing")
        compose.onNodeWithTag(nodeTestTag(SCROLL)).performTouchInput { up() }
    }

    @Test
    fun fr46_android_ancestor_keeps_moves_while_a_child_scroll_drags() {
        // Down, Move, Up and Cancel: the wire tags less one, as shifts.
        val mask = (1L shl 3) or 1L or (1L shl 4) or (1L shl 5)
        val tree = listOf(
            Mutation.Create(OUTER, WidgetKind.Box),
            Mutation.SetModifier(OUTER, 0, ProtocolModifier.RequiredSize(200f, 200f)),
            Mutation.SetProp(OUTER, PropertyKind.OnPointer, PropertyValue.Integer(OUTER_HANDLER)),
            Mutation.SetProp(OUTER, PropertyKind.PointerKinds, PropertyValue.Integer(mask)),
            Mutation.Create(SCROLL, WidgetKind.ScrollColumn),
            Mutation.SetModifier(SCROLL, 0, ProtocolModifier.RequiredSize(200f, 200f)),
            Mutation.Create(CONTENT, WidgetKind.Box),
            Mutation.SetModifier(CONTENT, 0, ProtocolModifier.RequiredSize(200f, 800f)),
            Mutation.Insert(SCROLL, CONTENT, 0),
            Mutation.Insert(OUTER, SCROLL, 0),
        )
        val host = RecordingHost(tree)
        compose.setContent { ComposeRustContent(rememberComposeRustHost(host)) }
        compose.waitForIdle()
        val before = compose.onNodeWithTag(nodeTestTag(CONTENT)).fetchSemanticsNode().positionInRoot.y
        compose.onNodeWithTag(nodeTestTag(OUTER)).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(0f, -25f)) }
            up()
        }
        compose.waitForIdle()
        assertTrue(
            compose.onNodeWithTag(nodeTestTag(CONTENT)).fetchSemanticsNode().positionInRoot.y < before,
            "the column took the drag and scrolled",
        )
        val kinds = host.events.filterIsInstance<HostEvent.Pointer>().filter { it.nodeId == OUTER }.map { it.kind }
        assertEquals(PointerKind.Down, kinds.first())
        assertEquals(PointerKind.Up, kinds.last(), "the press ends with an Up")
        assertTrue(PointerKind.Cancel !in kinds, "a scroll taking the drag is no cancel: $kinds")
        assertTrue(kinds.count { it == PointerKind.Move } >= 5, "the moves keep coming while the column scrolls: $kinds")
    }
}
