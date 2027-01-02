// Asking the platform to draw the text context menu is behind a flag while it is being
// finished upstream. It is read here and nowhere else, and pinned to Compose 1.13.0-rc01: a
// version that settles the question removes the flag and fails this file rather than
// quietly going back to a menu Compose drew.
@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.ComposeFoundationFlags
import java.lang.System
import dev.darkpyonix.composerust.runtime.WindowContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.FollowWindowTitle
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.windowTitle
import dev.darkpyonix.composerust.runtime.WindowCaption
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.semantics.getOrNull
import dev.darkpyonix.composerust.protocol.SemanticsRole
import dev.darkpyonix.composerust.runtime.LocalSystemDarkObserver
import dev.darkpyonix.composerust.runtime.LocalWindowShowsDesktop
import dev.darkpyonix.composerust.runtime.asksForWindowMaterial
import dev.darkpyonix.composerust.ui.DeclaredRole
import dev.darkpyonix.composerust.foundation.MacosOsMenuLoop
import dev.darkpyonix.composerust.foundation.ProvideOsMenu
import dev.darkpyonix.composerust.ui.node.Asset
import kotlinx.coroutines.delay
import org.thisisthepy.compose.window.DockIcon
import org.thisisthepy.compose.window.ElementRole
import org.thisisthepy.compose.window.SystemDarkMonitor
import org.thisisthepy.compose.window.contentMinimum
import org.thisisthepy.compose.window.macos.DeclaredElementRoles
import org.thisisthepy.compose.window.macos.MacosApplicationLoop
import org.thisisthepy.compose.window.macos.MacosWindow
import org.thisisthepy.compose.window.macos.observeSystemAppearance
import org.thisisthepy.compose.window.macos.systemIsDark
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import platform.AppKit.NSApplication
import platform.AppKit.NSApplicationActivationPolicy
import platform.AppKit.NSWindow
import platform.AppKit.NSWindowWillCloseNotification
import platform.AppKit.NSWindowStyleMaskResizable
import platform.AppKit.NSWorkspace
import platform.AppKit.accessibilityDisplayShouldReduceMotion
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSTimer
import platform.Foundation.NSUserDefaults
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.Window
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ZoomLevelStore
import dev.darkpyonix.composerust.runtime.clampZoomLevel

/**
 * Runs the renderer's Compose application. This is what `compose_rust_renderer_run`
 * calls.
 *
 * The window is this renderer's own. Compose opens one for this platform and it draws
 * correctly, but nothing it opens says what is in it: a reader is given the three title
 * bar buttons and the title, and every control the application drew is invisible to it.
 *
 * Returns when the application stops, which is when the window closes.
 */
