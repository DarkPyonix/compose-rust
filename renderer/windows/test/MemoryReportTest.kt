package dev.darkpyonix.composerust.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals

/** The memory report prints on a clock and lets go of one holder at a time, in order. */
class MemoryReportTest {
    private val lines = mutableListOf<String>()
    private val released = mutableListOf<MemoryHolder>()
    private var now = 0L

    private fun report(releaseAt: Long?) = MemoryReport(releaseAt, { now }, { lines += it }, { released += it })

    @Test
    fun nfr3_a_report_says_what_is_held_every_ten_seconds_and_lets_go_of_nothing_unasked() {
        val report = report(releaseAt = null)
        for (second in 0..25) {
            now = second * 1_000L
            report.turn()
        }
        assertEquals(listOf("at-0s", "at-10s", "at-20s"), lines)
        assertEquals(emptyList(), released)
    }

    @Test
    fun nfr3_each_holder_is_let_go_of_once_with_a_line_after_it() {
        val report = report(releaseAt = 1L)
        now = 0L
        report.turn()
        for (half in 2..23) {
            now = half * 500L
            report.turn()
        }
        assertEquals(MemoryHolder.entries.toList(), released)
        assertEquals(listOf("at-0s", "before-release") + MemoryHolder.entries.take(4).map { "released-${it.label}" }, lines.take(6))
        assertEquals(1, lines.count { it == "before-release" })
    }
}
