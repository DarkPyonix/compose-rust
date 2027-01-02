@file:JvmName("AppKitWindow")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.framePhaseFrameDone
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhase
import dev.darkpyonix.composerust.runtime.framePhasePresent
import dev.darkpyonix.composerust.runtime.framePhaseWindowTick
import androidx.compose.foundation.background
import org.thisisthepy.compose.window.graalvm.windows.Win32Frames
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import dev.darkpyonix.composerust.runtime.asksForWindowMaterial
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.TitleBar
import androidx.compose.ui.scene.ComposeScene
import dev.darkpyonix.composerust.ui.SceneFrames
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.thisisthepy.compose.window.AccessibleAction
import org.thisisthepy.compose.window.DockIcon
import org.thisisthepy.compose.window.FrameClock
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.contentMinimum
import org.thisisthepy.compose.window.graalvm.macos.AppKitUpcallSlots
import org.thisisthepy.compose.window.graalvm.macos.NativeWindow
import org.thisisthepy.compose.window.graalvm.macos.resizeSoakState
import org.thisisthepy.compose.window.graalvm.macos.configureNativeWindow
import org.thisisthepy.compose.window.graalvm.macos.describeTo
import org.thisisthepy.compose.window.graalvm.macos.forgetFrameCallback
import org.thisisthepy.compose.window.graalvm.macos.frameTimeNanos
import org.thisisthepy.compose.window.graalvm.macos.installApplicationMenu
import org.thisisthepy.compose.window.graalvm.macos.isWindowClosed
import org.thisisthepy.compose.window.graalvm.macos.measureTitleBar
import org.graalvm.nativeimage.c.function.CFunction
import org.thisisthepy.compose.window.graalvm.macos.configureNativeWindowChrome
import org.thisisthepy.compose.window.graalvm.macos.showContextMenu
import org.thisisthepy.compose.window.graalvm.macos.openNativeWindow
import org.thisisthepy.compose.window.graalvm.macos.pumpWindowEvents
import org.thisisthepy.compose.window.graalvm.macos.readDroppedPaths
import org.thisisthepy.compose.window.graalvm.macos.registerFrameCallback
import org.thisisthepy.compose.window.graalvm.macos.setAppearanceCode
import org.thisisthepy.compose.window.graalvm.macos.setApplicationIcon
import org.thisisthepy.compose.window.graalvm.macos.setPointerShape
import org.thisisthepy.compose.window.graalvm.macos.setTitle
import org.thisisthepy.compose.window.graalvm.macos.setTitleBarHeight
import org.thisisthepy.compose.window.graalvm.macos.ACCESSIBILITY_ACTION_EVENT
import org.thisisthepy.compose.window.graalvm.macos.takeAccessibilityArgument

// A window that is ours, drawn into with Skia and with no toolkit in between.
//
// The window itself, its C and the calls that reach it are the Compose fork's
// `extended/window/graalvm/graalvm-macos` module. What is here is the Compose half: the
// scene the window is drawn from, the events it hears handed to that scene, and the loop.
//
// The scene this drives is Compose's own, reached through an interface the library marks
// as being for its own modules. There is no other way in: the supported entry builds a
// toolkit window, and a toolkit window is the thing being removed. Kept to the window
// files and pinned to the version in the module file, which is what the rule about
// unstable APIs asks for. A Compose upgrade changes these files or it changes nothing.

@CFunction("dxc_appkit_window_focused")
private external fun appKitWindowFocused(window: org.graalvm.word.Pointer?): Int

@CFunction("dxc_appkit_process_footprint_mb")
private external fun appKitProcessFootprintMb(): Int

@CFunction("dxc_appkit_process_resident_mb")
private external fun appKitProcessResidentMb(): Int

@CFunction("dxc_appkit_metal_allocated_mb")
private external fun appKitMetalAllocatedMb(device: org.graalvm.word.Pointer?): Int

@CFunction("dxc_appkit_footprint_breakdown")
private external fun appKitFootprintBreakdown(elapsedSeconds: Int, isEnd: Int)

private fun NativeWindow.isKeyAndActive(): Boolean =
    appKitWindowFocused(org.graalvm.word.WordFactory.pointer(window)) != 0