internal fun runRenderer(connection: () -> HostConnection): Int {
    // Asked for by a build that proves the executable shapes and wraps Korean with no ICU data
    // file beside it. A failure stops here, before a window, so the build sees it.
    if (runTextSelfCheckIfAsked() == false) return RendererApi.RUN_FAILED
    // Before anything that lasts is allocated, so the heap never reaches the room the
    // default would have given it.
    configureRendererHeap()
    // This renderer's windows have a place for the Host's platform views, so a batch that
    // attaches one is not refused.
    dev.darkpyonix.composerust.foundation.NativeViewPlatform.available = true
    // Web content goes in the same slot, in a renderer built with it. Nothing of WebKit is
    // touched until the first `WebView` node asks for a view.
    installWebViews()
    val application = NSApplication.sharedApplication()
    // An executable that is not inside a bundle is not, by default, something the system
    // will put in front of anything else: it has no place in the dock and cannot take the
    // keyboard. Said before the window is made, because what kind of application this is
    // decides what its windows are allowed to be sent.
    application.setActivationPolicy(
        NSApplicationActivationPolicy.NSApplicationActivationPolicyRegular,
    )

    // Started before there is a window, because what the window should look like is in
    // the first batch and a window cannot be told afterwards: how big it is and what it
    // is called are settled when it is made.
    // The menu a selection offers, drawn by the system rather than by Compose.
    //
    // On, because the new path is the one with a place to say what the menu is: a text
    // field or selection asks `LocalTextContextMenuDropdownProvider`, and the Compose this
    // links answers it on this platform with an `NSMenu` holding Compose's own items. The
    // old path has no such place here and draws a menu of its own, which came up beside
    // the one the window put up, two menus for one click. The window puts up none now,
    // so the one that appears is the system's, the same one the native image shows.
    ComposeFoundationFlags.isNewContextMenuEnabled = true

    // The interface face, before the Host starts: every piece of text drawn after this reads
    // it. SF taken by name, so its tracking and its optical size are applied as CoreText
    // applies them, rather than the toolkit's generic family, which is SF untracked.
    dev.darkpyonix.composerust.design.installPlatformUiFamily()
    installMacosDeclaredElementRoles()
    installMacosReducedMotion()
    // AVIF through ImageIO, and through the decoder the renderer carries where this macOS is
    // older than ImageIO's AVIF support.
    dev.darkpyonix.composerust.ui.node.installAppleAvif()
    dev.darkpyonix.composerust.ui.node.installNativeAvif()
    installMacosZoomLevelStore()
    // A box that draws its own text and asked for input method text gets the input session.
    dev.darkpyonix.composerust.foundation.installBoxTextInputSession()
    // A code editor's text menu acts on its whole document.
    installPresentedEditorMenu()
    // The notification centre, before the Host exists: the Host's first batch may already
    // post one. A press on the body brings this application to the front and its window
    // back from the Dock, which is what the platform does for an application it launches.
    // The media players: AVPlayer, the menu bar's Now Playing and the media keys.
    // Nothing pauses them when the application is hidden: a desktop player goes on playing.
    dev.darkpyonix.composerust.ui.platform.installAppleMedia(ios = false)
    Notifications.platform = AppleNotifications(
        withdrawAtExit = true,
        bringToFront = {
            application.activateIgnoringOtherApps(true)
            application.windows.forEach { (it as? NSWindow)?.deminiaturize(null) }
        },
    )
    // Files let go over a window go to the node under them. Set before the Host starts, because
    // its first batch may already contain a drop target.
    dev.darkpyonix.composerust.ui.node.platformFileDrop = { modifier, node, dispatcher ->
        modifier.nativeFileDrop(node, dispatcher)
    }
    // The file dialogs, before the Host exists for the same reason: the node table takes the
    // platform when it is made, and the first batch may already ask for one. The windows they
    // attach to are handed in once they exist.
    val fileDialogs = MacosFileDialogPlatform()
    FileDialogs.platform = fileDialogs
    val host = ComposeRustHost(connection())
    fileDialogs.nodeWindow = { id -> host.table.fileDialogs.windowResolver(id) }
    host.table.assets.iconSide = DOCK_ICON_SIDE
    // The first batch brings the application's icon, which is made smaller as it arrives, and no
    // window is open yet.
    dev.darkpyonix.composerust.ui.connectGraphics()
    host.start()
    // Low Power Mode, before the first frame and on every change. A desktop window has no
    // lifecycle to report: being minimised or covered is the window's state, not a stop.
    ApplePowerModeReporter(host).install()
    // A quit from the Dock, a logout or the application menu makes `run` below return, so what
    // the renderer and the application do after the loop is done.
    MacosApplicationLoop.install()
    // What the application asked for. A window that said nothing is listed under whatever
    // this renderer happens to be called, which is the library's name and not any
    // application's, and a measurement of zero means it did not ask.
    val asked = host.table.window
    // Several windows in one process: the Host's `Window` nodes are the windows, and
    // everything below is the single window's path, which stays as it was.
    if (asked?.mode == WindowMode.Windows) return runWindows(application, host, asked)
    // Whether the system is dark, now and as it changes. Held here so the first answer is the
    // real one and the window is not drawn light and corrected a moment later.
    var requestFrame: () -> Unit = {}
    val dark = mutableStateOf(systemIsDark())
    val appearance = SystemDarkMonitor(
        read = ::systemIsDark,
        requestFrame = { requestFrame() },
        onChange = { dark.value = it },
    )
    observeSystemAppearance(appearance::refresh)
    val window = singleMacosWindow(host)
    requestFrame = window::requestFrame
    // The window's appearance is the theme's scheme, not the system's: the material behind
    // the scene is drawn in it. Given before the first frame from the theme the first batch
    // set, and again below whenever the application changes it.
    val appearanceFollower = WindowAppearanceFollower(window.window)
    appearanceFollower.follow(host.table.theme)
    // The one window is where a dialog on node 0, the implicit window, is shown.
    fileDialogs.rootWindow = { window.window }
    // The fork's window runs the scene's coroutines (the frame requests below among them, and
    // every delay) only inside a frame, and an idle window is not drawn. A request a Host
    // worker makes would wait for a frame nobody asks for, so each one is turned into a
    // redraw on the main thread, which is where AppKit wants `needsDisplay` set.
    @OptIn(DelicateCoroutinesApi::class)
    GlobalScope.launch(Dispatchers.Default) {
        FrameRequests.global.counter.collect {
            NSOperationQueue.mainQueue.addOperationWithBlock { window.requestFrame() }
        }
    }
    val dockIcon = DockIcon(
        lookup = { id -> (host.table.assets.asset(id) as? Asset.Raster)?.icon },
        apply = { picture -> applyDockIcon(picture) },
    )
    val iconAsset = asked?.icon ?: 0
    val cursorBlink = System.getenv("DXC_CURSOR_BLINK")?.let { it != "0" }
        ?: !IdleSoakSetting.requested()
    window.leaveRightClickMenuToCompose()
    val nativeViews = MacosNativeViewWindow(window)
    // The window's entry menus are `NSMenu`s, put up between its frames.
    val osMenu = MacosOsMenuLoop({ window.window }, window::requestFrame)
    // Before the content is set, which is when the first frame is drawn.
    val opening = OpeningFrame(window)
    window.setRendererContent {
        CompositionLocalProvider(
            dev.darkpyonix.composerust.foundation.LocalNativeViewWindow provides nativeViews,
            LocalCursorBlinkEnabled provides cursorBlink,
            LocalSystemDarkObserver provides { dark.value },
            dev.darkpyonix.composerust.runtime.LocalWindowDrag provides {
            beginMacosWindowDrag(window.window)
        },
        ) {
            // A theme the application sends later moves the window's appearance with it.
            // Read as a snapshot rather than in composition, so a new theme does not
            // recompose this scope as well as everything that resolves it.
            LaunchedEffect(Unit) {
                snapshotFlow { host.table.theme }.collect { appearanceFollower.follow(it) }
            }
            FollowWindowTitle(host::windowTitle) { window.window.setTitle(it) }
            // The asset arrives a little after the first batch names it, so it is looked for
            // until it is there.
            if (iconAsset != 0) {
                LaunchedEffect(Unit) {
                    while (!dockIcon.tryApply(iconAsset)) delay(100)
                }
            }
            // A parity scene's Compose twin, drawn in place of the Host's tree so the two are
            // measured in the same window with the same harness.
            val twin = parityTwinContent()
            if (twin != null) {
                twin()
            } else {
                val strip = window.caption.value
                ProvideOsMenu(osMenu.presenter) {
                    WindowContent(
                        host,
                        caption = WindowCaption(
                            height = strip.height,
                            buttonsWidth = strip.buttonsWidth,
                            buttonsAtStart = strip.buttonsAtStart,
                            insetTop = strip.insetTop,
                            cornerRadius = strip.cornerRadius,
                            plainHeight = strip.plainHeight,
                            fullSize = asked?.chrome == Chrome.FullSize,
                        ),
                    )
                }
            }
        }
    }
    window.routeFileDrops { 0 }
    configureSingleMacosWindow(window, asked)

    // How far the start got, in the words the native image's window uses. The scene was
    // made with the window, but its size and density are the screen's, which are known only
    // now that the window is on one. The frame is the window's to report, and the first one
    // was drawn as the content was set: that is the frame the report names.
    reportWindowStart(window, opening)
    val reported = window.onFrameDrawn
    window.onFrameDrawn = { width, height ->
        reported?.invoke(width, height)
        // A caret going on or off is not activity: a focused field would hold the trim off for ever.
        if (!window.frameWasCaretBlink) rendererIdleTrimmer.noteActivity()
    }
    startSingleWindowTurns(window, osMenu)
    // How often the display refreshed against how often the Host was called, when asked.
    MacosFrameClockReport.startFor(window.window)
    // The made-up input of a parity run, when `DXC_SYNTH` asks for it.
    startParityRun(window)
    // The allocation, recomposition and phase measurement of a parity scene, when
    // `DXC_PARITY_SCENE` asks for one.
    startSceneMeasurement(window)

    endLoopWhenClosed(window.window)
    application.activateIgnoringOtherApps(true)
    // Returns with the windows off the screen: the process may go on after `launch` returns.
    MacosApplicationLoop.run()
    // What this application posted is taken back: a notification left behind would point at work
    // no process knows about.
    host.table.notifications.shutdown()
    return 0
}

