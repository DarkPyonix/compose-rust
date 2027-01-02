package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.FollowWindowTitle
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.UNNAMED_WINDOW
import dev.darkpyonix.composerust.runtime.WindowCaption
import dev.darkpyonix.composerust.runtime.WindowContent
import dev.darkpyonix.composerust.runtime.windowTitle
import dev.darkpyonix.composerust.ui.node.Asset
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.thisisthepy.compose.window.DockIcon
import org.thisisthepy.compose.window.TitleBarStyle
import org.thisisthepy.compose.window.WindowChrome
import org.thisisthepy.compose.window.WindowConfig
import org.thisisthepy.compose.window.X11Chrome

/**
 * Runs the renderer's Compose application. This is what `compose_rust_renderer_run` calls.
 *
 * The window is this renderer's own, and on this platform there is no alternative to compare
 * it with: Compose Multiplatform opens no window for Kotlin/Native on Linux, because it
 * publishes no Kotlin/Native target for Linux at all. What it has here is Skia and the
 * composition, which is the half that was worth keeping.
 *
 * Returns when the window closes.
 */
internal fun runRenderer(connection: () -> HostConnection): Int {
    // Asked for by a build that proves the executable shapes and wraps Korean with no ICU data
    // file beside it. A failure stops here, before a window, so the build sees it.
    if (runTextSelfCheckIfAsked() == false) return RendererApi.RUN_FAILED
    // `Dispatchers.Main` is the window's frame dispatcher, made here on the thread that will
    // draw the window. Installed first, before the Host starts and before any scene exists,
    // because Compose asks what Main is once and keeps the answer, and kotlinx.coroutines on
    // Linux would otherwise answer with a stand-in that throws at the first dispatch.
    val main = FrameDispatcher()
    installMainDispatcher(main)
    // Asked for by the build that proves the window draws in device pixels at every `Xft.dpi`
    // (`HiDpiCheck.kt`). It is the whole run: its window is the check's, not the application's,
    // so the application does not start after it.
    runFr82LinuxChecksIfAsked(main)?.let { passed -> return if (passed) RendererApi.RUN_OK else RendererApi.RUN_FAILED }
    // The notification daemon, over the session bus, before the Host starts: its first batch
    // may already post one. A press on a notification's body raises the window, which does
    // not exist yet, so it is found when the press arrives.
    var opened: LinuxWindow? = null
    var openedMany: LinuxWindowBackend? = null
    installLinuxReducedMotion()
    // The media players: GStreamer when the machine has it, and MPRIS for the media keys.
    installLinuxMedia()
    // Linux has no system AVIF decoder, so the one the renderer carries reads AVIF.
    dev.darkpyonix.composerust.ui.node.installNativeAvif()
    // Web content, in a renderer built with it: WebKitGTK is opened at the first `WebView`
    // node, never before.
    installWebViews(linuxApplicationIdentity())
    // The interface face, before the Host starts: every piece of text drawn after this reads
    // it. The desktop's own face where it has one (Adwaita Sans or Cantarell on GNOME, Noto
    // Sans on KDE), rather than the toolkit's generic family, which is Noto Sans or DejaVu Sans
    // whatever the desktop is.
    dev.darkpyonix.composerust.design.installPlatformUiFamily()
    Notifications.platform = DBusNotifications(
        open = { PosixBusConnection.open() },
        bringToFront = { opened?.raise() ?: openedMany?.raiseAny() },
        applicationName = PosixBusConnection.applicationName(),
    )
    // Started before there is a window, because what the window should look like is in the first
    // batch and a window cannot be told afterwards: how big it is and what it is called are
    // settled when it is made. Started on this thread, which is the one every later call to it is
    // made from and the one the frames are drawn on.
    // Files let go over the window go to the node under them. Set before the Host starts, because
    // its first batch may already contain a drop target.
    dev.darkpyonix.composerust.ui.node.platformFileDrop = { modifier, node, dispatcher ->
        modifier.nativeFileDrop(node, dispatcher)
    }
    // A box that draws its own text and asked for input method text gets the input session.
    dev.darkpyonix.composerust.foundation.installBoxTextInputSession()
    // A code editor's text menu acts on its whole document.
    installPresentedEditorMenu()
    NativeViewPlatform.available = true
    val host = ComposeRustHost(connection())
    host.start()
    // Linux has no power saving setting every desktop shares to read, so the Host is told it
    // is unknown, once, before the first frame. A desktop window has no lifecycle to report.
    installLinuxPowerMode(host)

    // What the application asked for. A window that said nothing is listed under whatever this
    // renderer happens to be called, which is the library's name and not any application's, and a
    // measurement of zero means it did not ask.
    val asked = host.table.window
    if (asked?.mode == dev.darkpyonix.composerust.protocol.WindowMode.Windows) {
        return runWindows(host, main) { openedMany = it }
    }
    val window = LinuxWindow.open(linuxWindowConfig(asked, host.windowTitle()), main)
    if (window == null) {
        java.lang.System.err.println(
            "compose-rust: no X11 display, or no double buffered GLX visual on it. " +
                "Check DISPLAY, and that the machine has an X or XWayland server to talk to.",
        )
        host.shutdown()
        return RendererApi.RUN_FAILED
    }

    // The application's own tree, drawn by the same interpreter the native image path uses.
    // Nothing in it knows which of the two it is running on, which is the point.
    opened = window
    val iconAsset = asked?.icon ?: 0
    val windowIcon = DockIcon(
        lookup = { id -> (host.table.assets.asset(id) as? Asset.Raster)?.bitmap },
        apply = { picture -> window.setIcon(picture) },
    )
    if (iconAsset != 0) windowIcon.tryApply(iconAsset)
    // The bus is read on this thread every turn, because there is no other thread to read it
    // on and nothing else would notice a press arriving while the window is idle. The icon
    // asset may also arrive after the first batch, so it is checked until applied.
    // How often the Host was called against the window's clock, when asked. The window has no
    // synchronisation signal to count under a virtual display, so it is held to the clock it
    // should have there: a timer at the fallback rate.
    val clockReport = fallbackFrameClockReport()
    window.onTurn = {
        if (iconAsset != 0 && !windowIcon.applied) windowIcon.tryApply(iconAsset)
        host.table.notifications.pump()
        clockReport?.poll()
    }
    val caption = linuxWindowCaption(asked?.chrome, window.x11.caption())
    window.setContent {
        FollowWindowTitle(host::windowTitle) { window.x11.setTitle(it) }
        CompositionLocalProvider(LocalNativeViewWindow provides window.nativeViewWindow) {
            WindowContent(host, caption = caption)
        }
    }
    try {
        window.run()
    } finally {
        host.shutdown()
    }
    return RendererApi.RUN_OK
}

