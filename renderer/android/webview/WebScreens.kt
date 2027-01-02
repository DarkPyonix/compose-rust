package dev.darkpyonix.composerust.ui.platform

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import java.util.UUID

/** What the two processes of a web screen say to each other. */
internal object WebScreenLink {
    /** From the screen, first of all: it is up, and `replyTo` is where it listens. */
    const val READY = 1

    /** From the screen: the user went back past the page's first entry. */
    const val BACK = 2

    /** From the screen: the page's renderer ended, or this device has no web view to draw it. */
    const val PAGE_GONE = 3

    /** From the screen: the Activity ended for another reason, such as the system ending it. */
    const val ENDED = 4

    /** To the screen: end. */
    const val CLOSE = 5

    /** From the screen: the page was kept from an address, which is in the message's data. */
    const val BLOCKED = 6

    const val URL = "url"
    const val NEW_WINDOW = "new-window"
    const val BY_USER = "by-user"

    const val EXTRA_LINK = "compose-rust.web-screen.link"
    const val EXTRA_TOKEN = "compose-rust.web-screen.token"
    const val EXTRA_URL = "compose-rust.web-screen.url"
    const val EXTRA_ORIGINS = "compose-rust.web-screen.origins"
    const val EXTRA_FRAMES = "compose-rust.web-screen.frames"
    const val EXTRA_LOOPBACK_ONLY = "compose-rust.web-screen.loopback-only"
    const val EXTRA_TITLE = "compose-rust.web-screen.title"
    const val BINDER = "binder"

    const val OPENER_SERVICE = "dev.darkpyonix.composerust.ui.platform.WebScreenOpenerService"
}

/**
 * Runs in the application's own process and does nothing. The web screen binds to it, which tells
 * Android that what the user sees needs this process.
 */
class WebScreenOpenerService : Service() {
    override fun onBind(intent: Intent?): IBinder = Binder()
}

/**
 * The web screen as the application's own process sees it: opened, brought forward, closed, and
 * reported to the Host once when it ends.
 *
 * The page is in [WebScreenActivity], which the manifest puts in the `:web` process. This
 * process never names Android's web view, not even that Activity's class, so the web view
 * library is never loaded here. The two are joined by one binder each way: the Activity gets
 * this side's with its intent and answers with its own, and either learns from the other's
 * death that the process behind it is gone.
 *
 * Everything runs on the UI thread.
 */
internal object WebScreens {
    private const val TAG = "dxc-web-screen"

    /** Names the screen to the Activity that started it. Its result says nothing. */
    private const val REQUEST = 0x5753
    private const val ACTIVITY = "dev.darkpyonix.composerust.ui.platform.WebScreenActivity"

    /** Tells the Host how the screen ended. The device test, which has no Host, puts its own here. */
    var report: (Int) -> Unit = ::nativeWebScreenClosed

    /** Tells the Host what the page was kept from: the address, whether in a new window, and whether the user asked. */
    var reportBlocked: (String, Boolean, Boolean) -> Unit = ::nativeWebScreenBlocked

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    /** The application's Activities, the one the user was in last at the end. */
    private val activities = ArrayList<Activity>()
    private var watched: Application? = null

    /** An Activity of the application is up. Called by the runtime for each one it is given. */
    fun attach(activity: Activity) {
        if (watched == null) {
            watched = activity.application.also { it.registerActivityLifecycleCallbacks(Watcher) }
        }
        activities.remove(activity)
        activities += activity
        session?.takeIf { it.opener == null }?.opener = activity
    }

    fun open(
        url: String,
        allowedOrigins: List<String>,
        frameOrigins: List<String>,
        loopbackOnly: Boolean,
        title: String,
    ): Int {
        if (Looper.myLooper() != Looper.getMainLooper()) return WEB_SCREEN_OFF_UI_THREAD
        val from = activities.lastOrNull() ?: return WEB_SCREEN_NO_ACTIVITY
        val current = session
        if (current != null) {
            return if (current.show(from)) WEB_SCREEN_OPENED else WEB_SCREEN_REFUSED
        }
        val created = Session(from, url, allowedOrigins, frameOrigins, loopbackOnly, title)
        if (!created.show(from)) return WEB_SCREEN_REFUSED
        session = created
        return WEB_SCREEN_OPENED
    }

    fun close() {
        session?.close()
    }

