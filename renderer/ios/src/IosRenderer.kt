package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.foundation.SystemChrome
import dev.darkpyonix.composerust.foundation.systemChrome
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.TearOffDrag
import dev.darkpyonix.composerust.runtime.TearOffRequest
import dev.darkpyonix.composerust.runtime.TearOffTargets
import dev.darkpyonix.composerust.runtime.TearOffTrigger
import dev.darkpyonix.composerust.runtime.reduceTransparency
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlin.random.Random
import platform.Foundation.NSBundle
import platform.Foundation.NSClassFromString
import platform.Foundation.NSItemProvider
import platform.Foundation.NSItemProviderRepresentationVisibilityAll
import platform.Foundation.NSItemProviderWritingProtocol
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSStringFromClass
import platform.Foundation.NSUserActivity
import platform.UIKit.UIAccessibilityIsReduceTransparencyEnabled
import platform.UIKit.UIAccessibilityReduceTransparencyStatusDidChangeNotification
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDelegateProtocol
import platform.UIKit.UIApplicationDelegateProtocolMeta
import platform.UIKit.UIApplicationMain
import platform.UIKit.UIDragInteraction
import platform.UIKit.UIDragInteractionDelegateProtocol
import platform.UIKit.UIDragItem
import platform.UIKit.UIDragSessionProtocol
import platform.UIKit.UIDropInteraction
import platform.UIKit.UIDropInteractionDelegateProtocol
import platform.UIKit.UIDropOperationCancel
import platform.UIKit.UIDropOperationMove
import platform.UIKit.UIDropProposal
import platform.UIKit.UIDropSessionProtocol
import platform.UIKit.UIView
import platform.UIKit.UIResponder
import platform.UIKit.UIResponderMeta
import platform.UIKit.UIScene
import platform.UIKit.UISceneConfiguration
import platform.UIKit.UISceneConnectionOptions
import platform.UIKit.UISceneSession
import platform.UIKit.UIScreen
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.UIWindowSceneDelegateProtocol
import platform.UIKit.UIWindowSceneDelegateProtocolMeta
import platform.UIKit.addInteraction
import platform.darwin.NSObject

/**
 * Runs the renderer's Compose application. This is what `compose_rust_renderer_run`
 * calls.
 *
 * The desktop renderer opens a window and returns when the window closes. iOS has no such
 * moment: `UIApplicationMain` installs the run loop and never returns, and the system, not
 * the application, decides when the process ends. So on iOS `run` blocks for the lifetime of
 * the process. A Rust `main` that calls `compose_rust::launch(app)` gets the behaviour it
 * already expects on desktop, which is that nothing after the call runs while the UI is up.
 *
 * The screen is drawn entirely from the mutation batches the Host streams.
 */
internal fun runRenderer(connection: () -> HostConnection): Int {
    hostConnectionFactory = connection
    UIApplicationMain(0, null, null, NSStringFromClass(RendererAppDelegate))
    return 0
}

private var hostConnectionFactory: () -> HostConnection = { IosHostConnection() }

/**
 * Updates the shared [reduceTransparency] flag from the iOS accessibility setting so Liquid Glass
 * surfaces switch to their opaque fallback and skip blur passes when Reduce Transparency is on.
 */
internal fun syncReduceTransparency(
    enabled: Boolean = UIAccessibilityIsReduceTransparencyEnabled(),
) {
    reduceTransparency = enabled
}

/**
 * Installs [systemChrome] so apps that force Light or Dark `ColorScheme` independent of the OS
 * setting keep the status bar icons legible against the resolved theme across all windows.
 */
internal fun installIosSystemChrome(windowsProvider: () -> List<UIWindow>) {
    systemChrome = object : SystemChrome {
        override fun setDarkIcons(dark: Boolean) {
            val style = if (dark) {
                UIUserInterfaceStyle.UIUserInterfaceStyleLight
            } else {
                UIUserInterfaceStyle.UIUserInterfaceStyleDark
            }
            for (window in windowsProvider()) {
                window.overrideUserInterfaceStyle = style
                window.rootViewController?.setNeedsStatusBarAppearanceUpdate()
            }
        }
    }
}

