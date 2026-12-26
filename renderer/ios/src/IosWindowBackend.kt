package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.ColorScheme
import kotlinx.cinterop.useContents
import platform.Foundation.NSUserActivity
import platform.UIKit.UIApplication
import platform.UIKit.UISceneSession
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene

/**
 * One iOS/iPadOS `UIWindowScene` acting as a [PlatformWindow].
 *
 * When the system disconnects a background scene (`sceneDidDisconnect`), [disconnect] drops
 * the `UIWindow` while keeping this handle and its `Window` node alive; [reconnect] binds the
 * new `UIWindow` when the session comes back. Only [closedBySystem] (`didDiscardSceneSessions`)
 * reports that the user dismissed the scene from the app switcher.
 */
internal class IosSceneWindow(
    var nodeId: Int,
    val restoreKey: String,
    var session: UISceneSession?,
    var window: UIWindow?,
    private var listener: PlatformWindowListener,
    private val onRequestActivation: (UISceneSession?, Int, String) -> Unit,
    /** The application removed the window: what becomes of its scene and its `UIWindow`. */
    private val onClosed: (UISceneSession?, UIWindow?) -> Unit,
    /** What the scene is called, until the application says otherwise. */
    private var title: String = "",
    /** Whether no scene draws the window and none was asked for ([MobileWindowStart.LeftFree]). */
    free: Boolean = false,
) : PlatformWindow {
    private var closed = false

    /** Whether the window is neither closed by the application nor by the system. */
    val isOpen: Boolean get() = !closed

    /** Whether the next scene of the application itself may draw this window. */
    var isFree: Boolean = free
        private set
        get() = field && !closed

    private var keyWindow = window?.isKeyWindow() == true

    /**
     * This scene's frame clock. The scene's content serves it from its own frames
     * ([ServeWindowFrames]), so the process's one driver draws when any scene draws.
     */
    val frames = WindowFrameClock()

    override fun setListener(listener: PlatformWindowListener) {
        this.listener = listener
    }

    init {
        if (title.isNotEmpty()) window?.windowScene?.title = title
    }

    override fun setTitle(title: String) {
        this.title = title
        window?.windowScene?.title = title
    }

    override fun setPosition(x: Float, y: Float) {
        // iOS and iPadOS place scenes through the system window manager.
    }

    override fun setContentSize(width: Float, height: Float) {
        // Scene dimensions are controlled by the system on iOS and iPadOS.
    }

    override fun bounds(): ScreenBounds? {
        val w = window ?: return null
        return w.frame.useContents {
            ScreenBounds(
                x = origin.x.toFloat(),
                y = origin.y.toFloat(),
                width = size.width.toFloat(),
                height = size.height.toFloat(),
            )
        }
    }

    override fun focus() {
        if (closed) return
        val currentSession = session
        if (currentSession != null) {
            onRequestActivation(currentSession, nodeId, restoreKey)
        } else {
            window?.makeKeyAndVisible()
        }
    }

    override val isKey: Boolean
        get() = keyWindow

    override fun pointerOnScreen(): ScreenPointer? = null

    override fun followPointer(anchorX: Float, anchorY: Float): Boolean = false

    override fun setColorScheme(scheme: ColorScheme) {
        val style = when (scheme) {
            ColorScheme.Light -> platform.UIKit.UIUserInterfaceStyle.UIUserInterfaceStyleLight
            ColorScheme.Dark -> platform.UIKit.UIUserInterfaceStyle.UIUserInterfaceStyleDark
            ColorScheme.FollowSystem -> platform.UIKit.UIUserInterfaceStyle.UIUserInterfaceStyleUnspecified
        }
        window?.overrideUserInterfaceStyle = style
    }

    override fun adoptedBy(nodeId: Int) {
        this.nodeId = nodeId
    }

    override suspend fun awaitFrame(onFrame: (Long) -> Unit) {
        frames.awaitFrame(onFrame)
    }

    override fun close() {
        if (closed) return
        closed = true
        frames.close()
        val currentSession = session
        val currentWindow = window
        window = null
        session = null
        onClosed(currentSession, currentWindow)
    }

    /** Called when the scene becomes active or resigns active. */
    fun focusChanged(focused: Boolean) {
        if (closed || keyWindow == focused) return
        keyWindow = focused
        listener.onFocusChanged(focused)
    }

    /** Called on `sceneDidDisconnect`: drops the view hierarchy without closing the `Window` node. */
    fun disconnect() {
        window = null
        if (keyWindow) {
            keyWindow = false
            listener.onFocusChanged(false)
        }
    }

    /**
     * Called when a scene that draws this window connects in `scene(_:willConnectTo:)`: the one
     * asked for, a disconnected session's, or the application's own for a window nothing drew.
     */
    fun reconnect(newSession: UISceneSession?, newWindow: UIWindow) {
        if (closed) return
        isFree = false
        session = newSession
        window = newWindow
        if (title.isNotEmpty()) newWindow.windowScene?.title = title
        bounds()?.let { listener.onMoved(it) }
    }

    /** Called on `didDiscardSceneSessions`: the user dismissed the scene from the app switcher. */
    fun closedBySystem() {
        if (closed) return
        closed = true
        frames.close()
        window = null
        session = null
        listener.onClosedBySystem()
    }
}