/** The single window is the application: the loop ends when [window] closes. */
internal fun endLoopWhenClosed(window: NSWindow) {
    NSNotificationCenter.defaultCenter.addObserverForName(
        name = NSWindowWillCloseNotification,
        `object` = window,
        queue = null,
    ) { _ -> MacosApplicationLoop.end() }
}

/** How often the single-window scene takes a turn on the main run loop. */
private const val SINGLE_WINDOW_TURN_SECONDS = 1.0 / 60.0

/**
 * Connects the Host's declared semantics roles ([DeclaredRole]) to the macOS window's
 * accessibility bridge ([DeclaredElementRoles]) so that roles Compose has no enum for
 * (group, list, tab list, tree, menu, navigation, etc.) reach NSAccessibility as their
 * platform roles rather than falling back to `AXStaticText`.
 */
internal fun installMacosDeclaredElementRoles() {
    DeclaredElementRoles.of = { config ->
        when (config.getOrNull(DeclaredRole)) {
            SemanticsRole.TabList -> ElementRole.TAB_GROUP
            SemanticsRole.Tree -> ElementRole.OUTLINE
            SemanticsRole.TreeItem -> ElementRole.OUTLINE_ROW
            SemanticsRole.Menu -> ElementRole.MENU
            SemanticsRole.MenuItem -> ElementRole.MENU_ITEM
            SemanticsRole.TextBox -> ElementRole.FIELD
            SemanticsRole.Heading -> ElementRole.HEADING
            SemanticsRole.Navigation -> ElementRole.NAVIGATION
            SemanticsRole.List -> ElementRole.LIST
            SemanticsRole.ListItem -> ElementRole.LIST_ITEM
            SemanticsRole.Group -> ElementRole.GROUP
            SemanticsRole.ComboBox -> ElementRole.COMBO_BOX
            SemanticsRole.ListBox -> ElementRole.LIST
            SemanticsRole.Option -> ElementRole.LIST_ITEM
            else -> null
        }
    }
}

