@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import dev.darkpyonix.composerust.foundation.WebViewPlatform
import kotlin.math.roundToLong

/**
 * The platform view slot of one browser viewport: positions DOM elements in an overlay
 * container above the Compose canvas, clips them to their ancestors' bounds, cuts the holes
 * the surfaces above them need, and reports keyboard focus.
 *
 * The Host's elements are registered by handle on `globalThis.__composeRustNativeViews` (a
 * `Map` from numeric handle to `HTMLElement`), with handle `1` reserved for the overlay
 * container itself. Elements the renderer makes itself (a `WebView` node's `<iframe>`) never
 * go through that registry: [adopt] gives them a negative handle that only this window knows.
 *
 * Each slot is one container element placed at the visible part of the view (its frame cut by
 * its ancestors' clip), with the view inside it at its full frame. The holes are a `clip-path`
 * on the container: an `evenodd` `path()` whose outer rectangle is the container and whose
 * inner rounded rectangles are the holes. The browser sends no pointer event to the part of an
 * element outside its `clip-path`, so a press inside a hole reaches the canvas below.
 */
internal class WebNativeViewWindow : NativeViewWindow {
    private class Slot(
        val id: Int,
        val handle: Long,
    ) {
        var frame: NativeRect = NativeRect.EMPTY
        var clip: NativeRect? = null
        var holes: List<NativeHole> = emptyList()
        var requestedVisible: Boolean = false
    }

    private val slots = LinkedHashMap<Int, Slot>()
    private val own = HashMap<Long, JsAny>()
    private var nextOwn = -1L
    private var focusedSlotId: Int? = null
    private val rootHandle: Long = ensureDomOverlayHost().toLong()

    init {
        // The page's webviews are this window's: a `WebView` node puts its `<iframe>` here.
        WebViewPlatform.hosts = WebWebViewHosts(this)
    }

    override var events: NativeViewWindowEvents? = null

    override val parentHandle: Long
        get() = rootHandle

    override val parentKind: Int
        get() = PARENT_DOM

    override val scale: Float
        get() = domDevicePixelRatio().toFloat().takeIf { it > 0f } ?: 1f

    /**
     * Takes [element], one the renderer made, as a view this window can place, and returns the
     * handle that [attach] knows it by. The handle is negative, so it can never be one of the
     * Host's registry numbers.
     */
    fun adopt(element: JsAny): Long {
        val handle = nextOwn--
        own[handle] = element
        return handle
    }

    /** Forgets an element given to [adopt]. A slot that still holds it keeps it until detached. */
    fun release(handle: Long) {
        own.remove(handle)
    }

    override fun attach(id: Int, handle: Long): Boolean {
        if (handle == 0L || handle == rootHandle) return false
        if (slots.values.any { it.handle == handle && it.id != id }) return false
        val element = if (handle < 0L) own[handle] else domRegisteredElement(handle.toDouble())
        if (element == null) return false
        if (!domAttachSlot(id, element, ::domFocusChanged)) return false
        slots[id] = Slot(id = id, handle = handle)
        return true
    }

    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {
        val slot = slots[id] ?: return
        slot.frame = NativeRect(x, y, width, height)
        applyLayout(slot)
    }

    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {
        val slot = slots[id] ?: return
        slot.clip = clip
        slot.holes = holes
        applyLayout(slot)
    }

    override fun setFrameAndVisibleRegion(
        id: Int,
        frame: NativeRect,
        clip: NativeRect?,
        holes: List<NativeHole>,
    ) {
        val slot = slots[id] ?: return
        slot.frame = frame
        slot.clip = clip
        slot.holes = holes
        applyLayout(slot)
    }

    override fun setVisible(id: Int, visible: Boolean) {
        val slot = slots[id] ?: return
        slot.requestedVisible = visible
        if (!visible && focusedSlotId == id) {
            domBlurSlot(id)
            markFocus(id, false)
        }
        applyLayout(slot)
    }

    override fun focus(id: Int) {
        if (!slots.containsKey(id)) return
        val previous = focusedSlotId
        if (previous != null && previous != id) {
            domBlurSlot(previous)
            markFocus(previous, false)
        }
        markFocus(id, true)
        domFocusSlot(id)
    }

    override fun focusScene() {
        val previous = focusedSlotId ?: return
        markFocus(previous, false)
        domBlurSlot(previous)
        domFocusCanvas()
    }

    override fun detach(id: Int) {
        slots.remove(id) ?: return
        if (focusedSlotId == id) {
            domBlurSlot(id)
            markFocus(id, false)
        }
        // The element leaves the overlay but stays in the registry: the Host owns it.
        domDetachSlot(id)
    }