/**
 * Multi-window [WindowBackend] for iOS and iPadOS backed by `UIWindowScene` sessions.
 *
 * The first `Window` node binds to the window the application was opened with. When the system
 * started the process to bring back a scene of another window ([startedAsWindow]) it binds to
 * none, and the application's own scene draws it when it connects ([MobileWindowStarts]). Each
 * additional `Window` node requests a new scene session via
 * `UIApplication.requestSceneSessionActivation` carrying the node id and `RestoreKey` in an
 * `NSUserActivity`.
 *
 * A scene that is on screen while the application has no node for it can be held: it draws
 * nothing, and the next `Window` node that needs a window takes it ([onDrawn]).
 */
internal class IosWindowBackend(
    private var initialWindow: UIWindow? = null,
    private var initialSession: UISceneSession? = null,
    private val multipleScenesSupported: () -> Boolean = {
        UIApplication.sharedApplication.supportsMultipleScenes
    },
    /**
     * The token of this process, carried with the node id, so a scene reconnected in a later
     * process is not bound by an id that process never issued.
     */
    private val processToken: Long = 0L,
    /** Whether [initialWindow] belongs to a scene of a further window the system brought back. */
    startedAsWindow: Boolean = false,
    private val activateScene: (UISceneSession?, Int, String) -> Boolean = { session, nodeId, restoreKey ->
        val activity = NSUserActivity(activityType = WINDOW_ACTIVITY_TYPE)
        activity.userInfo = mapOf(
            KEY_NODE_ID to nodeId,
            KEY_PROCESS to processToken,
            KEY_RESTORE_KEY to restoreKey,
        )
        UIApplication.sharedApplication.requestSceneSessionActivation(
            sceneSession = session,
            userActivity = activity,
            options = null,
            errorHandler = null,
        )
        true
    },
    private val destroyScene: (UISceneSession?) -> Unit = { session ->
        if (session != null) {
            UIApplication.sharedApplication.requestSceneSessionDestruction(
                sceneSession = session,
                options = null,
                errorHandler = null,
            )
        }
    },
) : WindowBackend {
    private var appListener: ApplicationListener? = null
    private val starts = MobileWindowStarts(startedAsWindow)
    private val windows = LinkedHashMap<Int, IosSceneWindow>()

    private class HeldScene(val session: UISceneSession?, val window: UIWindow)

    private var held: HeldScene? = null

    /** The window [connect] is asking a node for now, whose content its caller puts up. */
    private var asked: IosSceneWindow? = null

    /** A held scene got a `Window` node after it connected: its content is to be put up. */
    var onDrawn: (IosSceneWindow) -> Unit = {}

    /** The node a `UIWindow` drew is gone and its scene stays: its content is to be taken down. */
    var onEmptied: (UIWindow) -> Unit = {}

    override val supportsMultipleWindows: Boolean
        get() = multipleScenesSupported()

    override fun setApplicationListener(listener: ApplicationListener?) {
        appListener = listener
    }

    /** The nodes the application started with have windows; every later one gets a scene of its own. */
    fun started() {
        starts.started()
        initialWindow = null
        initialSession = null
    }

    override fun open(
        config: PlatformWindowConfig,
        listener: PlatformWindowListener,
    ): PlatformWindow? {
        val start = starts.next()
        // Not the scene that is being asked for once a node of the answer has it.
        val waiting = held.takeIf { (asked?.nodeId ?: 0) == 0 }
        val opened = when {
            waiting != null -> {
                held = null
                sceneWindow(config.nodeId, config.restoreKey, waiting.session, waiting.window, listener, config.title)
            }
            start == MobileWindowStart.DrawnByStarter && initialWindow != null ->
                sceneWindow(config.nodeId, config.restoreKey, initialSession, initialWindow, listener, config.title)
            start == MobileWindowStart.LeftFree ->
                sceneWindow(config.nodeId, config.restoreKey, null, null, listener, config.title, free = true)
            !supportsMultipleWindows || !activateScene(null, config.nodeId, config.restoreKey) -> return null
            else -> sceneWindow(config.nodeId, config.restoreKey, null, null, listener, config.title)
        }
        windows[config.nodeId] = opened
        // The caller of [connect] puts up the content of the scene it connects.
        if (waiting != null && waiting.window != asked?.window) onDrawn(opened)
        return opened
    }

    private fun sceneWindow(
        nodeId: Int,
        restoreKey: String,
        session: UISceneSession?,
        window: UIWindow?,
        listener: PlatformWindowListener,
        title: String = "",
        free: Boolean = false,
        onClosed: (UISceneSession?, UIWindow?) -> Unit = ::sceneClosed,
    ) = IosSceneWindow(
        nodeId = nodeId,
        restoreKey = restoreKey,
        session = session,
        window = window,
        listener = listener,
        onRequestActivation = { s, id, key -> activateScene(s, id, key) },
        onClosed = onClosed,
        title = title,
        free = free,
    )

    /**
     * The application removed a window. Its scene goes with it where scenes can be closed. An
     * iPhone's one scene cannot, so it is held for the next node.
     */
    private fun sceneClosed(session: UISceneSession?, window: UIWindow?) {
        if (supportsMultipleWindows && session != null) {
            destroyScene(session)
        } else if (window != null && held == null) {
            held = HeldScene(session, window)
            onEmptied(window)
        }
    }

    /**
     * A scene connected and shows [window]. Returns the window it draws, or null: then the
     * application has no node for it, and the scene is being closed or is held ([isHeld]).
     *
     * [nodeId] is the node the scene carries from this very process, or 0. [restoreKey] is the
     * key of a scene made for a further window (one the renderer asked for, a dropped tab, one
     * of these brought back after the process died), and null for a scene of the application
     * itself: the one it was opened with, brought back or not, and the system's "new window".
     *
     * A scene with a key asks the application for its node by the key and draws only the node it
     * gets. One of the application itself draws a window nothing draws yet, the first window of a
     * process that was started for another one, and otherwise asks with an empty key. The scene
     * an application with no `Window` node was opened with is not closed when no node comes back:
     * it is held, and the node the application puts in later is drawn in it.
     */
    fun connect(nodeId: Int, restoreKey: String?, session: UISceneSession?, window: UIWindow): IosSceneWindow? {
        windowDrawing(window)?.let { return it }
        val own = windows[nodeId]?.takeIf { it.isOpen && it.window == null }
            ?: if (restoreKey == null) windows.values.firstOrNull { it.isFree } else null
        if (own != null) {
            own.reconnect(session, window)
            return own
        }
        val opening = restoreKey == null && windows.isEmpty() && held == null
        if (opening) held = HeldScene(session, window)
        val made = sceneWindow(
            nodeId = 0,
            restoreKey = restoreKey.orEmpty(),
            session = session,
            window = window,
            listener = NoNodeYet,
            onClosed = { closedSession, closedWindow ->
                // The scene the application was opened with is held, not closed.
                if (!isHeld(window) && windowDrawing(window) == null) sceneClosed(closedSession, closedWindow)
            },
        )
        asked = made
        try {
            appListener?.onWindowRequested(restoreKey.orEmpty(), made)
        } finally {
            asked = null
        }
        // The application may have answered with a node under a key of its own, which took the
        // held scene.
        val taken = windowDrawing(window)
        if (made.nodeId == 0) return taken
        windows[made.nodeId] = made
        if (taken != null) {
            // It answered with that one and with one under the key: this one gets its own scene.
            made.session = null
            made.disconnect()
            activateScene(null, made.nodeId, made.restoreKey)
            return taken
        }
        if (opening) held = null
        return made
    }

    /** Whether [window] is on screen, draws nothing and waits for a `Window` node. */
    fun isHeld(window: UIWindow): Boolean = held?.window == window

    /** The scene of [window] disconnected: it keeps its node, and no later node is put in it. */
    fun disconnected(window: UIWindow) {
        windowDrawing(window)?.disconnect()
        if (isHeld(window)) held = null
    }

    /** Every currently connected `UIWindow`, for system chrome updates across all scenes. */
    fun allWindows(): List<UIWindow> = windows.values.mapNotNull { it.window } + listOfNotNull(held?.window)

    /** The scene window [window] draws, or null. */
    fun windowDrawing(window: UIWindow): IosSceneWindow? = windows.values.firstOrNull { it.window == window }

    /** Looks up the tracked scene window for a `Window` node id. */
    fun windowFor(nodeId: Int): IosSceneWindow? = windows[nodeId]

    /** Looks up the tracked scene window for a `UISceneSession` (e.g. on `didDiscardSceneSessions`). */
    fun windowForSession(session: UISceneSession): IosSceneWindow? =
        windows.values.firstOrNull {
            it.session === session || it.session?.persistentIdentifier == session.persistentIdentifier
        }

    companion object {
        const val WINDOW_ACTIVITY_TYPE = "dev.darkpyonix.composerust.window"
        const val KEY_NODE_ID = "nodeId"

        /** The token of the process that issued [KEY_NODE_ID]. */
        const val KEY_PROCESS = "process"
        const val KEY_RESTORE_KEY = "restoreKey"

        /** Builds the `NSUserActivity` that carries a `TearOffKey` into a new scene session. */
        fun tearOffUserActivity(restoreKey: String): NSUserActivity =
            NSUserActivity(activityType = WINDOW_ACTIVITY_TYPE).apply {
                userInfo = mapOf(KEY_RESTORE_KEY to restoreKey)
            }
    }
}

