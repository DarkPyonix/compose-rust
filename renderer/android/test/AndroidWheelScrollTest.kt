package dev.darkpyonix.composerust.android

import android.view.ViewConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val COLUMN = 3
private const val INSIDE = 4
private const val COLUMN_HANDLER = 83L

/** A column at offset 0 that hears its PostScroll and Settled, `inside` dp of content tall. */
private fun wheelColumn(inside: Float = 800f): List<Mutation> = listOf(
    Mutation.Create(COLUMN, WidgetKind.ScrollColumn),
    Mutation.SetModifier(COLUMN, 0, ProtocolModifier.RequiredSize(200f, 200f)),
    Mutation.SetProp(COLUMN, PropertyKind.OnNestedScroll, PropertyValue.Integer(COLUMN_HANDLER)),
    Mutation.SetProp(COLUMN, PropertyKind.NestedScrollKinds, PropertyValue.Integer(2L or 16L)),
    Mutation.Create(INSIDE, WidgetKind.Box),
    Mutation.SetModifier(INSIDE, 0, ProtocolModifier.RequiredSize(200f, inside)),
    Mutation.Insert(COLUMN, INSIDE, 0),
)

/** The mouse wheel on Android, by the same rules as the desktop, run on the JVM under Robolectric. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidWheelScrollTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(host: RecordingHost): ViewConfiguration {
        lateinit var configuration: ViewConfiguration
        compose.setContent {
            configuration = ViewConfiguration.get(LocalView.current.context)
            ComposeRustContent(rememberComposeRustHost(host))
        }
        compose.waitForIdle()
        return configuration
    }

    private fun RecordingHost.nested(phase: NestedScrollPhase) =
        events.filterIsInstance<HostEvent.NestedScroll>().filter { it.phase == phase }

    @Test
    fun fr80_android_wheel_step_is_the_platform_scroll_factor() {
        val host = RecordingHost(wheelColumn())
        val configuration = show(host)
        // Up at the top: the column cannot go that way, so the whole step is a pull past it.
        compose.onNodeWithTag(nodeTestTag(COLUMN)).performMouseInput {
            moveTo(center)
            scroll(-1f)
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val pulls = host.nested(NestedScrollPhase.PostScroll).filter { it.availableY > 0f }
        assertTrue(pulls.isNotEmpty(), "a wheel up at the top is a pull past the edge")
        assertTrue(pulls.all { it.source == NestedScrollSource.Wheel && it.pointerType == NestedScrollPointer.Mouse }, "$pulls")
        val pulled = pulls.sumOf { it.availableY.toDouble() }.toFloat()
        val factor = configuration.scaledVerticalScrollFactor
        assertTrue(abs(pulled - factor) < 0.5f, "one wheel step pulls $factor pixels, the platform's factor; it pulled $pulled")
    }

    @Test
    fun fr80_android_wheel_settles_after_the_stop_rule() {
        val host = RecordingHost(wheelColumn())
        show(host)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(nodeTestTag(COLUMN)).performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        // Inside the run: the step's animation and the 50 ms after it have not passed.
        compose.mainClock.advanceTimeBy(30)
        assertEquals(0, host.nested(NestedScrollPhase.Settled).size, "no Settled while the run goes on")
        // A second wheel within the run keeps it one run.
        compose.onNodeWithTag(nodeTestTag(COLUMN)).performMouseInput { scroll(1f) }
        compose.mainClock.advanceTimeBy(30)
        assertEquals(0, host.nested(NestedScrollPhase.Settled).size, "a wheel inside the run extends it")
        compose.mainClock.advanceTimeBy(1_000)
        val settled = host.nested(NestedScrollPhase.Settled)
        assertEquals(1, settled.size, "one Settled once no wheel came for the stop rule's time")
        assertEquals(NestedScrollSource.Wheel, settled.single().source)
        assertEquals(NestedScrollPointer.Mouse, settled.single().pointerType)
    }

    @Test
    fun fr80_android_wheel_reaching_the_edge_mid_animation_settles_by_the_stop_rule() {
        // Ten dp to scroll, and a wheel step much longer: the step's animation reaches the end
        // of the column part way, the frame there is not consumed in full, and the animation
        // ends. The rest is a push past the end, and the run stops by the wait after it.
        val host = RecordingHost(wheelColumn(inside = 210f))
        show(host)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(nodeTestTag(COLUMN)).performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        compose.mainClock.advanceTimeBy(16)
        assertEquals(0, host.nested(NestedScrollPhase.Settled).size, "no Settled at the first frame of the step")
        compose.mainClock.advanceTimeBy(1_000)
        val pushes = host.nested(NestedScrollPhase.PostScroll).filter { it.availableY < 0f }
        assertTrue(pushes.isNotEmpty(), "what the column could not take went on as PostScroll")
        assertTrue(pushes.all { it.source == NestedScrollSource.Wheel }, "$pushes")
        assertEquals(1, host.nested(NestedScrollPhase.Settled).size, "one Settled once the run stopped")
        val settledAt = host.events.indexOfFirst { it is HostEvent.NestedScroll && it.phase == NestedScrollPhase.Settled }
        val lastPush = host.events.indexOfLast { it is HostEvent.NestedScroll && it.phase == NestedScrollPhase.PostScroll }
        assertTrue(settledAt > lastPush, "Settled comes after the last push, not in the middle of the step")
    }
}