    /** What the DOM said: focus moved into slot [id]'s element, or out of it. */
    private fun domFocusChanged(id: Int, focused: Boolean) {
        if (!slots.containsKey(id)) return
        if (focused) {
            val previous = focusedSlotId
            if (previous != null && previous != id) markFocus(previous, false)
        }
        markFocus(id, focused)
    }

    /** Records and reports a focus change once: the DOM and the calls above both report the same move. */
    private fun markFocus(id: Int, focused: Boolean) {
        if (focused) {
            if (focusedSlotId == id) return
            focusedSlotId = id
        } else {
            if (focusedSlotId != id) return
            focusedSlotId = null
        }
        events?.focusChanged(id, focused)
    }

    private fun applyLayout(slot: Slot) {
        val s = scale.toDouble()
        val effective = slot.clip?.intersect(slot.frame) ?: slot.frame
        if (effective.isEmpty || !slot.requestedVisible) {
            domSetSlotLayout(slot.id, false, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, "")
            return
        }
        domSetSlotLayout(
            slot.id,
            true,
            effective.x.toDouble() / s,
            effective.y.toDouble() / s,
            effective.width.toDouble() / s,
            effective.height.toDouble() / s,
            (slot.frame.x - effective.x).toDouble() / s,
            (slot.frame.y - effective.y).toDouble() / s,
            slot.frame.width.toDouble() / s,
            slot.frame.height.toDouble() / s,
            clipPath(effective, slot.holes, s),
        )
    }

    companion object {
        const val PARENT_DOM = 6

        /**
         * The `clip-path` that cuts [holes] (window pixels) out of a container placed at
         * [visible] (window pixels), in the container's CSS pixels, or "" when no hole touches
         * it. The outer rectangle and each hole are separate subpaths of one `evenodd` path, so
         * every hole is a region outside the clip.
         */
        fun clipPath(visible: NativeRect, holes: List<NativeHole>, scale: Double): String {
            val cut = holes.filter { it.rect.intersects(visible) }
            if (cut.isEmpty()) return ""
            val w = visible.width / scale
            val h = visible.height / scale
            val path = StringBuilder()
            path.append("M0 0H").append(css(w)).append("V").append(css(h)).append("H0Z")
            for (hole in cut) {
                val x = (hole.rect.x - visible.x) / scale
                val y = (hole.rect.y - visible.y) / scale
                val hw = hole.rect.width / scale
                val hh = hole.rect.height / scale
                val r = minOf(hole.cornerRadius / scale, hw / 2, hh / 2).coerceAtLeast(0.0)
                if (r == 0.0) {
                    path.append("M").append(css(x)).append(" ").append(css(y))
                        .append("H").append(css(x + hw)).append("V").append(css(y + hh))
                        .append("H").append(css(x)).append("Z")
                } else {
                    val rr = css(r)
                    path.append("M").append(css(x + r)).append(" ").append(css(y))
                        .append("H").append(css(x + hw - r))
                        .append("A").append(rr).append(" ").append(rr).append(" 0 0 1 ")
                        .append(css(x + hw)).append(" ").append(css(y + r))
                        .append("V").append(css(y + hh - r))
                        .append("A").append(rr).append(" ").append(rr).append(" 0 0 1 ")
                        .append(css(x + hw - r)).append(" ").append(css(y + hh))
                        .append("H").append(css(x + r))
                        .append("A").append(rr).append(" ").append(rr).append(" 0 0 1 ")
                        .append(css(x)).append(" ").append(css(y + hh - r))
                        .append("V").append(css(y + r))
                        .append("A").append(rr).append(" ").append(rr).append(" 0 0 1 ")
                        .append(css(x + r)).append(" ").append(css(y))
                        .append("Z")
                }
            }
            return "path(evenodd, \"$path\")"
        }

        /** A CSS length to a thousandth of a pixel, without an exponent the path grammar refuses. */
        private fun css(value: Double): String {
            val thousandths = (value * 1000.0).roundToLong()
            val negative = thousandths < 0
            val magnitude = if (negative) -thousandths else thousandths
            val whole = magnitude / 1000
            val fraction = magnitude % 1000
            val text = if (fraction == 0L) {
                whole.toString()
            } else {
                whole.toString() + "." + fraction.toString().padStart(3, '0').trimEnd('0')
            }
            return if (negative && magnitude != 0L) "-$text" else text
        }
    }
}

private fun domDevicePixelRatio(): Double = js(
    """(typeof window !== 'undefined' && window.devicePixelRatio > 0) ? window.devicePixelRatio : 1"""
)

