package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.protocol.WindowMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.ui.node.NodeTable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The one frame driver of a multi-window process.
 *
 * [FrameRequests.global] is served by exactly one collector, here, however many windows are
 * open. A request waits for the first frame **any** window draws (a hidden window's stopped
 * clock holds nothing up), then `render_frame` is called once, its batch is applied to the
 * one node table that every window reads (so every window sees the same snapshot), and
 * the manager sends what the frame gathered. Only when no window's clock answers within
 * [stoppedAfterMillis] is the Host called directly, as [serveFrameRequests] does for one
 * window.
 *
 * Never started for a single window application, which keeps the driver it always had.
 */
internal suspend fun serveWindowFrames(
    host: ComposeRustHost,
    manager: WindowManager,
    requests: FrameRequestSource = FrameRequests.global,
    stoppedAfterMillis: Long = STOPPED_CLOCK_MILLIS,
    alreadyServed: Long = requests.counter.value,
) {
    serveFrameRequests(
        requests = requests.counter,
        awaitFrame = { onFrame -> manager.awaitFrame { onFrame(it) } },
        serve = { frameTimeNanos ->
            manager.lastFrameWindow?.let(HostFrameCount::countedFor)
            host.renderFrame(frameTimeNanos)
            manager.flushFrame()
        },
        stoppedAfterMillis = stoppedAfterMillis,
        alreadyServed = alreadyServed,
    )
}

/**
 * Whether Android, whose windows each draw in the composition of their own Activity, runs the
 * process's one driver, [serveWindowFrames]: an application of several windows ([mode]), with a
 * platform window open for a `Window` node ([openWindows]) and an Activity attached to draw it
 * ([attachedWindows]).
 *
 * Otherwise the one Activity's content serves the Host's frame requests itself, or, with no
 * Activity attached, the loop of a process with no window does. Two of them serving the same
 * requests would call the Host twice for one request. iOS does not ask this: a scene with no
 * node draws nothing there, so its driver runs from the first scene on.
 */
fun windowFrameDriverWanted(mode: WindowMode?, openWindows: Int, attachedWindows: Int): Boolean =
    mode == WindowMode.Windows && openWindows > 0 && attachedWindows > 0

/** What the Activity an Android application was started with does, in an application of several windows. */
sealed interface StartedActivity<out W> {
    /** It draws [window]: the first window, or the one the application answered with. */
    class Draw<W>(val window: W) : StartedActivity<W>

    /** It draws the tree's root: a `Window` node exists that has no platform window. */
    object DrawRoot : StartedActivity<Nothing>

    /**
     * The application answered with no window. This Activity alone is finished; no other
     * window is closed and no task is removed, so an Activity stacked on the task of a window
     * that is still open leaves that task as it was.
     */
    object FinishOnlyThis : StartedActivity<Nothing>
}

/** Where the platform window of a newly put in `Window` node comes from, on a phone or a tablet. */
enum class MobileWindowStart {
    /** The Activity or the scene the application was started with draws it. */
    DrawnByStarter,

    /** Nothing draws it yet. It is free, and the next start of the application draws it. */
    LeftFree,

    /** The platform is asked for an Activity or a scene of its own. */
    OwnWindow,
}

/**
 * Whether an Android window of [width] by [height] on a display of [displayWidth] by
 * [displayHeight] is free-form, in pixels. [severalOnScreen] is the system's word that the display
 * is shared between windows.
 *
 * Android has no public call that says so. Half of a split reaches across the display one way, and
 * a free-form window is smaller than the display both ways. One stretched across the display is
 * taken for a split.
 */
fun isFreeFormWindow(severalOnScreen: Boolean, width: Int, height: Int, displayWidth: Int, displayHeight: Int): Boolean =
    severalOnScreen && width in 1 until displayWidth && height in 1 until displayHeight

