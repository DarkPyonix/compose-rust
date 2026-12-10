package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.ComposeRustHost
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification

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
    private val afterLaunch: (() -> Unit) -> Unit = { block ->
        NSOperationQueue.mainQueue.addOperationWithBlock(block)
    },
) {
    private val observers = mutableListOf<Any>()

    fun install() {
        // Launched straight into the background (a background fetch, a location update):
        // the Host is told before the first frame. In the foreground it is told nothing,
        // because it starts out running.
        //
        // The state is read again once launching has finished, not while it is under way.
        // This runs inside didFinishLaunching, where recent iOS reports the background even
        // for an application the user just opened; only afterwards does it move to the
        // foreground and post the will-enter-foreground notification. Reading it then told
        // the Host the application stopped and started again before its first frame.
        if (startsInBackground()) {
            afterLaunch { if (startsInBackground()) host.reportLifecycle(running = false) }
        }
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

    fun dispose() {
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers.clear()
    }
}