/** Hears a window that has no node, until the application answers with one. */
private object NoNodeYet : PlatformWindowListener {
    override fun onCloseRequested() {}
    override fun onFocusChanged(focused: Boolean) {}
    override fun onMoved(bounds: ScreenBounds) {}
    override fun onFollowEnded(cancelled: Boolean) {}
}

/**
 * The one scene of an application that runs in one window.
 *
 * Such an application has one content and one frame loop for it, and any application's
 * `Info.plist` may still let the user open more scenes. A scene that connects while another one
 * draws the content gets none: the scene that draws it is brought to the front and the new one
 * is closed, because the platform gives an application no way to refuse a scene before it
 * connects. A scene that disconnects lets go of the content, and the next one to connect draws
 * it. [S] is the platform's scene session.
 */
internal class IosOnlyScene<S : Any>(
    private val bringToFront: (S) -> Unit,
    private val close: (S) -> Unit,
) {
    private var window: UIWindow? = null
    private var session: S? = null

    /** Whether the scene of [session], showing [window], draws the content. */
    fun connect(window: UIWindow, session: S?): Boolean {
        val drawing = this.window
        if (drawing != null && drawing != window) {
            this.session?.let(bringToFront)
            session?.let(close)
            return false
        }
        this.window = window
        this.session = session
        return true
    }

    /** The scene of [session] now shows [window], which drew the content before it had a scene. */
    fun sceneArrived(window: UIWindow, session: S) {
        if (this.window == window) this.session = session
    }

    fun disconnected(window: UIWindow) {
        if (this.window != window) return
        this.window = null
        session = null
    }
}
