package dev.darkpyonix.composerust.ui.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.protocol.NativeViewWire
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSelectorFromString
import platform.UIKit.UIGestureRecognizer
import platform.UIKit.UIGestureRecognizerDelegateProtocol
import platform.UIKit.UISceneDidActivateNotification
import platform.UIKit.UISceneWillDeactivateNotification
import platform.UIKit.UITapGestureRecognizer
import platform.UIKit.UITextFieldTextDidBeginEditingNotification
import platform.UIKit.UITextFieldTextDidEndEditingNotification
import platform.UIKit.UITextViewTextDidBeginEditingNotification
import platform.UIKit.UITextViewTextDidEndEditingNotification
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.UIKit.endEditing
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol

/**
 * The platform view slot of one iOS [UIWindow].
 *
 * Each attached `UIView` is composed into the scene with Compose's `UIKitView`, in the place of
 * its `NativeView` node. Compose lays it out, clips it with the node's ancestors, draws the
 * surfaces opened after it (a popover, a menu, a dialog) on top of it and routes touches to
 * it, so nothing here places, clips or cuts holes. A tap anywhere in a view gives it focus. VoiceOver reaches the view's own
 * accessibility elements through the interop.
 *
 * The Host owns every view. Taking one out removes it from the scene and leaves it alive.
 */
internal class IosNativeViewWindow(private val window: UIWindow) : NativeViewWindow {
    private class Slot(val handle: Long, val view: UIView, val tap: UITapGestureRecognizer) {
        var visible by mutableStateOf(false)
    }

    // Hears every tap inside a hosted view, whatever kind of view it is, without taking the
    // touch from it: the view and its own recognizers still get the tap.
    private val tapTarget = TapTarget { view -> pressed(view) }
    private val tapDelegate = SimultaneousTaps()

    private val slots = mutableStateMapOf<Int, Slot>()
    private var focusedSlotId: Int? = null

    // The slot that had focus when the window went inactive, to take it back on return.
    private var suspendedSlotId: Int? = null

