@file:JvmName("Win32Window")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.framePhaseFrameDone
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhase
import dev.darkpyonix.composerust.runtime.framePhasePresent
import dev.darkpyonix.composerust.runtime.framePhaseResizeDraw
import dev.darkpyonix.composerust.runtime.framePhaseWindowTick
import org.graalvm.nativeimage.c.function.CFunction
import androidx.compose.ui.graphics.asComposeCanvas
import dev.darkpyonix.composerust.ui.SceneFrames
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.IntSize
import org.graalvm.nativeimage.StackValue
import org.graalvm.nativeimage.c.type.CCharPointer
import org.graalvm.nativeimage.c.type.CIntPointer
import org.graalvm.nativeimage.c.type.CTypeConversion
import org.graalvm.word.Pointer
import org.graalvm.word.WordFactory
import dev.darkpyonix.composerust.foundation.WindowsMediaSession
import org.thisisthepy.compose.window.TextScale
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.graalvm.windows.SWAPCHAIN_FORMAT
import org.thisisthepy.compose.window.graalvm.windows.Win32Frames
import org.thisisthepy.compose.window.graalvm.windows.Win32GraalWindow
import org.thisisthepy.compose.window.graalvm.windows.describeTo
import org.thisisthepy.compose.window.graalvm.windows.openWin32Window

// The Compose half of the native image's window on Windows. The window itself, its calls
// into the C, its event reader, the frame door and the upcall a resize draws through, is the
// Compose fork's `extended/window/graalvm/graalvm-windows` module, over the C in
// `extended/window/windows-shared/c/win32_window.c` that build-native-windows.ps1 compiles
// into the image. What is here draws the renderer's content into it, plus the three calls the
// fork's window object does not make: how the next window is configured, whether it is
// maximised, and the system's text size.

/**
 * Says how the next window is made. Without it the fork's window takes the caption strip
 * only when told the renderer draws the buttons (compose-rust#339): this path used to skip
 * the call, and its windows lost the caption with nothing drawn in its place.
 */
@CFunction("dxc_native_window_configure")
private external fun configureWindow(
    resizable: Int,
    minWidth: Int,
    minHeight: Int,
    systemChrome: Int,
    backdrop: Int,
)

/**
 * Whether the application owns the caption strip of the next window (`Chrome.FullSize`):
 * called after [configureWindow], which resets it to 0 for each window.
 */
@CFunction("dxc_native_window_configure_app_caption")
private external fun configureAppCaption(enabled: Int)

/** The pointer as the system cursor IDC_* [idc] (`CursorShape.win32Idc`), hidden for 0. */
@CFunction("dxc_native_set_cursor_id")
private external fun setCursorId(idc: Int)

/**
 * How tall, in dip, the next window's caption strip is, so its hit test moves the window and
 * answers for the buttons across the strip that is drawn. 0 for the platform's 32.
 */
@CFunction("dxc_native_window_configure_caption_height")
private external fun configureCaptionHeight(dip: Int)

/**
 * Draws the window's caption and frame light or dark: 0 follows the system, 1 is light,
 * 2 is dark.
 */
@CFunction("dxc_native_window_set_color_scheme")
private external fun setWindowColorScheme(scheme: Int): Int

@CFunction("dxc_native_window_set_title")
private external fun setWindowTitle(title: CCharPointer?)

/**
 * The system's popup menu, built from the lines [items] holds (`packMenu`): up until it
 * closes, answering the index of the entry chosen or -1. The window's C defines it on every
 * desktop.
 */
@CFunction("dxc_native_context_menu")
private external fun contextMenu(window: Pointer?, items: CCharPointer?): Int

/** user32's IsZoomed on the window the C side opened (renderer_entry.c; 0 off Windows). */
@CFunction("dxc_win32_window_zoomed")
private external fun isZoomed(window: Pointer?): Int

/**
 * The Text size slider as a percent, 0 when it was never moved (the window's C reads the
 * registry). Asked here because the fork's window object carries no text size of its own.
 */
@CFunction("dxc_native_text_scale_percent")
private external fun textScalePercent(): Int

/**
 * 1 once for each change of the window's activation since the last call, with whether it is
 * active now in [active]; 0 when nothing changed. The window's C defines it on Windows and
 * renderer_entry.c answers 0 on the other desktops.
 */
