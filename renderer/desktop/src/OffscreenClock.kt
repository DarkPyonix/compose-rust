@file:OptIn(InternalCoroutinesApi::class)

package dev.darkpyonix.composerust.ui.platform

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable

/**
 * The time a picture drawn without a window lives in. Work runs where it is sent, and a `delay`
 * ends when [advanceTo] reaches its moment rather than after real time, so what a scene that
 * waits shows at 500 ms does not depend on how fast the machine drew the frames before it.
 *
 * Used on the one thread that draws.
 */
internal class OffscreenClock : CoroutineDispatcher(), Delay {
    private class Waiting(val at: Long, val run: () -> Unit)

    private var now = 0L

    /** In the order they were asked for, which is the order two due at one moment end in. */
    private val waiting = ArrayList<Waiting>()

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

    override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = after(timeMillis) { continuation.resume(Unit) }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        after(timeMillis) { block.run() }

    private fun after(timeMillis: Long, run: () -> Unit): DisposableHandle {
        val due = now + timeMillis.coerceAtLeast(0L)
        // A wait too long to count is one that never ends.
        val entry = Waiting(if (due < now) Long.MAX_VALUE else due, run)
        waiting += entry
        return DisposableHandle { waiting.remove(entry) }
    }

    /** Moves to [millis], ending every wait due by then at its own moment, the earliest first. */
    fun advanceTo(millis: Long) {
        while (true) {
            val next = waiting.minByOrNull { it.at } ?: break
            if (next.at > millis) break
            waiting.remove(next)
            now = maxOf(now, next.at)
            next.run()
        }
        now = maxOf(now, millis)
    }
}