/**
 * Starts the run-loop turns for the single-window Kotlin/Native macOS path.
 *
 * The window hands its scene the input it hears from its own event handlers, so input needs
 * no turn. The scene's own work does: the coroutines its dispatcher holds and the frames an
 * animation or a state change asks for run only in a turn or a draw, and nothing asks AppKit
 * to draw when such work is waiting. `NSApplication.run()` never calls `pumpHost` on its own,
 * so a timer on the main run loop (in the common modes, so it also runs during a live resize
 * or menu tracking) takes one turn per frame.
 *
 * Accessibility is the window's own business. A frame its display's clock draws describes
 * what changed once, and only while a reader listens: VoiceOver is on, or a client (VoiceOver, `System Events`, an
 * `AXUIElement`) has asked the window for its children, which turns listening on and
 * describes the tree before answering. Nothing here turns listening on, so a window nobody
 * reads describes nothing, and nothing describes again after a draw, so a frame is
 * described at most once. The one exception is a check that asks for a reader from the start
 * ([readerFromTheStart]), on a machine where no outside reader is allowed to ask.
 *
 * [osMenu] is told after every frame and every turn, so an entry menu the content asked for
 * goes up right after the frame that asked, never from inside it.
 */
internal fun startSingleWindowTurns(window: MacosWindow, osMenu: MacosOsMenuLoop? = null): NSTimer {
    if (readerFromTheStart) window.listenForReader()
    val previousOnFrameDrawn = window.onFrameDrawn
    window.onFrameDrawn = { width, height ->
        previousOnFrameDrawn?.invoke(width, height)
        osMenu?.afterFrame()
    }
    var turning = false
    val timer = NSTimer.timerWithTimeInterval(interval = SINGLE_WINDOW_TURN_SECONDS, repeats = true) { _: NSTimer? ->
        if (!turning) {
            turning = true
            try {
                window.pumpHost(0L)
            } finally {
                turning = false
            }
            // After the turn has returned: the menu goes up from a timer of its own.
            osMenu?.afterFrame()
        }
    }
    NSRunLoop.mainRunLoop.addTimer(timer, forMode = NSRunLoopCommonModes)
    return timer
}

/**
 * The one window of an application without `Window` nodes, as the Host's first batch asked for
 * it. The desktop is behind it only where something in the tree asked to be made of a material:
 * any other window is opaque, which costs the compositor less.
 */
internal fun singleMacosWindow(host: ComposeRustHost): MacosWindow {
    val asked = host.table.window
    // How the title bar is built, by the same decision the native image's window takes, so
    // both macOS renderers have the same corners and start the content at the same height.
    val chrome = MacosWindowChrome.of(
        chrome = asked?.chrome ?: Chrome.Modern,
        titleBar = asked?.titleBar ?: TitleBar.Normal,
    )
    return MacosWindow(
        name = host.windowTitle(),
        width = if (asked != null && asked.width > 0) asked.width else 520,
        height = if (asked != null && asked.height > 0) asked.height else 360,
        minimumSize = contentMinimum(asked?.minWidth ?: 0, asked?.minHeight ?: 0),
        chrome = org.thisisthepy.compose.window.macos.MacosWindowChrome(
            fullSizeContentView = chrome.fullSizeContentView,
            titlebarAppearsTransparent = chrome.titlebarAppearsTransparent,
            titleHidden = chrome.titleHidden,
            unifiedToolbar = chrome.unifiedToolbar,
        ),
        transparent = host.table.asksForWindowMaterial(host.roots),
    )
}

