package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WebNativeViewWindowTest {
    @Test
    fun fr81_web_native_view_window_attaches_places_focuses_and_detaches() {
        val window = WebNativeViewWindow()
        assertEquals(WebNativeViewWindow.PARENT_DOM, window.parentKind)
        assertNotEquals(0L, window.parentHandle)

        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        window.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }

        assertFalse(window.attach(1, 0L))
        assertFalse(window.attach(1, window.parentHandle))

        registerFakeDomElement(42.0)
        try {
            assertTrue(window.attach(1, 42L))
            assertFalse(window.attach(2, 42L))

            window.setFrameAndVisibleRegion(
                id = 1,
                frame = NativeRect(10, 20, 200, 100),
                clip = NativeRect(10, 20, 200, 100),
                holes = emptyList(),
            )
            window.setVisible(1, true)
            window.focus(1)
            window.focusScene()
            window.detach(1)

            assertEquals(listOf(1 to true, 1 to false), focusLog)
        } finally {
            unregisterFakeDomElement(42.0)
        }
    }

    @Test
    fun fr81_web_slot_places_clips_and_holes_a_dom_element() {
        val window = WebNativeViewWindow()
        assertEquals(6, window.parentKind, "the parent is the page's DOM")
        assertEquals(1L, window.parentHandle, "the parent handle is the overlay's registry number")
        registerFakeDomElement(43.0)
        try {
            assertTrue(window.attach(81, 43L))
            window.setVisible(81, true)
            val scale = window.scale.toDouble()
            // Half the view scrolled out of its container, and a menu's rounded hole over it.
            window.setFrameAndVisibleRegion(
                81,
                frame = NativeRect(100, 100, 200, 100),
                clip = NativeRect(0, 0, 1000, 150),
                holes = listOf(NativeHole(NativeRect(150, 110, 40, 20), 6)),
            )
            assertEquals(listOf(100.0, 100.0, 200.0, 50.0).map { it / scale }, containerBox(81))
            assertEquals(listOf(0.0, 0.0, 200.0, 100.0).map { it / scale }, elementBox(81))
            assertTrue(containerClipPath(81).startsWith("path(evenodd,"), containerClipPath(81))

            // A press inside the hole is the canvas's; one beside it is the element's.
            val holeX = (170.0 / scale)
            val holeY = (120.0 / scale)
            assertFalse(hitsElement(43.0, holeX, holeY), "a press inside the hole reached the element")
            assertTrue(hitsElement(43.0, 120.0 / scale, 120.0 / scale), "a press beside the hole missed the element")
            // Below the clip the element is not there at all.
            assertFalse(hitsElement(43.0, 120.0 / scale, 175.0 / scale))

            // It follows the next frame.
            window.setFrameAndVisibleRegion(81, NativeRect(110, 90, 200, 100), null, emptyList())
            assertEquals(listOf(110.0, 90.0, 200.0, 100.0).map { it / scale }, containerBox(81))
            assertEquals("", containerClipPath(81))
            window.detach(81)
        } finally {
            unregisterFakeDomElement(43.0)
        }
    }

    @Test
    fun fr81_web_slot_focus_detach_and_rejection() {
        val window = WebNativeViewWindow()
        val focusLog = mutableListOf<Pair<Int, Boolean>>()
        window.events = object : NativeViewWindowEvents {
            override fun focusChanged(id: Int, focused: Boolean) {
                focusLog += id to focused
            }

            override fun scaleChanged(scale: Float) {}
        }
        registerFakeInputElement(44.0)
        try {
            assertTrue(window.attach(82, 44L))
            window.setFrameAndVisibleRegion(82, NativeRect(0, 0, 100, 40), null, emptyList())
            window.setVisible(82, true)

            focusRegisteredInput(44.0)
            assertEquals(listOf(82 to true), focusLog, "focusin inside the element")
            blurRegisteredInput(44.0)
            assertEquals(listOf(82 to true, 82 to false), focusLog, "focusout to outside the element")

            window.detach(82)
            assertTrue(isRegistered(44.0), "detaching left the Host's element in the registry")
            assertFalse(isInOverlay(44.0), "detaching took the element out of the overlay")
            assertTrue(window.attach(82, 44L), "the same element can be attached again")
            window.detach(82)

            assertFalse(window.attach(83, 999L), "a number nobody registered is refused")
        } finally {
            unregisterFakeDomElement(44.0)
        }
    }
}


private fun registerFakeDomElement(handle: Double): Unit = js(
    """{
        if (!globalThis.__composeRustNativeViews) globalThis.__composeRustNativeViews = new Map();
        const el = typeof document !== 'undefined' ? document.createElement('div') : { style: {}, focus() {}, blur() {} };
        globalThis.__composeRustNativeViews.set(handle, el);
    }"""
)

private fun unregisterFakeDomElement(handle: Double): Unit = js(
    """{
        if (globalThis.__composeRustNativeViews) globalThis.__composeRustNativeViews.delete(handle);
    }"""
)

private fun registerFakeInputElement(handle: Double): Unit = js(
    """{
        if (!globalThis.__composeRustNativeViews) globalThis.__composeRustNativeViews = new Map();
        const el = document.createElement('input');
        globalThis.__composeRustNativeViews.set(handle, el);
    }"""
)

private fun focusRegisteredInput(handle: Double): Unit = js("{ globalThis.__composeRustNativeViews.get(handle).focus(); }")

private fun blurRegisteredInput(handle: Double): Unit = js("{ globalThis.__composeRustNativeViews.get(handle).blur(); }")

private fun isRegistered(handle: Double): Boolean = js("globalThis.__composeRustNativeViews.has(handle)")

private fun isInOverlay(handle: Double): Boolean = js(
    "(() => { const el = globalThis.__composeRustNativeViews.get(handle); const host = globalThis.__composeRustNativeViews.get(1); return !!(el && host && host.contains(el)); })()"
)

private fun containerBox(id: Int): List<Double> = listOf(
    slotStyle(id, true, "left"), slotStyle(id, true, "top"), slotStyle(id, true, "width"), slotStyle(id, true, "height"),
)

private fun elementBox(id: Int): List<Double> = listOf(
    slotStyle(id, false, "left"), slotStyle(id, false, "top"), slotStyle(id, false, "width"), slotStyle(id, false, "height"),
)

private fun slotStyle(id: Int, container: Boolean, name: String): Double = js(
    """(() => {
        const entry = globalThis.__composeRustNativeSlots.get(id);
        const target = container ? entry.container : entry.el;
        return parseFloat(target.style[name]);
    })()"""
)

private fun containerClipPath(id: Int): String = js(
    "String(globalThis.__composeRustNativeSlots.get(id).container.style.clipPath || '')"
)

private fun hitsElement(handle: Double, x: Double, y: Double): Boolean = js(
    """(() => {
        const el = globalThis.__composeRustNativeViews.get(handle);
        const hit = document.elementFromPoint(x, y);
        return !!(hit && (hit === el || el.contains(hit)));
    })()"""
)