/**
 * The `UIDragInteraction` delegate of one scene's window, which pulls a node carrying a
 * `TearOffKey` out into a scene of its own on iPadOS.
 *
 * UIKit's drag interaction recognises the long press and the lift itself; an application
 * cannot start a drag session any other way. When it lifts, this asks the interpreter which
 * keyed node of the scene's `Window` node is under the touch ([TearOffTargets]) and offers a
 * drag item whose provider carries the window `NSUserActivity` with that key, the way Safari's
 * tabs do. Dropped at the edge of the screen, the system makes a new scene from it, and the
 * scene delegate asks the application for a window under the key. Anywhere else nothing is
 * offered and the touch goes on to the content. On an iPhone the interaction is disabled by
 * default, so no drag starts there.
 */
internal class IosTearOffDragDelegate(
    private val windowNodeId: () -> Int,
) : NSObject(), UIDragInteractionDelegateProtocol {
    override fun dragInteraction(
        interaction: UIDragInteraction,
        itemsForBeginningSession: UIDragSessionProtocol,
    ): List<*> {
        val view = interaction.view ?: return emptyList<Any>()
        val windowId = windowNodeId()
        if (windowId == 0) return emptyList<Any>()
        // The interpreter laid the nodes out in pixels; UIKit measures the touch in points.
        val scale = view.window?.screen?.scale ?: UIScreen.mainScreen.scale
        val key = itemsForBeginningSession.locationInView(view).useContents {
            TearOffTargets.keyAt(windowId, (x * scale).toFloat(), (y * scale).toFloat())
        } ?: return emptyList<Any>()
        // Which window the tab comes from, for the other scenes it passes over. A session's
        // local context is seen only inside this application, as Android's local state is.
        itemsForBeginningSession.localContext = windowId
        val activity = IosWindowBackend.tearOffUserActivity(key)
        val provider = NSItemProvider()
        provider.registerObject(activity as NSItemProviderWritingProtocol, NSItemProviderRepresentationVisibilityAll)
        val item = UIDragItem(itemProvider = provider)
        item.localObject = activity
        return listOf(item)
    }
}

/**
 * The `UIDropInteraction` delegate of one scene's window, which tells the scene's drop targets
 * about a tab dragged out of another scene (`WindowDragOver`).
 *
 * Only a drag this application started as a tear-off is taken: its session is local and its
 * local context is the `Window` node the tab came from. Every place the tab passes goes to the
 * window manager, which decides as it does for Android: the registered node under the tab in
 * this window hears Enter, a Move once per frame, Leave and Drop, and the window the tab came
 * from is never a target. The window proposes to take the drop only over such a node; anywhere
 * else the drop stays the system's, so a tab let go at the edge of the screen still becomes a
 * scene of its own. A place is the touch in points, which are this window's dp; the drop
 * targets scale it by the screen's pixels per point, the pixels the content was laid out in.
 */
internal class IosTabDropDelegate(
    private val windowNodeId: () -> Int,
    private val manager: () -> WindowManager?,
) : NSObject(), UIDropInteractionDelegateProtocol {
    /** The `Window` node the tab of [session] came from, or null for a drag that is not a tear-off. */
    private fun sourceOf(session: UIDropSessionProtocol): Int? =
        when (val context = session.localDragSession?.localContext) {
            is Number -> context.toInt()
            is NSNumber -> context.intValue
            else -> null
        }

    private fun place(interaction: UIDropInteraction, session: UIDropSessionProtocol): Pair<Float, Float>? {
        val view: UIView = interaction.view ?: return null
        return session.locationInView(view).useContents { x.toFloat() to y.toFloat() }
    }

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, canHandleSession: UIDropSessionProtocol): Boolean =
        sourceOf(canHandleSession) != null

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidEnter: UIDropSessionProtocol) {
        // The first place arrives with the first update.
    }

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidUpdate: UIDropSessionProtocol): UIDropProposal {
        val source = sourceOf(sessionDidUpdate)
        val windows = manager()
        val window = windowNodeId()
        val at = place(interaction, sessionDidUpdate)
        if (source == null || windows == null || window == 0 || at == null) {
            return UIDropProposal(dropOperation = UIDropOperationCancel)
        }
        windows.tabDragMoved(window, source, at.first, at.second)
        // Moves are sent once per frame, so a frame is asked for.
        FrameRequests.request()
        val lands = windows.tabDragLands(window, source, at.first, at.second)
        return UIDropProposal(dropOperation = if (lands) UIDropOperationMove else UIDropOperationCancel)
    }

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidExit: UIDropSessionProtocol) {
        manager()?.tabDragExited(windowNodeId())
    }

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, performDrop: UIDropSessionProtocol) {
        val source = sourceOf(performDrop) ?: return
        val at = place(interaction, performDrop) ?: return
        manager()?.tabDropped(windowNodeId(), source, at.first, at.second)
    }

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidEnd: UIDropSessionProtocol) {
        manager()?.tabDragEnded()
    }
}

