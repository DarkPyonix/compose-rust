package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.AndroidFramePhases
import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import android.app.Activity
import android.os.Build
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * The process-wide Host.
 *
 * Android recreates an Activity for a configuration change but not the process, and the
 * VirtualDom is kept for the life of the process. Holding the interpreted tree here, and
 * not in the composition, is what makes a rotation cost nothing: the new Activity composes
 * the same node table again, with no boundary call and no state lost.
 *
 * Everything here runs on the UI thread, which is where the VirtualDom lives.
 */
object ComposeRustRuntime {
    /**
     * The application's cdylib, once it has been named.
     *
     * It is the Rust side of the app: it links this crate, declares its root component
     * through `compose_rust::android_main!`, and carries the generated JNI shims and
     * `JNI_OnLoad` with it. Its file name is the application's to choose, which is why it
     * is not a constant here: an application built by the Dioxus CLI gets one name, a
     * Gradle project put together by hand another.
     */
    private var library: String? = null

    private val connection = AndroidHostConnection()
    private var host: ComposeRustHost? = null
    private var windowBackend: AndroidWindowBackend? = null
    private var windowManager: WindowManager? = null
    private var attachedActivities = 0
    private var powerMode: AndroidPowerModeReporter? = null

    /**
     * This process' token. A window Activity carries it with its node id, in its intent and in
     * its saved state, and a node id carried with another process' token is not trusted: that
     * process' ids name other nodes here, or none.
     */
    val processToken: Long = Random.nextLong().let { if (it == 0L) 1L else it }

    /**
     * The application's files directory, set by [installStorageLocation] before the Host is
     * started, and handed to the Host once when it is.
     */
    internal var storageLocation: String? = null

    /**
     * Loads the application's cdylib. The generated Activity calls this before anything
     * else, with the name the build gave it.
     *
     * Loading more than once is the ordinary case rather than a mistake: an Activity is
     * recreated for a configuration change and the process is not. The second call is the
     * runtime's own no-op.
     */
    fun load(name: String) {
        try {
            System.loadLibrary(name)
        } catch (missing: UnsatisfiedLinkError) {
            // The default message names the library and the directories it looked in,
            // which leaves the reader with a file name and no way to get the file. So the
            // message says what produces it.
            throw UnsatisfiedLinkError(
                "lib$name.so is not in this APK, so there is no Host to draw with. It is " +
                    "the Rust side of this application, built for an Android target and " +
                    "packaged under lib/<abi>/ in the APK. " +
                    "(${missing.message})",
            )
        }
        library = name
    }

    /**
     * An Activity of the application was created. The generated Activity calls this before it
     * asks for the Host, whose first tree may already want something of an Activity, such as a
     * web screen opened from it.
     */
    fun created(activity: Activity) {
        attachWebScreens(activity)
    }

    /** The Host, started on first use and kept until the process ends. */
    fun host(): ComposeRustHost {
        host?.let { return it }
        checkNotNull(library) {
            "no cdylib has been loaded, so the boundary functions this is about to call " +
                "are not in the process yet. An Activity calls ComposeRustRuntime.load() with " +
                "the name of the application's own library before asking for the Host."
        }
        installAndroidBack()
        installAndroidOverlayWindow()
        dev.darkpyonix.composerust.ui.node.installAndroidAvif()
        installAndroidBoxTextInput()
        NativeViewPlatform.available = true
        // Web content goes in the same slot, in a renderer built with it.
        installWebViews()
        val created = ComposeRustHost(connection)
        created.start()
        // Before the first frame, so an application's first read finds where its values are.
        storageLocation?.let { location ->
            created.dispatch(HostEvent.StorageLocation(NO_NODE, NO_HANDLER, location))
        }
        host = created
        return created
    }

    /**
     * Which of the process' Activities are on screen. The Host has one lifecycle for all of
     * them, so it hears a stop when the last one leaves the screen, not when any one does.
     */
    private val onScreen = WindowsOnScreen { running ->
        // Players that did not ask to play in the background pause with the UI.
        if (running) MediaPlatform.enteredForeground() else MediaPlatform.enteredBackground()
        host?.reportLifecycle(running)
    }