@CFunction("dxc_native_take_activation")
private external fun takeActivation(active: CIntPointer?): Int

/**
 * Whether the window stopped being the active one since the last call. Every change it reported
 * is taken, so a deactivation is seen even when the window was active again by this turn.
 */
private fun deactivatedSinceLastTurn(): Boolean {
    val active = StackValue.get(CIntPointer::class.java)
    var lost = false
    while (takeActivation(active) != 0) {
        if (active.read() == 0) lost = true
    }
    return lost
}


/**
 * Draws the application into a window of our own, and holds it there until it closes.
 *
 * The Windows half of the step everything after it rests on: a scene that Compose
 * composed, painted by Skia into a swapchain buffer Direct3D gave us, reaching the screen
 * with no toolkit anywhere between.
 *
 * The window every Windows run of the native image opens. [autoExitMillis], when given, closes
 * it after that long, for the smoke runs.
 */
internal fun runWin32Window(autoExitMillis: Long? = null) {
    // The media keys, before the Host starts: its first batch may already play something.
    installWin32MediaTransport()
    // The Host is started before there is a window, because what the window should look
    // like is in its first batch and a window cannot be told afterwards. Started on this
    // thread, which is the one every later call to it is made from: the boundary is a
    // direct call on one thread and the Host keeps its state there.
    // The window places platform views (a `WebView` node's among them) through the fork's
    // slots, so a view is not refused as unsupported. Said before the Host starts, because its
    // first batch can already ask for one.
    dev.darkpyonix.composerust.foundation.NativeViewPlatform.available = true
    // A box that draws its own text and asked for input method text gets the input session.
    // Set before the Host starts, because its first batch may already contain one.
    dev.darkpyonix.composerust.foundation.installBoxTextInputSession()
    // A code editor's text menu acts on its whole document.
    dev.darkpyonix.composerust.ui.platform.installDesktopEditorMenu()
    val host = dev.darkpyonix.composerust.runtime.ComposeRustHost(NativeHostConnection())
    host.start()
    var exitRequested = false
    val singleWindow = SingleWindowSession(host, onExit = { exitRequested = true })
    singleWindow.attach()
    val asked = host.table.window
    // Who draws the caption, as the Kotlin/Native renderer decides it: with Chrome.System the
    // system's, otherwise the caption strip is the content's and the buttons are drawn below.
    val systemChrome = asked?.chrome == dev.darkpyonix.composerust.protocol.Chrome.System
    val fullSize = asked?.chrome == dev.darkpyonix.composerust.protocol.Chrome.FullSize
    configureWindow(
        if (asked?.resizable == false) 0 else 1,
        asked?.minWidth?.takeIf { it > 0 } ?: 0,
        asked?.minHeight?.takeIf { it > 0 } ?: 0,
        if (systemChrome) 1 else 0,
        0,
    )
    configureAppCaption(if (fullSize) 1 else 0)
    // The strip the content draws and the strip the window hit tests are one height: the title
    // bar mode's, as the platform's design system measures it.
    val captionHeight = if (systemChrome) {
        androidx.compose.ui.unit.Dp(0f)
    } else {
        dev.darkpyonix.composerust.design.platformCaptionHeight(
            dev.darkpyonix.composerust.design.HostPlatform.Windows,
            asked?.titleBar ?: dev.darkpyonix.composerust.protocol.TitleBar.Normal,
        )
    }
    configureCaptionHeight(kotlin.math.round(captionHeight.value).toInt())
    val window = openWin32Window(
        singleWindow.title,
        if (asked != null && asked.width > 0) asked.width else 520,
        if (asked != null && asked.height > 0) asked.height else 360,
    )
    if (window == null) {
        System.err.println(
            "compose-rust: this machine has no Direct3D 12 adapter: no graphics card made a " +
                "device, and neither did Windows' software adapter (WARP).",
        )
        singleWindow.shutdown()
        host.shutdown()
        return
    }
    // Counted among the windows whose showing lets the media controls attach.
    WindowsMediaSession.visibility.opened(window)
    // The window's own light or dark, for what the system draws of it: the caption of a window
    // with the system's chrome, and the frame of every window. Given before the first frame
    // from the theme the first batch set, and again in the scene below whenever it changes.
    // The window's platform view slot: views are made against its HWND and placed above the
    // scene by the fork's Win32 native views.
    val nativeViews = GraalNativeViewWindow(
        slots = { window.nativeViews },
        parentKind = dev.darkpyonix.composerust.protocol.NativeViewWire.PARENT_WIN32,
        measuredScale = { window.measure().scale },
    )
    // The scale the views were last told of. The window reports no scale change of its own, so
    // it is read each turn, as the frame reads it.
    var viewScale = window.measure().scale
    val colorScheme = WindowSchemeFollower { scheme -> setWindowColorScheme(windowAppearanceCode(scheme)) }
    colorScheme.follow(host.table.theme)
    val context = org.jetbrains.skia.DirectContext.makeDirect3D(
        window.adapter,
        window.device,
        window.queue,
    )
    val measured = window.measure()
    WindowStartReport.windowOpened(measured.width, measured.height, measured.scale)

    val report = System.getenv("DXC_REPORT_INPUT") != null
    // Held rather than measured once. The window is resizable, and what the scene is told
    // about the window it sits in is read from here.
    var size = IntSize(measured.width, measured.height)
    val textInput = NativeTextInput()
    // Made-up input for measuring without a hand (DXC_SYNTH); unset, nothing here runs.
    val synthetic = System.getenv("DXC_SYNTH")?.let { SyntheticInput(it) }
    // What the window would tell a reader who cannot see it, read after each frame that
    // painted and handed on when it has changed. Where it goes is UI Automation, which
    // the window answers for rather than this file.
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
    // The system's text size, the scene's font scale, followed while the window is open.
    val textScale = WindowTextScale(TextScale.fromWindowsPercent(textScalePercent()))
    // The modifier keys held, which the scene's WindowInfo reports.
    val modifiers = WindowModifiers()
    val frames = SceneFrames(
        work = work,
        density = textScale.density(measured.scale),
        size = size,
        platformContext = NativePlatformContext(
            { size },
            textInput,
            semantics,
            window::setCursor,
            setCursorShape = { shape -> setCursorId(shape.win32Idc) },
            keyboardModifiers = { modifiers.value },
        ),
    )
    val scene = frames.scene
    // The application's own tree, drawn by the same interpreter the toolkit path uses.
    // Nothing in it knows which of the two it is running on, which is the point.
    // The window's own clipboard (dxc_native_clipboard_read and _write), as the AppKit and X11
    // windows have through NativeWindowContent: Compose's desktop default is the toolkit's, and
    // this image carries no toolkit.
    // The caption's three buttons, which the window gave up with the caption strip: drawn
    // by ComposeRustContent when it is handed a caption and the actions, as on every other
    // platform where the renderer draws the caption.
    val maximised = androidx.compose.runtime.mutableStateOf(false)
    val actions = if (systemChrome) null else nativeWindowActions().copy(maximised = maximised)
    val caption = if (systemChrome) {
        dev.darkpyonix.composerust.runtime.WindowCaption.None
    } else {
        dev.darkpyonix.composerust.runtime.WindowCaption(height = captionHeight, fullSize = fullSize)
    }
    // The right-click menu is the system's popup, holding what Compose's menu holds: a text
    // field's Cut, Copy, Paste and Select All as the field allows them, and whatever an
    // application added around them. Given as the default representation, so a part of the
    // tree that provides its own replaces it and one menu comes up either way, as on the AppKit
    // window. The window's own edit menu stays off: it would be a second menu.
    // `DXC_MENU_OVERRIDE=drawn` stands in for an application that draws its own menu.
    val menu = if (System.getenv("DXC_MENU_OVERRIDE") == "drawn") {
        androidx.compose.foundation.LightDefaultContextMenuRepresentation
    } else {
        NativeContextMenuRepresentation { entries ->
            val packed = (packMenu(entries).toByteArray(Charsets.UTF_8) + byteArrayOf(0))
            CTypeConversion.toCBytes(packed).use { items -> contextMenu(WordFactory.pointer(window.window), items.get()) }
        }
    }
    // Entry menus as Windows' own popup menus, anchored in this window's pixels. The loop below
    // puts a waiting one up after the frame, because `TrackPopupMenuEx` holds the thread.
    val osMenu = dev.darkpyonix.composerust.foundation.BlockingOsMenuPresenter(
        Win32BlockingOsMenu(window) { window.measure().scale },
    )
    @Suppress("DEPRECATION")
    scene.setContent {
        // A theme the application sends later moves the window's caption and frame with it.
        // Read as a snapshot rather than in composition, so a new theme does not recompose
        // this scope as well as everything that resolves it.
        androidx.compose.runtime.LaunchedEffect(Unit) {
            androidx.compose.runtime.snapshotFlow { host.table.theme }.collect { colorScheme.follow(it) }
        }
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.foundation.LocalContextMenuRepresentation provides menu,
            androidx.compose.ui.platform.LocalClipboard provides WindowClipboard,
            androidx.compose.ui.platform.LocalClipboardManager provides WindowClipboardManagerInstance,
            dev.darkpyonix.composerust.runtime.LocalWindowActions provides actions,
            dev.darkpyonix.composerust.runtime.LocalWindowDrag provides { beginNativeWindowDrag(0) },
            dev.darkpyonix.composerust.foundation.LocalNativeViewWindow provides nativeViews,
        ) {
            dev.darkpyonix.composerust.foundation.ProvideOsMenu(osMenu) {
                SingleWindowHostContent(
                    singleWindow,
                    setTitle = { title ->
                        val text = title.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
                        CTypeConversion.toCBytes(text).use { setWindowTitle(it.get()) }
                    },
                    caption = caption,
                )
            }
        }
    }
    WindowStartReport.sceneCreated(size.width, size.height, measured.scale)

    // What a frame is, wherever the ask comes from. The loop below is one caller and the
    // window's own resize handling is the other, and they draw the same frame.
    var nanos = 0L
    var painted = false
    var drew = false
    Win32Frames.paint = {
        // Read every frame and written only on a change, so an idle window draws nothing
        // extra. Maximising resizes the window, and a resize always draws a frame.
        if (actions != null) {
            val zoomed = isZoomed(WordFactory.pointer(window.window)) != 0
            if (maximised.value != zoomed) maximised.value = zoomed
        }
        // The scene's own work first. A list that asked for rows on the last frame wants
        // them in hand before this one is measured, and during a drag of the window's
        // edge this is the only place that runs at all. Compose's main-thread work first,
        // as the AppKit and X11 windows do: it runs here, once a frame, not on Swing's queue.
        FrameMainDispatcher.runPending()
        work.runPending()
        // The window's monotonic frame clock, so animations keep wall-clock time at any
        // refresh rate and through a late frame.
        nanos = window.frameTimeNanos()
        val begun = System.nanoTime()
        LatencyTrace.mark("draw begin (invalidated=${frames.needsFrame()})")
        val at = if (window.rasterFrame()) drawRasterFrame(window, frames, nanos, textScale) else drawFrame(window, context, frames, nanos, textScale)
        if (at != null) {
            size = at
            painted = true
            drew = true
            WindowStartReport.frameDrawn(at.width, at.height)
            LatencyTrace.mark("draw end ${at.width}x${at.height}")
        }
        LatencyTrace.frameDrawn(System.nanoTime() - begun)
    }
    window.registerFrameCallback()
    val started = System.nanoTime()

    try {
        // Rests only when the last turn found nothing to do. A frame that drew has
        // already waited for the screen inside `Present`, and waiting again on top of
        // that would halve the rate of anything that animates.
        var busy = true
        // How often the Host was called against the clock this window should have, when asked.
        // The image cannot count the display's refreshes from here, so the window is held to a
        // timer at the fallback rate.
        val clockReport = fallbackFrameClockReport()
        while (!window.closed() && !exitRequested) {
            if (autoExitMillis != null && (System.nanoTime() - started) / 1_000_000 >= autoExitMillis) {
                break
            }
            // Cleared before the window is given its turn rather than after. A drag of an
            // edge draws its frames from inside that turn, and a turn that forgot them
            // would be a window that said nothing about itself for the length of a drag,
            // which is exactly when everything in it has moved.
            drew = false
            // The window's own turn, before anything is read from it. This thread is the
            // one Windows delivers to, so the messages of this frame arrive here or not
            // at all.
            window.pump(if (busy || osMenu.waiting) 0.0 else FRAME_SECONDS)
            clockReport?.poll()
            LatencyTrace.mark("loop turn")
            // The media keys pressed since the last turn, and the controls attached once the
            // window is shown.
            WindowsMediaSession.poll()
            FrameMainDispatcher.runPending()
            work.runPending()
            var heard = false
            // A modifier let go while another window had the keyboard is never heard here.
            if (deactivatedSinceLastTurn()) modifiers.clear()
            // DXC_SYNTH's type and click modes, as window events. Its resize and keys modes
            // are not wired here: the probe drives real drags from outside the process.
            for (event in synthetic?.due(System.nanoTime(), size) ?: emptyList()) {
                modifiers.heard(event)
                scene.receive(event)
                textInput.receive(event)
                LatencyTrace.mark("synthetic ${event.kind} sent")
            }
            for (event in window.drainEvents()) {
                nativeViews.onWindowEvent(event)
                if (report && event.kind != WindowEvent.POINTER_MOVE) {
                    System.err.println("compose-rust: window heard $event")
                }
                if (LatencyTrace.enabled && event.kind != WindowEvent.POINTER_MOVE) {
                    LatencyTrace.mark("window heard ${event.kind}")
                }
                // A reader's request goes to the control it names, not to the scene as input.
                if (semantics.receive(event)) {
                    heard = true
                    continue
                }
                // The window's C puts the slider's percent in a text size change; the
                // scene's font scale is the multiplier.
                if (event.isTextScaleChanged) {
                    textScale.receive(WindowEvent.TextScaleChanged(TextScale.fromWindowsPercent(event.x.toInt())))
                }
                receiveWin32Visibility(window, event)
                modifiers.heard(event)
                scene.receive(event)
                textInput.receive(event)
                heard = true
            }
            // A move to a screen of another density: the Host hears the new scale with the views.
            val nowScale = window.measure().scale
            if (nowScale != viewScale) {
                viewScale = nowScale
                nativeViews.onScaleChanged(nowScale)
            }
            // Only when there is something to draw. A window that is being looked at
            // rather than used should cost a comparison a frame.
            if (!painted || heard || frames.needsFrame()) {
                Win32Frames.draw()
            }
            // Every frame, and after the drawing. After, because that is when what is in
            // the window has been placed and can say where it is. Every frame, because a
            // tree that changed on the last one is a tree nobody has been told about, and
            // a window that has gone still is exactly where that would be forgotten.
            semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
            // Last, with the frame presented and outside the frame door: `TrackPopupMenuEx`
            // runs the system's menu loop until the menu closes.
            val menu = dev.darkpyonix.composerust.foundation.runOsMenuAfterFrame(osMenu)
            busy = heard || drew || menu
        }
        LatencyTrace.summary()
    } finally {
        // In this order. A message dispatched after the scene has closed would otherwise
        // be a frame drawn into it.
        Win32Frames.paint = null
        window.forgetFrameCallback()
        WindowsMediaSession.visibility.closed(window)
        scene.forgetPointer()
        frames.close()
        context.close()
        singleWindow.shutdown()
        host.shutdown()
    }
}

