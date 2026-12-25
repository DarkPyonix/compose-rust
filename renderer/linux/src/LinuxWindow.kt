@file:OptIn(
    androidx.compose.ui.InternalComposeUiApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewLoop
import dev.darkpyonix.composerust.runtime.framePhaseFrameDone
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhaseBegin
import dev.darkpyonix.composerust.runtime.framePhaseEnd
import dev.darkpyonix.composerust.runtime.framePhasePresent
import dev.darkpyonix.composerust.runtime.framePhaseWindowTick
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.ComposeScene
import dev.darkpyonix.composerust.ui.SceneFrames
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.foundation.DrawnOsMenuHost
import dev.darkpyonix.composerust.foundation.DrawnOsMenuPresenter
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.runtime.LocalDisplayScale
import dev.darkpyonix.composerust.runtime.LocalSystemDarkObserver
import dev.darkpyonix.composerust.runtime.LocalWindowActions
import dev.darkpyonix.composerust.runtime.LocalZoom
import dev.darkpyonix.composerust.runtime.WindowActions
import dev.darkpyonix.composerust.runtime.Zoom
import java.lang.System
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.thisisthepy.compose.window.CaptionAction
import org.thisisthepy.compose.window.CaretRect
import org.thisisthepy.compose.window.FrameClock
import org.thisisthepy.compose.window.SystemTheme
import org.thisisthepy.compose.window.WindowConfig
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.WindowFrames
import org.thisisthepy.compose.window.WindowListener
import org.thisisthepy.compose.window.candidateSpot
import org.thisisthepy.compose.window.linux.CURSOR_ARROW
import org.thisisthepy.compose.window.linux.CURSOR_CROSSHAIR
import org.thisisthepy.compose.window.linux.CURSOR_HAND
import org.thisisthepy.compose.window.linux.CURSOR_TEXT
import org.thisisthepy.compose.window.linux.X11Window
import x11.PropModeReplace
import x11.XChangeProperty
import x11.XFlush
import x11.XInternAtom
import x11.glXGetCurrentDisplay
import x11.glXGetCurrentDrawable

/**
 * The Compose half of the window this renderer opens on X11: the scene, what is typed into it
 * and what a reader is told about it.
 *
 * The window itself, Xlib, GLX, the sync extension, the input method and the clipboard, is the
 * Compose fork's `extended/window/native/linux` module, which implements the common window
 * interface and knows nothing of Compose. This class listens to it and draws a scene into it,
 * and it is the only place the two meet.
 *
 * The one thing that window does that no toolkit window does, and the reason it exists: **the
 * frame that belongs to a resize is drawn from inside the handling of the resize.** The display
 * server has already moved the window's edge by the time the event arrives, and what is inside
 * that edge is whatever was last painted. A frame drawn on the next turn of the loop leaves a
 * strip of window that has been claimed and not painted, as wide as the speed of the hand times
 * how late the painting is. So the window hands the listener a resize event and expects the
 * frame drawn and presented before the call returns: [frames] is that, and it refuses a second
 * frame started on top of one already being drawn.
 */
internal class LinuxWindow private constructor(
    internal val x11: X11Window,
    private val title: String,
    /**
     * Where the scene's own work runs: here, on the thread that draws, once a frame.
     *
     * Kept rather than left to the scene. A scene left to choose hands its work to a dispatcher
     * of the library's choosing, and the Host this renderer talks to is on this thread and
     * invisible from every other. The renderer passes the one it installed as
     * `Dispatchers.Main`, so the application's main-thread work runs here too, in the same queue.
     */
    private val work: FrameDispatcher,
    internal val zoom: Zoom,
) : WindowListener {

    /** Whether to paint the mark that says where the drawing reaches; see [EdgeMark]. */
    private val edgeMark = EdgeMark.enabled()

    private val reportFrames = System.getenv("DXC_REPORT_FRAMES") != null
    private val reportInput = System.getenv("DXC_REPORT_INPUT") != null

    private var reportedZoomLevel: Int? = null
    private var reportedOs: Float? = null
    private var zoomDirty = true

    internal fun setZoomLevel(level: Int) {
        if (closed) return
        if (zoom.setLevel(level)) {
            zoomDirty = true
            x11.requestFrame()
        }
        reportZoom()
    }

    private fun reportZoom() {
        val listener = platformListener ?: return
        if (reportedZoomLevel != zoom.level || reportedOs != zoom.os) {
            reportedZoomLevel = zoom.level
            reportedOs = zoom.os
            listener.onZoomChanged(zoom.k, zoom.os, zoom.level)
        }
    }

    internal var colorScheme by mutableStateOf(ColorScheme.FollowSystem)

    /**
     * The scale of the screen the window is on, as the window last measured it.
     *
     * Snapshot state, so the content that tells the Host the density is composed again when
     * the window moves to a screen of another scale. Read from the window rather than from
     * the scene, whose Density also carries the zoom and starts at a placeholder that the
     * first frame corrects.
     */
    private var displayScale by mutableFloatStateOf(x11.measure().scale)

    internal fun resolvedDark(): Boolean = when (colorScheme) {
        ColorScheme.Dark -> true
        ColorScheme.Light -> false
        ColorScheme.FollowSystem -> x11.systemTheme() == SystemTheme.Dark
    }

    /**
     * Whether this window has the keyboard, as the window last said.
     *
     * Snapshot state, so that what reads it in composition is told when it changes: whether
     * the window is the active one decides whether a notification that asked to be shown only
     * when it is not is shown at all.
     */
    private var focused by mutableStateOf(true)

    /** The modifier keys held, which the scene's WindowInfo reports. */
    private val modifiers = WindowModifiers()

    /**
     * Runs once every turn of the loop, after the window has heard the server.
     *
     * For what reaches this process through a socket of its own rather than through the
     * display server: the session bus is read here, on the one thread this renderer has.
     */
    var onTurn: () -> Unit = {}

    /** What the window heard this turn, in order. Reused, because a frame is not the place to allocate a list. */
    private val heard = mutableListOf<WindowEvent>()

    /** Where committed and composing text goes. */
    private val textInput = NativeTextInput()

    /**
     * What the window would tell a reader who cannot see it, as the platform-neutral list the
     * other desktops hand their reader. Kept for the frame report below; the window itself
     * serves it on the AT-SPI bus and hands a reader's requests back to [onAccessibilityAction].
     */
    private var described: List<org.thisisthepy.compose.window.AccessibleElement> = emptyList()

    /** Input and resizing made up from inside the window, for the parity check. Unset, nothing runs. */
    private val synthetic = System.getenv("DXC_SYNTH")?.let { SyntheticInput(it) }

    /** The thread this window was made on, which is the one its scene runs on. */
    private val sceneThread = platform.posix.pthread_self()

    private val semantics = NativeSemantics(
        AccessibilityReport.forWindow { platform.posix.pthread_self() == sceneThread },
    ) { elements ->
        described = elements
        synthetic?.noteElements(elements)
        x11.setAccessibility(elements)
        if (reportFrames) {
            System.err.println(
                "compose-rust: the window holds ${described.size} things to say" +
                    (described.firstOrNull()?.let { ", the first being \"${it.label}\"" } ?: ""),
            )
        }
    }

    /** The field that asked to be typed into, kept to ask where its caret is. */
    private var inputRequest: PlatformTextInputMethodRequest? = null

    private val windowInfo = object : WindowInfo {
        override val isWindowFocused: Boolean get() = focused
        override val keyboardModifiers: PointerKeyboardModifiers get() = modifiers.value
        override val containerSize: IntSize
            get() = x11.measure().let { IntSize(it.width, it.height) }
    }

    private val platformContext: PlatformContext =
        object : PlatformContext by PlatformContext.Empty() {
            override val windowInfo get() = this@LinuxWindow.windowInfo
            override val semanticsOwnerListener get() = semantics

            override suspend fun startInputMethod(
                request: PlatformTextInputMethodRequest,
            ): Nothing {
                inputRequest = request
                try {
                    textInput.run(request)
                } finally {
                    inputRequest = null
                    x11.setImeActive(false)
                }
            }

            /**
             * The shape the pointer takes over whatever it is on.
             *
             * Compose names a few shapes and leaves the rest to the platform. One it does not
             * name becomes the arrow, which is what a pointer over something unremarkable looks
             * like anyway.
             */
            override fun setPointerIcon(pointerIcon: PointerIcon) {
                // A CSS `cursor` keyword: the fork's closest X cursor font glyph.
                val keyword = (pointerIcon as? dev.darkpyonix.composerust.foundation.CursorKeywordIcon)
                    ?.let { org.thisisthepy.compose.window.CursorShape.fromWire(it.keyword) }
                if (keyword != null) {
                    x11.setCursorShape(keyword)
                    return
                }
                x11.setCursor(
                    when (pointerIcon) {
                        PointerIcon.Hand -> CURSOR_HAND
                        PointerIcon.Text -> CURSOR_TEXT
                        PointerIcon.Crosshair -> CURSOR_CROSSHAIR
                        else -> CURSOR_ARROW
                    },
                )
            }
        }

    private val sceneFrames = SceneFrames(
        work = work,
        density = zoom.density(displayScale),
        size = x11.measure().let { IntSize(it.width, it.height) },
        platformContext = platformContext,
    )

    private val scene: ComposeScene = sceneFrames.scene

    init {
        // How far the start got, in the words the native image's window uses: the window is
        // open and the scene is made, at the size and density it was made with.
        val opened = x11.measure()
        WindowStartReport.windowOpened(opened.width, opened.height, opened.scale)
        WindowStartReport.sceneCreated(opened.width, opened.height, scene.density.density)
    }

    /** Whether anything has been drawn yet, so the first turn always draws one. */
    private var painted = false

    /**
     * Keeps a copy of every frame's pixels in [lastFrame], read back from the back buffer
     * before it is presented, for the check that compares the screen with what was drawn
     * (`HiDpiCheck.kt`). Off otherwise: the read back costs a copy of the whole frame.
     */
    internal var keepFrames = false

    /** The pixels of the last frame, as drawn, while [keepFrames] is on. */
    internal var lastFrame: HiDpiImage? = null
        private set

    /** How many frames reached the window. */
    internal var framesDrawn = 0
        private set

    /** The size of the back buffer the last frame was drawn into, in pixels. */
    internal var drawnSize = IntSize.Zero
        private set

    /** How many times the scene's density changed, which a change of the display scale does once. */
    internal var densityChanges = 0
        private set

    /** The density the scene is drawn at now. */
    internal val sceneDensity: Density get() = scene.density

    // The window says when each frame is drawn, on the monotonic clock the Host reads too, so
    // an animation moves at the speed of the wall clock whatever the refresh rate.
    private val frameClock = FrameClock(x11::frameTimeNanos)

    /**
     * The one place a frame is drawn from, whoever asked for it.
     *
     * The loop asks once a turn. The resize asks from inside the event that recorded the new
     * size. The size is read here rather than remembered, because the resize recorded it a
     * moment ago and nothing has told the loop.
     */
    private val frames = WindowFrames({ x11.measure() }) { width, height, scale ->
        framePhaseWindowTick(0)
        val frameBegun = System.nanoTime()
        val size = IntSize(width, height)
        val density = zoom.density(scale)
        if (scale > 0f && displayScale != scale) displayScale = scale
        // Told to the scene here, in the frame that is about to be drawn at that size, because
        // a framebuffer that fits and a scene that does not is a window drawing its old size
        // into a corner of its new one.
        if (scene.size != size || scene.density != density) {
            if (scene.density.density != density.density) densityChanges++
            scene.density = density
            scene.size = size
        }
        val nanos = frameClock.frameNanos()
        val begun = System.nanoTime()
        var submitting = false
        val drew = x11.draw(width, height) { canvas ->
            if (edgeMark) {
                EdgeMark.around(canvas, width, height) { sceneFrames.render(canvas.asComposeCanvas(), nanos) }
            } else {
                sceneFrames.render(canvas.asComposeCanvas(), nanos)
            }
            if (keepFrames) lastFrame = readCanvas(canvas, width, height)
            // The window submits the drawing to the GPU once this returns, which is part of
            // drawing it.
            framePhaseBegin(FramePhase.Draw)
            submitting = true
        }
        if (submitting) framePhaseEnd(FramePhase.Draw)
        if (drew) {
            painted = true
            framesDrawn++
            drawnSize = size
            LatencyTrace.frameDrawn(System.nanoTime() - begun)
            // The drawing goes to the server and then the manager is told, in that order. This
            // is the whole of what keeps a dragged edge attached to what is inside it.
            framePhasePresent { x11.present(width, height) }
            WindowStartReport.frameDrawn(width, height)
            if (frameWaiters.isNotEmpty()) {
                val waiting = frameWaiters.toList()
                frameWaiters.clear()
                for (waiter in waiting) waiter(nanos)
            }
        } else {
            x11.noFrame()
        }
        if (drew) FrameTimeReport.record(System.nanoTime() - frameBegun)
        framePhaseFrameDone()
    }

    internal val nativeViewWindow: LinuxNativeViewWindow = LinuxNativeViewWindow(this)

    override fun onEvent(event: WindowEvent) {
        nativeViewWindow.onWindowEvent(event)
        if (event.kind == WindowEvent.RESIZE) {
            // The window is waiting for the frame that belongs to this size.
            frames.draw()
            return
        }
        heard.add(event)
    }

    /**
     * The display's scale changed (`Xft.dpi`, read again by the window when the desktop writes
     * it). Nothing in the scene has invalidated, so the next turn is told to draw: the frame
     * reads the new scale from the window and lays the scene out at the new density. Without
     * this the old frame stays on the screen until something else asks for one.
     */
    override fun onScaleChanged(scale: Float) {
        zoomDirty = true
        nativeViewWindow.onScaleChanged(scale)
    }

    /**
     * The window manager of a multi-window application, which is told what the window hears.
     * Null for the one window of a single window application, which closes when asked.
     */
    internal var platformListener: PlatformWindowListener? = null
        set(value) {
            field = value
            reportedZoomLevel = null
            reportedOs = null
        }

    /** Whether [close] has run, so that a second call does nothing. */
    private var closed = false

    /** Who waits for the next frame to be drawn, the process's frame driver among them. */
    private val frameWaiters = ArrayList<(Long) -> Unit>()

    /** Calls [onFrame] with the frame time once this window has drawn its next frame. */
    internal fun addFrameWaiter(onFrame: (Long) -> Unit): (Long) -> Unit {
        frameWaiters.add(onFrame)
        return onFrame
    }

    internal fun removeFrameWaiter(waiter: (Long) -> Unit) {
        frameWaiters.remove(waiter)
    }

    /**
     * A close request is passed to the manager and the window stays: only the application
     * removing the node closes it. With no manager it is the user's word and the window closes.
     */
    override fun onCloseRequested(): Boolean {
        val listener = platformListener ?: return true
        listener.onCloseRequested()
        return false
    }

    override fun onFocusChanged(focused: Boolean) {
        platformListener?.onFocusChanged(focused)
    }

    override fun onMoved(bounds: org.thisisthepy.compose.window.WindowBounds) {
        platformListener?.onMoved(
            ScreenBounds(bounds.x.toFloat(), bounds.y.toFloat(), bounds.width.toFloat(), bounds.height.toFloat()),
        )
    }

    override fun onFollowEnded(cancelled: Boolean) {
        platformListener?.onFollowEnded(cancelled)
    }

    /** A screen reader asked a control to do something; the window serves the bus, the scene does it. */
    override fun onAccessibilityAction(id: Int, action: Int, argument: String?): Boolean =
        semantics.perform(id, action, argument)

    @Suppress("DEPRECATION")
    fun setContent(content: @Composable () -> Unit) {
        scene.setContent {
            val defaultClipboard = LocalClipboard.current
            val clipboard = remember(x11, defaultClipboard) {
                LinuxWindowClipboard(
                    readText = x11::readClipboardText,
                    writeText = x11::writeClipboardText,
                    native = { defaultClipboard.nativeClipboard },
                )
            }
            val clipboardManager = remember(x11) {
                LinuxWindowClipboardManager(
                    readText = x11::readClipboardText,
                    writeText = x11::writeClipboardText,
                )
            }
            val actions = remember(x11) {
                if (x11.caption().buttonsDrawnByScene) {
                    WindowActions(
                        minimise = { x11.performCaptionAction(CaptionAction.Minimize) },
                        maximise = { x11.performCaptionAction(CaptionAction.ToggleMaximize) },
                        close = { x11.performCaptionAction(CaptionAction.Close) },
                    )
                } else {
                    null
                }
            }
            val drawnMenu = remember { DrawnOsMenuPresenter() }
            DrawnOsMenuHost(drawnMenu) {
                CompositionLocalProvider(
                    LocalZoom provides zoom,
                    LocalDisplayScale provides displayScale,
                    LocalSystemDarkObserver provides { resolvedDark() },
                    LocalClipboard provides clipboard,
                    LocalClipboardManager provides clipboardManager,
                    LocalWindowActions provides actions,
                    // A node the application made a drag region (`WindowDrag(true)`) moves the
                    // window from the press it is holding: the window manager takes the pointer
                    // with _NET_WM_MOVERESIZE, so snapping and edge tiling are the manager's.
                    dev.darkpyonix.composerust.runtime.LocalWindowDrag provides { x11.startMove() },
                ) {
                    content()
                }
            }
        }
    }

    /**
     * Publishes [picture] as this X11 window's `_NET_WM_ICON` property so taskbars and
     * window switchers show the application's icon.
     */
    internal fun setIcon(picture: ImageBitmap): Boolean {
        if (closed) return false
        val pixels = linuxIconPixels(picture) ?: return false
        val data = netWmIconData(pixels.rgba, pixels.width, pixels.height) ?: return false
        return applyNetWmIcon(x11, data)
    }

    /**
     * Brings the window up: back from being minimised, and in front of the others.
     *
     * Asked of the window manager rather than done, because stacking is the manager's. The
     * request says it comes from a pager, which is the source a manager honours without its
     * focus stealing prevention: the press on a notification that led here was the user's.
     */
    fun raise() = x11.raise()

    /**
     * Runs the window until the reader closes it.
     *
     * The loop and the order of a turn are the other desktops', and each step in it is a defect
     * that has been found on one of them: a window that hears nothing, a list whose rows are
     * fetched on a thread with no Host, a screen redrawn sixty times a second while nothing is
     * happening, a tree nobody was told about.
     */
    fun run() {
        // Work for this thread sent from another one ends the wait in the pump at once, rather
        // than when the frame's wait runs out: a worker's frame request and a coroutine
        // resumed on `Dispatchers.Main` both arrive in [work].
        work.wakeLoop = x11::wake
        try {
            while (!x11.isClosed) {
                // The window's own turn, before anything is read from it. This thread is the one
                // the display server answers on, so the events of this frame arrive here or not
                // at all. Waiting the frame's length rather than sleeping afterwards, because a
                // window with nothing happening should rest rather than spin, and because a
                // resize that arrives during the wait is drawn inside it.
                // A webview's own loop (WebKitGTK) runs here too while one lives: its descriptors
                // end the wait as soon as one is readable, the wait is no longer than its next
                // timer, and what it has ready runs after the wait.
                WebViewLoop.wait(FRAME_MILLISECONDS.toInt()) { millis, descriptors -> x11.pump(millis, descriptors) }
                WebViewLoop.pump()
                focused = x11.isFocused
                onTurn()
                // Before the events and before the drawing. What is waiting here is the scene's
                // own work and whatever was sent to `Dispatchers.Main`, and a list that asked for
                // rows on the last frame wants them in hand before this one is measured. Work sent
                // from another thread asks for a frame, because what it changed is news to this one.
                val woken = work.takeWake()
                work.runPending()
                synthetic?.due(System.nanoTime(), x11.measure().let { IntSize(it.width, it.height) })?.forEach { event ->
                    if (event.kind == WindowEvent.TEXT_COMMIT) LatencyTrace.inputSent()
                    // The parity script waits for these before it presses the shortcuts.
                    LatencyTrace.mark("synthetic ${event.kind} sent")
                    heard.add(event)
                }
                if (synthetic != null && synthetic.resizeDue(System.nanoTime())) {
                    LatencyTrace.phase = "resize"
                    x11.scriptedResize(
                        SYNTHETIC_RESIZE_WIDTH, SYNTHETIC_RESIZE_HEIGHT, SYNTHETIC_RESIZE_STEPS,
                        SYNTHETIC_RESIZE_PAUSE_MILLISECONDS,
                    )
                    LatencyTrace.phase = "idle"
                }
                if (synthetic != null && synthetic.exitDue(System.nanoTime())) break
                processTurn(woken)
            }
        } finally {
            work.wakeLoop = {}
            LatencyTrace.summary()
            if (System.getenv("DXC_REPORT_RESIZE") != null) System.err.println(x11.resizeStats.report())
            close()
        }
    }

    /**
     * One turn of [run]'s loop for a check that drives the window itself: the server, the
     * scene's work, and [processTurn]. Waits up to a frame's length for the server first.
     */
    internal fun stepOnce() {
        WebViewLoop.wait(FRAME_MILLISECONDS.toInt()) { millis, descriptors -> x11.pump(millis, descriptors) }
        WebViewLoop.pump()
        focused = x11.isFocused
        onTurn()
        val woken = work.takeWake()
        work.runPending()
        processTurn(woken)
    }

    /** Reads whether the server says the window has the keyboard, for a loop that drives [processTurn]. */
    internal fun pollFocus() {
        focused = x11.isFocused
    }

    /**
     * What one turn does for this window once the connection has been pumped and the shared
     * work has run: hand the scene what the window heard, draw if there is a reason to, and
     * tell the reader and the input method. [woken] is whether work sent from another thread
     * arrived this turn, which is news to every window.
     */
    internal fun processTurn(woken: Boolean) {
        if (zoom.refresh()) zoomDirty = true
        reportZoom()
        val turnHeard = heard.isNotEmpty() || woken
        // A modifier let go while another window had the keyboard is never heard here.
        modifiers.follow(focused)
        for (event in heard) {
            if (reportInput && event.kind != WindowEvent.POINTER_MOVE) {
                System.err.println("compose-rust: window heard $event")
            }
            if (event.kind == WindowEvent.FILES_ENTERED ||
                event.kind == WindowEvent.FILES_DROPPED ||
                event.kind == WindowEvent.FILES_EXITED
            ) {
                routeFileDrop(event.kind, androidx.compose.ui.geometry.Offset(event.x, event.y)) {
                    event.text
                }
            }
            modifiers.heard(event)
            scene.receive(event)
            textInput.receive(event)
        }
        heard.clear()
        // Only when there is something to draw. A window that is being resized has
        // already had its frame drawn by the resize, and a window where nothing is
        // happening should leave the screen alone.
        val drew = if (!painted || zoomDirty || turnHeard || sceneFrames.needsFrame() || frameWaiters.isNotEmpty()) {
            frames.draw().also { if (it) zoomDirty = false }
        } else {
            false
        }
        // Every frame, and after the drawing. After, because that is when what is in the
        // window has been placed and can say where it is. Every frame, because a tree
        // that changed on the last one is a tree nobody has been told about, and a window
        // that has gone still is exactly where that would be forgotten.
        semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
        updateInputMethod()
    }

    /**
     * Gives the input method the keyboard while a field wants text, and tells it where the caret
     * is so that its candidate window opens under it. Asking again where it already is costs the
     * window nothing: it sends the server only a change.
     */
    private fun updateInputMethod() {
        val wanted = focused && textInput.isActive
        x11.setImeActive(wanted)
        if (!wanted) return
        val caret = inputRequest?.focusedRectInRoot?.invoke()?.let {
            CaretRect(it.left, it.top, it.right, it.bottom)
        }
        val spot = candidateSpot(caret, DENSITY) ?: return
        x11.setImeSpot(spot.first, spot.second)
    }

    internal fun close() {
        if (closed) return
        closed = true
        scene.forgetPointer()
        sceneFrames.close()
        x11.close()
    }

    companion object {
        /**
         * Opens the window, or answers null where there is no X11 display or no double
         * buffered GLX visual on it.
         */
        fun open(title: String, width: Int, height: Int): LinuxWindow? =
            open(WindowConfig(title = title, width = width, height = height))

        /**
         * Opens the window as [config] describes it. Whether it may be resized and the smallest
         * size it may be dragged to go to the window manager as size hints, which the platform
         * layer works out from the config, so they are settled before the window is mapped.
         *
         * [work] is where the scene's work runs. It must have been made on this thread, which is
         * the one the window is run on.
         */
        fun open(
            config: WindowConfig,
            work: FrameDispatcher = FrameDispatcher(),
            zoom: Zoom = Zoom(nativeLinuxTextScale(), nativeLinuxZoomLevelStore()),
        ): LinuxWindow? {
            val x11 = X11Window()
            // The listener is the window being made, and the window cannot exist before the
            // platform does, so it is handed over once both are there.
            val handoff = Handoff()
            if (!x11.open(config, handoff)) {
                return null
            }
            val window = LinuxWindow(x11, config.title, work, zoom)
            handoff.target = window
            return window
        }

        /** Forwards to the window once it exists, and holds nothing back before that. */
        private class Handoff : WindowListener {
            var target: LinuxWindow? = null

            override fun onEvent(event: WindowEvent) {
                target?.onEvent(event)
            }

            override fun onScaleChanged(scale: Float) {
                target?.onScaleChanged(scale)
            }

            override fun onCloseRequested(): Boolean = target?.onCloseRequested() ?: true

            override fun onFocusChanged(focused: Boolean) {
                target?.onFocusChanged(focused)
            }

            override fun onMoved(bounds: org.thisisthepy.compose.window.WindowBounds) {
                target?.onMoved(bounds)
            }

            override fun onFollowEnded(cancelled: Boolean) {
                target?.onFollowEnded(cancelled)
            }

            override fun onAccessibilityAction(id: Int, action: Int, argument: String?): Boolean =
                target?.onAccessibilityAction(id, action, argument) ?: false
        }

        private const val FRAME_MILLISECONDS = 16L

        // The scripted drag of a parity run: the size every window is taken to, in the same steps.
        private const val SYNTHETIC_RESIZE_WIDTH = 360
        private const val SYNTHETIC_RESIZE_HEIGHT = 420
        private const val SYNTHETIC_RESIZE_STEPS = 60
        private const val SYNTHETIC_RESIZE_PAUSE_MILLISECONDS = 8L

        private const val DENSITY = 1.0f
    }
}

/**
 * Compose [Clipboard] backed by the X11 window's CLIPBOARD selection so drawn text menus
 * enable Paste only when clipboard text is present and execute Cut/Copy/Paste through X11.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal class LinuxWindowClipboard(
    private val readText: () -> String?,
    private val writeText: (String) -> Unit,
    private val native: () -> NativeClipboard,
) : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? =
        readText()?.takeIf { it.isNotEmpty() }?.let { ClipEntry.withPlainText(it) }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        writeText(clipEntry?.getPlainText().orEmpty())
    }

    override val nativeClipboard: NativeClipboard
        get() = native()
}

/**
 * Legacy [ClipboardManager] backed by the same X11 CLIPBOARD selection for callers that still
 * read [LocalClipboardManager].
 */
@Suppress("DEPRECATION")
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal class LinuxWindowClipboardManager(
    private val readText: () -> String?,
    private val writeText: (String) -> Unit,
) : ClipboardManager {
    override fun getText(): AnnotatedString? =
        readText()?.takeIf { it.isNotEmpty() }?.let { AnnotatedString(it) }

    override fun setText(annotatedString: AnnotatedString) {
        writeText(annotatedString.text)
    }

    override fun hasText(): Boolean = !readText().isNullOrEmpty()

    override fun getClip(): ClipEntry? =
        readText()?.takeIf { it.isNotEmpty() }?.let { ClipEntry.withPlainText(it) }

    @Suppress("GetterSetterNames")
    override fun setClip(clipEntry: ClipEntry?) {
        writeText(clipEntry?.getPlainText().orEmpty())
    }
}

/** RGBA premultiplied pixels read from a Compose [ImageBitmap] for `_NET_WM_ICON`. */
internal class LinuxIconPixels(val rgba: ByteArray, val width: Int, val height: Int)

/** Reads [picture] as premultiplied RGBA bytes, or null if Skia cannot read it in that form. */
internal fun linuxIconPixels(picture: ImageBitmap): LinuxIconPixels? {
    val bitmap = picture.asSkiaBitmap()
    if (bitmap.width <= 0 || bitmap.height <= 0) return null
    val info = ImageInfo(bitmap.width, bitmap.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    val rgba = bitmap.readPixels(info, info.minRowBytes) ?: return null
    return LinuxIconPixels(rgba, bitmap.width, bitmap.height)
}

/**
 * Encodes premultiplied RGBA pixels into the EWMH `_NET_WM_ICON` format: width, height,
 * then one 32-bit straight ARGB value per pixel stored in native `unsigned long` words.
 */
internal fun netWmIconData(rgba: ByteArray, width: Int, height: Int): ULongArray? {
    if (width <= 0 || height <= 0) return null
    val pixels = width.toLong() * height.toLong()
    if (pixels <= 0L || pixels * 4L > rgba.size.toLong()) return null
    val count = pixels.toInt()
    val data = ULongArray(count + 2)
    data[0] = width.toULong()
    data[1] = height.toULong()
    for (index in 0 until count) {
        val base = index * 4
        var r = rgba[base].toInt() and 0xFF
        var g = rgba[base + 1].toInt() and 0xFF
        var b = rgba[base + 2].toInt() and 0xFF
        val a = rgba[base + 3].toInt() and 0xFF
        if (a != 0 && a != 255) {
            r = ((r * 255 + a / 2) / a).coerceAtMost(255)
            g = ((g * 255 + a / 2) / a).coerceAtMost(255)
            b = ((b * 255 + a / 2) / a).coerceAtMost(255)
        }
        data[index + 2] = (a.toULong() shl 24) or (r.toULong() shl 16) or (g.toULong() shl 8) or b.toULong()
    }
    return data
}

/** Writes [data] to the X11 window's `_NET_WM_ICON` property via its active GLX drawable. */
internal fun applyNetWmIcon(x11: X11Window, data: ULongArray): Boolean {
    if (data.size < 3 || !x11.makeCurrent()) return false
    val display = glXGetCurrentDisplay() ?: return false
    val drawable = glXGetCurrentDrawable()
    if (drawable == 0uL) return false
    val atom = XInternAtom(display, "_NET_WM_ICON", 0)
    val cardinal = XInternAtom(display, "CARDINAL", 0)
    if (atom == 0uL || cardinal == 0uL) return false
    data.usePinned { pinned ->
        XChangeProperty(
            display,
            drawable,
            atom,
            cardinal,
            32,
            PropModeReplace,
            pinned.addressOf(0).reinterpret(),
            data.size,
        )
    }
    XFlush(display)
    return true
}
