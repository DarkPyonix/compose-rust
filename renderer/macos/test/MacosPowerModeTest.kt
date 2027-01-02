package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.ui.platform.ApplePowerModeReporter
import dev.darkpyonix.composerust.ui.platform.applePowerMode
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfoPowerStateDidChangeNotification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Low Power Mode on macOS: the same `NSProcessInfo` value and notification iOS has. */
class MacosPowerModeTest {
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

    @Test
    fun fr93_macos_power_mode_is_reported_at_start_and_on_change() {
        // The machine's own answer is one of the two a Mac from 12 on can give.
        assertTrue(applePowerMode() == PowerMode.Normal || applePowerMode() == PowerMode.Low)

        val connection = RecordingHost()
        var low = true
        val reporter = ApplePowerModeReporter(
            ComposeRustHost(connection),
            read = { if (low) PowerMode.Low else PowerMode.Normal },
        )
        val reported = { connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode } }
        val post = {
            NSNotificationCenter.defaultCenter.postNotificationName(
                NSProcessInfoPowerStateDidChangeNotification!!,
                `object` = null,
            )
        }
        try {
            reporter.install()
            assertEquals(listOf(PowerMode.Low), reported())
            post()
            assertEquals(listOf(PowerMode.Low), reported(), "a repeat is not reported")
            low = false
            post()
            assertEquals(listOf(PowerMode.Low, PowerMode.Normal), reported())
            assertEquals(
                emptyList(),
                connection.events.filter { it is HostEvent.LifecycleStop || it is HostEvent.LifecycleStart },
                "a desktop window has no lifecycle to report",
            )
        } finally {
            reporter.dispose()
        }
    }
}
