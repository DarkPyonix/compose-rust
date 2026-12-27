@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeViewport
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewPlatform
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import dev.darkpyonix.composerust.ui.platform.WebNativeViewWindow
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

private const val PLAIN = "web-nvcost-plain"
private const val VIEWS = "web-nvcost-views"
private const val FIRST_HANDLE = 8100

/**
 * What four native views (DOM elements over the canvas) cost a frame of a scrolling page in the
 * browser, against the same page with plain boxes in their places.
 *
 * A frame's time is what the page's own `requestAnimationFrame` callbacks took in it. What the
 * browser does with the moved elements afterwards, its layout and compositing, is not in it.
 */
@OptIn(ExperimentalComposeUiApi::class)
class WebNativeViewFrameCostTest {
    private class Page(val container: String, handles: List<Long>, private val slot: WebNativeViewWindow) {
        val connection = FakeHostConnection(NativeViewPage.timedPage(handles.first(), handles.drop(1)))
        private val frames = FrameRequestSource()
        private var scrolls = 0

        suspend fun open() {
            createCostViewport(container)
            ComposeViewport(container) {
                CompositionLocalProvider(LocalFrameRequests provides frames, LocalNativeViewWindow provides slot) {
                    ComposeRustContent(rememberComposeRustHost(remember { connection }), Modifier.fillMaxSize())
                }
            }
            withTimeout(10_000) {
                while (!connection.initialized || !costCanvasReady(container)) delay(20)
            }
            delay(500)
        }

        /** One animated scroll, the other way than the one before, for as long as one is given. */
        suspend fun scroll() {
            connection.scheduleFrame(listOf<Mutation>(scrollOfPass(scrolls++, slot.scale.toDouble())))
            frames.request()
            delay(SCROLL_PASS_MILLIS)
        }

        /** The middle of the frame times of a scroll back and forth, in milliseconds. */
        suspend fun measure(): Double {
            val times = ArrayList<Double>()
            var pass = 0
            while (needsAnotherPass(pass, times.size)) {
                startFrameTimes()
                scroll()
                val taken = frameTimeCount()
                for (index in 0 until taken) times += frameTime(index)
                pass++
            }
            assertTrue(times.size >= FRAMES_FOR_A_MEDIAN, "frames drawn: ${times.size} in $pass passes")
            times.sort()
            // The browser's clock moves in steps of a tenth of a millisecond, which is as much as
            // the budget allows, so the one middle time says too little: the middle half is averaged.
            return times.subList(times.size / 4, times.size - times.size / 4).average()
        }
    }

    @Test
    fun fr81_native_views_stay_inside_the_frame_budget_web(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        val handles = List(4) { (FIRST_HANDLE + it).toLong() }
        handles.forEach { registerCostElement(it.toDouble()) }
        val wasAvailable = NativeViewPlatform.available
        NativeViewPlatform.available = true
        // Before the viewports, which take the function they ask for frames with when they open.
        installFrameTimer()
        try {
            // Two pages that stay open and take turns: a browser keeps few canvases with a GPU
            // context alive, and a page that does not move draws nothing.
            val slot = WebNativeViewWindow()
            val plain = Page(PLAIN, List(4) { 0L }, slot).also { it.open() }
            val views = Page(VIEWS, handles, slot).also { it.open() }
            val before = costElementTop(FIRST_HANDLE.toDouble())
            views.scroll()
            assertNotEquals(before, costElementTop(FIRST_HANDLE.toDouble()), "the scroll moved no native view")
            val pairs = List(FRAME_BUDGET_PAIRS) { FramePair(plain.measure(), views.measure()) }
            recordFrameBudget("web", "the page's animation frame callbacks", pairs, judged = false)
        } finally {
            removeFrameTimer()
            removeCostViewport(PLAIN)
            removeCostViewport(VIEWS)
            handles.forEach { unregisterCostElement(it.toDouble()) }
            NativeViewPlatform.available = wasAvailable
        }
        null
    }
}

private fun createCostViewport(id: String): Unit = js("""{
    document.getElementById(id)?.remove();
    const container = document.createElement('div');
    container.id = id;
    container.style.width = '480px';
    container.style.height = '320px';
    document.body.appendChild(container);
}""")

private fun costCanvasReady(id: String): Boolean =
    js("!!document.getElementById(id)?.firstElementChild?.firstElementChild?.shadowRoot?.querySelector('canvas')")

private fun removeCostViewport(id: String): Unit = js("document.getElementById(id)?.remove()")

/** Times every animation frame callback of the page, adding up the ones of one frame. */
private fun installFrameTimer(): Unit = js("""{
    const real = globalThis.requestAnimationFrame;
    globalThis.__costRealFrame = real;
    globalThis.__costFrames = new Map();
    globalThis.requestAnimationFrame = (callback) => real.call(globalThis, (time) => {
        const begun = performance.now();
        try {
            callback(time);
        } finally {
            const frames = globalThis.__costFrames;
            frames.set(time, (frames.get(time) ?? 0) + performance.now() - begun);
        }
    });
}""")

private fun removeFrameTimer(): Unit = js("{ globalThis.requestAnimationFrame = globalThis.__costRealFrame; }")

private fun startFrameTimes(): Unit = js("{ globalThis.__costFrames = new Map(); }")

private fun frameTimeCount(): Int = js("(globalThis.__costTimes = Array.from(globalThis.__costFrames.values())).length")

private fun frameTime(index: Int): Double = js("globalThis.__costTimes[index]")

private fun registerCostElement(handle: Double): Unit = js("""{
    if (!globalThis.__composeRustNativeViews) globalThis.__composeRustNativeViews = new Map();
    const element = document.createElement('div');
    element.style.background = 'red';
    globalThis.__composeRustNativeViews.set(handle, element);
}""")

private fun unregisterCostElement(handle: Double): Unit = js("{ globalThis.__composeRustNativeViews?.delete(handle); }")

/** Where the element is on the page, from its top, and -1 where it is not shown. */
private fun costElementTop(handle: Double): Double = js("""(() => {
    const element = globalThis.__composeRustNativeViews.get(handle);
    return element && element.getClientRects().length ? element.getBoundingClientRect().top : -1;
})()""")
