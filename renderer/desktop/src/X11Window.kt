@file:JvmName("X11Window")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewLoop
import dev.darkpyonix.composerust.runtime.framePhaseFrameDone
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhase
import dev.darkpyonix.composerust.runtime.framePhasePresent
import dev.darkpyonix.composerust.runtime.framePhaseWindowTick
import androidx.compose.ui.graphics.asComposeCanvas
import dev.darkpyonix.composerust.ui.SceneFrames
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.dp
import org.thisisthepy.compose.window.FrameClock
import org.thisisthepy.compose.window.WindowConfig
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.WindowFrames
import org.thisisthepy.compose.window.WindowListener
import org.thisisthepy.compose.window.graalvm.linux.X11Upcalls
import org.thisisthepy.compose.window.graalvm.linux.X11Window as ForkX11Window

// X11 and GLX own the window and framebuffer, and they are the Compose fork's
// `extended/window/graalvm/graalvm-linux` module: the C file, the calls into it and the
// table of calls back. What is here is the Compose half. The event record, scene input
// conversion and window content are shared with the other desktop windows.

private const val GL_RGBA8 = 0x8058

/**
 * Draws a Compose scene into a window of our own on X11, and holds it there until it is
 * closed.
 *
 * The pair of the macOS loop and the same shape: the window is given its turn to hear
 * things, the scene's own work is run on the thread that draws, what the window heard
 * reaches the scene, and a frame is drawn when something has changed. XWayland takes the
 * same connection, so this is the loop on a Wayland desktop as well, until a Wayland window
 * of its own is written.
 *
 * One thing is not in the loop, and it is the thing the loop cannot do: the frame that
 * belongs to a resize is drawn inside the handling of the resize, by the window, through
 * the painter registered below. A loop that drew it on its next turn would be a window
 * whose edge moves before its content does.
 *
 * [autoExitMillis] closes the window by itself after that long, for runs nobody watches.
 */
