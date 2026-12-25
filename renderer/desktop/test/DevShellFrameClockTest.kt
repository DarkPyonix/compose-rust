package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The JVM development shell's frame clock against the Host's frames.
 *
 * The shell is not something anyone ships, so what is held here is only the rule itself, on
 * Compose's test clock: a Host that asks for the next frame from inside every frame (an
 * animation that never ends) is called once per Compose frame, never twice in one and never
 * in between. The clock moves only when the test moves it, so both sides are counted exactly.
 */
@OptIn(ExperimentalTestApi::class)
class DevShellFrameClockTest {
    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun restoreTags() = ShippedTags.restore()

    private val frames = FrameRequestSource()

    /** A Host whose every frame changes the label and asks for the next one. */
    private inner class AnimatingHost : HostConnection {
        var renderFrames = 0
            private set

        override fun init(onMutation: (Mutation) -> Unit) {
            onMutation(Mutation.Create(LABEL, WidgetKind.Text))
            onMutation(Mutation.SetProp(LABEL, PropertyKind.Text, PropertyValue.Text("frame 0")))
        }

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long = 0

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
            renderFrames++
            onMutation(Mutation.SetProp(LABEL, PropertyKind.Text, PropertyValue.Text("frame $renderFrames")))
            // Asked from inside the frame, and more than once, as a Host whose several
            // signals all changed in it would: they are still the one next frame.
            frames.request()
            frames.request()
        }

        override fun shutdown() {}
    }

    @Test
    fun nfr9_one_frame_clock_per_window_devshell_one_host_frame_per_compose_frame() = runComposeUiTest {
        val host = AnimatingHost()
        var composeFrames = 0
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalFrameRequests provides frames) {
                ComposeRustContent(rememberComposeRustHost(host))
            }
            // Counts the frames of the same clock, the way a platform's report counts its
            // display's ticks: one callback per frame, asked for again from inside each.
            LaunchedEffect(Unit) {
                while (true) withFrameNanos { composeFrames++ }
            }
        }
        // The first frames bring the tree up; what is measured starts after them. A request
        // made while the Host starts counts as already served (the first batch carries it), so
        // the animation is started here, as a worker would, and keeps itself going from then on.
        repeat(WARM_UP_FRAMES) { mainClock.advanceTimeByFrame() }
        frames.request()
        repeat(WARM_UP_FRAMES) { mainClock.advanceTimeByFrame() }
        check(host.renderFrames > 0) { "the Host was never called after a frame request" }
        val hostBefore = host.renderFrames
        val composeBefore = composeFrames
        repeat(MEASURED_FRAMES) { mainClock.advanceTimeByFrame() }
        val hostFrames = host.renderFrames - hostBefore
        val clockTicks = composeFrames - composeBefore
        assertEquals(MEASURED_FRAMES, clockTicks, "the test clock ticked a different number of times than it was moved")
        assertEquals(
            clockTicks,
            hostFrames,
            "the Host was called $hostFrames times in $clockTicks frames of an animation that asks for every frame",
        )
    }

    private companion object {
        const val LABEL = 1
        const val WARM_UP_FRAMES = 3
        const val MEASURED_FRAMES = 30
    }
}
