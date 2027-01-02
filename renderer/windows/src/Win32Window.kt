@file:OptIn(
    androidx.compose.ui.InternalComposeUiApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.framePhaseFrameDone
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhase
import dev.darkpyonix.composerust.runtime.framePhasePresent
import dev.darkpyonix.composerust.runtime.framePhaseResizeDraw
import dev.darkpyonix.composerust.runtime.framePhaseWindowTick
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.WindowInfo
import dev.darkpyonix.composerust.ui.SceneFrames
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.foundation.BlockingOsMenuPresenter
import dev.darkpyonix.composerust.foundation.WindowsBlockingOsMenu
import dev.darkpyonix.composerust.foundation.WindowsMediaSession
import dev.darkpyonix.composerust.foundation.runOsMenuAfterFrame
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.ui.node.LayoutProfile
import java.lang.System
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.value
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlin.math.roundToInt
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.WindowMeasurement
import org.thisisthepy.compose.window.windows.Win32Cursor
import org.thisisthepy.compose.window.windows.Win32Loop
import org.thisisthepy.compose.window.windows.Win32NativeWindow

// The window itself is the Compose fork's windows-shared module: its C
// (`extended/window/windows-shared/c/win32_window.c`), compiled for MSVC by
// `desktop/scripts/build-windows.sh` and linked into the same executable, and the
// Kotlin/Native layer over it (`Win32NativeWindow`, `Win32Loop`), which this links as
// org.thisisthepy.compose.window:windows-shared. What is here is the scene: what it draws and
// what it is told.

/**
 * A window of this renderer's own on Windows, drawn into with Skia through Direct3D 12 and with
 * no toolkit in between.
 *
 * The Kotlin/Native twin of the native image's `Win32Window.kt`, and the same window: the
 * fork's C opens it, owns the device and the swapchain, translates messages into the shared event
 * record, composes text through IMM32 and answers UI Automation. What is here is what a scene
 * needs from all that, drawn the same way the native image draws it.
 *
 * The frame that belongs to a resize is drawn from inside the resize. While the reader drags an
 * edge, Windows runs a loop of its own inside the message that began the drag and this thread's
 * own loop does not get another turn until the drag ends. The C side calls back into
 * [draw] from there, and a frame already being drawn refuses a second one
 * rather than nesting it.
 */
internal class Win32Window private constructor(
    private val native: Win32NativeWindow,
    private val context: DirectContext,
    measured: WindowMeasurement,
    /**
     * One window of several. The C window keeps a record per window, and the calls that name
     * none run for the selected one, so a window of several selects itself before each (see
     * [select]); a window on its own never does, which is what keeps its path as it was.
     */
    private val multi: Boolean = false,
    /** The time of the next frame, shared by every window of a process; null for a window on its own. */
    private val frameNanos: (() -> Long)? = null,
) {

    /** The `Window` node this window draws, 0 for a window on its own. */
    var nodeId = 0

    private val reportInput = System.getenv("DXC_REPORT_INPUT") != null

    init {
        // Counted among the windows whose showing lets the media controls attach.
        WindowsMediaSession.visibility.opened(this)
    }

    /** The size the scene was last told. Changed only where a frame finds the buffer is new. */
    private var size = IntSize(measured.width, measured.height)

    private val textInput = NativeTextInput()

    /** Whether the window is maximised, for the caption's maximise or restore glyph. */
    val maximised = androidx.compose.runtime.mutableStateOf(false)

    /** What a selection offers when Compose asks the platform's toolbar, drawn by the system. */
    private val textToolbar = Win32TextToolbar { native.window }

    /**
     * The flags this window's own text edit menu was last given (`Win32EditMenu.flagsFor`):
     * 0 while it is off. Read by the checks.
     */
    var editMenuFlags = 0
        private set

    /**
     * When this window's own text edit menu is on: while a field has focus, unless the
     * application draws its menu ([Win32EditMenu.systemMenu]) or took this press for one.
     */
    private val editMenu = SystemEditMenuGate(Win32EditMenu.systemMenu) { field ->
        val flags = Win32EditMenu.flagsFor(field)
        editMenuFlags = flags
        Win32EditMenu.set(native.window, flags)
    }

    /** Whether a field had the keyboard when the edit menu was last brought up to date. */
    private var editMenuFocused = false

    /** Handed to UI Automation, which the C side answers for. */
    /** The thread this window was made on, which is the one its scene runs on. */
    private val sceneThread = platform.windows.GetCurrentThreadId()

    private val semantics = NativeSemantics(
        AccessibilityReport.forWindow { platform.windows.GetCurrentThreadId() == sceneThread },
    ) { elements -> native.setAccessibility(elements) }

    /** Where the scene's own work runs: here, on the thread that draws, once a frame. */
    private val work = FrameDispatcher()

    /**
     * Whether the window is the active one. A window on its own starts from
     * whether it is active and follows the activations it reports, read once a turn in [run];
     * a window of several is told by the window manager, which reads the same reports.
     */
    private val activation = WindowActivation(initial = if (multi) true else windowIsActive()) {
        if (multi) null else memScopedActivation()
    }
    val focused = activation.focused

    /** The modifier keys held, which the scene's WindowInfo reports. */
    private val modifiers = WindowModifiers()

    /** Called with the frame's time after each frame that reached the swapchain. Windows of several only. */
    var afterFrame: ((Long) -> Unit)? = null

    /** Whether something asked for a frame that the scene itself does not know of. Windows of several only. */
    var frameWanted: () -> Boolean = { false }

    /** Set once the window is destroyed; nothing is drawn or read after that. */
    var gone = false
        private set

    /** Whether a button went down in this window and has not come up. Windows of several only. */
    private var pointerHeld = false

    /** The held pointer was taken from the content: what is left of its gesture is not the content's. */
    private var pointerWithheld = false

    /** The scene has yet to be told the gesture is over, which it is told between two events. */
    private var pointerCancelPending = false

    /** The handle of the window, which names it to the C side. */
    val handle: COpaquePointer get() = native.window

    /**
     * The window's place for the Host's platform views, provided to its content as
     * `LocalNativeViewWindow`. It hears the window's events after the scene and the scale of
     * every frame.
     */
    val nativeViews = WindowsNativeViewWindow(native)

    /** How many pixels a point is on the monitor the window is on. */
    fun pixelsPerPoint(): Float = native.measure().scale

    /**
     * This window's entry menus as Windows' own popup menus, anchored in its pixels. Its content
     * is given this as `LocalOsMenuPresenter` ([WindowsPlatformLocals]), and [step] and [turn]
     * put a waiting menu up after the frame, once the frame has been presented.
     */
    val osMenu = BlockingOsMenuPresenter(WindowsBlockingOsMenu({ native.window }, { pixelsPerPoint() }))

    /** Whether an entry menu waits to go up, so the loop must not wait on the message queue. */
    val osMenuWaiting: Boolean get() = osMenu.waiting

    private val windowInfo = object : WindowInfo {
        override val isWindowFocused: Boolean get() = focused.value
        override val containerSize: IntSize get() = size
        override val keyboardModifiers: PointerKeyboardModifiers get() = modifiers.value
    }

    private val platformContext: PlatformContext =
        object : PlatformContext by PlatformContext.Empty() {
            override val windowInfo get() = this@Win32Window.windowInfo
            override val textToolbar get() = this@Win32Window.textToolbar
            override val semanticsOwnerListener get() = semantics

            override suspend fun startInputMethod(
                request: PlatformTextInputMethodRequest,
            ): Nothing = textInput.run(request)

            /**
             * The shape the pointer takes over whatever it is on. The numbering is the C
             * side's, the same one every desktop window here answers to.
             */
            override fun setPointerIcon(pointerIcon: PointerIcon) {
                this@Win32Window.select()
                // A CSS `cursor` keyword: the fork's closest IDC_* shape for it.
                val keyword = (pointerIcon as? dev.darkpyonix.composerust.foundation.CursorKeywordIcon)
                    ?.let { org.thisisthepy.compose.window.CursorShape.fromWire(it.keyword) }
                if (keyword != null) {
                    Win32Loop.setCursorShape(keyword)
                    return
                }
                Win32Loop.setCursor(
                    when (pointerIcon) {
                        PointerIcon.Hand -> Win32Cursor.HAND
                        PointerIcon.Text -> Win32Cursor.TEXT
                        PointerIcon.Crosshair -> Win32Cursor.CROSSHAIR
                        else -> Win32Cursor.ARROW
                    },
                )
            }
        }

    /** The system's text size, which the scene gets as its font scale and follows when it changes. */
    private val textScale = WindowTextScale(Win32Loop.textScale())

    private val frames = SceneFrames(
        work = work,
        density = textScale.density(measured.scale),
        size = size,
        platformContext = platformContext,
    )

    private val scene: ComposeScene = frames.scene

    private var nanos = 0L
    /** This window's own clock, for a window on its own; one of several reads [frameNanos]. */
    private val ownTime = WindowFrameTime()
    private var drawing = false
    private var painted = false
    private var drew = false

    /**
     * Keeps a copy of every frame's pixels in [lastFrame], read back from the buffer after it
     * was drawn, for the check that compares the screen with what was drawn
     * (`HiDpiCheck.kt`). Off otherwise: the read back costs a copy of the whole frame.
     */
    internal var keepFrames = false

    /** The pixels of the last frame, as drawn, while [keepFrames] is on. */
    internal var lastFrame: HiDpiImage? = null
        private set

    /** How many frames reached the window. */
    internal var framesDrawn = 0
        private set

    /** The size of the buffer the last frame was drawn into, in pixels. */
    internal var drawnSize = IntSize.Zero
        private set

    /** How many times the scene's density changed, which a change of the display scale does once. */
    internal var densityChanges = 0
        private set

    /** The density the scene is drawn at now. */
    internal val sceneDensity: Density get() = scene.density

    /**
     * Draws [paint] into a texture of [width] by [height] pixels on this window's own Direct3D
     * context, in the swapchain's colour type, colour space, origin and pixel geometry, and
     * reads it back; null where the texture could not be made or read. For the check that
     * compares the screen with Compose drawn off the screen, which has to draw that reference
     * with the rasteriser the window's frames use (`HiDpiCheck.kt`).
     */
    internal fun drawOnContext(width: Int, height: Int, paint: (Canvas) -> Unit): HiDpiImage? {
        if (gone || width <= 0 || height <= 0) return null
        select()
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
        val surface = runCatching {
            Surface.makeRenderTarget(context, false, info, 0, SurfaceOrigin.TOP_LEFT, SurfaceProps(PixelGeometry.RGB_H))
        }.getOrNull() ?: return null
        try {
            paint(surface.canvas)
            surface.flushAndSubmit(true)
            return readSurface(surface, width, height)
        } finally {
            surface.close()
        }
    }

    fun setContent(content: @Composable () -> Unit) {
        // No parent composition: the scene composes under its own frame recomposer.
        scene.setContent(content = content)
        if (!multi) WindowStartReport.sceneCreated(size.width, size.height, scene.density.density)
    }

    /** Holds the window until it closes. */
    fun run() {
        begin()
        // Rests only when the last turn found nothing to do. A frame that drew has already
        // waited for the screen inside Present, and waiting again would halve the rate of
        // anything that animates.
        var busy = true
        if (System.getenv("DXC_HITTEST_CHECK") == "1") native.debugHitTest()
        while (!Win32Loop.closed) {
            busy = step(busy)
            // Between turns, where no frame is in flight: the frame report reads the Host
            // frames and the display's refreshes together here, when frames are reported.
            WindowsFrameClockReport.poll()
        }
    }

    /** What [run] does before its loop: from here on a resize draws this window. */
    internal fun begin() {
        resizing = this
        installResizeCallback()
    }

    /**
     * One turn of [run]'s loop. [busy] is what the turn before answered, and a turn that
     * follows one with nothing to do waits a frame's length for the system first. True when
     * this turn heard something or drew.
     */
    internal fun step(busy: Boolean): Boolean {
        drew = false
        // The window's own turn, before anything is read from it. This thread is the one
        // Windows delivers to, so the messages of this frame arrive here or not at all.
        Win32Loop.pump(if (busy || osMenu.waiting) 0.0 else FRAME_SECONDS)
        deliverWindowsFileDialogs()
        // The media keys pressed since the last turn, and the controls attached once the
        // window they belong to is shown.
        WindowsMediaSession.poll()
        work.runPending()
        if (DrawBench.due()) DrawBench.run(frames, context) { nanos }
        if (ResizeMetrics.due()) {
            ResizeMetrics.run(
                phase = { name ->
                    System.err.println(
                        "compose-rust: metrics phase $name ${ResizeMetrics.summary()} " +
                            "skia_cache_limit_mb=${context.resourceCacheLimit / 1048576}",
                    )
                    Win32Loop.reportMetrics(name)
                },
                resize = { from, to, steps ->
                    native.debugResize(from.first, from.second, to.first, to.second, steps, 0)
                },
            )
        }
        // After the pump, which is when WM_ACTIVATE arrives. A change invalidates what
        // reads isWindowFocused, so the frame below draws it.
        activation.poll()
        // A modifier let go while another window had the keyboard is never heard here.
        modifiers.follow(focused.value)
        var heard = false
        Win32EditMenu.current = editMenu
        for (event in Win32Loop.drainEvents()) {
            if (reportInput && event.kind != WindowEvent.POINTER_MOVE) {
                System.err.println("compose-rust: window heard $event")
            }
            // A reader's request goes to the control it names, not to the scene as input.
            if (semantics.receive(event)) {
                heard = true
                continue
            }
            textScale.receive(event)
            receiveVisibility(this, event)
            // Files let go over the window go to the node under them.
            routeFileDrop(nodeId, event)
            modifiers.heard(event)
            scene.receive(event)
            nativeViews.receive(event)
            textInput.receive(event)
            noteForEditMenu(event)
            heard = true
        }
        if (!painted || heard || frames.needsFrame()) {
            draw()
        }
        updateEditMenu(changed = heard || drew)
        // After the drawing, because that is when what is in the window has been placed.
        semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
        // Last, with the frame presented and nothing of the scene's on the stack:
        // `TrackPopupMenuEx` runs the system's menu loop until the menu closes.
        val menu = runOsMenuAfterFrame(osMenu)
        return heard || drew || menu
    }

    /**
     * Makes this the window the C calls that name none are about. Only a window of several
     * does anything here.
     */
    fun select() {
        if (multi) selectWindow(native.window)
    }

    /**
     * One turn of a window of several: its scene's work, what it heard, and a frame when there
     * is a reason to draw one. The process's message queue was served before this, once for
     * every window. True when this window heard something or drew, so the loop does not rest.
     */
    fun turn(): Boolean {
        if (gone) return false
        select()
        drew = false
        work.runPending()
        applyPointerCancel()
        WindowsMediaSession.poll()
        // The window manager sets [focused] for a window of several.
        modifiers.follow(focused.value)
        var heard = false
        Win32EditMenu.current = editMenu
        for (event in Win32Loop.drainEvents()) {
            if (reportInput && event.kind != WindowEvent.POINTER_MOVE) {
                System.err.println("compose-rust: window heard $event")
            }
            // A reader's request goes to the control it names, not to the scene as input.
            if (semantics.receive(event)) {
                heard = true
                // The control may have closed this window, as a handler of an event may.
                if (gone) return true
                continue
            }
            textScale.receive(event)
            receiveVisibility(this, event)
            routeFileDrop(nodeId, event)
            modifiers.heard(event)
            if (!withheld(event)) scene.receive(event)
            nativeViews.receive(event)
            textInput.receive(event)
            noteForEditMenu(event)
            heard = true
            // The application may have removed this window while handling the event.
            if (gone) return true
            // A handler of that event may have torn a window off under the pointer.
            applyPointerCancel()
        }
        if (!painted || heard || frames.needsFrame() || frameWanted()) {
            draw()
        }
        if (gone) return true
        updateEditMenu(changed = heard || drew)
        semantics.pushIfChanged(scene.density.density, afterDrawing = drew)
        // Last, with the frame presented and nothing of the scene's on the stack:
        // `TrackPopupMenuEx` runs the system's menu loop until the menu closes. The other
        // windows' messages arrive meanwhile and wait in their records for their turns.
        val menu = runOsMenuAfterFrame(osMenu)
        return heard || drew || menu
    }

    /**
     * A release of the secondary button ends a press the application took for a menu of its
     * own, and the window's edit menu comes back on. Read after the scene had the event, and
     * so after the window had already decided whether that release put its menu up.
     */
    private fun noteForEditMenu(event: WindowEvent) {
        if (event.kind == WindowEvent.POINTER_UP && event.buttons and WindowEvent.SECONDARY_HELD == 0) {
            editMenu.pointerReleased()
        }
    }

    /**
     * Tells the window's edit menu whether a field has the keyboard and what it allows. The
     * field's state only moves with an event or a frame, so it is read again only after one
     * ([changed]) or when a field gained or lost the keyboard.
     */
    private fun updateEditMenu(changed: Boolean) {
        if (gone) return
        val active = textInput.isActive
        if (!changed && active == editMenuFocused) return
        editMenuFocused = active
        val value = if (active) textInput.focusedValue() else null
        select()
        editMenu.update(
            focused = value != null,
            hasSelection = value != null && !value.selection.collapsed,
            hasText = value != null && value.text.isNotEmpty(),
        )
    }

    /** Whether a text field of this window has the keyboard. Read by the checks. */
    val textFieldFocused: Boolean get() = textInput.isActive

    /**
     * Takes the pointer that is held down in this window away from its content: the node that
     * had it is told the gesture was cancelled, and the rest of that gesture (the moves with
     * the button still down, and the release) is kept from the scene. The next press is a
     * new gesture. True when a pointer was held, false when there was nothing to end.
     *
     * The scene is told between two events and never from inside one. This is called from a
     * batch, and a batch can be the answer to a pointer event the scene is still handing
     * out; Compose drops a cancel that arrives in the middle of that.
     */
    fun cancelPointerInput(): Boolean {
        if (gone || !pointerHeld) return false
        pointerHeld = false
        pointerWithheld = true
        pointerCancelPending = true
        return true
    }

    private fun applyPointerCancel() {
        if (!pointerCancelPending || gone) return
        pointerCancelPending = false
        scene.cancelPointerInput()
    }

    /**
     * Follows the buttons, and answers whether [event] belongs to a gesture that was taken
     * from the content with [cancelPointerInput]. The window keeps the mouse captured until
     * the button comes up, so those events still arrive here.
     */
    private fun withheld(event: WindowEvent): Boolean {
        when (event.kind) {
            WindowEvent.POINTER_DOWN -> {
                pointerHeld = true
                pointerWithheld = false
            }
            WindowEvent.POINTER_UP -> {
                pointerHeld = false
                if (pointerWithheld) {
                    pointerWithheld = false
                    return true
                }
            }
            WindowEvent.POINTER_MOVE -> if (pointerWithheld) {
                if (event.buttons != 0) return true
                // No button is down any more: the release was lost with the capture.
                pointerWithheld = false
            }
        }
        return false
    }

    /** What a caption button of this window asks: 0 minimises, 1 maximises or restores, 2 closes. */
    fun perform(which: Int) {
        select()
        Win32Loop.action(which)
    }

    /** Hands a press in an application-owned caption strip or drag region to Windows' move loop. */
    fun beginDrag() {
        if (gone) return
        select()
        beginWindowDrag()
    }

    /**
     * Destroys the window now and leaves the scene and the GPU objects for [release], which
     * the loop calls once nothing is inside the scene any more. Closing a scene from inside
     * the event that asked for it would take it down in the middle of its own input.
     */
    fun destroy() {
        if (gone) return
        gone = true
        live.remove(native.window.rawValue.toLong())
        WindowsMediaSession.visibility.closed(this)
        if (live.isEmpty()) Win32Loop.setDrawCallback(null)
        destroyHandle(native.window)
    }

    /** Takes the scene and everything under it down after [destroy]. */
    fun release() {
        scene.forgetPointer()
        frames.close()
        context.close()
        releaseHandle(native.window)
    }

    /** In this order: a message dispatched after the scene has closed would draw into it. */
    fun close() {
        WindowsMediaSession.visibility.closed(this)
        Win32Loop.setDrawCallback(null)
        resizing = null
        scene.forgetPointer()
        frames.close()
        context.close()
    }

    /** Draws one frame unless one is already being drawn. */
    fun draw(): Boolean {
        if (drawing || gone) return false
        drawing = true
        try {
            select()
            // The scene's own work first: during a drag of the window's edge this is the only
            // place that runs at all.
            work.runPending()
            val shared = frameNanos
            nanos = if (shared != null) shared() else ownTime.next()
            ResizeMetrics.frameBegin()
            framePhaseWindowTick(0)
            // While the window is changing size the C side asks for the frame in CPU
            // pixels, which it copies into the window before the resize returns.
            val drawn = if (Win32Loop.rasterFrameWanted) drawRasterFrame() else drawFrame()
            ResizeMetrics.frameEnd(size.width, size.height)
            framePhaseFrameDone()
            if (drawn) {
                painted = true
                drew = true
                framesDrawn++
                drawnSize = size
                if (!multi) WindowStartReport.frameDrawn(size.width, size.height)
                afterFrame?.invoke(nanos)
            }
        } finally {
            drawing = false
        }
        return true
    }

    /**
     * One frame: take a buffer, let the scene paint it, give it to the screen.
     *
     * False where there was nothing to draw into. A minimised window answers that for as long
     * as it stays down, and a swapchain that could not be made to fit a new size answers it
     * once.
     */
    private fun drawFrame(): Boolean {
        val resource = native.beginFrame() ?: return false
        // Read every frame, written only on a change: maximising resizes, and a resize draws.
        val zoomed = platform.windows.IsZoomed(native.window.reinterpret()) != 0
        if (maximised.value != zoomed) maximised.value = zoomed
        // After the buffer and not before it: that is where a swapchain waiting to be refitted
        // is refitted, and what is measured here is the buffer that came back.
        val measured = native.measure()
        val fitted = IntSize(measured.width, measured.height)
        val density = textScale.density(measured.scale)
        if (scene.size != fitted || scene.density != density) {
            if (scene.density.density != density.density) densityChanges++
            scene.density = density
            scene.size = fitted
        }
        size = fitted
        val target = BackendRenderTarget.makeDirect3D(
            measured.width,
            measured.height,
            resource.rawValue,
            SWAPCHAIN_FORMAT,
            // One sample and one level: a swapchain buffer is neither multisampled nor
            // mipmapped.
            1,
            1,
        )
        val surface = Surface.makeFromBackendRenderTarget(
            context,
            target,
            SurfaceOrigin.TOP_LEFT,
            SurfaceColorFormat.BGRA_8888,
            ColorSpace.sRGB,
            SurfaceProps(PixelGeometry.RGB_H),
        )
        if (surface == null) {
            // Not ended: ending moves the texture from render target to present, and Skia
            // never put it in render target, so that barrier would be invalid.
            target.close()
            return false
        }
        frames.render(surface.canvas.asComposeCanvas(), nanos)
        // After the layout of this frame, so the views placed again for a new scale are placed
        // where it put them; they reach the screen with this frame (the window places them
        // after the present).
        nativeViews.scaleSeen(measured.scale)
        // Submitted, not only recorded: a buffer presented before Skia's command list runs is
        // a buffer with nothing in it.
        framePhase(FramePhase.Draw) { surface.flushAndSubmit(true) }
        // Before the buffer is given to the screen, which takes it away.
        if (keepFrames) lastFrame = readSurface(surface, measured.width, measured.height)
        surface.close()
        target.close()
        // Waits for the screen, so there is no sleep after this.
        framePhasePresent { native.endFrame() }
        return true
    }

    /**
     * One resize frame on the CPU: the same scene, drawn by Skia's raster backend into the
     * pixels the C side hands over (its DIB), at the size the window is becoming.
     *
     * The same colour type order as the window's buffer reads (BGRA is the DIB's byte order),
     * the same colour space and the same pixel geometry as the GPU frame, so the switch
     * between the two is not visible.
     */
    private fun drawRasterFrame(): Boolean {
        framePhaseResizeDraw()
        val target = Win32Loop.beginRasterFrame() ?: return false
        val measured = native.measure()
        val fitted = IntSize(target.width, target.height)
        val density = textScale.density(measured.scale)
        if (scene.size != fitted || scene.density != density) {
            if (scene.density.density != density.density) densityChanges++
            scene.density = density
            scene.size = fitted
        }
        size = fitted
        RasterDraw.draw(RasterVariant.chosen, target.pixels, target.rowBytes, fitted.width, fitted.height) { canvas ->
            frames.render(canvas.asComposeCanvas(), nanos)
        }
        nativeViews.scaleSeen(measured.scale)
        if (keepFrames) {
            // The C side's DIB, in blue, green, red, alpha order, rows from the top.
            val bytes = target.pixels.reinterpret<ByteVar>().readBytes(target.rowBytes * fitted.height)
            lastFrame = HiDpiImage.fromBgra(bytes, fitted.width, fitted.height, target.rowBytes)
        }
        Win32Loop.endRasterFrame()
        return true
    }

    companion object {
        /** What a caption button asks of the window: 0 minimises, 1 maximises or restores, 2 closes. */
        fun action(which: Int) = Win32Loop.action(which)

        /**
         * Opens one window of several, from what its `Window` node asked for, or null where this
         * machine has no Direct3D 12 adapter or the window table is full.
         *
         * The window asks the system to hold its request to close for the application
         * (`dxc_native_window_set_close_deferred`): closing is the application removing the
         * node. Sizes and the position are in points, which are dp at the monitor's scale.
         */
        fun openOf(config: PlatformWindowConfig, frameNanos: () -> Long): Win32Window? {
            if (System.getenv("DXC_LAYOUT_PROFILE") == "1") LayoutProfile.enabled = true
            Win32NativeWindow.configure(
                config.resizable,
                config.minWidth.toInt(),
                config.minHeight.toInt(),
                config.chrome == Chrome.System,
                backdrop = 0,
            )
            configureAppCaption(config.chrome == Chrome.FullSize)
            configureCaptionHeight(windowsCaptionHeight(config.chrome, config.titleBar))
            val x = config.x
            val y = config.y
            if (x != null && y != null) {
                configurePosition(1, x.roundToInt(), y.roundToInt())
            } else {
                configurePosition(0, 0, 0)
            }
            val width = if (config.width > 0f) config.width.roundToInt() else DEFAULT_OPEN_WIDTH
            val height = if (config.height > 0f) config.height.roundToInt() else DEFAULT_OPEN_HEIGHT
            val native = Win32NativeWindow.open(config.title.ifEmpty { "compose-rust" }, width, height)
                ?: return null
            selectWindow(native.window)
            setCloseDeferred(1)
            val context = DirectContext.makeDirect3D(native.adapter.rawValue, native.device.rawValue, native.queue.rawValue)
            val window = Win32Window(native, context, native.measure(), multi = true, frameNanos = frameNanos)
            live[native.window.rawValue.toLong()] = window
            installResizeCallback()
            return window
        }

        /**
         * Opens a window, or null where this machine has no Direct3D 12 adapter.
         *
         * Null rather than an exception: a machine without one is not a mistake in this code.
         */
        fun open(
            title: String,
            width: Int,
            height: Int,
            resizable: Boolean = true,
            minWidth: Int = 0,
            minHeight: Int = 0,
            systemChrome: Boolean = true,
            appCaption: Boolean = false,
            captionHeight: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp(0f),
        ): Win32Window? {
            if (System.getenv("DXC_LAYOUT_PROFILE") == "1") LayoutProfile.enabled = true
            Win32NativeWindow.configure(resizable, minWidth, minHeight, systemChrome, backdrop = 0)
            configureAppCaption(appCaption)
            configureCaptionHeight(captionHeight)
            val native = Win32NativeWindow.open(title, width, height) ?: return null
            val context = DirectContext.makeDirect3D(native.adapter.rawValue, native.device.rawValue, native.queue.rawValue)
            if (System.getenv("DXC_PIXEL_COMPARE") == "1") PixelCompare.run(context)
            val measured = native.measure()
            WindowStartReport.windowOpened(measured.width, measured.height, measured.scale)
            return Win32Window(native, context, measured)
        }
    }
}

/**
 * The window a resize is drawn for, which is the only one there is. Top level because the
 * callback the C side holds cannot capture anything, so it finds the window here.
 */
private var resizing: Win32Window? = null

/** The windows of a process that has several, by handle: a resize finds its window here. */
private val live = HashMap<Long, Win32Window>()

/**
 * The window a resize is drawn for. With several windows open the C side says which one is
 * resizing (`dxc_native_current_window`), because the draw callback is the process's.
 */
private fun resizingWindow(): Win32Window? =
    if (live.isEmpty()) resizing else live[currentWindow()]

private fun installResizeCallback() {
    Win32Loop.setDrawCallback(staticCFunction { _: COpaquePointer? -> resizingWindow()?.draw(); Unit })
}

/** What a window that did not give a size is opened at, as a single window's is. */
private const val DEFAULT_OPEN_WIDTH = 520
private const val DEFAULT_OPEN_HEIGHT = 360

/**
 * DXGI_FORMAT_B8G8R8A8_UNORM, what the swapchain was made with and Skia has to be told again.
 * A format that disagrees between the two is a window of swapped colour channels rather than
 * a failure anything reports.
 */
private const val SWAPCHAIN_FORMAT = 87

private const val FRAME_SECONDS = 0.016

/** The activation the selected window reported since it was last asked, or null. */
private fun memScopedActivation(): Boolean? = kotlinx.cinterop.memScoped {
    val active = alloc<kotlinx.cinterop.IntVar>()
    if (takeActivation(active.ptr)) active.value != 0 else null
}
