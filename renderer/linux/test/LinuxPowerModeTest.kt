package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlin.test.Test
import kotlin.test.assertEquals

class LinuxPowerModeTest {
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

    /** Linux has nothing to read, so the Host hears `Unknown` once and no lifecycle at all. */
    @Test
    fun fr93_linux_power_mode_is_unknown() {
        val connection = RecordingHost()
        val host = ComposeRustHost(connection)
        installLinuxPowerMode(host)
        installLinuxPowerMode(host)
        assertEquals(
            listOf<HostEvent>(HostEvent.PowerModeChanged(0, 0, PowerMode.Unknown)),
            connection.events,
        )
    }
}
