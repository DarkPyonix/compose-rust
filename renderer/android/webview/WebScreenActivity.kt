package dev.darkpyonix.composerust.ui.platform

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import java.io.ByteArrayInputStream

/**
 * The web screen: one page over the whole window, in the application's `:web` process.
 *
 * [WebScreens] starts it from the application's own process and is all it talks to. It says it
 * is up before it makes the page, so that the other side knows of it whatever the page does,
 * and it says why it ends. When the application's process goes away, so does it.
 */
class WebScreenActivity : ComponentActivity() {
    /** Where the application's own process listens. */
    private var opener: Messenger? = null
    private var page: WebView? = null

    /** Stands in for the last window the page asked for, until it says for which address. */
    private var asked: WebView? = null
    private lateinit var origins: WebScreenOrigins

    /** Whether the other side knows that, and why, this ends. */
    private var said = false

    private val inbox = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            if (message.what == WebScreenLink.CLOSE) {
                said = true
                finish()
            }
            true
        },
    )

    /**
     * Keeps the application's own process running for as long as this is up. This Activity covers
     * all of that process's, and Android freezes a process nobody sees after ten seconds: the
     * server this page comes from is in it. Nothing is said over this connection.
     */
    private val openerHeld = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

        // Let go at once. Still bound, Android would start the process again for the service.
        override fun onServiceDisconnected(name: ComponentName?) = letGoOfOpener()
    }
    private var holding = false

    private val openerDeath = IBinder.DeathRecipient { runOnUiThread { finish() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(WebScreenLink.EXTRA_TOKEN)
        val binder = intent.getBundleExtra(WebScreenLink.EXTRA_LINK)?.getBinder(WebScreenLink.BINDER)
        val url = intent.getStringExtra(WebScreenLink.EXTRA_URL)
        // Saved by another process means the one that held the page died and the system started
        // this one in its place. The application has been told the screen is gone.
        val revived = savedInstanceState != null && token != shownHere
        if (token == null || binder == null || url == null || revived || !join(binder)) {
            said = true
            finish()
            return
        }
        shownHere = token
        holdOpener()
        origins = WebScreenOrigins(
            intent.getStringArrayExtra(WebScreenLink.EXTRA_ORIGINS)?.toList().orEmpty(),
            intent.getBooleanExtra(WebScreenLink.EXTRA_LOOPBACK_ONLY, true),
            intent.getStringArrayExtra(WebScreenLink.EXTRA_FRAMES)?.toList().orEmpty(),
        )
        nameTask(intent.getStringExtra(WebScreenLink.EXTRA_TITLE).orEmpty())
        val root = FrameLayout(this)
        setContentView(root)
        dress(root)
        val made = try {
            makePage()
        } catch (missing: RuntimeException) {
            // No web view on this device, or one that is being updated right now.
            Log.e(TAG, "this device's web view cannot be used", missing)
            end(WebScreenLink.PAGE_GONE)
            return
        }
        page = made
        root.addView(
            made,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val shown = page
                    if (shown != null && shown.canGoBack()) shown.goBack() else end(WebScreenLink.BACK)
                }
            },
        )
        val restored = savedInstanceState?.let(made::restoreState)
        if (restored == null) made.loadUrl(url)
    }

    /** Tells the application's process this is up, and follows its life. False when it is gone. */
    private fun join(binder: IBinder): Boolean {
        val messenger = Messenger(binder)
        return try {
            binder.linkToDeath(openerDeath, 0)
            messenger.send(Message.obtain(null, WebScreenLink.READY).also { it.replyTo = inbox })
            opener = messenger
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private fun holdOpener() {
        holding = true
        val service = Intent().setClassName(this, WebScreenLink.OPENER_SERVICE)
        if (!bindService(service, openerHeld, Context.BIND_AUTO_CREATE)) {
            Log.w(TAG, "the application's process may stop while this screen is up")
        }
    }

    private fun letGoOfOpener() {
        if (!holding) return
        holding = false
        unbindService(openerHeld)
    }

    private fun say(what: Int) {
        if (said) return
        said = true
        try {
            opener?.send(Message.obtain(null, what))
        } catch (_: RemoteException) {
            // Nobody is left to hear it.
        }
    }

    private fun end(why: Int) {
        say(why)
        finish()
    }

    private fun nameTask(title: String) {
        if (title.isEmpty()) return
        this.title = title
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(ActivityManager.TaskDescription.Builder().setLabel(title).build())
        } else {
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(title))
        }
    }

    /**
     * Keeps the page clear of the system's bars and the keyboard, and gives what shows around
     * it, and before it draws, the system's light or dark.
     */
    private fun dress(root: FrameLayout) {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        root.setBackgroundColor(if (dark) Color.BLACK else Color.WHITE)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val covered = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(covered.left, covered.top, covered.right, covered.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    // The page is the application's own and is a web application, so it runs scripts.
    @SuppressLint("SetJavaScriptEnabled")
    private fun makePage(): WebView {
        if (!dataFolderNamed) {
            // Two processes of one application may not share a web view's data folder. Before
            // Android 9 they could, and there was no way to say otherwise.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) WebView.setDataDirectorySuffix("web")
            dataFolderNamed = true
        }
        val view = WebView(this)
        view.setBackgroundColor(Color.TRANSPARENT)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            allowFileAccess = false
            allowContentAccess = false
            // On, so that a page asking for a window is heard and refused. Off, the web view
            // would open what it asked for in this one.
            setSupportMultipleWindows(true)
        }
        // Throws where the web view is too old to take it, which ends the screen: without it the
        // page would not be held to its origins.
        WebViewCompat.addDocumentStartJavaScript(view, frameRule(), setOf("*"))
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                resultMsg ?: return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                dropAsked()
                // The web view says which address only to the window it is given. This one is
                // never shown and loads nothing.
                val window = WebView(this@WebScreenActivity)
                window.webViewClient = NewWindow(isUserGesture)
                asked = window
                transport.webView = window
                resultMsg.sendToTarget()
                return true
            }
        }
        return view
    }

    /**
     * A script for every document the page is made of, run before any of its own. It gives the
     * document a content security policy, which the engine also checks at each redirect.
     *
     * The policy stays when the element that brought it is gone. Policies add up, so the page's
     * own still holds as well. They have no way to name an IPv6 address: a page on `[::1]` may
     * have frames from there as its own origin, and another page may not.
     */
    private fun frameRule(): String {
        fun places(named: List<String>) = (listOf("'self'") + named.filterNot { '[' in it }).joinToString(" ")
        val policy = "frame-src ${places(origins.allFrames())} ${LOCAL_SCHEMES.joinToString(" ")}; " +
            "form-action ${places(origins.all())}"
        return """
            (() => {
              const html = 'http://www.w3.org/1999/xhtml'
              const head = document.createElementNS(html, 'head')
              const meta = document.createElementNS(html, 'meta')
              meta.httpEquiv = 'Content-Security-Policy'
              meta.content = "$policy"
              head.append(meta)
              document.documentElement?.prepend(head)
              head.remove()
            })()
        """.trimIndent()
    }

    private fun dropAsked() {
        asked?.destroy()
        asked = null
    }

    /** Tells the application's process what the page was kept from. */
    private fun tellBlocked(address: String, newWindow: Boolean, byUser: Boolean) {
        if (said || address.length > MOST_ADDRESS) return
        val message = Message.obtain(null, WebScreenLink.BLOCKED)
        message.data = Bundle().apply {
            putString(WebScreenLink.URL, address)
            putBoolean(WebScreenLink.NEW_WINDOW, newWindow)
            putBoolean(WebScreenLink.BY_USER, byUser)
        }
        try {
            opener?.send(message)
        } catch (_: RemoteException) {
            // Nobody is left to hear it, or it has more waiting than it can take.
        }
    }

    /** Hears which address a new window was asked for, and lets nothing load in it. */
    private inner class NewWindow(private val byUser: Boolean) : WebViewClient() {
        private var heard = false

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            if (request?.isForMainFrame == true) hear(view, request.url.toString())
            return true
        }

        // The first address of a window is not always asked about above. Not on the UI thread.
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse {
            if (request?.isForMainFrame == true) {
                val address = request.url.toString()
                runOnUiThread { hear(view, address) }
            }
            return noContent()
        }

        // One that ends takes this process with it unless it is handled. The page shares it, and
        // says so itself.
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean = true

        private fun hear(window: WebView?, address: String) {
            if (heard) return
            heard = true
            Log.w(TAG, "a web screen opens no new window, and the page asked for one at ${named(address)}")
            tellBlocked(address, newWindow = true, byUser = byUser)
            // Not from inside its own call.
            window?.post { if (asked === window) dropAsked() }
        }
    }

    private fun noContent() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        .apply { setStatusCodeAndReasonPhrase(204, "No Content") }

    /** The origin of an address alone, for the log. The rest of it may hold a secret. */
    private fun named(address: String): String = webOrigin(address) ?: address.substringBefore(':')

    /**
     * Holds the page to its origins.
     *
     * The web view asks [shouldOverrideUrlLoading] about links, scripts and redirects, but not
     * about a form that posts or a frame inside the page. Those it only asks for as a request, so
     * [shouldInterceptRequest] answers them with "no content", which leaves the page as it is.
     * A frame that is redirected it does not ask about at all; [frameRule] holds that.
     * Pictures, scripts and other parts of a page are not navigations and are not held.
     */
    private inner class Client : WebViewClient() {
        /**
         * Whether the page is on its way with a form it sends. The web view asks about a redirect
         * of one as about any other, and a form is stopped without being told: its address alone
         * does not send it again. Set off the UI thread.
         */
        @Volatile private var sendsForm = false

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val address = request?.url?.toString() ?: return true
            if (mayBe(request, address)) return false
            // What a frame is given in place of an address: nothing, or text the page made.
            if (!request.isForMainFrame && LOCAL_SCHEMES.any(address::startsWith)) return false
            refused(address)
            val ofForm = sendsForm && request.isRedirect
            if (request.isForMainFrame && !ofForm) tellBlocked(address, newWindow = false, byUser = request.hasGesture())
            return true
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            request ?: return null
            if (request.isForMainFrame) sendsForm = request.method == "POST"
            if (!request.isForMainFrame && !opensAFrame(request)) return null
            val address = request.url.toString()
            if (mayBe(request, address)) return null
            refused(address)
            return noContent()
        }

        /** Whether what [request] is for, the page or a frame in it, may be at [address]. */
        private fun mayBe(request: WebResourceRequest, address: String): Boolean =
            if (request.isForMainFrame) origins.allows(address) else origins.allowsFrame(address)

        /** Whether a request inside the page is for a document of a frame, by what it accepts. */
        private fun opensAFrame(request: WebResourceRequest): Boolean =
            request.requestHeaders.orEmpty().any { (name, value) ->
                name.equals("Accept", ignoreCase = true) && value.startsWith("text/html,application/xhtml+xml")
            }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.w(TAG, "the page's renderer ended (crashed: ${detail?.didCrash()})")
            end(WebScreenLink.PAGE_GONE)
            // Handled: this process goes on, to finish the Activity.
            return true
        }

        private fun refused(address: String) {
            Log.w(TAG, "the page may not go to ${named(address)}")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        page?.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        page?.onResume()
    }

    override fun onPause() {
        page?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) say(WebScreenLink.ENDED)
        // Null when it never joined, and false when the other process died first.
        opener?.let { runCatching { it.binder.unlinkToDeath(openerDeath, 0) } }
        opener = null
        letGoOfOpener()
        dropAsked()
        page?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        page = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "dxc-web-screen"

        /** The longest address told to the application. One message between processes has a limit. */
        const val MOST_ADDRESS = 65_536
        val LOCAL_SCHEMES = listOf("about:", "blob:", "data:")

        /** The screen this process has shown, which tells a rotation from a revival. */
        var shownHere: String? = null
        var dataFolderNamed = false
    }
}