/**
 * Runs an application of several windows: one X11 window for each `Window` node, kept
 * in step with the node table by the window manager, until the last one is gone under the
 * `Exit` policy, which is the default on this platform.
 *
 * The Host's frame requests are served here, once for the process: the first of all the
 * windows to draw is the frame clock, one `render_frame` is made, and the batch it returns is
 * applied to the one node table that every window's scene reads.
 */
private fun runWindows(
    host: ComposeRustHost,
    main: FrameDispatcher,
    opened: (LinuxWindowBackend) -> Unit,
): Int {
    val defaultIcon = host.table.window?.icon ?: 0
    val backend = LinuxWindowBackend(
        work = main,
        lookupIcon = { id -> (host.table.assets.asset(id) as? Asset.Raster)?.bitmap },
        defaultIcon = defaultIcon,
        windowContent = { config, window ->
            val caption = linuxWindowCaption(config.chrome, window.x11.caption())
            // Named rather than left as a bare lambda on its own line, which Kotlin would read
            // as a trailing lambda passed to the call above it.
            val content: @Composable () -> Unit = {
                CompositionLocalProvider(LocalNativeViewWindow provides window.nativeViewWindow) {
                    WindowContent(host, caption = caption, windowNodeId = config.nodeId)
                }
            }
            content
        },
    )
    opened(backend)
    val manager = WindowManager(host, backend, onExit = backend::requestExit, dropTargets = DropTargets.Registered)
    // A tab carrying a `TearOffKey` pulled out of its window becomes a window that follows the pointer.
    manager.tearOffDrag = manager.leaveWindowTearOff
    val frames = CoroutineScope(main + Job())
    try {
        manager.attach()
        val nodes = host.table.roots.count { host.table.node(it)?.widget == WidgetKind.Window }
        if (nodes > 0 && manager.openWindows.isEmpty()) {
            java.lang.System.err.println(
                "compose-rust: no X11 display, or no double buffered GLX visual on it. " +
                    "Check DISPLAY, and that the machine has an X or XWayland server to talk to.",
            )
            return RendererApi.RUN_FAILED
        }
        // Each window's Host frames against the clock it should have under a virtual display, a
        // 60 Hz timer, when asked. A report is started for a window the first turn it is open.
        val reporting = java.lang.System.getenv("DXC_REPORT_FRAMES") != null
        val clockReports = LinkedHashMap<PlatformWindow, FrameClockReport>()
        backend.onTurn = {
            host.table.notifications.pump()
            if (reporting) {
                for (open in manager.openPlatformWindows) {
                    clockReports.getOrPut(open) {
                        FrameClockReport(
                            window = clockReports.size + 1,
                            emit = { java.lang.System.err.println(it) },
                            clock = FrameClockReport.fallbackName(FrameClockReport.FALLBACK_HZ),
                            fallbackHz = FrameClockReport.FALLBACK_HZ,
                            frameKey = { open },
                        )
                    }
                }
                for (report in clockReports.values) report.poll()
            }
        }
        backend.onApplicationFocus = { host.table.notifications.windowFocusChanged(it) }
        frames.launch {
            // The shared driver, which also counts each Host frame under the window whose clock
            // answered it.
            serveWindowFrames(host, manager, alreadyServed = host.requestsBeforeStart)
        }
        backend.run()
    } finally {
        frames.cancel()
        manager.shutdown()
        backend.closeAll()
        host.shutdown()
    }
    return RendererApi.RUN_OK
}

