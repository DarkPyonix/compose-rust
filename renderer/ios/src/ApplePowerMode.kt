package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSProcessInfoPowerStateDidChangeNotification
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSThread
import platform.Foundation.lowPowerModeEnabled
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Low Power Mode, as iOS and macOS both keep it in `NSProcessInfo`.
 *
 * macOS has it from 12 on. On an older system the property is missing, and the answer is
 * `Unknown` rather than a guess.
 */
internal fun applePowerMode(): PowerMode {
    val info = NSProcessInfo.processInfo
    if (!info.respondsToSelector(NSSelectorFromString("isLowPowerModeEnabled"))) return PowerMode.Unknown
    return if (info.lowPowerModeEnabled) PowerMode.Low else PowerMode.Normal
}

/**
 * Tells the Host the power mode before the first frame and again whenever the system says
 * it changed. Shared by iOS and macOS, which post the same notification.
 *
 * The notification arrives on whichever thread changed the state, and a boundary call is
 * made only on the thread the Host runs on, which is the main thread. So the report is
 * moved there first when it is not already on it.
 */
internal class ApplePowerModeReporter(
    private val host: ComposeRustHost,
    private val read: () -> PowerMode = ::applePowerMode,
) {
    private var observer: Any? = null

    fun install() {
        host.reportPowerMode(read())
        observer = NSNotificationCenter.defaultCenter.addObserverForName(
            name = NSProcessInfoPowerStateDidChangeNotification,
            `object` = null,
            queue = null,
        ) { _ ->
            if (NSThread.isMainThread) {
                host.reportPowerMode(read())
            } else {
                dispatch_async(dispatch_get_main_queue()) { host.reportPowerMode(read()) }
            }
        }
    }

    fun dispose() {
        observer?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observer = null
    }
}
