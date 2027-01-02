package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection

/**
 * Checks on the device that the Host hears the app's lifecycle and Battery Saver, in order.
 *
 * The Host is a [ComposeRustHost] over a connection that records what reaches it. The
 * Activity reports its lifecycle the way the generated Activity does through
 * `ComposeRustRuntime` (`onStop` stops, `onStart` starts), and Battery Saver goes through the
 * renderer's own [AndroidPowerModeReporter], installed before the first frame as
 * `ComposeRustRuntime.attachActivity` installs it.
 *
 * run-probe.sh drives it from outside: it starts the Activity with Battery Saver off, sends
 * the app home and brings it back, turns Battery Saver on and off, then starts the Activity
 * again with the extra `step` set to `verdict`. Every event the Host receives is logged as
 * "lifecycle probe: event ..." under DxcLifecycleProbe, so the script can wait for each one;
 * the verdict compares the whole sequence and ends in "lifecycle probe: ok" or
 * "lifecycle probe: N failed".
 */
class LifecycleProbeActivity : Activity() {
    private val received = ArrayList<HostEvent>()
    private val failures = ArrayList<String>()

    /** Records what reaches the Host. Nothing here answers with a batch. */
    private val connection = object : HostConnection {
        override fun init(onMutation: (Mutation) -> Unit) = Unit

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
            received += event
            log("event ${describe(event)}")
            return 0
        }

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit

        override fun shutdown() = Unit
    }

    private val host = ComposeRustHost(connection)
    private var powerMode: AndroidPowerModeReporter? = null

    private fun log(line: String) = Log.i(TAG, "lifecycle probe: $line")

    private fun check(ok: Boolean, what: String) {
        if (ok) log("pass: $what") else {
            failures += what
            log("FAIL: $what")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        powerMode = AndroidPowerModeReporter(applicationContext, host).also { it.install() }
        log("started")
    }

    override fun onStart() {
        super.onStart()
        host.reportLifecycle(running = true)
    }

    override fun onStop() {
        host.reportLifecycle(running = false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("step") == "verdict") verdict()
    }

    private fun verdict() {
        val power = received.filterIsInstance<HostEvent.PowerModeChanged>().map { it.mode }
        val lifecycle = received.filter { it is HostEvent.LifecycleStart || it is HostEvent.LifecycleStop }.map(::describe)
        check(
            power == listOf(PowerMode.Normal, PowerMode.Low, PowerMode.Normal),
            "fr93_android_power_mode_is_reported_at_start_and_on_change: Normal at start, then Low and Normal once each (${power.joinToString()})",
        )
        check(
            received.firstOrNull() == HostEvent.PowerModeChanged(0, 0, PowerMode.Normal),
            "fr93_android_power_mode_is_reported_at_start_and_on_change: the power mode is the first thing the Host hears (${received.firstOrNull()?.let(::describe)})",
        )
        check(
            lifecycle == listOf("LifecycleStop", "LifecycleStart"),
            "fr93_android_app_goes_to_background_and_back: one LifecycleStop, then one LifecycleStart (${lifecycle.joinToString()})",
        )
        check(
            received.map(::describe) == listOf("PowerModeChanged(Normal)", "LifecycleStop", "LifecycleStart", "PowerModeChanged(Low)", "PowerModeChanged(Normal)"),
            "fr93_android_lifecycle_and_power_mode_arrive_in_order (${received.joinToString { describe(it) }})",
        )
        check(
            received.all { it.nodeId == 0 && it.handlerId == 0L },
            "fr93_android_lifecycle_and_power_mode_arrive_in_order: every report addresses the Host, node 0 and handler 0",
        )
        log(if (failures.isEmpty()) "ok" else "${failures.size} failed")
    }

    override fun onDestroy() {
        // Said because the next Activity starts with nothing recorded: the bits are
        // ActivityInfo.CONFIG_*, and 0 is an end that no configuration change asked for.
        log("ended, configuration changes 0x${changingConfigurations.toUInt().toString(16)}")
        powerMode?.dispose()
        powerMode = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "DxcLifecycleProbe"

        fun describe(event: HostEvent): String = when (event) {
            is HostEvent.PowerModeChanged -> "PowerModeChanged(${event.mode})"
            is HostEvent.LifecycleStart -> "LifecycleStart"
            is HostEvent.LifecycleStop -> "LifecycleStop"
            else -> event::class.simpleName ?: "event"
        }
    }
}