/** What a window that did not say is opened at, in the units the scene measures in. */
private const val DEFAULT_WIDTH = 520
private const val DEFAULT_HEIGHT = 360

/** Maps the Host's chrome choice to the X11 window layer's chrome mode. */
internal fun linuxWindowChrome(chrome: Chrome?): WindowChrome = when (chrome) {
    Chrome.System -> WindowChrome.System
    Chrome.Modern, Chrome.FullSize, null -> WindowChrome.Modern
}

/** Maps the Host's title bar style to the X11 window layer's title bar style. */
internal fun linuxTitleBarStyle(titleBar: TitleBar?): TitleBarStyle = when (titleBar) {
    TitleBar.Simple -> TitleBarStyle.Simple
    TitleBar.Normal, null -> TitleBarStyle.Normal
}

/**
 * The window the application asked for, in the form the X11 layer opens one from.
 *
 * Everything the application can say about its window's size, chrome and title bar travels:
 * whether it may be resized and the smallest size it may be dragged to, as well as the size
 * it opens at and whether the window manager draws the frame or the scene draws the caption.
 * A window that said nothing opens at the default size, resizable, with no minimum, in modern
 * chrome with a normal title bar.
 */
internal fun linuxWindowConfig(
    asked: dev.darkpyonix.composerust.protocol.Window?,
    title: String = asked?.title.orEmpty().ifEmpty { UNNAMED_WINDOW },
): WindowConfig =
    WindowConfig(
        title = title,
        width = if (asked != null && asked.width > 0) asked.width else DEFAULT_WIDTH,
        height = if (asked != null && asked.height > 0) asked.height else DEFAULT_HEIGHT,
        minWidth = asked?.minWidth?.takeIf { it > 0 } ?: 0,
        minHeight = asked?.minHeight?.takeIf { it > 0 } ?: 0,
        resizable = asked?.resizable ?: true,
        chrome = linuxWindowChrome(asked?.chrome),
        titleBar = linuxTitleBarStyle(asked?.titleBar),
    )

/**
 * The caption strip the interpreter lays out around, from the X11 window's own caption
 * measurement and the application's chrome mode.
 *
 * System chrome leaves the frame to the window manager, so there is no strip for the scene.
 * Modern and full-size chrome carry the strip height and button metrics the X11 layer
 * resolved for the title bar mode, with `fullSize` set when content starts at the top edge.
 */