/**
 * Sets what [this] window draws, and tells it whether the desktop is behind the window. The
 * answer is read from the window as it was opened, never from what was asked for, so content
 * is not drawn for a desktop that does not show through.
 */
@Suppress("DEPRECATION")
internal fun MacosWindow.setRendererContent(content: @Composable () -> Unit) {
    initWindow()
    val showsDesktop = !window.opaque
    setContent {
        CompositionLocalProvider(LocalWindowShowsDesktop provides showsDesktop, content = content)
    }
}

/**
 * Sends the files dragged over [this] window to the node under them. [nodeId] is the `Window`
 * node the window draws now, 0 for a window on its own. Called once the content is set, which
 * is where the window's scene hooks its own event handler in; this one is chained after it.
 */
internal fun MacosWindow.routeFileDrops(nodeId: () -> Int) {
    val scene = onEvent
    onEvent = { event ->
        scene?.invoke(event)
        // What the Host answers with is drawn in the next frame, which nothing else asks for.
        if (routeFileDrop(nodeId(), event)) requestFrame()
    }
}

/**
 * Wires both reduced-motion hooks to macOS's accessibility setting.
 *
 * Reading `accessibilityDisplayShouldReduceMotion` is an in-process AppKit property lookup,
 * so both the setting reported to the Host and the boolean read during press feedback and
 * motion resolution follow the live system preference.
 */
internal fun installMacosReducedMotion(
    read: () -> Boolean = { NSWorkspace.sharedWorkspace.accessibilityDisplayShouldReduceMotion },
) {
    dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting = {
        if (read()) {
            dev.darkpyonix.composerust.protocol.ReducedMotion.On
        } else {
            dev.darkpyonix.composerust.protocol.ReducedMotion.Off
        }
    }
    dev.darkpyonix.composerust.ui.node.platformReducedMotion = {
        dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting() ==
            dev.darkpyonix.composerust.protocol.ReducedMotion.On
    }
}

/** Installs the `NSUserDefaults`-backed zoom level store for both single-window and multi-window runs. */
internal fun installMacosZoomLevelStore(
    store: () -> ZoomLevelStore = { UserDefaultsZoomLevel() },
) {
    dev.darkpyonix.composerust.runtime.platformZoomLevelStore = store
}

/** The application's zoom level in the user defaults. */
internal class UserDefaultsZoomLevel(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val key: String = KEY,
) : ZoomLevelStore {
    override fun load(): Int? {
        if (defaults.objectForKey(key) == null) return null
        return clampZoomLevel(defaults.integerForKey(key).toInt())
    }

    override fun save(level: Int) {
        defaults.setInteger(clampZoomLevel(level).toLong(), key)
    }

    companion object {
        internal const val KEY = "ComposeRustZoomLevel"
    }
}

/** Applies single-window configuration that `MacosWindow` does not take as a constructor parameter. */
internal fun configureSingleMacosWindow(window: MacosWindow, asked: Window?) {
    val resizable = asked?.resizable ?: true
    val native = window.window
    native.styleMask = if (resizable) {
        native.styleMask or NSWindowStyleMaskResizable
    } else {
        native.styleMask and NSWindowStyleMaskResizable.inv()
    }
}

/** What a window sets up before its first frame, as far as a picture without one needs it. */
internal fun prepareOffscreen() {
    dev.darkpyonix.composerust.ui.node.installAppleAvif()
    dev.darkpyonix.composerust.ui.node.installNativeAvif()
    dev.darkpyonix.composerust.design.installPlatformUiFamily()
}

/**
 * Whether a window counts as having a reader from its first frame, the way it does once a
 * reader has asked it something. For the accessibility checks on a CI runner, where no outside
 * reader is trusted to ask: `DXC_ACCESSIBILITY_READER`, read once when the renderer starts.
 * Without it nothing turns listening on but a reader's own question or VoiceOver.
 */
internal val readerFromTheStart: Boolean = System.getenv("DXC_ACCESSIBILITY_READER") != null