/**
 * One frame: take a buffer, let the scene paint it, give it to the screen.
 *
 * Answers the size it was drawn at, which is the swapchain's and not the size anything
 * asked for: a resize is taken inside the call that hands this frame its buffer, so the
 * size that comes back is the one the buffer really is. Null where there was nothing to
 * draw into. A closed window answers that, a minimised one answers it for as long as it
 * stays down, and a swapchain that could not be made to fit a size it was given answers
 * it once.
 */
private fun drawFrame(
    window: Win32GraalWindow,
    context: org.jetbrains.skia.DirectContext,
    frames: SceneFrames,
    nanos: Long,
    textScale: WindowTextScale,
): IntSize? {
    // One frame of the frame-phase record: begun at the window's tick, written once the
    // frame is presented or skipped.
    framePhaseWindowTick(0)
    try {
        return drawSceneFrame(window, context, frames, nanos, textScale)
    } finally {
        framePhaseFrameDone()
    }
}

private fun drawSceneFrame(
    window: Win32GraalWindow,
    context: org.jetbrains.skia.DirectContext,
    frames: SceneFrames,
    nanos: Long,
    textScale: WindowTextScale,
): IntSize? {
    val scene = frames.scene
    val resource = window.beginFrame()
    if (resource == 0L) return null
    // After the buffer and not before it, because that is where a swapchain waiting to be
    // refitted is refitted, and what is measured here is the buffer that came back.
    val measured = window.measure()
    val fitted = IntSize(measured.width, measured.height)
    val density = textScale.density(measured.scale)
    // The window was resized, or moved onto a screen of another density. Told to the
    // scene here, because a buffer that fits and a scene that does not is a window drawing
    // its old size into a corner of its new one.
    if (scene.size != fitted || scene.density != density) {
        scene.density = density
        scene.size = fitted
    }
    val target = org.jetbrains.skia.BackendRenderTarget.makeDirect3D(
        measured.width,
        measured.height,
        resource,
        SWAPCHAIN_FORMAT,
        // One sample and one level: a swapchain buffer is neither multisampled nor
        // mipmapped, and saying otherwise would have Skia describe a buffer that is not
        // the one it was handed.
        1,
        1,
    )
    val surface = org.jetbrains.skia.Surface.makeFromBackendRenderTarget(
        context,
        target,
        org.jetbrains.skia.SurfaceOrigin.TOP_LEFT,
        org.jetbrains.skia.SurfaceColorFormat.RGBA_8888,
        org.jetbrains.skia.ColorSpace.sRGB,
        org.jetbrains.skia.SurfaceProps(org.jetbrains.skia.PixelGeometry.RGB_H),
    )
    if (surface == null) {
        target.close()
        window.endFrame()
        return null
    }
    frames.render(surface.canvas.asComposeCanvas(), nanos)
    // Submitted, not only recorded. Skia's Direct3D backend keeps the frame in a command
    // list of its own, and a buffer presented before that list runs is a buffer with
    // nothing in it: on macOS the same mistake made the window come up black with the
    // paint never reaching the GPU.
    framePhase(FramePhase.Draw) { surface.flushAndSubmit(true) }
    surface.close()
    target.close()
    // Waits for the screen, so there is no sleep after this: presenting with an interval
    // of one is what paces a frame that was drawn.
    framePhasePresent { window.endFrame() }
    return fitted
}