/**
 * iPadOS' tear-off. The drag interaction on each scene's window starts the drag, so the
 * interpreter only records where keyed nodes are and is never asked to start one.
 */
private object IosTearOffGesture : TearOffDrag {
    override val trigger: TearOffTrigger get() = TearOffTrigger.PlatformGesture

    override fun start(request: TearOffRequest): Boolean = false
}

/**
 * Process-wide iOS renderer state shared across all `UIWindowScene` sessions so one Host and
 * one node table drive every scene on the main thread.
 */
private object IosRendererSession {
    private var platformConfigured = false
    private var host: ComposeRustHost? = null
    private var windowBackend: IosWindowBackend? = null
    private var windowManager: WindowManager? = null
    private var fallbackWindow: UIWindow? = null
    private var reduceTransparencyObserver: Any? = null

    // The window made as the application launched, until a scene takes it.
    private var launchWindow: UIWindow? = null
    private var windowFrames: Job? = null

    /** The drag interactions' delegates, which UIKit holds weakly, one per scene window. */
    private val tearOffDelegates = HashMap<UIWindow, IosTearOffDragDelegate>()

    /** The drop interactions' delegates, which UIKit also holds weakly, one per scene window. */
    private val tabDropDelegates = HashMap<UIWindow, IosTabDropDelegate>()

    /**
     * This process' token. A scene session keeps its `userInfo` after the process dies, and a
     * node id saved there with another process' token names another node here, or none.
     */
    val processToken: Long = Random.nextLong().let { if (it == 0L) 1L else it }

    /** The scene that draws an application of one window. */
    private val onlyScene = IosOnlyScene<UISceneSession>(
        bringToFront = { session ->
            UIApplication.sharedApplication.requestSceneSessionActivation(
                sceneSession = session,
                userActivity = null,
                options = null,
                errorHandler = null,
            )
        },
        close = { session ->
            UIApplication.sharedApplication.requestSceneSessionDestruction(
                sceneSession = session,
                options = null,
                errorHandler = null,
            )
        },
    )

