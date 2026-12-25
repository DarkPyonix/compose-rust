@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost

/**
 * Tells the Host when the page is hidden and shown again, and that the power mode is unknown.
 *
 * A hidden page is a stopped one: the browser stops `requestAnimationFrame` for it, so drawing
 * really stops, which is what `LifecycleStop` means on every platform. The Host suppresses its
 * timers and animations until the page is shown, and the application reads the same lifecycle
 * it reads on Android and iOS.
 *
 * A browser tells a page nothing about the device saving power, so the Host is told `Unknown`
 * once, before the first frame.
 */
internal class WebAppStateReporter(
    private val host: ComposeRustHost,
    private val isHidden: () -> Boolean = ::documentHidden,
    private val listen: (onChange: () -> Unit) -> (() -> Unit) = ::listenForVisibility,
) {
    private var stop: (() -> Unit)? = null

    fun install() {
        if (stop != null) return
        host.reportPowerMode(PowerMode.Unknown)
        // Opened in a background tab: the Host hears so before the first frame. A visible
        // page says nothing, because the Host starts out running.
        if (isHidden()) host.reportLifecycle(running = false)
        stop = listen { host.reportLifecycle(running = !isHidden()) }
    }

    fun dispose() {
        stop?.invoke()
        stop = null
    }
}

/** `document.hidden`, or false where there is no document. */
private fun documentHidden(): Boolean = js("typeof document !== 'undefined' && document.hidden === true")

private fun listenForVisibility(onChange: () -> Unit): () -> Unit {
    val listener = addVisibilityListener(onChange)
    return { removeVisibilityListener(listener) }
}

private fun addVisibilityListener(onChange: () -> Unit): JsAny =
    js("{ const listener = () => onChange(); if (typeof document !== 'undefined') document.addEventListener('visibilitychange', listener); return listener; }")

private fun removeVisibilityListener(listener: JsAny): Unit =
    js("{ if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', listener); }")