private fun ensureDomOverlayHost(): Int = js(
    """(() => {
        const g = globalThis;
        if (!g.__composeRustNativeViews) g.__composeRustNativeViews = new Map();
        if (!g.__composeRustNativeSlots) g.__composeRustNativeSlots = new Map();
        if (typeof document === 'undefined' || !document.body) return 1;
        let host = g.__composeRustNativeViews.get(1);
        if (!host) {
            host = document.createElement('div');
            host.style.position = 'fixed';
            host.style.left = '0';
            host.style.top = '0';
            host.style.width = '100%';
            host.style.height = '100%';
            host.style.pointerEvents = 'none';
            host.style.zIndex = '1000';
            document.body.appendChild(host);
            g.__composeRustNativeViews.set(1, host);
        }
        return 1;
    })()"""
)

private fun domRegisteredElement(handle: Double): JsAny? = js(
    """(() => {
        const map = globalThis.__composeRustNativeViews;
        return (map && map.get(handle)) || null;
    })()"""
)

private fun domAttachSlot(id: Int, el: JsAny, focusChanged: (Int, Boolean) -> Unit): Boolean = js(
    """(() => {
        const g = globalThis;
        const map = g.__composeRustNativeViews;
        if (!g.__composeRustNativeSlots) g.__composeRustNativeSlots = new Map();
        const slots = g.__composeRustNativeSlots;
        if (slots.has(id)) {
            const old = slots.get(id);
            if (old && old.container && old.container.parentNode) old.container.parentNode.removeChild(old.container);
            slots.delete(id);
        }
        if (typeof document === 'undefined') {
            slots.set(id, { container: null, el });
            return true;
        }
        const host = map && map.get(1);
        const container = document.createElement('div');
        container.style.position = 'absolute';
        container.style.overflow = 'hidden';
        container.style.display = 'none';
        container.style.pointerEvents = 'auto';
        el.style.position = 'absolute';
        container.appendChild(el);
        // Focus inside the element is the slot's; focus that leaves the container is the scene's.
        container.addEventListener('focusin', () => focusChanged(id, true));
        container.addEventListener('focusout', (event) => {
            const next = event.relatedTarget;
            if (next && container.contains(next)) return;
            focusChanged(id, false);
        });
        if (host) host.appendChild(container);
        slots.set(id, { container, el });
        return true;
    })()"""
)

private fun domSetSlotLayout(
    id: Int,
    visible: Boolean,
    cx: Double,
    cy: Double,
    cw: Double,
    ch: Double,
    vx: Double,
    vy: Double,
    vw: Double,
    vh: Double,
    clipPath: String,
): Unit = js(
    """{
        const entry = globalThis.__composeRustNativeSlots && globalThis.__composeRustNativeSlots.get(id);
        if (entry && entry.container) {
            const c = entry.container;
            const e = entry.el;
            if (!visible) {
                c.style.display = 'none';
            } else {
                c.style.display = 'block';
                c.style.left = cx + 'px';
                c.style.top = cy + 'px';
                c.style.width = cw + 'px';
                c.style.height = ch + 'px';
                c.style.clipPath = clipPath ? clipPath : '';
                e.style.left = vx + 'px';
                e.style.top = vy + 'px';
                e.style.width = vw + 'px';
                e.style.height = vh + 'px';
            }
        }
    }"""
)

private fun domFocusSlot(id: Int): Unit = js(
    """{
        const entry = globalThis.__composeRustNativeSlots && globalThis.__composeRustNativeSlots.get(id);
        if (entry && entry.el) {
            if (typeof entry.el.__composeRustFocus === 'function') entry.el.__composeRustFocus();
            else if (typeof entry.el.focus === 'function') entry.el.focus();
        }
    }"""
)

private fun domBlurSlot(id: Int): Unit = js(
    """{
        const entry = globalThis.__composeRustNativeSlots && globalThis.__composeRustNativeSlots.get(id);
        if (entry && entry.el && typeof document !== 'undefined') {
            const active = document.activeElement;
            if (active && entry.el.contains && entry.el.contains(active) && typeof active.blur === 'function') active.blur();
            else if (typeof entry.el.blur === 'function') entry.el.blur();
        }
    }"""
)

private fun domFocusCanvas(): Unit = js(
    """{
        if (typeof document !== 'undefined') {
            let canvas = document.querySelector('canvas');
            if (!canvas) {
                // Compose draws into a canvas inside its viewport's shadow root.
                for (const el of document.querySelectorAll('*')) {
                    canvas = el.shadowRoot && el.shadowRoot.querySelector('canvas');
                    if (canvas) break;
                }
            }
            if (canvas && typeof canvas.focus === 'function') canvas.focus({ preventScroll: true });
        }
    }"""
)

private fun domDetachSlot(id: Int): Unit = js(
    """{
        const slots = globalThis.__composeRustNativeSlots;
        if (slots) {
            const entry = slots.get(id);
            if (entry) {
                if (entry.el && entry.el.parentNode) entry.el.parentNode.removeChild(entry.el);
                if (entry.container && entry.container.parentNode) entry.container.parentNode.removeChild(entry.container);
                slots.delete(id);
            }
        }
    }"""
)