    /** An Activity came on screen. Timers and animations resume if it is the first. */
    fun start() {
        onScreen.started()
    }

    /**
     * An Activity left the screen. The Host suppresses timers and animations once none is
     * left: another Activity of the process may still be on screen, in a split or in front.
     */
    fun stop() {
        onScreen.stopped()
    }

    /**
     * Asks for the whole tree again, for a Renderer that lost its node table.
     *
     * Nothing calls it on the ordinary path, and that is the point: the two sides share a
     * process, so the table can only be lost if the Renderer throws it away, and this
     * object does not. It is here for a Renderer that chooses to, and it costs component
     * state, because the Host keeps no shadow of the tree it already sent.
     */
    fun resync() {
        host?.resync()
    }

    private val scope = MainScope()
    private var unattended: Job? = null

    /**
     * Binds an Activity to the process-wide [WindowManager] and [AndroidWindowBackend].
     *
     * For single-window applications this returns null and the Activity renders the implicit
     * root (`windowNodeId = 0`). For multi-window applications (`WindowMode.Windows`), the
     * Activity the launcher started claims the first `Window` node, recreated Activities rebind
     * by [nodeId], and system-revived tasks notify the Host with `WindowRequested(restoreKey)`
     * and draw only the node it answers with. When such a task started the process, the first
     * node is drawn by nobody until the launcher starts the application. An Activity started
     * from the launcher with no window it may draw (every window closed, or the first one
     * closed while another is shown by its own Activity) asks the same way, with an empty key,
     * and is finished alone when the application answers with none ([startedActivityWindow]).
     *
     * [nodeId] is trusted only when [carriedProcess], the token it was saved or sent with, is
     * this process' [processToken]. After the process died, the saved state and the intent
     * still carry the dead process' id; such a window is matched by its restore key instead,
     * and one the application does not answer for is closed and recorded nowhere.
     */
    fun attachActivity(
        activity: Activity,
        nodeId: Int,
        restoreKey: String,
        carriedProcess: Long,
    ): AndroidActivityWindow? {
        created(activity)
        val currentHost = host()
        // The display's vsync ticks against the Host's frames, when the launch asked for them.
        AndroidFrameClockReport.startIfAsked(activity)
        if (FRAME_PHASES) AndroidFramePhases.attach(activity)
        // Battery Saver, told to the Host before the first frame the first Activity draws,
        // and listened for on the application's context for as long as the process lives.
        if (powerMode == null) {
            powerMode = AndroidPowerModeReporter(activity.applicationContext, currentHost).also { it.install() }
        }
        val trustedId = carriedWindowNodeId(nodeId, carriedProcess, processToken)
        // Only the renderer's own launches (a window it opened, a tab torn off) carry these
        // extras, and the intent survives recreation and process death, so they tell a window
        // Activity from the one the application was started with.
        val launchedAsWindow = activity.intent?.let {
            it.hasExtra(AndroidWindowBackend.EXTRA_WINDOW_NODE_ID) ||
                it.hasExtra(AndroidWindowBackend.EXTRA_WINDOW_RESTORE_KEY)
        } == true
        val backend = windowBackend ?: AndroidWindowBackend(
            rootActivity = activity,
            processToken = processToken,
            startedAsWindow = launchedAsWindow,
        ).also { createdBackend ->
            windowBackend = createdBackend
            // A tab dragged over a window finds the node under it from where the window's
            // content laid its registered nodes out, in the same pixels the drag reports.
            val manager = WindowManager(currentHost, createdBackend, onExit = {}, dropTargets = DropTargets.Registered)
            createdBackend.tabDrags = manager
            // A long press and a drag on a tab carrying a `TearOffKey` starts the system drag
            // that may open it as an Activity of its own. Before Android 15 the public API has
            // no such drag, and the tab is an ordinary node.
            if (androidTearOffSupported(Build.VERSION.SDK_INT)) manager.tearOffDrag = AndroidTearOffDrag(createdBackend)
            windowManager = manager
            manager.attach()
            createdBackend.started()
        }
        if (currentHost.table.window?.mode != WindowMode.Windows) {
            backend.attachRootActivity(activity)
            return null
        }
        activity.window?.decorView?.let { backend.acceptTearOffDrops(it) }
        // The Activity that launched the others until now, kept for a start that ends at once.
        val previousRoot = backend.rootActivity()
        // The Activity the application was started with launches the others, recreated or not.
        // A window Activity does it only while no other live one can: after the process was
        // started to revive a window, or after the first window closed.
        val rootGone = previousRoot == null || previousRoot.isFinishing || previousRoot.isDestroyed
        if (!launchedAsWindow || rootGone) backend.attachRootActivity(activity)
        if (trustedId == 0 && !launchedAsWindow) {
            // The first window that no live Activity draws; otherwise the window the application
            // answers the start with, or nothing, and then this Activity alone ends.
            val started = startedActivityWindow(
                currentHost.table,
                windowFor = backend::windowFor,
                mayDraw = { window -> window.mayBeDrawnBy(activity) },
                requestWindow = {
                    backend.activityCreated(activity, 0, restoreKey, releaseIfUnanswered = true)
                        ?.takeIf { it.nodeId != 0 }
                },
            )
            return when (started) {
                is StartedActivity.Draw -> started.window.also { it.rebind(activity) }
                StartedActivity.DrawRoot -> null
                StartedActivity.FinishOnlyThis -> {
                    // The Activity that launched the open windows stays the one that launches.
                    previousRoot?.let { root -> if (root !== activity) backend.attachRootActivity(root) }
                    activity.finish()
                    null
                }
            }
        }
        return backend.activityCreated(activity, trustedId, restoreKey)
    }