internal fun linuxWindowCaption(
    chrome: Chrome?,
    strip: org.thisisthepy.compose.window.WindowCaption,
): WindowCaption {
    if (chrome == Chrome.System || strip.height <= 0f) return WindowCaption.None
    return WindowCaption(
        height = strip.height.dp,
        buttonsWidth = strip.buttonsWidth.dp,
        buttonsAtStart = strip.buttonsAtStart,
        fullSize = chrome == Chrome.FullSize,
    )
}

/** Pure caption computation from a Host window description, for tests without a display server. */
internal fun linuxWindowCaption(
    asked: dev.darkpyonix.composerust.protocol.Window?,
    fullscreen: Boolean = false,
): WindowCaption = linuxWindowCaption(
    chrome = asked?.chrome,
    strip = X11Chrome.caption(linuxWindowConfig(asked), fullscreen),
)

/**
 * Wires both reduced-motion hooks to the Linux desktop query.
 *
 * The full setting query runs at startup and whenever focus returns, and caches its answer so
 * the boolean hook read during composition and press feedback does not spawn a subprocess on
 * every render.
 */
internal fun installLinuxReducedMotion(
    ask: () -> dev.darkpyonix.composerust.protocol.ReducedMotion = ::askLinuxForMotion,
) {
    var cached: dev.darkpyonix.composerust.protocol.ReducedMotion? = null
    dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting = {
        ask().also { cached = it }
    }
    dev.darkpyonix.composerust.ui.node.platformReducedMotion = {
        val current = cached ?: ask().also { cached = it }
        current == dev.darkpyonix.composerust.protocol.ReducedMotion.On
    }
}

/**
 * What the desktop says about reducing motion: KDE's animation speed factor, where zero is
 * no animation, in a KDE session, and GNOME's `enable-animations` otherwise, which is the
 * same question the other way round. Unknown where neither can be asked.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun askLinuxForMotion(): dev.darkpyonix.composerust.protocol.ReducedMotion {
    val kde = platform.posix.getenv("XDG_CURRENT_DESKTOP")?.toKString()
        .orEmpty().contains("KDE", ignoreCase = true)
    if (kde) {
        val factor = runQuery("kreadconfig5 --group KDE --key AnimationDurationFactor 2>/dev/null")
            ?.trim()?.toDoubleOrNull()
        if (factor != null) {
            return if (factor == 0.0) dev.darkpyonix.composerust.protocol.ReducedMotion.On
            else dev.darkpyonix.composerust.protocol.ReducedMotion.Off
        }
    }
    return when (runQuery("gsettings get org.gnome.desktop.interface enable-animations 2>/dev/null")?.trim()) {
        "false" -> dev.darkpyonix.composerust.protocol.ReducedMotion.On
        "true" -> dev.darkpyonix.composerust.protocol.ReducedMotion.Off
        else -> dev.darkpyonix.composerust.protocol.ReducedMotion.Unknown
    }
}

/** The first line a shell command prints, or null where it could not be run. */
@OptIn(ExperimentalForeignApi::class)
private fun runQuery(command: String): String? {
    val pipe = platform.posix.popen(command, "r") ?: return null
    try {
        memScoped {
            val buffer = allocArray<ByteVar>(256)
            val line = platform.posix.fgets(buffer, 256, pipe) ?: return null
            return line.toKString()
        }
    } finally {
        platform.posix.pclose(pipe)
    }
}

/**
 * Tells the Host the power mode, which on Linux is always `Unknown`: no setting is shared by
 * every desktop and distribution, so there is nothing that could be read the same way
 * everywhere.
 */
internal fun installLinuxPowerMode(host: ComposeRustHost) {
    host.reportPowerMode(dev.darkpyonix.composerust.protocol.PowerMode.Unknown)
}

/** What a window sets up before its first frame, as far as a picture without one needs it. */
internal fun prepareOffscreen() {
    dev.darkpyonix.composerust.ui.node.installNativeAvif()
    dev.darkpyonix.composerust.design.installPlatformUiFamily()
}
