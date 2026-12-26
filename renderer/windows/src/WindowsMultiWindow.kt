@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.runtime.WindowContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.LocalServesFrames
import dev.darkpyonix.composerust.runtime.LocalWindowActions
import dev.darkpyonix.composerust.runtime.LocalWindowNodeId
import dev.darkpyonix.composerust.runtime.WindowActions
import dev.darkpyonix.composerust.runtime.WindowCaption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.thisisthepy.compose.window.windows.Win32Loop
import org.thisisthepy.compose.window.windows.Win32System

// Several windows in one process on Windows: one Host, one node table, one message
// loop, one frame driver, and a Win32 window with a scene of its own for every `Window` node.
// A single-window application never comes here (see runRenderer).

/**
 * Runs a multi-window application until the last window is removed (policy `Exit`) or the
 * application asks to quit, and returns the renderer's status.
 */
internal fun runMultiWindow(host: ComposeRustHost): Int {
    val windows = Win32System.windows
    val loop = MultiWindowLoop(host) { windows.postQuit(0) }
    loop.attach()
    // A file dialog for node 0 in an application of several windows goes to the first open one.
    installedWindowsFileDialogs?.rootWindow = { loop.backend.handles.firstOrNull() }
    if (loop.backend.openCount == 0 && host.roots.isNotEmpty()) {
        // Windows were asked for and none opened. Told to the application as WindowUnavailable
        // where it listens, and to the person here, as a window on its own says it.
        java.lang.System.err.println(
            "compose-rust: this machine has no Direct3D 12 adapter: no graphics card made a " +
                "device, and neither did Windows' software adapter (WARP).",
        )
        loop.stop()
        return RendererApi.RUN_FAILED
    }
    try {
        var busy = true
        while (windows.quitPosted() == null) busy = loop.step(rest = !busy)
    } finally {
        loop.stop()
    }
    return RendererApi.RUN_OK
}

/**
 * The loop of one thread, the Host's, for a process with several windows:
 *
 * 1. the frame driver's coroutine runs (it serves the Host's frame requests once per process,
 *    [serveWindowFrames]);
 * 2. one pump serves the message queue for every window;
 * 3. every window hears what is its own, draws where it has reason to, and tells the window
 *    manager what happened to it ([WindowsWindowBackend.turn]).
 *
 * The manager opens and closes the windows from the nodes each batch leaves, and ends the loop
 * through [onExit] (the fork's `Win32System.windows.postQuit`): destroying a window never does.
 */
internal class MultiWindowLoop(
    private val host: ComposeRustHost,
    private val requests: FrameRequestSource = FrameRequests.global,
    /**
     * What the manager opens its windows through, given the real window system. Itself in an
     * application; a check puts a scripted pointer in front of it, because the real one is
     * wherever the person at the machine left it.
     */
    windowSystem: (WindowBackend) -> WindowBackend = { it },
    onExit: () -> Unit,
) {
    private val driver = FrameDispatcher()
    private val frames = CoroutineScope(driver + SupervisorJob())
    val backend = WindowsWindowBackend { config, window ->
        val content = windowContent(host, config, window)
        ServedBy(requests, content)
    }

    /** Which node of a window is under a point of its content, answered from where the scenes laid the nodes out. */
    val dropTargets = DropTargets { windowId, x, y -> backend.dropTargetAt(windowId, x, y) }
    val manager = WindowManager(
        host,
        windowSystem(backend),
        onExit = onExit,
        dropTargets = dropTargets,
        // A window torn off under a held pointer takes it over, and the node that held it lets
        // go twice over. The node table's router tells the node its Cancel and drops what is
        // left of that press, as on every platform. The window the press began in also ends
        // the gesture inside its scene, so a control there (a click, a drag, a press that is
        // drawn) does not act on a release that is no longer its own.
        cancelCapture = { pointerId ->
            host.table.pointers.cancelPointer(pointerId)
            backend.cancelPointerCapture()
        },
    )

    /** Hooks the manager to the Host's batches and opens the windows the tree already has. */
    fun attach() {
        // A tab carrying a `TearOffKey` pulled out of its window becomes a window that follows the pointer.
        manager.tearOffDrag = manager.leaveWindowTearOff
        manager.attach()
        frames.launch {
            serveWindowFrames(host, manager, requests, alreadyServed = host.requestsBeforeStart)
        }
    }

    /**
     * One turn of the loop. [rest] lets the pump wait up to a frame for a message, which a
     * caller does only when the last turn found nothing to do. True when this turn did.
     */
    fun step(rest: Boolean): Boolean {
        driver.runPending()
        if (backend.openCount == 0) {
            // A pump with no window does not wait, and a loop that kept the policy
            // `KeepRunning` with none open would spin.
            Win32Loop.pump(0.0)
            deliverWindowsFileDialogs()
            platform.windows.Sleep(IDLE_MILLIS)
            return false
        }
        // A menu waiting to go up is a turn that is due, like a frame.
        Win32Loop.pump(if (rest && !backend.osMenuWaiting) FRAME_SECONDS else 0.0)
        deliverWindowsFileDialogs()
        return backend.turn()
    }

    /** Closes the windows and lets go of the Host. */
    fun stop() {
        frames.cancel()
        manager.shutdown()
        backend.closeAll()
        host.shutdown()
    }
}

/**
 * What the window of a `Window` node draws: the content of that node, in a scene of its own,
 * under the node's id, so the events a window names itself by (its size class, its zoom) carry
 * it. Frame requests are not served here, because the window manager serves them once for
 * every window.
 */
private fun windowContent(
    host: ComposeRustHost,
    config: PlatformWindowConfig,
    window: Win32Window,
): @Composable () -> Unit {
    val nodeId = config.nodeId
    if (config.chrome == Chrome.System) {
        return {
            ForWindow(nodeId) { WindowsPlatformLocals(window, host, iconOf(host, config)) { WindowContent(host) } }
        }
    }
    val actions = WindowActions(
        minimise = { window.perform(0) },
        maximise = { window.perform(1) },
        close = { window.perform(2) },
        maximised = window.maximised,
    )
    return {
        ForWindow(nodeId) {
            CompositionLocalProvider(LocalWindowActions provides actions) {
                WindowsPlatformLocals(window, host, iconOf(host, config)) {
                    WindowContent(host, caption = WindowCaption(height = windowsCaptionHeight(config.chrome, config.titleBar), fullSize = config.chrome == Chrome.FullSize))
                }
            }
        }
    }
}

/**
 * A window's content given the frame requests this loop serves. The content asks for a frame
 * through them whenever an answer from another thread is waiting (a file dialog that ended, a
 * notification, a clipboard read), and the answer is handed to the Host in that frame. Left to
 * the default, a loop serving a source of its own, as the checks do, never heard those asks:
 * a file dialog's request waited for a frame that never came and was never shown.
 */
private fun ServedBy(requests: FrameRequestSource, content: @Composable () -> Unit): @Composable () -> Unit = {
    CompositionLocalProvider(LocalFrameRequests provides requests, content = content)
}

@Composable
private fun ForWindow(nodeId: Int, content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalWindowNodeId provides nodeId,
        LocalServesFrames provides false,
    ) {
        content()
    }
}

private const val FRAME_SECONDS = 0.016
private const val IDLE_MILLIS = 16u

/** The icon a window of several wears: its own `WindowIcon`, or else the application's. */
private fun iconOf(host: ComposeRustHost, config: PlatformWindowConfig): Int =
    config.icon.takeIf { it != 0 } ?: host.table.window?.icon ?: 0