    /** The active multi-window backend, once an Activity has attached. */
    fun windowBackend(): AndroidWindowBackend? = windowBackend

    /**
     * An Activity is drawing the Host's tree again, and its frame loop serves the Host's
     * frame requests.
     */
    fun attached() {
        attachedActivities += 1
        unattended?.cancel()
        unattended = null
        updateWindowFrames()
    }

    private var windowFrames: Job? = null

    /**
     * Starts or stops the one frame driver of a multi-window process. Each Activity of such
     * an application draws one `Window` node and serves no frames of its own; the driver asks
     * the Host once per frame, when the first of the windows' clocks ticks, on this UI thread.
     */
    private fun updateWindowFrames() {
        val currentHost = host ?: return
        val manager = windowManager ?: return
        val wanted = windowFrameDriverWanted(
            currentHost.table.window?.mode,
            manager.openWindows.size,
            attachedActivities,
        )
        if (!wanted) {
            windowFrames?.cancel()
            windowFrames = null
            return
        }
        if (windowFrames != null) return
        val requests = FrameRequests.global
        windowFrames = scope.launch {
            serveWindowFrames(
                currentHost,
                manager,
                requests,
                alreadyServed = if (currentHost.startedWith === requests) currentHost.requestsBeforeStart else requests.counter.value,
            )
        }
    }

    /**
     * The Activity whose native view slot is [nativeViews] is being destroyed: the web views
     * made in it are destroyed and its webview host is dropped, so nothing keeps the Activity's
     * context alive. A recreated Activity makes its views again in its own slot. Called before
     * the slot is closed, while it still has its handle.
     */
    fun windowClosing(nativeViews: AndroidNativeViewWindow?) {
        val handle = nativeViews?.parentHandle ?: return
        if (handle == 0L) return
        releaseWebViews(handle)
    }

    /**
     * One Activity was destroyed. Only when no Activity remains attached does the unattended
     * loop take over so worker notifications still go out while the process is backgrounded.
     */
    fun detached() {
        attachedActivities = (attachedActivities - 1).coerceAtLeast(0)
        updateWindowFrames()
        if (attachedActivities > 0) return
        val host = host ?: return
        if (unattended != null) return
        unattended = scope.launch {
            serveFrameRequests(
                FrameRequests.global.counter,
                awaitFrame = { awaitCancellation() },
                serve = host::renderFrame,
                stoppedAfterMillis = 0,
            )
        }
    }

    /** True once the Host exists, so a recreated Activity can tell the two cases apart. */
    val isStarted: Boolean get() = host != null

    /** A report about the process addresses the Host itself, so it carries no node and no handler. */
    private const val NO_NODE = 0
    private const val NO_HANDLER = 0L
}
