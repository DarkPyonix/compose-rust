package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.ComposeRustHost
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time

/** How many seconds in a row a launch has to read as the background before it is one. */
private const val BACKGROUND_LAUNCH_SECONDS = 5

/** Whether the application is running in the background right now. */
internal fun iosStartsInBackground(): Boolean =
    UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground

/**
 * Tells the Host when the application goes to the background and comes back.
 *
 * The background is where drawing really stops, which is what a stop means to the Host:
 * its timers and animations wait until the start. Being inactive is not that. Control
 * Centre pulled over the application, an incoming call or the app switcher leave it
 * visible and drawing, and the scene's focus already reports them, so the resign and
 * become active notifications are not listened to here.
 *
 * The notifications are the application's, not a scene's. With several scenes they arrive
 * once when the last scene leaves and once when the first comes back, which is the moment
 * the Host cares about. Both are posted on the main thread, which is the Host's.
 */
internal class IosLifecycleReporter(
    private val host: ComposeRustHost,
    private val startsInBackground: () -> Boolean = ::iosStartsInBackground,
    private val afterASecond: (() -> Unit) -> Unit = { block ->
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 1_000_000_000L), dispatch_get_main_queue(), block)
    },
) {
    private val observers = mutableListOf<Any>()

    fun install() {
        // Launched straight into the background (a background fetch, a location update):
        // the Host is told so, and there is no frame before that because nothing draws in the
        // background. In the foreground it is told nothing, because it starts out running.
        //
        // The state is not believed at once. This runs inside didFinishLaunching, where recent
        // iOS reports the background even for an application the user just opened, and goes on
        // doing so until the application's scene comes forward, which can be some turns of the
        // main queue later. Believing it told the Host that the application stopped and
        // started again before its first frame. Nothing says which launch it is, so only a
        // launch that stays in the background is one.
        believeBackgroundAfter(BACKGROUND_LAUNCH_SECONDS)
        val center = NSNotificationCenter.defaultCenter
        observers += center.addObserverForName(
            name = UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = null,
        ) { _ -> host.reportLifecycle(running = false) }
        observers += center.addObserverForName(
            name = UIApplicationWillEnterForegroundNotification,
            `object` = null,
            queue = null,
        ) { _ -> host.reportLifecycle(running = true) }
    }

    /**
     * Counted in single seconds rather than waited for at once: a main thread that was busy for
     * a long time, as in a slow launch, then uses up one of them and not the whole wait.
     */
    private fun believeBackgroundAfter(seconds: Int) {
        if (!startsInBackground()) return
        if (seconds == 0) return host.reportLifecycle(running = false)
        afterASecond { believeBackgroundAfter(seconds - 1) }
    }

    fun dispose() {
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers.clear()
    }
}
