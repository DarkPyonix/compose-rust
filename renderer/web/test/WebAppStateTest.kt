package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class WebAppStateTest {
    private class RecordingHost : HostConnection {
        val events = mutableListOf<HostEvent>()
        override fun init(onMutation: (Mutation) -> Unit) {}
        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
            events += event
            return 0
        }
        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {}
        override fun shutdown() {}
    }

    private fun lifecycle(events: List<HostEvent>): List<String> = events.mapNotNull {
        when (it) {
            is HostEvent.LifecycleStop -> "stop"
            is HostEvent.LifecycleStart -> "start"
            else -> null
        }
    }

    /**
     * Hiding the page stops the Host and showing it starts it, once each, however many
     * `visibilitychange` events arrive. The power mode is `Unknown`, once.
     */
    @Test
    fun fr93_web_visibility_change_sends_lifecycle_once() {
        val connection = RecordingHost()
        var hidden = false
        var onChange: (() -> Unit)? = null
        var stopped = false
        val reporter = WebAppStateReporter(
            ComposeRustHost(connection),
            isHidden = { hidden },
            listen = { callback ->
                onChange = callback
                { stopped = true }
            },
        )
        reporter.install()
        assertEquals(
            listOf(PowerMode.Unknown),
            connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode },
        )
        assertEquals(emptyList(), lifecycle(connection.events), "a visible page says nothing at start")

        val change = assertNotNull(onChange)
        hidden = true
        change()
        change()
        hidden = false
        change()
        change()
        assertEquals(listOf("stop", "start"), lifecycle(connection.events))

        reporter.dispose()
        assertEquals(true, stopped, "dispose stops listening")

        // A page opened in a background tab is stopped before its first frame.
        val background = RecordingHost()
        WebAppStateReporter(ComposeRustHost(background), isHidden = { true }, listen = { { } }).install()
        assertEquals(listOf("stop"), lifecycle(background.events))
    }
}
