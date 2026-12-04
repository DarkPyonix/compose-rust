@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.WebViewHosts
import dev.darkpyonix.composerust.foundation.WebViewLoop
import dev.darkpyonix.composerust.foundation.WebViewNode
import dev.darkpyonix.composerust.foundation.WebViewNodeEvents
import dev.darkpyonix.composerust.foundation.WebViewPlatform
import dev.darkpyonix.composerust.foundation.WebViewPoll
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.addressOf
import org.thisisthepy.compose.window.WindowConfig
import org.thisisthepy.compose.window.WindowEvent
import org.thisisthepy.compose.window.WindowListener
import org.thisisthepy.compose.window.linux.X11Window
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.close
import platform.posix.getenv
import platform.posix.pipe
import platform.posix.read
import platform.posix.timespec
import platform.posix.usleep
import platform.posix.write

/**
 * The Linux window loop waits on WebKitGTK's descriptors beside its own X connection while a
 * `WebView` lives, through the X11 window's `pump(timeoutMillis, extraDescriptors)`: work that
 * reaches GTK on one of its sockets ends the wait at once, rather than at the end of the frame.
 *
 * The webview's descriptor is a pipe here, standing in for GTK's, handed to the loop by a
 * [WebViewHosts] whose poll names it, the way LinuxWebViewHosts names GLib's. Skipped where there
 * is no display (CI runs these under Xvfb).
 */
class WebViewLoopWakeTest {
    @AfterTest
    fun noViewsLeft() {
        WebViewPlatform.live = 0
        WebViewPlatform.hosts = null
    }

    @OptIn(ObsoleteWorkersApi::class)
    @Test
    fun fr92_linux_loop_wakes_when_a_web_view_descriptor_is_readable() {
        if (getenv("DISPLAY")?.toKString().isNullOrEmpty()) {
            assertTrue(getenv("CI") == null, "no DISPLAY under CI, so the wait was not measured")
            return
        }
        val x11 = X11Window()
        val listener = object : WindowListener {
            override fun onEvent(event: WindowEvent) {}
        }
        assertTrue(x11.open(WindowConfig("web view wake", 320, 240), listener), "no window on a display that is there")
        val (readEnd, writeEnd) = memScoped {
            val ends = allocArray<IntVar>(2)
            assertEquals(0, pipe(ends), "no pipe")
            ends[0] to ends[1]
        }
        val worker = Worker.start(name = "web-view-descriptor")
        try {
            // Let the window settle, so the waits below are for the descriptor alone.
            repeat(30) { x11.pump(10) }
            val hosts = PipeHosts(readEnd)
            WebViewPlatform.hosts = hosts
            WebViewPlatform.live = 1

            // GLib has no timer due (-1): the wait is the window's own, and the descriptor ends it.
            val written = worker.execute(TransferMode.SAFE, { writeEnd }) { fd ->
                usleep(20_000u)
                byteArrayOf(1).usePinned { write(fd, it.addressOf(0), 1u) }
            }
            val started = monotonicMillis()
            var waited = -1L
            var waitedOn = IntArray(0)
            WebViewLoop.wait(LONG_WAIT_MILLIS) { millis, descriptors ->
                waited = millis
                waitedOn = descriptors
                x11.pump(millis, descriptors)
            }
            val took = monotonicMillis() - started
            written.result
            assertEquals(LONG_WAIT_MILLIS.toLong(), waited, "no GLib timer is due, so the wait is the window's own")
            assertEquals(listOf(readEnd), waitedOn.toList(), "the loop does not wait on the web view's descriptor")
            assertTrue(
                took < LONG_WAIT_MILLIS / 2,
                "a readable web view descriptor did not end the wait: it took $took ms of $LONG_WAIT_MILLIS",
            )
            assertEquals(1, hosts.polls, "the web view is asked once a turn")
            WebViewLoop.pump()
            assertEquals(1, hosts.pumps, "what the web view has ready runs after the wait")
            byteArrayOf(0).usePinned { read(readEnd, it.addressOf(0), 1u) }

            // The last view gone: the descriptor is not waited on, and GTK is neither asked nor run.
            WebViewPlatform.live = 0
            WebViewLoop.wait(LONG_WAIT_MILLIS) { _, descriptors -> waitedOn = descriptors }
            assertEquals(0, waitedOn.size, "no view: the loop waits on the web view's descriptor")
            assertEquals(1, hosts.polls, "no view: the web view is asked")
            WebViewLoop.pump()
            assertEquals(1, hosts.pumps, "no view: GTK is run")
        } finally {
            worker.requestTermination().result
            close(readEnd)
            close(writeEnd)
            x11.close()
        }
    }

    /** Hosts whose loop waits on [descriptor] with no timer of its own. */
    private class PipeHosts(private val descriptor: Int) : WebViewHosts {
        var polls = 0
        var pumps = 0

        override fun node(parentHandle: Long, attach: (handle: Long) -> Unit, events: WebViewNodeEvents): WebViewNode =
            error("this test makes no view")

        override fun pump() {
            pumps++
        }

        override fun poll(): WebViewPoll {
            polls++
            return WebViewPoll(intArrayOf(descriptor), -1)
        }
    }

    private companion object {
        const val LONG_WAIT_MILLIS = 2_000

        fun monotonicMillis(): Long = memScoped {
            val now = alloc<timespec>()
            clock_gettime(CLOCK_MONOTONIC, now.ptr)
            now.tv_sec * 1_000L + now.tv_nsec / 1_000_000L
        }
    }
}