private fun NativeWindow.metalAllocatedMb(): Int =
    appKitMetalAllocatedMb(org.graalvm.word.WordFactory.pointer(device))

/**
 * The strip of the window the title bar occupies and the room its three buttons take, in the
 * form the renderer's content is laid out around.
 */
internal fun NativeWindow.captionStrip(chrome: MacosWindowChrome): dev.darkpyonix.composerust.runtime.WindowCaption? {
    val bar = measureTitleBar()
    return macosWindowCaption(
        chrome = chrome,
        windowHeight = bar.windowHeight.toDouble(),
        contentLayoutHeight = bar.contentLayoutHeight.toDouble(),
        closeMinX = bar.closeMinX?.toDouble(),
        zoomMaxX = bar.zoomMaxX?.toDouble(),
        cornerRadius = bar.cornerRadius?.toDouble(),
        plainHeight = bar.plainHeight?.toDouble(),
    )
}

/** Hands the window the title bar [chrome] describes, before the window is made. */
private fun chromeForNextWindow(chrome: MacosWindowChrome) = configureNativeWindowChrome(
    fullSizeContentView = chrome.fullSizeContentView,
    titlebarAppearsTransparent = chrome.titlebarAppearsTransparent,
    titleHidden = chrome.titleHidden,
    unifiedToolbar = chrome.unifiedToolbar,
)

/**
 * Draws the application into a window of our own, and holds it there until it is closed.
 *
 * A scene that Compose composed, painted by Skia into a drawable AppKit gave us, reaching
 * the screen with no toolkit anywhere between. This is the window every macOS run opens:
 * it is made from what the application asked for in its first batch, takes its title bar
 * from the system, and hears the input method and the screen reader through AppKit's own
 * protocols.
 *
 * [autoExitMillis] closes the window by itself after that long, for runs that nobody
 * watches.
 */