    fun ensurePlatformConfigured() {
        if (platformConfigured) return
        platformConfigured = true
        // Before anything else, and before the Host: a notification pressed while the
        // application was not running is delivered as soon as launching finishes, and the
        // delegate that hears it has to be in place by then.
        Notifications.platform = AppleNotifications(withdrawAtExit = false, bringToFront = {})
        // The media players: AVPlayer, the now playing display and the lock screen's keys.
        dev.darkpyonix.composerust.ui.platform.installAppleMedia(ios = true)
        dev.darkpyonix.composerust.ui.platform.observeAppleMediaLifecycle()
        // The interface face, before the Host exists: every piece of text drawn after this
        // reads it. SF taken by name, so its tracking and its optical size are applied as
        // CoreText applies them, rather than the toolkit's generic family, which is SF
        // untracked.
        dev.darkpyonix.composerust.design.installPlatformUiFamily()
        // The accessibility setting a page's `prefers-reduced-motion` answers to, asked at
        // start and whenever the application comes back into use.
        dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting = {
            if (platform.UIKit.UIAccessibilityIsReduceMotionEnabled()) {
                dev.darkpyonix.composerust.protocol.ReducedMotion.On
            } else {
                dev.darkpyonix.composerust.protocol.ReducedMotion.Off
            }
        }
        // AVIF through ImageIO from iOS 16, and through the decoder the renderer carries
        // before it.
        dev.darkpyonix.composerust.ui.node.installAppleAvif()
        dev.darkpyonix.composerust.ui.node.installNativeAvif()
        // Respect OS "Reduce Transparency" at startup and whenever the user toggles it live.
        syncReduceTransparency()
        reduceTransparencyObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIAccessibilityReduceTransparencyStatusDidChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            syncReduceTransparency()
        }
        // Keep status bar icons legible against the resolved theme on every window.
        installIosSystemChrome {
            val sceneWindows = windowBackend?.allWindows().orEmpty()
            val fallback = fallbackWindow
            if (fallback != null && fallback !in sceneWindows) sceneWindows + fallback else sceneWindows
        }
        // Where the application's zoom level is kept between runs: the user defaults, which
        // are already the application's own.
        dev.darkpyonix.composerust.runtime.platformZoomLevelStore = { UserDefaultsZoomLevel }
        NativeViewPlatform.available = true
        // Web content goes in the same slot, in a renderer built with it; WebKit is touched
        // at the first `WebView` node.
        installWebViews()
        installIosBack()
        // A box that draws its own text and asked for input method text gets the input session.
        dev.darkpyonix.composerust.foundation.installBoxTextInputSession()
    }

    fun ensureHost(): ComposeRustHost {
        host?.let { return it }
        ensurePlatformConfigured()
        val created = ComposeRustHost(hostConnectionFactory())
        created.start()
        // Before the first frame: whether the application starts in the background, and
        // the power mode, then each change the system announces.
        IosLifecycleReporter(created).install()
        ApplePowerModeReporter(created).install()
        host = created
        return created
    }

    /**
     * [window] is on screen, in the scene of [session] or, with no scene manifest, on its own.
     * Puts up what it draws. False when it draws nothing and is being closed.
     *
     * [nodeId] and [restoreKey] are what its scene carries, as [IosWindowBackend.connect] takes
     * them.
     */
    fun connect(window: UIWindow, session: UISceneSession?, nodeId: Int, restoreKey: String?): Boolean {
        val currentHost = ensureHost()
        if (currentHost.table.window?.mode != WindowMode.Windows) {
            // One window has one content and one frame loop, however many scenes the
            // application's Info.plist lets the user open.
            if (!onlyScene.connect(window, session)) return false
            fallbackWindow = window
            show(window, buildRootViewController(window, currentHost, 0))
            return true
        }
        val backend = windowBackend
            ?: createWindowBackend(currentHost, window, session, startedAsWindow = restoreKey != null)
        val drawn = backend.connect(nodeId, restoreKey, session, window)
        startWindowFrames(currentHost)
        if (drawn != null) {
            draw(drawn, openedAsWindow = restoreKey != null)
            return true
        }
        if (!backend.isHeld(window)) return false
        show(window, UIViewController())
        return true
    }

    /** Puts the first content up in [window], made as the application launched, with no scene yet. */
    fun launchedWith(window: UIWindow) {
        launchWindow = window
        connect(window, session = null, nodeId = 0, restoreKey = null)
    }

    /**
     * Moves the window made at launch into [scene], and answers it, or null when there is none.
     *
     * iOS 26 connects a scene to an application whose Info.plist has no scene manifest too. The
     * window made at launch then belongs to no scene and is on no screen, though it draws the
     * content. It goes into the scene as it is, rather than the scene getting a window of its
     * own: that one would be a second scene of an application that has one.
     */
    fun moveLaunchWindow(scene: UIWindowScene, session: UISceneSession): UIWindow? {
        val window = launchWindow ?: return null
        launchWindow = null
        window.windowScene = scene
        window.setFrame(scene.coordinateSpace.bounds)
        onlyScene.sceneArrived(window, session)
        window.makeKeyAndVisible()
        return window
    }

    private fun createWindowBackend(
        host: ComposeRustHost,
        window: UIWindow,
        session: UISceneSession?,
        startedAsWindow: Boolean,
    ): IosWindowBackend {
        val backend = IosWindowBackend(
            initialWindow = window,
            initialSession = session,
            processToken = processToken,
            startedAsWindow = startedAsWindow,
        )
        backend.onDrawn = { drawn -> draw(drawn, openedAsWindow = false) }
        backend.onEmptied = { emptied ->
            takeDown(emptied)
            show(emptied, UIViewController())
        }
        // A tab dragged over a scene finds the node under it from where the scene's content
        // laid its registered nodes out, in pixels: a point of the touch is the screen's
        // scale in pixels.
        val manager = WindowManager(
            host,
            backend,
            onExit = {},
            dropTargets = DropTargets.registered { _ -> UIScreen.mainScreen.scale.toFloat() },
        )
        if (backend.supportsMultipleWindows) manager.tearOffDrag = IosTearOffGesture
        windowBackend = backend
        windowManager = manager
        manager.attach()
        backend.started()
        return backend
    }

    /**
     * Puts the content of [drawn]'s node up in its `UIWindow`, and saves in its session what
     * brings the same node back: the node id with this process' token, and, for a scene that was
     * opened as a further window, the restore key it is asked for by in a later process. A
     * scene of the application itself saves no key, so in a later process it draws the first
     * window again, as the launcher's Activity does on Android.
     */
    private fun draw(drawn: IosSceneWindow, openedAsWindow: Boolean) {
        val window = drawn.window ?: return
        val saved = mutableMapOf<Any?, Any?>(
            IosWindowBackend.KEY_NODE_ID to drawn.nodeId,
            IosWindowBackend.KEY_PROCESS to processToken,
        )
        if (openedAsWindow) saved[IosWindowBackend.KEY_RESTORE_KEY] = drawn.restoreKey
        drawn.session?.userInfo = saved
        show(window, buildRootViewController(window, ensureHost(), drawn.nodeId))
    }

    private fun show(window: UIWindow, content: UIViewController) {
        window.rootViewController = content
        window.makeKeyAndVisible()
    }

    /** The content of [window] goes: its web views, its drag delegates and its composition. */
    private fun takeDown(window: UIWindow) {
        // The web views' native view slot is keyed by the window, so they go first.
        releaseWebViews(window.objcPtr().toLong())
        tearOffDelegates.remove(window)
        tabDropDelegates.remove(window)
        window.rootViewController = null
    }

    /** The scene of [window] disconnected. Its `Window` node and the node's state stay. */
    fun disconnected(window: UIWindow) {
        windowBackend?.disconnected(window)
        onlyScene.disconnected(window)
        if (fallbackWindow == window) fallbackWindow = null
        takeDown(window)
    }

    fun focusChanged(window: UIWindow, focused: Boolean) {
        windowBackend?.windowDrawing(window)?.focusChanged(focused)
    }

    /**
     * Starts the one frame driver of an application of several windows, once, when its first
     * scene connects. Each scene of such an application draws one `Window` node and serves no
     * frames of its own; the driver asks the Host once per frame, when the first of the scenes'
     * clocks ticks, on the main thread. With no `Window` node yet there is no clock, and the
     * driver answers the Host's requests directly, which is how the batch that puts the first
     * node in is asked for at all.
     */
    private fun startWindowFrames(host: ComposeRustHost) {
        if (windowFrames != null) return
        val manager = windowManager ?: return
        val requests = FrameRequests.global
        windowFrames = MainScope().launch {
            serveWindowFrames(
                host,
                manager,
                requests,
                alreadyServed = if (host.startedWith === requests) host.requestsBeforeStart else requests.counter.value,
            )
        }
    }

    private fun buildRootViewController(window: UIWindow, host: ComposeRustHost, windowNodeId: Int): UIViewController {
        val nativeViews = IosNativeViewWindow(window)
        val osMenus = IosOsMenuPresenter(window)
        // One scene of several draws its `Window` node and answers the driver from its frames.
        val frames = if (windowNodeId == 0) null else windowBackend?.windowFor(windowNodeId)?.frames
        if (windowNodeId != 0 && windowBackend?.supportsMultipleWindows == true) {
            val delegate = IosTearOffDragDelegate { windowNodeId }
            tearOffDelegates[window] = delegate
            val drops = IosTabDropDelegate({ windowNodeId }, { windowManager })
            tabDropDelegates[window] = drops
            window.addInteraction(UIDropInteraction(delegate = drops))
            window.addInteraction(UIDragInteraction(delegate = delegate))
        }
        val content = ComposeUIViewController(
            configure = {
                // The renderer stops the page above the keyboard itself and lifts a sheet's
                // surface by the same inset. Left on, Compose would also slide the whole
                // view up to keep the focused field clear, and everything would move twice.
                onFocusBehavior = androidx.compose.ui.uikit.OnFocusBehavior.DoNothing
            },
        ) {
            // The window's content is gone with its window: its views leave and it stops listening.
            androidx.compose.runtime.DisposableEffect(nativeViews) {
                onDispose { nativeViews.close() }
            }
            CompositionLocalProvider(
                LocalNativeViewWindow provides nativeViews,
                LocalOsMenuPresenter provides osMenus,
            ) {
                ServeWindowFrames(frames)
                ComposeRustContent(
                    host,
                    // The whole screen. Where the safe area is is the renderer's to decide:
                    // a bar that opens the tree grows up into the status bar and a navigation
                    // grows down into the home indicator, the way every application on the
                    // platform does, and whatever is left over is kept off the page there.
                    Modifier.fillMaxSize(),
                    windowNodeId = windowNodeId,
                )
                // The display link's ticks against the Host's frames, when asked, for the
                // window that serves the frames.
                if (windowNodeId == 0) IosFrameClockReport()
            }
        }
        return rendererRootViewController(content)
    }

    fun discardSessions(sessions: Set<*>) {
        val backend = windowBackend ?: return
        for (item in sessions) {
            val session = item as? UISceneSession ?: continue
            backend.windowForSession(session)?.closedBySystem()
        }
    }
}

