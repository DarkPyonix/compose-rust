package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfoPowerStateDidChangeNotification
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The application's lifecycle and Low Power Mode as the iOS renderer tells the Host, driven
 * by posting the system's notifications to the default centre directly.
 */
class IosAppStateTest {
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

    private fun post(name: String?) {
        NSNotificationCenter.defaultCenter.postNotificationName(name!!, `object` = null)
    }

    private fun lifecycle(events: List<HostEvent>): List<String> = events.mapNotNull {
        when (it) {
            is HostEvent.LifecycleStop -> "stop"
            is HostEvent.LifecycleStart -> "start"
            else -> null
        }
    }

    @Test
    fun fr93_ios_background_and_foreground_send_lifecycle_once() {
        val connection = RecordingHost()
        val host = ComposeRustHost(connection)
        val reporter = IosLifecycleReporter(host, startsInBackground = { false })
        try {
            reporter.install()
            assertEquals(emptyList(), lifecycle(connection.events), "a foreground start says nothing")
            post(UIApplicationDidEnterBackgroundNotification)
            post(UIApplicationDidEnterBackgroundNotification)
            post(UIApplicationWillEnterForegroundNotification)
            post(UIApplicationWillEnterForegroundNotification)
            assertEquals(listOf("stop", "start"), lifecycle(connection.events))
        } finally {
            reporter.dispose()
        }

        // Launched into the background, the Host hears so before anything else.
        val background = RecordingHost()
        val backgroundReporter = IosLifecycleReporter(
            ComposeRustHost(background),
            startsInBackground = { true },
            afterASecond = { it() },
        )
        try {
            backgroundReporter.install()
            assertEquals(listOf("stop"), lifecycle(background.events))
        } finally {
            backgroundReporter.dispose()
        }
    }

    @Test
    fun fr93_ios_foreground_launch_that_reads_background_while_launching_says_nothing() {
        // While didFinishLaunching runs, the application can still read as backgrounded
        // even though the user opened it. It goes on doing so until its scene comes forward,
        // which on a slow machine is not yet the case on the next turn of the main queue.
        val connection = RecordingHost()
        var launching = true
        var deferred: (() -> Unit)? = null
        val reporter = IosLifecycleReporter(
            ComposeRustHost(connection),
            startsInBackground = { launching },
            afterASecond = { deferred = it },
        )
        try {
            reporter.install()
            repeat(2) { deferred?.invoke() }
            assertEquals(emptyList(), lifecycle(connection.events), "the scene may still come forward")
            launching = false
            post(UIApplicationWillEnterForegroundNotification)
            deferred?.invoke()
            assertEquals(emptyList(), lifecycle(connection.events), "a foreground launch says nothing")
        } finally {
            reporter.dispose()
        }
    }

    @Test
    fun fr93_ios_resign_active_is_not_a_lifecycle_stop() {
        val connection = RecordingHost()
        val reporter = IosLifecycleReporter(ComposeRustHost(connection), startsInBackground = { false })
        try {
            reporter.install()
            post(UIApplicationWillResignActiveNotification)
            post(UIApplicationDidBecomeActiveNotification)
            assertEquals(emptyList(), lifecycle(connection.events), "inactive but visible is not the background")
        } finally {
            reporter.dispose()
        }
    }

    @Test
    fun fr93_ios_power_mode_is_reported_at_start_and_on_change() {
        val connection = RecordingHost()
        var low = false
        val reporter = ApplePowerModeReporter(
            ComposeRustHost(connection),
            read = { if (low) PowerMode.Low else PowerMode.Normal },
        )
        val reported = { connection.events.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode } }
        try {
            reporter.install()
            assertEquals(listOf(PowerMode.Normal), reported(), "one report at start, before any frame")
            post(NSProcessInfoPowerStateDidChangeNotification)
            assertEquals(listOf(PowerMode.Normal), reported(), "a notification that changed nothing is not reported")
            low = true
            post(NSProcessInfoPowerStateDidChangeNotification)
            post(NSProcessInfoPowerStateDidChangeNotification)
            assertEquals(listOf(PowerMode.Normal, PowerMode.Low), reported())
            low = false
            post(NSProcessInfoPowerStateDidChangeNotification)
            assertEquals(listOf(PowerMode.Normal, PowerMode.Low, PowerMode.Normal), reported())
            connection.events.forEach { assertEquals(0, it.nodeId) }
        } finally {
            reporter.dispose()
        }
    }
}