internal fun runAppKitWindow(autoExitMillis: Long? = null) {
    installNativeWindowHooks()
    // The Host is started before there is a window, because what the window should look
    // like is in its first batch and a window cannot be told afterwards. Started on this
    // thread, which is the one every later call to it is made from: the boundary is a
    // direct call on one thread and the Host keeps its state there.
    // The window places platform views (a `WebView` node's among them) through the fork's
    // slots, so a view is not refused as unsupported. Said before the Host starts, because its
    // first batch can already ask for one.
    dev.darkpyonix.composerust.foundation.NativeViewPlatform.available = true
    val host = dev.darkpyonix.composerust.runtime.ComposeRustHost(NativeHostConnection())
    host.table.assets.iconSide = DOCK_ICON_SIDE
    // The first batch brings the application's icon, which is made smaller as it arrives, and no
    // window is open yet.
    dev.darkpyonix.composerust.ui.connectGraphics()
    host.start()
    var exitRequested = false
    // Asked for as the session attaches, before there is a window, and again whenever the
    // application changes it.
    var titleBarHeight: Float? = null
    var titleBarHeightChanged: (() -> Unit)? = null
    val singleWindow = SingleWindowSession(
        host,
        onExit = { exitRequested = true },
        onTitleBarHeight = { height ->
            titleBarHeight = height
            titleBarHeightChanged?.invoke()
        },
    )
    singleWindow.attach()
    val asked = host.table.window
    val options = nativeWindowOptions(singleWindow, backdropSupported = true)
    val backdrop = options.backdrop
    val minimum = contentMinimum(options.minWidth, options.minHeight)
    configureNativeWindow(
        resizable = options.resizable,
        minWidth = minimum?.first?.toInt() ?: 0,
        minHeight = minimum?.second?.toInt() ?: 0,
        systemChrome = options.systemChrome,
        backdrop = backdrop,
    )
    val chrome = MacosWindowChrome.of(
        chrome = asked?.chrome ?: Chrome.Modern,
        titleBar = asked?.titleBar ?: TitleBar.Normal,
    )
    chromeForNextWindow(chrome)
    val window = openNativeWindow(options.title, options.width, options.height)
    if (window == null) {
        System.err.println("compose-rust: this machine has no Metal device")
        singleWindow.shutdown()
        host.shutdown()
        return
    }
    // The window's appearance is the theme's scheme, not the system's: the material behind
    // the scene is drawn in it. Given before the first frame from the theme the first batch
    // set, and again in the scene below whenever the application changes it.
    // The window's platform view slot: views are made against its slot root NSView and placed
    // above the scene by the fork's AppKit native views.
    val nativeViews = GraalNativeViewWindow(
        slots = { window.nativeViews },
        parentKind = dev.darkpyonix.composerust.protocol.NativeViewWire.PARENT_APPKIT,
        measuredScale = { window.measure().scale },
    )
    val appearance = WindowSchemeFollower { scheme -> window.setAppearanceCode(windowAppearanceCode(scheme)) }
    appearance.follow(host.table.theme)
    // Before the title bar is measured, so the first frame is laid out around the asked height.
    titleBarHeight?.let(window::setTitleBarHeight)
    val context = org.jetbrains.skia.DirectContext.makeMetal(window.device, window.queue)
    // A smaller Skia resource cache, for a soak that measures how much of what it holds is
    // that cache, and capped at 16 MB by default so blur scratch textures do not accumulate
    // toward Skia's 256 MB default.
    context.resourceCacheLimit =
        (System.getenv("DXC_SKIA_CACHE_MB")?.toLongOrNull() ?: 16L) * 1048576L
    val soak = if (System.getenv("DXC_RESIZE_SOAK") != null) SoakHeapReport(context) else null
    val idleSoak = System.getenv("DXC_IDLE_SOAK_SECONDS")?.toIntOrNull()?.takeIf { it > 0 }?.let {
        IdleSoakReport(window, context, it)
    }
    val measured = window.measure()
    WindowStartReport.windowOpened(measured.width, measured.height, measured.scale)

    val report = System.getenv("DXC_REPORT_INPUT") != null
    // Held rather than measured once. The window is resizable, and everything that reads
    // a size reads this: the scene, the render target, and what the scene is told about
    // the window it is in.
    var size = androidx.compose.ui.unit.IntSize(measured.width, measured.height)
    // The strip the title bar takes, which the bar at the top of the application's tree is
    // laid out around. Measured again whenever the window changes size, because entering
    // full screen removes the bar and leaving it brings it back.
    val caption = androidx.compose.runtime.mutableStateOf(
        window.captionStrip(chrome) ?: dev.darkpyonix.composerust.runtime.WindowCaption.None,
    )
    titleBarHeightChanged = {
        window.setTitleBarHeight(titleBarHeight)
        window.captionStrip(chrome)?.let { caption.value = it }
    }
    val textInput = NativeTextInput()
    val synthetic = System.getenv("DXC_SYNTH")?.let { SyntheticInput(it) }
    val sceneThread = Thread.currentThread()
    val semantics = NativeSemantics(AccessibilityReport.forWindow { Thread.currentThread() === sceneThread }) { elements ->
        if (report) {
            System.err.println("compose-rust: the window has ${elements.size} things to say")
        }
        synthetic?.noteElements(elements)
        window.describeTo(elements)
    }
    // Kept rather than left to the scene. What a scene picks for itself is the toolkit's
    // queue, and the Host this renderer talks to is on this thread and invisible from
    // there: a list asking for the rows it is about to show asked from a thread with no
    // Host and was told nothing had been initialised.
    val work = FrameDispatcher()
    val windowFocused = androidx.compose.runtime.mutableStateOf(true)
    // The modifier keys held, which the scene's WindowInfo reports.
    val modifiers = WindowModifiers()
    // macOS has no system text size of its own, so the font scale stays 1. The display scale
    // is followed: a window moved between a 1x and a 2x screen changes it without resizing.
    val backingScale = WindowBackingScale(measured.scale, WindowTextScale(1f))
    val frames = SceneFrames(
        work = work,
        density = backingScale.density(),
        size = size,
        platformContext = NativePlatformContext(
            { size },
            textInput,
            semantics,
            ::setPointerShape,
            { windowFocused.value },
            keyboardModifiers = { modifiers.value },
        ),
    )
    val scene = frames.scene
    WindowStartReport.sceneCreated(size.width, size.height, measured.scale)
    // Entry menus as `NSMenu`, anchored in this window's pixels. The loop below puts a waiting
    // one up after the frame, because `NSMenu` holds the thread while it tracks.
    val osMenu = dev.darkpyonix.composerust.foundation.BlockingOsMenuPresenter(
        AppKitBlockingOsMenu(window) { backingScale.scale },
    )
    // The application's own tree, drawn by the same interpreter every window uses.
    // Nothing in it knows which window it is in, which is the point.
    scene.setContent {
        // The right-click menu is the system's. Given as the default, so a part of the
        // tree that provides its own replaces it rather than showing a second one.
        // `DXC_MENU_OVERRIDE=drawn` stands in for an application that draws its own menu:
        // it provides Compose's drawn representation instead, as an application would, so
        // the one menu that comes up is that one. For checking that an override wins.
        val menu = if (System.getenv("DXC_MENU_OVERRIDE") == "drawn") {
            androidx.compose.foundation.LightDefaultContextMenuRepresentation
        } else {
            NativeContextMenuRepresentation { entries -> window.showContextMenu(packMenu(entries)) }
        }
        // A theme the application sends later moves the window's appearance with it. Read
        // as a snapshot rather than in composition, so a new theme does not recompose this
        // scope as well as everything that resolves it.
        androidx.compose.runtime.LaunchedEffect(Unit) {
            androidx.compose.runtime.snapshotFlow { host.table.theme }.collect { appearance.follow(it) }
        }
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.foundation.LocalContextMenuRepresentation provides menu,
            dev.darkpyonix.composerust.foundation.LocalNativeViewWindow provides nativeViews,
            // The window was opened with the desktop behind it only where the tree asked.
            dev.darkpyonix.composerust.runtime.LocalWindowShowsDesktop provides backdrop,
        ) {
            dev.darkpyonix.composerust.foundation.ProvideOsMenu(osMenu) {
                NativeWindowContent(
                    host,
                    caption.value.copy(fullSize = asked?.chrome == Chrome.FullSize),
                    actions = null,
                    session = singleWindow,
                    setTitle = window::setTitle,
                )
            }
        }
    }
    installApplicationMenu()

    val started = System.nanoTime()
    val dockIcon = DockIcon<androidx.compose.ui.graphics.ImageBitmap>(
        lookup = { id ->
            (host.table.assets.asset(id) as? dev.darkpyonix.composerust.ui.node.Asset.Raster)?.icon
        },
        apply = { picture ->
            iconPixels(picture)?.let { (pixels, width, height) ->
                setApplicationIcon(pixels, width, height)
            }
        },
    )
    var painted = false
    var frame = 0
    // When each frame reaches the screen, from the display link, so an animation moves at the
    // speed of the wall clock whatever the refresh rate and however late a frame.
    val frameClock = FrameClock(::frameTimeNanos)
    var drew = false

    // What one frame is, wherever the ask comes from. The loop below is one caller and the
    // window's own resize is the other: AppKit stays inside a tracking loop for as long as
    // an edge is dragged, so the loop is not running then and the view asks for the frame
    // itself, at the size it has just become. Both go through the one door, which refuses
    // a second ask while one is being drawn, because a scene rendered from inside its own
    // render is not something Compose survives.
    Win32Frames.paint = {
        frame++
        // The scene's own work first, before anything is read from it: a list that asked
        // for rows on the last frame wants them in hand before this one is measured.
        // Run in a short bounded pass so a coroutine resumed through FlushCoroutineDispatcher
        // drains both the outer launcher and the inner continuation in the same turn rather
        // than leaving FlushCoroutineDispatcher.hasImmediateTasks() true at hasInvalidations().
        repeat(4) {
            FrameMainDispatcher.runPending()
            work.runPending()
        }
        // The application's picture, once the asset it named has arrived. Asked each frame
        // until it is there and then not at all, by the same rule the other macOS window uses.
        if (!dockIcon.applied && asked != null) dockIcon.tryApply(asked.icon)
        var heard = false
        val nowFocused = window.isKeyAndActive()
        if (windowFocused.value != nowFocused) {
            windowFocused.value = nowFocused
            heard = true
        }
        // A modifier let go while another window had the keyboard is never heard here.
        modifiers.follow(nowFocused)
        // The backing scale, read each frame because a move to another screen changes it
        // whether or not anything else about the window does. A cheap read of the window.
        fun followScale(): Boolean {
            val now = window.measure()
            val change = backingScale.follow(now.width, now.height, now.scale) ?: return false
            if (change.density.density != scene.density.density) nativeViews.onScaleChanged(now.scale)
            scene.density = change.density
            size = change.size
            scene.size = size
            return true
        }
        if (followScale()) heard = true
        // Through the window rather than the process queue: the window puts where the focus went
        // among its native views into what it hands back.
        val events = window.drainEvents()
        for (event in synthetic?.due(System.nanoTime(), size) ?: emptyList()) {
            modifiers.heard(event)
            scene.receive(event)
            textInput.receive(event, macos = true)
            LatencyTrace.mark("synthetic ${event.kind} sent")
        }
        for (event in events) {
            nativeViews.onWindowEvent(event)
            // A reader asked a control to do something. It goes to the control, not to the
            // scene as input; a new value arrives apart from the event because it can be
            // longer than an event's text.
            if (event.kind == ACCESSIBILITY_ACTION_EVENT) {
                val argument = if (event.codePoint == AccessibleAction.SET_VALUE) takeAccessibilityArgument() else null
                if (semantics.perform(event.keyCode, event.codePoint, argument)) heard = true
                continue
            }
            if (report && event.kind != WindowEvent.POINTER_MOVE) {
                System.err.println("compose-rust: window heard $event")
            }
            if (event.kind == WindowEvent.FILES_ENTERED ||
                event.kind == WindowEvent.FILES_DROPPED ||
                event.kind == WindowEvent.FILES_EXITED
            ) {
                routeFileDrop(0, event.kind, androidx.compose.ui.geometry.Offset(event.x, event.y)) {
                    readDroppedPaths()
                }
            }
            if (event.kind == WindowEvent.RESIZE) {
                size = androidx.compose.ui.unit.IntSize(event.x.toInt(), event.y.toInt())
                scene.size = size
                followScale()
                window.captionStrip(chrome)?.let { caption.value = it }
            }
            if (LatencyTrace.enabled && event.kind != WindowEvent.POINTER_MOVE) {
                LatencyTrace.mark("window heard ${event.kind}")
            }
            modifiers.heard(event)
            scene.receive(event)
            textInput.receive(event, macos = true)
            heard = true
        }
        // Only when there is something to draw. Every frame reaches the window by asking
        // the main thread for a drawable and waiting for it, and the main thread is where
        // AppKit answers everything else: sixty of those a second left the input method
        // unable to reach this process at all, which showed up as every letter being
        // committed on its own instead of composing.
        if (!painted || heard || frames.needsFrame()) {
            val begun = System.nanoTime()
            LatencyTrace.mark("draw begin (heard=$heard invalidated=${frames.needsFrame()})")
            if (drawFrame(window, context, frames, frameClock.frameNanos(), size, backdrop)) {
                WindowStartReport.frameDrawn(size.width, size.height)
            }
            LatencyTrace.mark("draw end")
            LatencyTrace.frameDrawn(System.nanoTime() - begun)
            idleSoak?.onFrameDrawn()
            painted = true
            drew = true
        }
    }
    registerAppKitFrameCallback()
    // Set when the turn before put a menu up or left one waiting: the next turn does not wait
    // for the window, as for a frame that is due.
    var menuBusy = false

    try {
        // How often the Host was called against the clock this window should have, when asked.
        // The image cannot count the display's refreshes from here, so the window is held to a
        // timer at the fallback rate.
        val clockReport = fallbackFrameClockReport()
        // A plain loop rather than a clock: it waits for the window rather than for a
        // refresh. What a frame is drawn at comes from the display link, above.
        while (!isWindowClosed() && !exitRequested) {
            if (autoExitMillis != null &&
                (System.nanoTime() - started) / NANOS_PER_MILLI >= autoExitMillis
            ) {
                break
            }
            if (synthetic?.exitDue(System.nanoTime()) == true) break
            // Cleared before the window is given its turn, because a resize inside it
            // draws its own frames and the semantics below must hear of them.
            drew = false
            // The window's own turn, before anything is read from it. This thread is the
            // one AppKit delivers on, so the events of this frame arrive here or not at
            // all. Waiting the frame's length rather than sleeping afterwards, because a
            // window with nothing happening should rest rather than spin.
            pumpWindowEvents(if (menuBusy || osMenu.waiting) 0.0 else TURN_WAIT_SECONDS)
            clockReport?.poll()
            LatencyTrace.mark("loop turn $frame")
            if (synthetic != null && synthetic.resizeDue(System.nanoTime())) {
                window.scriptedResize(size.width / backingScale.scale.toInt() to size.height / backingScale.scale.toInt(),
                    360 to 420, 60, 8_000)
            }
            synthetic?.keysDue(System.nanoTime())?.let { (code, character) ->
                LatencyTrace.mark("synthetic key '$character' posted")
                window.postKey(code, character)
            }
            Win32Frames.draw()
            soak?.tick()
            if (idleSoak?.tick() == true) break
            // Every frame, and after the drawing. After, because that is when what is in
            // the window has been placed and can say where it is. Every frame, because a
            // tree that changed on the last one is a tree nobody has been told about, and
            // a window that has gone still is exactly where that would be forgotten.
            // Costs a comparison when nothing has changed, which is almost always.
            semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
            reportCaret(textInput)
            // Last, with the frame on the screen and outside the frame door: `NSMenu` tracks
            // until the menu closes, and a frame the display link asks for meanwhile is drawn
            // through the door as during a resize.
            menuBusy = dev.darkpyonix.composerust.foundation.runOsMenuAfterFrame(osMenu)
        }
        LatencyTrace.summary()
    } finally {
        Win32Frames.paint = null
        forgetAppKitFrameCallback()
        scene.forgetPointer()
        frames.close()
        context.close()
        singleWindow.shutdown()
        host.shutdown()
    }
}

