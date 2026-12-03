package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.serveFrameRequests
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The Host's frame requests against a window's frame clock.
 *
 * The clock here ticks only when the test says so, so what the Host is given can be counted
 * against the ticks exactly: however many requests come between two ticks, the tick after
 * them calls the Host once, and with no tick the Host is not called at all. The clock that
 * has stopped is a separate path with its own tests, so it is set far beyond these.
 */
class FrameClockTest {
    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun restoreTags() = ShippedTags.restore()

    @Test
    fun nfr9_one_frame_clock_per_window_requests_between_ticks_are_one_host_frame() = runBlocking {
        withTimeout(FRAME_LOOP_DEADLINE_MILLIS) {
            val frames = FrameRequestSource()
            val ticks = Channel<Long>(Channel.UNLIMITED)
            var served = 0
            val loop = launch {
                serveFrameRequests(
                    frames.counter,
                    awaitFrame = { onFrame -> onFrame(ticks.receive()) },
                    serve = { served++ },
                    stoppedAfterMillis = 60_000,
                )
            }
            delay(20)
            var time = 0L
            for (k in listOf(1, 2, 10)) {
                val before = served
                repeat(k) { frames.request() }
                delay(50)
                assertEquals(before, served, "$k requests with no tick called the Host")
                time += 16_666_667L
                ticks.send(time)
                delay(50)
                assertEquals(before + 1, served, "$k requests before one tick")
                delay(100)
                assertEquals(before + 1, served, "the Host was called again with no tick after $k requests")
            }
            loop.cancelAndJoin()
        }
    }
}