/**
 * Tells what each new `Window` node gets, from how the process was started.
 *
 * The first `Window` node belongs to the Activity or the scene that opens the application.
 * That is the one the process was started with, unless the system started the process to revive
 * a window ([startedAsWindow]): a torn-off window brought back from the recent tasks, a scene
 * session of a second window. Such a window asks the application for its node by its restore
 * key and draws only the node it gets, so the first node waits for the user to start the
 * application itself. Drawing it in the revived window instead showed the first window where the
 * user had picked another, and left the picked one nowhere.
 *
 * Only a node that is there when the process starts can be the first one. After [started] every
 * node gets a window of its own.
 */
class MobileWindowStarts(private val startedAsWindow: Boolean) {
    private var starting = true

    /** What the next new node gets. */
    fun next(): MobileWindowStart {
        if (!starting) return MobileWindowStart.OwnWindow
        starting = false
        return if (startedAsWindow) MobileWindowStart.LeftFree else MobileWindowStart.DrawnByStarter
    }

    /** The nodes the application started with have been handed out. */
    fun started() {
        starting = false
    }
}

/**
 * Which Activity draws a window, and who else may.
 *
 * A window has no Activity in two cases that must not be mixed up. One was [requested] and is
 * on its way: the window is that Activity's. Or nothing was ever asked for
 * ([MobileWindowStart.LeftFree]): the window is free.
 */
class WindowHolder<A : Any>(
    holder: A?,
    private var requested: Boolean,
    /** Whether an Activity still exists: not finishing and not destroyed. */
    private val isLive: (A) -> Boolean,
) {
    /** The Activity that draws the window, or null. */
    var current: A? = holder
        private set

    /** Whether an Activity the launcher started, [other], may draw the window: no live Activity does. */
    fun isFreeFor(other: A): Boolean {
        val holder = current ?: return !requested
        return holder === other || !isLive(holder)
    }

    /**
     * Whether [other], which carries the window's own id, may draw it: the Activity that was
     * asked for, or a recreated one. Not while another live Activity draws it.
     */
    fun admits(other: A): Boolean {
        val holder = current ?: return true
        return holder === other || !isLive(holder)
    }

    /** [activity] draws the window from now on. */
    fun hold(activity: A) {
        current = activity
        requested = false
    }

    /** The window closed: nothing draws it. */
    fun release() {
        current = null
    }
}

/**
 * What the Activity an Android application was started with draws, in an application of
 * several windows. An Activity the renderer launched as a window is bound by the node id or the
 * key it carries; this is the one the launcher started.
 *
 * It draws the first of the application's `Window` nodes it may: one whose platform window
 * [windowFor] gives and [mayDraw] says is this Activity's (the one it claimed when the process
 * started) or is drawn by no live Activity (the first window, when the process was started to
 * revive another one). A window that another live Activity draws is never taken from it: the
 * user closed the first window, another stayed open, and the launcher started the application
 * again, or a second instance was started on top of the first.
 *
 * Otherwise the start is the user asking for a window, as when the user closed every window and
 * the process stayed. The application is asked for one through [requestWindow], as for any
 * window the system made with no node for it (an empty restore key), which gives back the
 * window it answered with, or null. The Activity draws that window, or, with no answer, is
 * finished alone ([StartedActivity.FinishOnlyThis]). Drawing the tree's root instead left a
 * blank window that nothing filled, because the application never heard that the user was
 * back; drawing the open window took it from the Activity that showed it.
 */
fun <W : PlatformWindow> startedActivityWindow(
    table: NodeTable,
    windowFor: (nodeId: Int) -> W?,
    mayDraw: (window: W) -> Boolean,
    requestWindow: () -> W?,
): StartedActivity<W> {
    val nodes = table.roots.filter { table.node(it)?.widget == WidgetKind.Window }
    for (id in nodes) {
        val window = windowFor(id) ?: continue
        if (mayDraw(window)) return StartedActivity.Draw(window)
    }
    if (nodes.isNotEmpty() && windowFor(nodes.first()) == null) return StartedActivity.DrawRoot
    val answered = requestWindow() ?: return StartedActivity.FinishOnlyThis
    return StartedActivity.Draw(answered)
}

