package dev.darkpyonix.composerust.ui.platform

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.NativeViewWire
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Registry mapping Android [View] instances to opaque 64-bit handles carried across the
 * `NativeView` wire protocol (`NativeViewParent` and `AttachNativeView`).
 */
object AndroidNativeViews {
    private val nextHandle = AtomicLong(1L)
    private val views = ConcurrentHashMap<Long, View>()

    fun register(view: View): Long {
        val handle = nextHandle.getAndIncrement()
        views[handle] = view
        return handle
    }

    fun lookup(handle: Long): View? = if (handle == 0L) null else views[handle]

    fun unregister(handle: Long) {
        if (handle != 0L) views.remove(handle)
    }
}

/**
 * The platform view slot of one Activity's content, whose [root] is the view the Host makes
 * its views against (its `Context` is the Activity).
 *
 * Each attached view is composed into the scene with Compose's `AndroidView`, in the place of
 * its `NativeView` node. Compose lays it out, clips it with the node's ancestors, draws the
 * surfaces opened after it (a popover, a menu, a dialog) on top of it, routes touches to it,
 * and moves focus between it and the scene, so nothing here places, clips or cuts holes.
 *
 * The Host owns every view. Taking one out removes it from the scene and leaves it alive.
 */
class AndroidNativeViewWindow(private val root: View) : NativeViewWindow {
    private class Slot(val handle: Long, val view: View) {
        var visible by mutableStateOf(false)
    }

    private val slots = mutableStateMapOf<Int, Slot>()
    private var focusedSlotId: Int? = null

    // The slot that had focus when the window went inactive, to take it back on return.
    private var suspendedSlotId: Int? = null
    private var handle: Long = AndroidNativeViews.register(root)

    // A press inside a view gives it Android focus without anything here asking for it; this
    // is how the scene hears that the view took the keyboard, and that it gave it up.
    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
        focusMoved(newFocus)
    }

    init {
        root.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)
    }

    override var events: NativeViewWindowEvents? = null

    override val parentHandle: Long
        get() = handle

    override val parentKind: Int
        get() = NativeViewWire.PARENT_ANDROID

    override val scale: Float
        get() = root.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    override val composesViews: Boolean
        get() = true

    override fun attach(id: Int, handle: Long): Boolean {
        if (handle == 0L || this.handle == 0L) return false
        if (slots.entries.any { it.value.handle == handle && it.key != id }) return false
        val view = AndroidNativeViews.lookup(handle) ?: return false
        detach(id)
        slots[id] = Slot(handle, view)
        return true
    }

    // Compose places and clips the view: there is nothing to do with a frame or a region.
    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {}

    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {}

    override fun setFrameAndVisibleRegion(id: Int, frame: NativeRect, clip: NativeRect?, holes: List<NativeHole>) {}

    override fun setVisible(id: Int, visible: Boolean) {
        val slot = slots[id] ?: return
        if (!visible && focusedSlotId == id) {
            slot.view.clearFocus()
            loseFocus(id)
        }
        if (!visible && suspendedSlotId == id) suspendedSlotId = null
        slot.visible = visible
        // Hidden, not removed: the view keeps its state (a page, a caret) for when it shows again.
        slot.view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    override fun focus(id: Int) {
        val slot = slots[id] ?: return
        slot.view.requestFocus()
        takeFocus(id)
    }

    override fun focusScene() {
        suspendedSlotId = null
        val previous = focusedSlotId ?: return
        slots[previous]?.view?.clearFocus()
        loseFocus(previous)
    }

    override fun detach(id: Int) {
        val slot = slots.remove(id) ?: return
        if (suspendedSlotId == id) suspendedSlotId = null
        if (focusedSlotId == id) {
            slot.view.clearFocus()
            loseFocus(id)
        }
        // The AndroidView that held it leaves the composition with the slot and lets go of it
        // there; taking it out here as well leaves the scene with no view for a frame between.
        (slot.view.parent as? ViewGroup)?.removeView(slot.view)
    }

    @Composable
    override fun ViewContent(id: Int, modifier: Modifier) {
        val slot = slots[id]
        if (slot == null) {
            Box(modifier)
            return
        }
        // A new handle for the node is a new view: the old one's AndroidView goes with it.
        key(slot.handle) {
            AndroidView(
                factory = {
                    // A view can have one parent; one taken from another node lets go of it first.
                    (slot.view.parent as? ViewGroup)?.removeView(slot.view)
                    slot.view
                },
                modifier = modifier,
                update = { view -> view.visibility = if (slot.visible) View.VISIBLE else View.INVISIBLE },
                // The Host owns the view and destroys it; leaving the scene only lets go of it.
                onRelease = { view -> (view.parent as? ViewGroup)?.removeView(view) },
            )
        }
    }

    /** Detaches all views and releases the parent handle when the Activity is destroyed. */
    fun close() {
        for (id in slots.keys.toList()) detach(id)
        if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalFocusChangeListener(focusListener)
        AndroidNativeViews.unregister(handle)
        handle = 0L
    }

    private fun focusMoved(newFocus: View?) {
        val owner = newFocus?.let { slotHolding(it) }
        if (owner != null) {
            takeFocus(owner)
        } else {
            focusedSlotId?.let { loseFocus(it) }
        }
    }

    /** The slot whose view is [view] or holds it. */
    private fun slotHolding(view: View): Int? {
        var at: View? = view
        while (at != null) {
            for ((id, slot) in slots) if (slot.view === at) return id
            at = at.parent as? View
        }
        return null
    }

    /**
     * The window stopped being the active one ([active] false) or became it again. A view
     * with focus reports losing it, and reports taking it back when the window returns.
     */
    fun windowFocusChanged(active: Boolean) {
        if (!active) {
            val id = focusedSlotId ?: return
            suspendedSlotId = id
            loseFocus(id)
        } else {
            val id = suspendedSlotId ?: return
            suspendedSlotId = null
            if (id in slots) takeFocus(id)
        }
    }

    private fun takeFocus(id: Int) {
        val previous = focusedSlotId
        if (previous == id) return
        if (previous != null) loseFocus(previous)
        focusedSlotId = id
        events?.focusChanged(id, true)
    }

    private fun loseFocus(id: Int) {
        if (focusedSlotId != id) return
        focusedSlotId = null
        events?.focusChanged(id, false)
    }
}
