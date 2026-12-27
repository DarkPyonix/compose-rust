package dev.darkpyonix.composerust.ui.platform

import android.annotation.SuppressLint
import android.app.ActivityManager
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
        origins = WebScreenOrigins(
            intent.getStringArrayExtra(WebScreenLink.EXTRA_ORIGINS)?.toList().orEmpty(),
            intent.getBooleanExtra(WebScreenLink.EXTRA_LOOPBACK_ONLY, true),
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
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                Log.w(TAG, "the page asked for a new window, which a web screen does not open")
                return false
            }
        }
        return view
    }

    /**
     * Holds the page to its origins.
     *
     * The web view asks [shouldOverrideUrlLoading] about links, scripts and redirects, but not
     * about a form that posts or a frame inside the page. Those it only asks for as a request, so
     * [shouldInterceptRequest] answers them with "no content", which leaves the page as it is.
     * Pictures, scripts and other parts of a page are not navigations and are not held.
     */
    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val address = request?.url?.toString() ?: return true
            if (origins.allows(address)) return false
            // What a frame is given in place of an address: nothing, or text the page made.
            if (!request.isForMainFrame && LOCAL_SCHEMES.any(address::startsWith)) return false
            refused(address)
            return true
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            request ?: return null
            if (!request.isForMainFrame && !opensAFrame(request)) return null
            val address = request.url.toString()
            if (origins.allows(address)) return null
            refused(address)
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                .apply { setStatusCodeAndReasonPhrase(204, "No Content") }
        }

        /** Whether a request inside the page is for a document of a frame, by what it accepts. */
        private fun opensAFrame(request: WebResourceRequest): Boolean =
            request.requestHeaders.orEmpty().any { (name, value) ->
                name.equals("Accept", ignoreCase = true) && value.startsWith("text/html,application/xhtml+xml")
            }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.w(TAG, "the page's renderer ended")
            end(WebScreenLink.PAGE_GONE)
            // Handled: this process goes on, to finish the Activity.
            return true
        }

        private fun refused(address: String) {
            // The origin alone. The rest of an address may hold a secret.
            Log.w(TAG, "the page may not go to ${webOrigin(address) ?: address.substringBefore(':')}")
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
        page?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        page = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "dxc-web-screen"
        val LOCAL_SCHEMES = listOf("about:", "blob:", "data:")

        /** The screen this process has shown, which tells a rotation from a revival. */
        var shownHere: String? = null
        var dataFolderNamed = false
    }
}