/**
 * One resize frame on the CPU: the same scene, drawn by Skia's raster backend into the
 * pixels the C side hands over (its DIB: BGRA, top-down), with the GPU frame's colour
 * space and pixel geometry so the switch between the two is not visible, then copied into
 * the window before the resize returns. Null where the C side had no pixels to give.
 */
private fun drawRasterFrame(window: Win32GraalWindow, frames: SceneFrames, nanos: Long, textScale: WindowTextScale): IntSize? {
    // A frame of its own in the frame-phase record, drawn because the window is resizing.
    framePhaseWindowTick(0)
    framePhaseResizeDraw()
    try {
        return drawRasterSceneFrame(window, frames, nanos, textScale)
    } finally {
        framePhaseFrameDone()
    }
}

private fun drawRasterSceneFrame(window: Win32GraalWindow, frames: SceneFrames, nanos: Long, textScale: WindowTextScale): IntSize? {
    val scene = frames.scene
    val target = window.rasterBegin() ?: return null
    val measured = window.measure()
    val fitted = IntSize(target.width, target.height)
    val density = textScale.density(measured.scale)
    if (scene.size != fitted || scene.density != density) {
        scene.density = density
        scene.size = fitted
    }
    val surface = org.jetbrains.skia.Surface.makeRasterDirect(
        org.jetbrains.skia.ImageInfo(
            target.width,
            target.height,
            org.jetbrains.skia.ColorType.BGRA_8888,
            org.jetbrains.skia.ColorAlphaType.PREMUL,
            org.jetbrains.skia.ColorSpace.sRGB,
        ),
        target.address,
        target.rowBytes,
        org.jetbrains.skia.SurfaceProps(org.jetbrains.skia.PixelGeometry.RGB_H),
    )
    frames.render(surface.canvas.asComposeCanvas(), nanos)
    surface.close()
    window.rasterEnd()
    return fitted
}

private const val FRAME_SECONDS = 0.016