internal fun runX11Window(autoExitMillis: Long? = null) {
    // The Host is started before there is a window, because what the window should look
    // like is in its first batch and a window cannot be told afterwards. Started on this
    // thread, which is the one every later call to it is made from.
    // The window shows nothing behind itself, so a design is told it has no material.
    installNativeWindowHooks()
    // The window places platform views (a `WebView` node's among them) through the fork's
    // slots, so a view is not refused as unsupported. Said before the Host starts, because its
    // first batch can already ask for one.
    dev.darkpyonix.composerust.foundation.NativeViewPlatform.available = true
    val host = dev.darkpyonix.composerust.runtime.ComposeRustHost(NativeHostConnection())
    host.start()
    var closed = false
    val singleWindow = SingleWindowSession(host, onExit = { closed = true })
    singleWindow.attach()
    val asked = host.table.window
    val options = nativeWindowOptions(singleWindow, backdropSupported = false)
    val window = ForkX11Window()
    // The window's platform view slot: views are made against its X window and placed above
    // the scene by the fork's X11 native views.
    val nativeViews = GraalNativeViewWindow(
        slots = { window.nativeViews },
        parentKind = dev.darkpyonix.composerust.protocol.NativeViewWire.PARENT_X11,
        measuredScale = { window.measure().scale },
    )
    window.resizable = options.resizable
    window.backdrop = false
    val heard = ArrayList<WindowEvent>()
    // Set once the scene's semantics exist; a reader's request is answered from them.
    var semanticsRef: NativeSemantics? = null
    val listener = object : WindowListener {
        // A screen reader on the AT-SPI bus asked a control to do something. The window
        // keeps the tree and answers its questions; this is the one thing it cannot do.
        override fun onAccessibilityAction(id: Int, action: Int, argument: String?): Boolean =
            semanticsRef?.perform(id, action, argument) ?: false

        override fun onEvent(event: WindowEvent) {
            nativeViews.onWindowEvent(event)
            heard.add(event)
        }

        override fun onScaleChanged(scale: Float) {
            nativeViews.onScaleChanged(scale)
        }

        // Queued with the rest, so the scene takes the new size on the loop's turn.
        override fun onTextScaleChanged(scale: Float) {
            heard.add(WindowEvent.TextScaleChanged(scale))
        }

        override fun onCloseRequested(): Boolean {
            closed = true
            return true
        }
    }
    val opened = window.open(
        WindowConfig(
            title = options.title,
            width = options.width,
            height = options.height,
            minWidth = options.minWidth,
            minHeight = options.minHeight,
            decorated = options.systemChrome,
            resizable = options.resizable,
        ),
        listener,
    )
    if (!opened) {
        System.err.println("compose-rust: X11 or a GLX visual is unavailable")
        singleWindow.shutdown()
        host.shutdown()
        return
    }
    val context = org.jetbrains.skia.DirectContext.makeGL()
    val measured = window.measure()
    WindowStartReport.windowOpened(measured.width, measured.height, measured.scale)

    val report = System.getenv("DXC_REPORT_INPUT") != null
    // Held rather than measured once. Everything that reads a size reads this: the scene,
    // the render target, and what the scene is told about the window it is in.
    var size = androidx.compose.ui.unit.IntSize(measured.width, measured.height)
    val textInput = NativeTextInput()
    // Input and resizing made up from inside the window, for the parity check. Unset, nothing runs.
    val synthetic = System.getenv("DXC_SYNTH")?.let { SyntheticInput(it) }
    val sceneThread = Thread.currentThread()
    val semantics = NativeSemantics(AccessibilityReport.forWindow { Thread.currentThread() === sceneThread }) { elements ->
        if (report) {
            System.err.println("compose-rust: the window has ${elements.size} things to say")
        }
        synthetic?.noteElements(elements)
        window.setAccessibility(elements)
    }
    semanticsRef = semantics
    // Kept rather than left to the scene. What a scene picks for itself is the toolkit's
    // queue, and the Host this renderer talks to is on this thread and invisible from
    // there.
    val work = FrameDispatcher()
    // The system's text size, the scene's font scale, followed while the window is open.
    val textScale = WindowTextScale(window.textScale())
    // The modifier keys held, which the scene's WindowInfo reports.
    val modifiers = WindowModifiers()
    val sceneFrames = SceneFrames(
        work = work,
        density = textScale.density(measured.scale),
        size = size,
        platformContext = NativePlatformContext(
            { size },
            textInput,
            semantics,
            window::setCursor,
            keyboardModifiers = { modifiers.value },
        ),
    )
    val scene = sceneFrames.scene
    WindowStartReport.sceneCreated(size.width, size.height, measured.scale)
    // The application's own tree, drawn by the same interpreter the toolkit path uses.
    // Nothing in it knows which of the two it is running on, which is the point.
    // Without the manager's frame the renderer draws the caption: a strip that moves the
    // window, the three buttons, and the edges that resize it. The window manager does the
    // moving and the resizing; what is drawn here is only where a press starts it.
    val framed = options.systemChrome
    val caption = if (framed) {
        dev.darkpyonix.composerust.runtime.WindowCaption.None
    } else {
        dev.darkpyonix.composerust.runtime.WindowCaption(height = linuxCaptionHeight, fullSize = host.table.window?.chrome == dev.darkpyonix.composerust.protocol.Chrome.FullSize)
    }
    val actions = if (framed) null else nativeWindowActions()
    scene.setContent {
        val drawnMenu = androidx.compose.runtime.remember {
            dev.darkpyonix.composerust.foundation.DrawnOsMenuPresenter()
        }
        val contextMenu = androidx.compose.runtime.remember(drawnMenu) {
            OsMenuContextMenuRepresentation(drawnMenu)
        }
        dev.darkpyonix.composerust.foundation.DrawnOsMenuHost(drawnMenu) {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.foundation.LocalContextMenuRepresentation provides contextMenu,
                dev.darkpyonix.composerust.foundation.LocalNativeViewWindow provides nativeViews,
            ) {
                NativeWindowContent(
                    host,
                    caption,
                    actions,
                    drag = { if (!framed) NativeCaptionDrag(linuxCaptionHeight, actions) },
                    overlay = { if (!framed && options.resizable) NativeResizeEdges() },
                    session = singleWindow,
                    setTitle = window::setTitle,
                )
            }
        }
    }
    val autoStarted = System.nanoTime()
    var iconSettled = false

    // A clock rather than a count of turns, because a turn and a frame are no longer the
    // same thing: a resize draws its own, and a count only the loop advanced would hand
    // two frames in a row the same time and stop whatever is animating between them. The
    // window says what the time is, on the monotonic clock the Host reads too.
    val frameClock = FrameClock(window::frameTimeNanos)
    var painted = false
    val frames = WindowFrames({ window.measure() }) { width, height, scale ->
        val fitted = androidx.compose.ui.unit.IntSize(width, height)
        val density = textScale.density(scale)
        // Told to the scene here, in the frame that is about to be drawn at that size,
        // because a drawable that fits and a scene that does not is a window drawing its
        // old size into a corner of its new one.
        if (scene.size != fitted || scene.density != density) {
            scene.density = density
            scene.size = fitted
        }
        size = fitted
        val begun = System.nanoTime()
        if (drawFrame(window, context, sceneFrames, frameClock.frameNanos(), fitted)) {
            painted = true
            LatencyTrace.frameDrawn(System.nanoTime() - begun)
            WindowStartReport.frameDrawn(fitted.width, fitted.height)
        }
    }
    try {
        // Before the first frame and before the first event is read, because the events
        // that mapped the window are already waiting and one of them is its first real
        // size. Inside the try, so that whatever happens next the window is left asking
        // nothing of a scene that has closed.
        X11Upcalls.setFramePainter { frames.draw() }
        // Work for this thread sent from another one ends the loop's wait at once, rather
        // than when the wait runs out: a worker's frame request reaches the scene's work, and
        // a coroutine resumed on the main dispatcher reaches that one.
        work.loopWake.attach(window::wake)
        FrameMainDispatcher.loopWake.attach(window::wake)
        // How often the Host was called against the clock this window should have, when asked.
        // The image cannot count the display's refreshes from here, so the window is held to a
        // timer at the fallback rate.
        val clockReport = fallbackFrameClockReport()
        while (!closed) {
            if (autoExitMillis != null &&
                (System.nanoTime() - autoStarted) / NANOS_PER_MILLI >= autoExitMillis
            ) {
                break
            }
            if (!iconSettled) iconSettled = applyNamedIcon(host, asked?.icon ?: 0)
            // The window's own turn, before anything is read from it. This thread is the
            // one the display server answers on, so the events of this frame arrive here
            // or not at all. Waiting the frame's length rather than sleeping afterwards,
            // because a window with nothing happening should rest rather than spin, and
            // because a resize that arrives during the wait is drawn inside it.
            WebViewLoop.wait(TURN_WAIT_MILLIS.toInt()) { millis, descriptors -> window.pump(millis, descriptors) }
            // A webview's own loop (WebKitGTK) runs once a turn while one lives, after the wait,
            // which its descriptors end as soon as one is readable.
            WebViewLoop.pump()
            clockReport?.poll()
            // Before the events and before the drawing. What is waiting here is the
            // scene's own work, and a list that asked for rows on the last frame wants
            // them in hand before this one is measured.
            FrameMainDispatcher.runPending()
            work.runPending()
            var anyHeard = false
            var drew = false
            // A modifier let go while another window had the keyboard is never heard here.
            modifiers.follow(window.isFocused)
            for (event in synthetic?.due(System.nanoTime(), size) ?: emptyList()) {
                if (event.kind == WindowEvent.TEXT_COMMIT) LatencyTrace.inputSent()
                // The parity script waits for these before it presses the shortcuts.
                LatencyTrace.mark("synthetic ${event.kind} sent")
                modifiers.heard(event)
                scene.receive(event)
                textInput.receive(event)
                anyHeard = true
            }
            if (synthetic != null && synthetic.resizeDue(System.nanoTime())) {
                LatencyTrace.phase = "resize"
                window.scriptedResize(SYNTHETIC_RESIZE_WIDTH, SYNTHETIC_RESIZE_HEIGHT, SYNTHETIC_RESIZE_STEPS, 8_000)
                LatencyTrace.phase = "idle"
            }
            if (synthetic != null && synthetic.exitDue(System.nanoTime())) break
            for (event in heard) {
                if (report && event.kind != WindowEvent.POINTER_MOVE) {
                    System.err.println("compose-rust: window heard $event")
                }
                if (event.kind == WindowEvent.FILES_ENTERED ||
                    event.kind == WindowEvent.FILES_DROPPED ||
                    event.kind == WindowEvent.FILES_EXITED
                ) {
                    routeFileDrop(0, event.kind, androidx.compose.ui.geometry.Offset(event.x, event.y)) {
                        window.readDroppedPaths()
                    }
                }
                textScale.receive(event)
                modifiers.heard(event)
                scene.receive(event)
                textInput.receive(event)
                anyHeard = true
            }
            heard.clear()
            // Only when there is something to draw. A window that is being resized has
            // already had its frame drawn by the resize, and a window where nothing is
            // happening should leave the screen alone.
            if (!painted || anyHeard || sceneFrames.needsFrame()) {
                drew = frames.draw()
            }
            // Every frame, and after the drawing. After, because that is when what is in
            // the window has been placed and can say where it is. Every frame, because a
            // tree that changed on the last one is a tree nobody has been told about, and
            // a window that has gone still is exactly where that would be forgotten.
            semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
            reportCaret(textInput)
        }
    } finally {
        work.loopWake.detach()
        FrameMainDispatcher.loopWake.detach()
        // Before the scene closes. A resize arriving between the two would otherwise ask a
        // scene that has gone to draw into a context that has gone with it.
        X11Upcalls.clearFramePainter()
        LatencyTrace.summary()
        if (System.getenv("DXC_REPORT_RESIZE") != null) System.err.println(window.resizeReport())
        scene.forgetPointer()
        sceneFrames.close()
        context.close()
        singleWindow.shutdown()
        host.shutdown()
    }
}

