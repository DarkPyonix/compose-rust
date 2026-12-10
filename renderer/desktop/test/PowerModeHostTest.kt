package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What every platform's power mode goes through on the Host's side: the report before the
 * first frame, a change another thread left being told on the next frame, and a repeat
 * never being told.
 */
class PowerModeHostTest {
    @Test
    fun fr93_power_mode_is_reported_at_start_and_once_per_change() {
        val connection = FakeHostConnection()
        val host = ComposeRustHost(connection)
        var waiting: PowerMode? = null
        host.reportPowerMode(PowerMode.Normal)
        host.powerModeChanges = { waiting.also { waiting = null } }
        val reported = { connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode } }
        assertEquals(listOf(PowerMode.Normal), reported())

        host.renderFrame(16_000_000)
        assertEquals(listOf(PowerMode.Normal), reported(), "a frame with nothing waiting reports nothing")
        waiting = PowerMode.Normal
        host.renderFrame(32_000_000)
        assertEquals(listOf(PowerMode.Normal), reported(), "a repeat is not reported")
        waiting = PowerMode.Low
        host.renderFrame(48_000_000)
        host.renderFrame(64_000_000)
        assertEquals(listOf(PowerMode.Normal, PowerMode.Low), reported())
        assertEquals(
            emptyList(),
            connection.events.filter { it is HostEvent.LifecycleStop || it is HostEvent.LifecycleStart },
            "a power mode is not a lifecycle change",
        )
    }
}