/**
 * One window's frame clock, for a platform where each window draws in a composition of its
 * own (an Android Activity, an iOS scene).
 *
 * [awaitFrame] is the window's [PlatformWindow.awaitFrame]: it leaves a waiter and wakes the
 * window's content, whose loop ([serve], through [ServeWindowFrames]) answers every waiter
 * from inside its next frame. Its frame clock ticks with the display and stops while the
 * window is not on screen, and then this clock answers nothing: the driver waits for another
 * window's frame or, with none, serves the Host directly. A window between two compositions
 * (an Activity recreated for a configuration change) keeps its waiters for the next one.
 * After [close] the clock answers nothing again.
 *
 * Every call is made on the UI thread, where the Host and the compositions run, so the
 * waiters need no lock and nothing is queued between the Host and the Renderer.
 */
class WindowFrameClock {
    private val waiters = ArrayList<(Long) -> Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var closed = false

    /** How many callers are waiting for this window's next frame. */
    val waiting: Int get() = waiters.size

    suspend fun awaitFrame(onFrame: (Long) -> Unit) {
        if (closed) awaitCancellation()
        var waiter: ((Long) -> Unit)? = null
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                val callback: (Long) -> Unit = { nanos ->
                    onFrame(nanos)
                    if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
                }
                waiter = callback
                waiters += callback
                wake.trySend(Unit)
            }
        } finally {
            waiter?.let { waiters.remove(it) }
        }
    }

    /**
     * Answers the waiters from inside the frames of the composition it is called in, for as
     * long as that composition runs. Asks for a frame only while someone waits, so an idle
     * window draws nothing.
     */
    suspend fun serve() {
        while (true) {
            if (waiters.isEmpty()) wake.receive()
            if (closed) awaitCancellation()
            withFrameNanos { nanos -> draw(nanos) }
        }
    }

    /** Answers every waiter with the frame time [nanos]. */
    fun draw(nanos: Long) {
        if (waiters.isEmpty()) return
        val answered = waiters.toList()
        waiters.clear()
        for (callback in answered) callback(nanos)
    }

    /** The window is gone: its waiters are dropped and it answers nothing again. */
    fun close() {
        closed = true
        waiters.clear()
    }
}

/**
 * The Host's one lifecycle, for a platform where every window has a lifecycle of its own
 * (Android's Activities).
 *
 * The Host is started and stopped for the whole process: while it is stopped it holds back
 * the frames its timers and animations ask for, in every window at once. So it hears a stop
 * only when the last window leaves the screen, and a start only when the first one comes
 * back. Passed on one window at a time, the window that stopped last decided for all of
 * them: a window that went behind another, or one closed while another stayed on screen,
 * stopped the Host under the window in front, and nothing started it again, because a
 * window that stays on screen is never started a second time.
 *
 * Every call is made on the UI thread, where the Host runs. [report] hears true when the
 * first window comes on screen and false when the last one leaves it.
 */
class WindowsOnScreen(private val report: (running: Boolean) -> Unit) {
    private var started = 0

    /** Whether any window is on screen. */
    val onScreen: Boolean get() = started > 0

    /** A window came on screen (an Activity's `onStart`). */
    fun started() {
        started += 1
        if (started == 1) report(true)
    }

    /** A window left the screen (an Activity's `onStop`). A stop with no start before it changes nothing. */
    fun stopped() {
        if (started == 0) return
        started -= 1
        if (started == 0) report(false)
    }
}

/** Serves [clock] from the frames of the window content this is composed in; nothing for null. */
@Composable
fun ServeWindowFrames(clock: WindowFrameClock?) {
    if (clock != null) LaunchedEffect(clock) { clock.serve() }
}