/**
 * The UIKit application delegate: initializes the process-wide Host and routes multi-window
 * scene sessions to [RendererSceneDelegate].
 */
private class RendererAppDelegate : UIResponder, UIApplicationDelegateProtocol {
    @OverrideInit
    constructor() : super()

    companion object : UIResponderMeta(), UIApplicationDelegateProtocolMeta

    private var mainWindow: UIWindow? = null

    override fun window(): UIWindow? = mainWindow

    override fun setWindow(window: UIWindow?) {
        mainWindow = window
    }

    override fun application(
        application: UIApplication,
        didFinishLaunchingWithOptions: Map<Any?, *>?,
    ): Boolean {
        IosRendererSession.ensurePlatformConfigured()
        // When the Info.plist declares a scene manifest, UIKit connects the initial window
        // through RendererSceneDelegate instead of here. The manifest is asked for itself:
        // `supportsMultipleScenes` is false on an iPhone, which connects a scene all the same,
        // and a second window made here would draw the tree and serve its frames beside it.
        if (NSBundle.mainBundle.objectForInfoDictionaryKey("UIApplicationSceneManifest") != null) {
            IosRendererSession.ensureHost()
            return true
        }
        val window = UIWindow(frame = UIScreen.mainScreen.bounds)
        mainWindow = window
        IosRendererSession.launchedWith(window)
        return true
    }

