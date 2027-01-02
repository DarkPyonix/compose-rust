package dev.darkpyonix.composerust.test

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** How the frame budget of native views is judged, on times written down here. */
class NativeViewFrameBudgetTest {
    @Test
    fun fr81_frame_budget_judges_a_cost_clearly_over_as_over() {
        // Every pair carries 0.5 ms more than the recorded ones, on the recorded spread.
        val verdict = judgeFrameBudget(RECORDED_PAIRS.take(12).map { FramePair(it.without, it.with + 0.5) })
        assertEquals(FrameBudget.OVER, verdict.budget, verdict.reason)
    }

    @Test
    fun fr81_frame_budget_passes_the_measured_cost() {
        // The cost measured on a loaded machine: about 0.17 ms on a 1.9 ms frame, with a pair's
        // difference swinging by about 0.3 ms.
        val all = judgeFrameBudget(RECORDED_PAIRS)
        assertEquals(FrameBudget.INSIDE, all.budget, all.reason)
        assertEquals(0.166, all.cost, 0.001)
        val twelve = judgeFrameBudget(RECORDED_PAIRS.take(12))
        assertEquals(FrameBudget.INSIDE, twelve.budget, twelve.reason)
    }

    @Test
    fun fr81_frame_budget_does_not_tell_an_overrun_inside_the_noise_from_noise_by_design() {
        // Over the allowance by 0.05 ms, with differences spread by 0.3 ms: two standard errors
        // over twelve pairs are about 0.17 ms, so this is not called over. That is the stated
        // resolution of the method, not an accident of the numbers.
        val spread = listOf(-0.30, 0.30, -0.25, 0.25, -0.20, 0.20, -0.35, 0.35, -0.10, 0.10, -0.40, 0.40)
        val allowance = 0.10 * 1.9 + 0.05
        val pairs = spread.map { FramePair(1.9, 1.9 + allowance + 0.05 + it) }
        val verdict = judgeFrameBudget(pairs)
        assertTrue(verdict.cost > verdict.allowance, "the cost is over the allowance: ${verdict.reason}")
        assertEquals(FrameBudget.INSIDE, verdict.budget, verdict.reason)
    }

    @Test
    fun fr81_frame_budget_with_no_spread_is_strict() {
        // No noise at all: a cost a hair over the allowance is over.
        val allowance = 0.10 * 1.4 + 0.05
        val verdict = judgeFrameBudget(List(12) { FramePair(1.4, 1.4 + allowance + 0.001) })
        assertEquals(0.0, verdict.standardError, 1e-9)
        assertEquals(FrameBudget.OVER, verdict.budget, verdict.reason)
        assertEquals(FrameBudget.INSIDE, judgeFrameBudget(List(12) { FramePair(1.4, 1.4 + allowance - 0.001) }).budget)
    }

    @Test
    fun fr81_frame_budget_fails_without_a_measurement() {
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(emptyList()).budget)
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(listOf(FramePair(1.4, 1.5))).budget)
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(listOf(FramePair(1.4, 1.4), FramePair(Double.NaN, 1.4))).budget)
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(listOf(FramePair(1.4, Double.POSITIVE_INFINITY), FramePair(1.4, 1.4))).budget)
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(listOf(FramePair(0.0, 0.0), FramePair(1.4, 1.4))).budget)
        assertEquals(FrameBudget.NOT_MEASURED, judgeFrameBudget(listOf(FramePair(-1.0, 1.4), FramePair(1.4, 1.4))).budget)
    }

    /**
     * Where the times are not judged, a cost over the budget passes and both times are said.
     * Too few pairs fail there as anywhere: nothing was measured.
     */
    @Test
    fun fr81_frame_budget_is_printed_and_not_judged_on_a_shared_runner() {
        val over = List(12) { FramePair(1.5, 4.0) }
        assertEquals(FrameBudget.OVER, judgeFrameBudget(over).budget)
        recordFrameBudget("a shared runner", "wall time", over, judged = false)
        assertFailsWith<IllegalStateException> { recordFrameBudget("a developer's machine", "wall time", over, judged = true) }
        assertEquals(
            "fr81 frame budget not judged on CI: without views 1.5 ms, with four 4.0 ms",
            judgeFrameBudget(over).outcome(judged = false),
        )
        assertFailsWith<IllegalStateException> {
            recordFrameBudget("a shared runner", "wall time", listOf(FramePair(1.5, 4.0)), judged = false)
        }
    }
}

/**
 * Thirty pairs (without views, with four) in milliseconds, measured on a macOS arm64 machine
 * under its usual load, on two commits whose native view path is the same.
 */
private val RECORDED_PAIRS = listOf(
    FramePair(1.318, 1.506), FramePair(1.422, 1.724), FramePair(1.584, 1.702), FramePair(1.525, 1.813), FramePair(1.713, 2.178),
    FramePair(2.171, 1.929), FramePair(1.931, 2.497), FramePair(2.163, 2.293), FramePair(2.418, 1.988), FramePair(2.381, 2.418),
    FramePair(1.848, 1.861), FramePair(1.598, 2.332), FramePair(1.613, 2.224), FramePair(2.19, 1.983), FramePair(2.174, 1.859),
    FramePair(2.109, 2.034), FramePair(1.946, 2.142), FramePair(1.95, 2.303), FramePair(1.847, 1.748), FramePair(1.54, 2.1),
    FramePair(1.96, 2.377), FramePair(2.226, 2.139), FramePair(1.912, 2.329), FramePair(2.118, 2.285), FramePair(2.024, 2.505),
    FramePair(1.962, 2.207), FramePair(2.146, 2.145), FramePair(1.967, 2.314), FramePair(2.141, 2.159), FramePair(1.758, 1.529),
)
