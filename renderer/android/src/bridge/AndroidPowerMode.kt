package dev.darkpyonix.composerust.ui.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost

/** Battery Saver, as `PowerManager` reports it, or `Unknown` when there is no power service. */
internal fun androidPowerMode(context: Context): PowerMode {
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return PowerMode.Unknown
    return if (power.isPowerSaveMode) PowerMode.Low else PowerMode.Normal
}

/**
 * Listens for Battery Saver turning on and off. The broadcast is a protected system one, so
 * no other application can send it, and a receiver registered without a handler runs on the
 * main thread, which is the Host's. Returns what stops listening.
 */
internal fun listenForPowerSaveMode(context: Context, onChange: () -> Unit): () -> Unit {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onChange()
    }
    context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
    return { context.unregisterReceiver(receiver) }
}

/**
 * Tells the Host whether Battery Saver is on, before the first frame and again whenever it
 * changes. The renderer slows nothing down for it; what to defer is the application's choice.
 *
 * The lifecycle is not here: `onStop` and `onStart` already send it (`ComposeRustRuntime`).
 */
internal class AndroidPowerModeReporter(
    private val host: ComposeRustHost,
    private val read: () -> PowerMode,
    private val listen: (onChange: () -> Unit) -> (() -> Unit),
) {
    private var stop: (() -> Unit)? = null

    constructor(context: Context, host: ComposeRustHost) : this(
        host,
        read = { androidPowerMode(context) },
        listen = { onChange -> listenForPowerSaveMode(context, onChange) },
    )

    fun install() {
        if (stop != null) return
        host.reportPowerMode(read())
        stop = listen { host.reportPowerMode(read()) }
    }

    fun dispose() {
        stop?.invoke()
        stop = null
    }
}
