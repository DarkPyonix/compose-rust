package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.runtime.LocalWindowNodeId
import dev.darkpyonix.composerust.ui.node.Node
import org.thisisthepy.compose.window.WindowEvent

// Files let go over a window of our own, delivered to the node they were let go over.
//
// The toolkit's window did this through the toolkit's drag and drop, which knows which
// component is under the pointer. A window of our own is told where the files are and
// nothing else, so the nodes that take files say where they are and this finds the one
// under the point. No toolkit type appears here, which is what lets the same file serve
// every window that has no toolkit.

/**
 * The nodes that take files, and which of them the files are over in each window.
 *
 * A place is a place in one window, so every node is kept with the `Window` node it is drawn
 * in (0 for a window on its own) and only that window's files reach it. What the files are over
 * is kept for each window as well: a drag that crosses from one window to the next can be told
 * to the second before the first hears that it left. Called only from the thread the scenes
 * run on, which is the thread every event of the windows arrives on.
 */
internal object NativeFileDrops {

    private class Target(
        val windowId: Int,
        val nodeId: Int,
        var bounds: Rect,
        val entered: Long?,
        val left: Long?,
        val dropped: Long?,
        val dispatcher: EventDispatcher,
    )

    // Insertion order is composition order, and a node composed later is drawn over one
    // composed earlier, so the last that contains a point is the one on top.
    private val targets = LinkedHashMap<Int, Target>()

    /** The node the files are over, by window. */
    private val over = HashMap<Int, Int>()

    fun register(
        windowId: Int,
        nodeId: Int,
        bounds: Rect,
        entered: Long?,
        left: Long?,
        dropped: Long?,
        dispatcher: EventDispatcher,
    ) {
        val known = targets[nodeId]
        if (known != null &&
            known.windowId == windowId &&
            known.entered == entered &&
            known.left == left &&
            known.dropped == dropped
        ) {
            known.bounds = bounds
            return
        }
        targets.remove(nodeId)
        targets[nodeId] = Target(windowId, nodeId, bounds, entered, left, dropped, dispatcher)
    }

    fun unregister(nodeId: Int) {
        val target = targets.remove(nodeId) ?: return
        if (over[target.windowId] == nodeId) over.remove(target.windowId)
    }

    private fun at(windowId: Int, position: Offset): Target? =
        targets.values.lastOrNull { it.windowId == windowId && it.bounds.contains(position) }

    /**
     * Files are over [position] in [windowId]. Said once when they come over a node, not on
     * every move.
     * Coming over another node, or over no node, first tells the node they were over that
     * they left it, so the leave always arrives before the next entry.
     */
    fun enter(windowId: Int, position: Offset) {
        val target = at(windowId, position)
        if (target?.nodeId == over[windowId]) return
        leave(windowId)
        if (target == null) return
        over[windowId] = target.nodeId
        val handler = target.entered ?: return
        target.dispatcher.dispatch(HostEvent.FilesEntered(target.nodeId, handler))
    }

    /**
     * The files left [windowId] without being let go, or the drag was cancelled. Tells the node
     * they were over, if any, and forgets it.
     */
    fun leave(windowId: Int) {
        val target = over.remove(windowId)?.let { targets[it] }
        val handler = target?.left ?: return
        target.dispatcher.dispatch(HostEvent.FilesLeft(target.nodeId, handler))
    }

    /**
     * Whether the files were taken by a node. A node that takes them hears the drop and
     * never a leave; the node they were over hears a leave when it is not the one that
     * took them, so every entry ends in exactly one of the two.
     */
    fun drop(windowId: Int, position: Offset, paths: List<String>): Boolean {
        val target = at(windowId, position)
        val handler = target?.dropped
        if (target == null || handler == null || paths.isEmpty()) {
            leave(windowId)
            return false
        }
        if (target.nodeId == over[windowId]) over.remove(windowId) else leave(windowId)
        target.dispatcher.dispatch(
            HostEvent.FilesDropped(target.nodeId, handler, paths.joinToString("\u0000")),
        )
        return true
    }
}

/** Makes a file drop target of a node that asked to be one, and leaves the rest alone. */
@Composable
internal fun Modifier.nativeFileDrop(node: Node, dispatcher: EventDispatcher): Modifier {
    if (node.widget != WidgetKind.FileDropTarget) return this
    val windowId = LocalWindowNodeId.current
    val entered = node.handler(PropertyKind.OnFilesEntered)
    val left = node.handler(PropertyKind.OnFilesLeft)
    val dropped = node.handler(PropertyKind.OnFilesDropped)
    DisposableEffect(node.id) {
        onDispose { NativeFileDrops.unregister(node.id) }
    }
    return onGloballyPositioned { coordinates ->
        NativeFileDrops.register(
            windowId,
            node.id,
            coordinates.boundsInWindow(),
            entered,
            left,
            dropped,
            dispatcher,
        )
    }
}

/** Splits what the window carried into paths. They are separated by the byte no path holds. */
internal fun splitDroppedPaths(carried: String): List<String> =
    carried.split('\u0000').filter { it.isNotEmpty() }

/** Routes the file events of [windowId] to the node under the files. */
internal fun routeFileDrop(windowId: Int, kind: Int, position: Offset, carried: () -> String) {
    when (kind) {
        WindowEvent.FILES_ENTERED -> NativeFileDrops.enter(windowId, position)
        WindowEvent.FILES_EXITED -> NativeFileDrops.leave(windowId)
        WindowEvent.FILES_DROPPED -> NativeFileDrops.drop(windowId, position, splitDroppedPaths(carried()))
    }
}

/**
 * Routes [event] of [windowId] to the node under the files when it is one of the window's
 * file events, with the paths it carries in its text, NUL between them. Answers whether it
 * was one.
 */
internal fun routeFileDrop(windowId: Int, event: WindowEvent): Boolean {
    if (event.kind != WindowEvent.FILES_ENTERED &&
        event.kind != WindowEvent.FILES_DROPPED &&
        event.kind != WindowEvent.FILES_EXITED
    ) {
        return false
    }
    routeFileDrop(windowId, event.kind, Offset(event.x, event.y)) { event.text }
    return true
}