/**
 * Gives the window an address to ask for a frame at, and takes it away again.
 *
 * The thread goes with the address because an entry point of this image cannot be called
 * without being told which thread of which isolate is calling. Written out at the call
 * because native-image accepts a word value in straight-line code inside one method only.
 */
private fun registerAppKitFrameCallback() {
    AppKitUpcallSlots.frame = Runnable { Win32Frames.draw() }
    registerFrameCallback()
}

private fun forgetAppKitFrameCallback() {
    forgetFrameCallback()
    AppKitUpcallSlots.frame = null
}

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * The heap's part of the resize soak asked for with DXC_RESIZE_SOAK, which the window runs
 * and reads the rest of (the fork's graalvm-macos `native/appkit_resize_soak.h`).
 *
 * The window sees the process's footprint and what Metal has allocated, not the image's
 * heap, so this prints the heap twice a second while the soak runs: used (live objects and
 * garbage not yet collected), committed, and the most it may grow to, with the collections
 * so far and Skia's own caches. The loop does not turn while an edge is being dragged, so
 * these lines land between rounds, which is where the soak's settled readings are taken.
 * When the rounds have ended it collects once, so the last reading says what was held and
 * what was only waiting for a collection.
 */
private class SoakHeapReport(private val context: org.jetbrains.skia.DirectContext) {
    private var last = 0L
    private var collected = false

    fun tick() {
        val state = resizeSoakState()
        if (state == 0) return
        if (state == 2 && !collected) {
            collected = true
            System.gc()
        }
        val now = System.nanoTime()
        if (now - last < 500_000_000L) return
        last = now
        val runtime = Runtime.getRuntime()
        val gcs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
            .sumOf { maxOf(it.collectionCount, 0L) }
        System.err.println(
            "compose-rust: soak heap used_mb=${mb(runtime.totalMemory() - runtime.freeMemory())} " +
                "committed_mb=${mb(runtime.totalMemory())} max_mb=${mb(runtime.maxMemory())} gcs=$gcs " +
                "skia_cache_limit_mb=${mb(context.resourceCacheLimit)} " +
                "skia_cpu_cache_mb=${mb(org.jetbrains.skia.Graphics.resourceCacheTotalUsed.toLong())} " +
                "skia_font_cache_mb=${mb(org.jetbrains.skia.Graphics.fontCacheUsed.toLong())}",
        )
    }

    private fun mb(bytes: Long): Long = (bytes + 524288) / 1048576
}

/**
 * The long idle memory check asked for with DXC_IDLE_SOAK_SECONDS=<seconds>.
 *
 * Waits eight seconds from the window opening so any made-up typing (`DXC_SYNTH=type`) has
 * finished and settled, runs a collection, records the settled baseline ("start"), then
 * records a sample every ten seconds and a final collected reading ("end") once [seconds]
 * of rest have passed.
 */
private class IdleSoakReport(
    private val window: NativeWindow,
    private val context: org.jetbrains.skia.DirectContext,
    private val seconds: Int,
) {
    private val openedAt = System.nanoTime()
    private var idleStartedAt = 0L
    private var lastSampledSecond = 0
    private var framesDrawn = 0L

    fun onFrameDrawn() {
        framesDrawn++
    }

    fun tick(): Boolean {
        val now = System.nanoTime()
        if (idleStartedAt == 0L) {
            if ((now - openedAt) / 1_000_000_000L < 8L) return false
            System.gc()
            idleStartedAt = System.nanoTime()
            log("start", 0, breakdown = true, isEnd = false)
            return false
        }
        val elapsed = ((now - idleStartedAt) / 1_000_000_000L).toInt()
        if (elapsed >= seconds) {
            System.gc()
            log("end", seconds, breakdown = true, isEnd = true)
            System.err.println("compose-rust: idle-soak done seconds=$seconds")
            return true
        }
        val step = (elapsed / 10) * 10
        if (step > lastSampledSecond) {
            lastSampledSecond = step
            log("sample", step, breakdown = false, isEnd = false)
        }
        return false
    }

    private fun log(phase: String, elapsed: Int, breakdown: Boolean, isEnd: Boolean) {
        val runtime = Runtime.getRuntime()
        val gcs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
            .sumOf { maxOf(it.collectionCount, 0L) }
        System.err.println(
            "compose-rust: idle-soak phase $phase elapsed_s=$elapsed frames=$framesDrawn " +
                "footprint_mb=${appKitProcessFootprintMb()} resident_mb=${appKitProcessResidentMb()} " +
                "metal_allocated_mb=${window.metalAllocatedMb()} " +
                "heap_used_mb=${mb(runtime.totalMemory() - runtime.freeMemory())} " +
                "heap_max_mb=${mb(runtime.maxMemory())} gcs=$gcs " +
                "skia_cache_limit_mb=${mb(context.resourceCacheLimit)} " +
                "skia_cpu_cache_mb=${mb(org.jetbrains.skia.Graphics.resourceCacheTotalUsed.toLong())}",
        )
        if (breakdown) {
            appKitFootprintBreakdown(elapsed, if (isEnd) 1 else 0)
        }
    }

    private fun mb(bytes: Long): Long = (bytes + 524288) / 1048576
}

/**
 * One frame: take a drawable, let the scene paint it, give it to the screen.
 *
 * False where the frame was skipped: no drawable to take, or no surface over it.
 */
private fun drawFrame(
    window: NativeWindow,
    context: org.jetbrains.skia.DirectContext,
    frames: SceneFrames,
    nanos: Long,
    size: androidx.compose.ui.unit.IntSize,
    transparent: Boolean = false,
): Boolean {
    // One frame of the frame-phase record: begun at the window's tick, written once the
    // frame is presented or skipped.
    framePhaseWindowTick(0)
    try {
        return drawSceneFrame(window, context, scene, nanos, size, transparent)
    } finally {
        framePhaseFrameDone()
    }
}

private fun drawSceneFrame(
    window: NativeWindow,
    context: org.jetbrains.skia.DirectContext,
    scene: ComposeScene,
    nanos: Long,
    size: androidx.compose.ui.unit.IntSize,
    transparent: Boolean,
): Boolean {
    val texture = window.beginFrame()
    // Zero means the system had no drawable to give, which happens when frames are made
    // faster than the screen takes them. The answer is to skip one.
    if (texture == 0L) return false
    val target = org.jetbrains.skia.BackendRenderTarget.makeMetal(size.width, size.height, texture)
    val surface = org.jetbrains.skia.Surface.makeFromBackendRenderTarget(
        context,
        target,
        org.jetbrains.skia.SurfaceOrigin.TOP_LEFT,
        org.jetbrains.skia.SurfaceColorFormat.BGRA_8888,
        org.jetbrains.skia.ColorSpace.sRGB,
        org.jetbrains.skia.SurfaceProps(org.jetbrains.skia.PixelGeometry.RGB_H),
    )
    if (surface == null) {
        target.close()
        window.endFrame()
        return false
    }
    // A drawable comes back with whatever was last in it, and a window that shows what is
    // behind it must start every frame from nothing rather than from the last one.
    if (transparent) surface.canvas.clear(0)
    frames.render(surface.canvas.asComposeCanvas(), nanos)
    // Submitted, not only recorded. Skia's Metal backend keeps the frame in a command
    // buffer of its own, and a drawable presented before that buffer runs is a drawable
    // with nothing in it: the window came up black with the paint never reaching the GPU.
    framePhase(FramePhase.Draw) { surface.flushAndSubmit(true) }
    surface.close()
    target.close()
    framePhasePresent { window.endFrame() }
    return true
}

/**
 * Something recognisably Compose, so that a screenshot answers a question.
 *
 * Shared with the window Windows opens for itself, which is why it is not private to this
 * file: what a spike draws is not platform work, and two copies of it would drift.
 *
 * Text and a shape: text because it is the part that needs a font manager, a shaper and a
 * layout pass, and a shape because a page of text alone would leave it unclear whether
 * anything was drawn or the window simply stayed empty.
 */
@Composable
internal fun SpikeContent() {
    var clicks by remember { mutableStateOf(0) }
    val dropped = spikeDroppedFiles
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(Modifier.fillMaxSize().background(Color(0xFF12321A))) {
        Column(Modifier.padding(top = 40.dp, start = 24.dp)) {
            BasicText("no toolkit here", style = TextStyle(color = Color.White, fontSize = 24.sp))
            BasicText(
                if (dropped.value.isEmpty()) {
                    "composed, painted by Skia, shown by AppKit"
                } else {
                    dropped.value
                },
                style = TextStyle(color = Color(0xFF9CCC9C), fontSize = 14.sp),
            )
            // A field, because typing is what the next step has to carry and this is
            // where it will first show. It holds its own text, the way every field in
            // this renderer does.
            var typed by remember { mutableStateOf("") }
            BasicTextField(
                value = typed,
                onValueChange = { typed = it },
                modifier = Modifier
                    .padding(top = 16.dp)
                    .size(220.dp, 32.dp)
                    .background(Color(0xFF1E4620)),
                textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                cursorBrush = SolidColor(Color.White),
            )
            Box(
                Modifier
                    .padding(top = 24.dp)
                    .size(220.dp, 56.dp)
                    // Hover and click are what this frame is for. A control that changes
                    // under the pointer is the difference between a window that was
                    // drawn and a window that is running.
                    .background(if (hovered) Color(0xFF66BB6A) else Color(0xFF2E7D32))
                    .hoverable(hover)
                    .clickable(interactionSource = hover, indication = null) { clicks++ },
            ) {
                BasicText(
                    if (clicks == 0) "click me" else "clicked $clicks",
                    Modifier.padding(16.dp),
                    style = TextStyle(color = Color.White, fontSize = 18.sp),
                )
            }
        }
    }
}

/**
 * What was last dropped on the window, so a screenshot can show it arrived.
 *
 * Held beside the scene rather than in it, because what a drag carries reaches this side
 * before any node has asked for it: there is no drop target in the tree yet, and this
 * step is about the paths crossing at all.
 */
internal val spikeDroppedFiles = androidx.compose.runtime.mutableStateOf("")

// The longest a turn of the loop waits for the window to say something. Not a frame's
// length: frames are timed by the display link, and a turn ends as soon as there is an event.
private const val TURN_WAIT_SECONDS = 0.016