    private class Session(
        /** The Activity the screen was opened from; null while the system is making it again. */
        var opener: Activity?,
        private val url: String,
        private val allowedOrigins: List<String>,
        private val frameOrigins: List<String>,
        private val loopbackOnly: Boolean,
        private val title: String,
    ) {
        private val token = UUID.randomUUID().toString()
        private var started = false
        private var ended = false
        private var screen: Messenger? = null

        private val inbox = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                hear(message)
                true
            },
        )

        private val death = IBinder.DeathRecipient {
            // On a binder thread, and after anything the screen said before it died.
            main.post { end(WEB_SCREEN_CLOSED_PROCESS_GONE) }
        }

        /** Starts the screen, or brings it to the front when it is there already. */
        fun show(from: Activity): Boolean {
            val intent = Intent().setClassName(from as Context, ACTIVITY)
                .putExtra(WebScreenLink.EXTRA_LINK, Bundle().apply { putBinder(WebScreenLink.BINDER, inbox.binder) })
                .putExtra(WebScreenLink.EXTRA_TOKEN, token)
                .putExtra(WebScreenLink.EXTRA_URL, url)
                .putExtra(WebScreenLink.EXTRA_ORIGINS, allowedOrigins.toTypedArray())
                .putExtra(WebScreenLink.EXTRA_FRAMES, frameOrigins.toTypedArray())
                .putExtra(WebScreenLink.EXTRA_LOOPBACK_ONLY, loopbackOnly)
                .putExtra(WebScreenLink.EXTRA_TITLE, title)
            // A screen that is there comes forward as it is, with its page. One that never
            // arrived, because its process died before it could say so, is started again. Not the
            // first time: a screen closed a moment ago may not have ended yet, and it would come
            // forward in this one's place.
            if (started) intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            return try {
                // For a result only so that [close] can end it before it is up.
                if (started) from.startActivity(intent) else from.startActivityForResult(intent, REQUEST)
                started = true
                true
            } catch (refused: RuntimeException) {
                Log.w(TAG, "the web screen could not be started", refused)
                false
            }
        }

        fun close() {
            // One that is not up yet cannot be told. Android does not even start it while another
            // Activity covers it, so it would show itself once that one is gone.
            if (screen != null) sendClose() else opener?.finishActivity(REQUEST)
            end(WEB_SCREEN_CLOSED_BY_APPLICATION)
        }

        private fun sendClose() {
            try {
                screen?.send(Message.obtain(null, WebScreenLink.CLOSE))
            } catch (_: RemoteException) {
                // Its process is gone, and the screen with it.
            }
        }

        private fun hear(message: Message) {
            when (message.what) {
                WebScreenLink.READY -> ready(message.replyTo)
                WebScreenLink.BACK -> end(WEB_SCREEN_CLOSED_BACK)
                WebScreenLink.PAGE_GONE -> end(WEB_SCREEN_CLOSED_PROCESS_GONE)
                WebScreenLink.ENDED -> end(WEB_SCREEN_CLOSED_BY_APPLICATION)
                WebScreenLink.BLOCKED -> blocked(message.data)
            }
        }

        private fun blocked(what: Bundle) {
            if (ended) return
            val url = what.getString(WebScreenLink.URL) ?: return
            reportBlocked(url, what.getBoolean(WebScreenLink.NEW_WINDOW), what.getBoolean(WebScreenLink.BY_USER))
        }

        private fun ready(from: Messenger?) {
            from ?: return
            // A screen the system made again says so again, over a new binder.
            letGo()
            screen = from
            if (ended) {
                // Closed before it was up.
                sendClose()
                return
            }
            try {
                from.binder.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                end(WEB_SCREEN_CLOSED_PROCESS_GONE)
            }
        }

        private fun letGo() {
            val old = screen ?: return
            screen = null
            // False when the process died first, which is what this stops listening for.
            runCatching { old.binder.unlinkToDeath(death, 0) }
        }

        private fun end(reason: Int) {
            if (ended) return
            ended = true
            letGo()
            if (session === this) session = null
            report(reason)
        }
    }

    /** Follows the application's Activities, so the screen ends with the one it was opened from. */
    private object Watcher : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activities.remove(activity)) activities += activity
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (!activities.remove(activity)) return
            val open = session ?: return
            if (open.opener !== activity) return
            // Not finishing means the system is about to make it again, for a new configuration.
            if (activity.isFinishing) open.close() else open.opener = null
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
}
