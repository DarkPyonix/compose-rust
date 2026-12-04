package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WindowsPowerModeTest {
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

    /**
     * The value at start is reported before any frame. A change the system's callback leaves
     * is told on the next frame, on the Host's thread, and only when it differs.
     */
    @Test
    fun fr93_windows_power_mode_is_reported_at_start_and_on_change() {
        // This machine's own answer is one the wire can carry.
        assertTrue(win32PowerMode() in PowerMode.entries)

        val connection = RecordingHost()
        val host = ComposeRustHost(connection)
        installWindowsPowerMode(host, read = { PowerMode.Normal })
        val reported = { connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode } }
        assertEquals(listOf(PowerMode.Normal), reported())

        host.renderFrame(16_000_000)
        assertEquals(listOf(PowerMode.Normal), reported(), "a frame with nothing waiting reports nothing")
        leaveWindowsPowerModeForTest(PowerMode.Normal)
        host.renderFrame(32_000_000)
        assertEquals(listOf(PowerMode.Normal), reported(), "a repeat is not reported")
        leaveWindowsPowerModeForTest(PowerMode.Low)
        host.renderFrame(48_000_000)
        host.renderFrame(64_000_000)
        assertEquals(listOf(PowerMode.Normal, PowerMode.Low), reported())
        assertEquals(
            emptyList(),
            connection.events.filter { it is HostEvent.LifecycleStop || it is HostEvent.LifecycleStart },
            "a desktop window has no lifecycle to report",
        )
    }
}