    override fun application(
        application: UIApplication,
        configurationForConnectingSceneSession: UISceneSession,
        options: UISceneConnectionOptions,
    ): UISceneConfiguration {
        val config = UISceneConfiguration(
            name = "Default Configuration",
            sessionRole = configurationForConnectingSceneSession.role,
        )
        config.delegateClass = NSClassFromString(NSStringFromClass(RendererSceneDelegate))
        return config
    }

    override fun application(
        application: UIApplication,
        didDiscardSceneSessions: Set<*>,
    ) {
        IosRendererSession.discardSessions(didDiscardSceneSessions)
    }
}

/**
 * Scene delegate for one iOS/iPadOS `UIWindowScene`.
 *
 * Each scene mounts its own `UIWindow` and `ComposeUIViewController` over the process-wide
 * [ComposeRustHost], rendering only its `Window` node's subtree in multi-window mode.
 */
private class RendererSceneDelegate : UIResponder, UIWindowSceneDelegateProtocol {
    @OverrideInit
    constructor() : super()

    companion object : UIResponderMeta(), UIWindowSceneDelegateProtocolMeta

    private var sceneWindowHandle: UIWindow? = null

    override fun window(): UIWindow? = sceneWindowHandle

    override fun setWindow(window: UIWindow?) {
        sceneWindowHandle = window
    }

