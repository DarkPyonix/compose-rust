package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.FrameDispatcher
import kotlin.test.fail
import kotlinx.coroutines.Job

/** How long a test gives a frame loop to finish before it fails instead of waiting on. */
internal const val FRAME_LOOP_DEADLINE_MILLIS = 5_000L

/**
 * Turns [work] until [job] completes, and fails the test if it does not within [deadlineMillis].
 *
 * One call to `runPending` runs only what was queued when it was called, and finishing a
 * cancelled loop takes several turns: each wake-up it makes is queued for the next one. A test
 * that turns once and then waits for the job waits for ever. This keeps turning, and between
 * turns, when the job is still running, it sleeps briefly because a `delay` that ends resumes
 * from another thread and queues its work there.
 */
internal fun runUntilCompleted(
    work: FrameDispatcher,
    job: Job,
    what: String,
    deadlineMillis: Long = FRAME_LOOP_DEADLINE_MILLIS,
) {
    val deadline = System.nanoTime() + deadlineMillis * 1_000_000L
    var turns = 0
    while (true) {
        work.runPending()
        turns++
        if (job.isCompleted) return
        if (System.nanoTime() - deadline > 0) {
            fail("$what did not finish within $deadlineMillis ms and $turns turns of the dispatcher")
        }
        Thread.sleep(1)
    }
}