    // A tap in a text field or text view inside a slot makes it first responder without
    // anything here asking; its editing notifications are how the scene hears of it.
    private val observers: List<NSObjectProtocol> = listOf(
        UITextFieldTextDidBeginEditingNotification to true,
        UITextViewTextDidBeginEditingNotification to true,
        UITextFieldTextDidEndEditingNotification to false,
        UITextViewTextDidEndEditingNotification to false,
    ).map { (name, began) ->
        NSNotificationCenter.defaultCenter.addObserverForName(
            name = name,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { note: NSNotification? -> editingChanged(note?.`object` as? UIView, began) }
    } + listOf(
        UISceneWillDeactivateNotification to false,
        UISceneDidActivateNotification to true,
    ).map { (name, active) ->
        // The window's scene going inactive (the app switcher, a call, another app in front)
        // takes the keyboard from a focused view; coming back gives it back.
        NSNotificationCenter.defaultCenter.addObserverForName(
            name = name,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { note: NSNotification? ->
            val scene = window.windowScene
            if (scene == null || note?.`object` == scene) windowFocusChanged(active)
        }
    }

    override var events: NativeViewWindowEvents? = null

    override val parentHandle: Long
        get() = window.objcPtr().toLong()

    override val parentKind: Int
        get() = NativeViewWire.PARENT_UIKIT

    override val scale: Float
        get() = window.screen.scale.toFloat().takeIf { it > 0f } ?: 1f

    override val composesViews: Boolean
        get() = true

    override fun attach(id: Int, handle: Long): Boolean {
        if (handle == 0L) return false
        if (slots.entries.any { it.value.handle == handle && it.key != id }) return false
        val rawPtr = handle.toCPointer<kotlinx.cinterop.CPointed>() ?: return false
        val view = interpretObjCPointerOrNull<Any>(rawPtr.rawValue) as? UIView ?: return false
        detach(id)
        val tap = UITapGestureRecognizer(target = tapTarget, action = NSSelectorFromString("tapped:"))
        tap.cancelsTouchesInView = false
        tap.delaysTouchesBegan = false
        tap.delaysTouchesEnded = false
        tap.delegate = tapDelegate
        view.addGestureRecognizer(tap)
        slots[id] = Slot(handle, view, tap)
        return true
    }

    // Compose places and clips the view: there is nothing to do with a frame or a region.
    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {}

    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {}

    override fun setFrameAndVisibleRegion(id: Int, frame: NativeRect, clip: NativeRect?, holes: List<NativeHole>) {}

    override fun setVisible(id: Int, visible: Boolean) {
        val slot = slots[id] ?: return
        if (!visible && focusedSlotId == id) {
            slot.view.endEditing(true)
            slot.view.resignFirstResponder()
            loseFocus(id)
        }
        if (!visible && suspendedSlotId == id) suspendedSlotId = null
        slot.visible = visible
        // Hidden, not removed: the view keeps its state for when it shows again.
        slot.view.hidden = !visible
    }

    override fun focus(id: Int) {
        val slot = slots[id] ?: return
        slot.view.becomeFirstResponder()
        takeFocus(id)
    }

    override fun focusScene() {
        suspendedSlotId = null
        val previous = focusedSlotId ?: return
        slots[previous]?.view?.let {
            it.endEditing(true)
            it.resignFirstResponder()
        }
        loseFocus(previous)
    }

    override fun detach(id: Int) {
        val slot = slots.remove(id) ?: return
        if (suspendedSlotId == id) suspendedSlotId = null
        if (focusedSlotId == id) {
            slot.view.endEditing(true)
            slot.view.resignFirstResponder()
            loseFocus(id)
        }
        slot.view.removeGestureRecognizer(slot.tap)
        slot.view.removeFromSuperview()
    }

    /** A tap landed on [view], inside one of the hosted views: that view has the keyboard now. */
    internal fun pressed(view: UIView) {
        val owner = slotHolding(view) ?: return
        if (slots[owner]?.visible != true) return
        takeFocus(owner)
    }

    @Composable
    override fun ViewContent(id: Int, modifier: Modifier) {
        val slot = slots[id]
        if (slot == null) {
            Box(modifier)
            return
        }
        // A new handle for the node is a new view: the old one's UIKitView goes with it.
        key(slot.handle) {
            UIKitView(
                factory = {
                    // A view has one superview; one taken from another node lets go of it first.
                    slot.view.removeFromSuperview()
                    slot.view
                },
                modifier = modifier,
                update = { view -> view.hidden = !slot.visible },
                // The Host owns the view and releases it; leaving the scene only lets go of it.
                onRelease = { view -> view.removeFromSuperview() },
                properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true),
            )
        }
    }

    /** Takes every view out and stops listening, for a window that closed. */
    fun close() {
        for (id in slots.keys.toList()) detach(id)
        for (observer in observers) NSNotificationCenter.defaultCenter.removeObserver(observer)
    }

    private fun editingChanged(view: UIView?, began: Boolean) {
        val owner = view?.let { slotHolding(it) } ?: return
        if (began) takeFocus(owner) else loseFocus(owner)
    }

    /** The slot whose view is [view] or holds it. */
    private fun slotHolding(view: UIView): Int? {
        var at: UIView? = view
        while (at != null) {
            for ((id, slot) in slots) if (slot.view == at) return id
            at = at.superview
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

/** The action of the slots' tap recognizers. */
private class TapTarget(private val onTap: (UIView) -> Unit) : NSObject() {
    @ObjCAction
    fun tapped(sender: UITapGestureRecognizer) {
        sender.view?.let(onTap)
    }
}

/** Lets a slot's tap recognizer run beside the view's own, so the view loses nothing. */
private class SimultaneousTaps : NSObject(), UIGestureRecognizerDelegateProtocol {
    override fun gestureRecognizer(
        gestureRecognizer: UIGestureRecognizer,
        shouldRecognizeSimultaneouslyWithGestureRecognizer: UIGestureRecognizer,
    ): Boolean = true
}