    override fun scene(
        scene: UIScene,
        willConnectToSession: UISceneSession,
        options: UISceneConnectionOptions,
    ) {
        val windowScene = scene as? UIWindowScene ?: return
        IosRendererSession.moveLaunchWindow(windowScene, willConnectToSession)?.let { launched ->
            sceneWindowHandle = launched
            return
        }
        val uiWindow = UIWindow(windowScene = windowScene)
        val activityInfo = options.userActivities
            .filterIsInstance<NSUserActivity>()
            .firstOrNull { it.activityType == IosWindowBackend.WINDOW_ACTIVITY_TYPE }
            ?.userInfo
        val sessionInfo = willConnectToSession.userInfo
        // A node id is taken with the token saved beside it, from the same place. A session
        // reconnected after the process died carries the dead process' id, which is not trusted:
        // the scene is matched by its restore key instead.
        val carriedFrom = if (activityInfo?.get(IosWindowBackend.KEY_NODE_ID) != null) activityInfo else sessionInfo
        val carriedId = (carriedFrom?.get(IosWindowBackend.KEY_NODE_ID) as? Number)?.toInt() ?: 0
        val carriedProcess = (carriedFrom?.get(IosWindowBackend.KEY_PROCESS) as? Number)?.toLong() ?: 0L
        // Only a scene opened as a further window carries a key, which may be empty. One of the
        // application itself carries none.
        val restoreKey = (activityInfo?.get(IosWindowBackend.KEY_RESTORE_KEY) as? String)
            ?: (sessionInfo?.get(IosWindowBackend.KEY_RESTORE_KEY) as? String)
        val drawn = IosRendererSession.connect(
            uiWindow,
            willConnectToSession,
            carriedWindowNodeId(carriedId, carriedProcess, IosRendererSession.processToken),
            restoreKey,
        )
        if (drawn) sceneWindowHandle = uiWindow
    }

    override fun sceneDidDisconnect(scene: UIScene) {
        sceneWindowHandle?.let { IosRendererSession.disconnected(it) }
        sceneWindowHandle = null
    }

    override fun sceneDidBecomeActive(scene: UIScene) {
        sceneWindowHandle?.let { IosRendererSession.focusChanged(it, true) }
    }

    override fun sceneWillResignActive(scene: UIScene) {
        sceneWindowHandle?.let { IosRendererSession.focusChanged(it, false) }
    }
}

/** The application's zoom level in the user defaults. */
private object UserDefaultsZoomLevel : dev.darkpyonix.composerust.runtime.ZoomLevelStore {
    private const val KEY = "ComposeRustZoomLevel"

    override fun load(): Int? {
        val defaults = platform.Foundation.NSUserDefaults.standardUserDefaults
        if (defaults.objectForKey(KEY) == null) return null
        return dev.darkpyonix.composerust.runtime.clampZoomLevel(defaults.integerForKey(KEY).toInt())
    }

    override fun save(level: Int) {
        platform.Foundation.NSUserDefaults.standardUserDefaults.setInteger(
            dev.darkpyonix.composerust.runtime.clampZoomLevel(level).toLong(),
            KEY,
        )
    }
}