/**
 * One frame: take the framebuffer, let the scene paint it, give it to the screen.
 *
 * False where there was nothing to draw into, which is a closed window or one with no
 * pixels. The size is the caller's, measured in the same step that decided to draw, so that
 * what Skia is told and what the scene was told cannot disagree.
 */
private fun drawFrame(
    window: ForkX11Window,
    context: org.jetbrains.skia.DirectContext,
    frames: SceneFrames,
    nanos: Long,
    size: androidx.compose.ui.unit.IntSize,
): Boolean {
    // One frame of the frame-phase record: begun at the window's tick, written once the
    // frame is presented or skipped.
    framePhaseWindowTick(0)
    try {
        return drawSceneFrame(window, context, scene, nanos, size)
    } finally {
        framePhaseFrameDone()
    }
}

private fun drawSceneFrame(
    window: ForkX11Window,
    context: org.jetbrains.skia.DirectContext,
    scene: ComposeScene,
    nanos: Long,
    size: androidx.compose.ui.unit.IntSize,
): Boolean {
    if (!window.beginFrame()) return false
    val target = org.jetbrains.skia.BackendRenderTarget.makeGL(
        size.width, size.height, 0, 0, 0, GL_RGBA8,
    )
    val surface = org.jetbrains.skia.Surface.makeFromBackendRenderTarget(
        context,
        target,
        org.jetbrains.skia.SurfaceOrigin.BOTTOM_LEFT,
        org.jetbrains.skia.SurfaceColorFormat.RGBA_8888,
        org.jetbrains.skia.ColorSpace.sRGB,
        org.jetbrains.skia.SurfaceProps(org.jetbrains.skia.PixelGeometry.RGB_H),
    )
    if (surface == null) {
        target.close()
        return false
    }
    frames.render(surface.canvas.asComposeCanvas(), nanos)
    // Submitted, not only recorded. Skia keeps the frame in work of its own, and a buffer
    // swapped before that work runs is a buffer with nothing in it.
    framePhase(FramePhase.Draw) { surface.flushAndSubmit(true) }
    surface.close()
    target.close()
    framePhasePresent { window.present(size.width, size.height) }
    return true
}

/**
 * How long a turn of the loop is willing to wait for something to happen.
 *
 * A ceiling rather than a pace, and not how frames are timed: anything arriving sooner ends
 * the wait, a resize is drawn inside it rather than after it, and each frame is drawn at the
 * time the window reports.
 */
private const val TURN_WAIT_MILLIS = 16L

// The scripted drag of a parity run: the size every window is taken to, in the same steps.
private const val SYNTHETIC_RESIZE_WIDTH = 360
private const val SYNTHETIC_RESIZE_HEIGHT = 420
private const val SYNTHETIC_RESIZE_STEPS = 60
private const val NANOS_PER_MILLI = 1_000_000L

/** The caption strip a window with no frame of the system's draws for itself. */
internal val linuxCaptionHeight = 32.dp
