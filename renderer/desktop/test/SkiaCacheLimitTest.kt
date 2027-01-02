package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.platform.skiaCacheLimitBytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a window's Skia context may keep on the graphics device. */
class SkiaCacheLimitTest {
    @Test
    fun nfr3_a_window_keeps_sixteen_megabytes_of_skias_cache() {
        for (asked in listOf(null, "", "0", "-4", "much")) {
            assertEquals(16L * 1_048_576L, skiaCacheLimitBytes(asked), "asked for $asked")
        }
    }

    @Test
    fun nfr3_a_measuring_run_names_its_own_limit() = assertEquals(48L * 1_048_576L, skiaCacheLimitBytes("48"))
}
