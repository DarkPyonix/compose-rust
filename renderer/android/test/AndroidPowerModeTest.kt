package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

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

class AndroidPowerModeTest {
    /**
     * Battery Saver is told once at install and again only when the broadcast finds a
     * different value. The broadcast itself is the platform's; the emulator run that toggles
     * it with `adb shell settings put global low_power` drives the same callback.
     */
    @Test
    fun fr93_android_power_mode_is_reported_at_start_and_on_change() {
        val connection = RecordingHost()
        val host = ComposeRustHost(connection)
        var saving = false
        var onChange: (() -> Unit)? = null
        var stopped = false
        val reporter = AndroidPowerModeReporter(
            host,
            read = { if (saving) PowerMode.Low else PowerMode.Normal },
            listen = { callback ->
                onChange = callback
                { stopped = true }
            },
        )
        reporter.install()
        reporter.install()
        val powerEvents = { connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode } }
        assertEquals(listOf(PowerMode.Normal), powerEvents(), "one report at start, however often it is installed")

        val change = assertNotNull(onChange)
        change()
        assertEquals(listOf(PowerMode.Normal), powerEvents(), "a broadcast that changed nothing is not reported")
        saving = true
        change()
        change()
        assertEquals(listOf(PowerMode.Normal, PowerMode.Low), powerEvents())
        saving = false
        change()
        assertEquals(listOf(PowerMode.Normal, PowerMode.Low, PowerMode.Normal), powerEvents())
        connection.events.forEach { event ->
            assertEquals(0, event.nodeId)
            assertEquals(0L, event.handlerId)
        }

        reporter.dispose()
        assertEquals(true, stopped, "dispose stops listening")
    }
}
