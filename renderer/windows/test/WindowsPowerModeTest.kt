package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.PowerMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Windows half of the power mode: reading the energy saver and the slot the system's
 * callback leaves a change in. What the Host does with the slot on a frame, the first report
 * and dropping a repeat, is the shared `ComposeRustHost` and is tested with it on the JVM; the
 * first report on Windows is checked inside the MSVC-linked renderer
 * (`fr93_windows_first_power_mode_report_reaches_the_host` in `Fr53WindowsCheck.kt`).
 * This test does not build a `ComposeRustHost`: that pulls in skiko, whose C++ half is MSVC
 * and is linked by the Host, so a MinGW test executable cannot link it.
 */
class WindowsPowerModeTest {
    @Test
    fun fr93_windows_power_mode_is_reported_at_start_and_on_change() {
        // This machine's own answer is one the wire can carry.
        assertTrue(win32PowerMode() in PowerMode.entries)

        // Nothing is waiting until the system's callback leaves something.
        assertNull(takeWaitingPowerMode())
        leaveWindowsPowerModeForTest(PowerMode.Low)
        assertEquals(PowerMode.Low, takeWaitingPowerMode())
        assertNull(takeWaitingPowerMode(), "a change is taken once")

        // Only the latest change is kept for the next frame.
        leaveWindowsPowerModeForTest(PowerMode.Low)
        leaveWindowsPowerModeForTest(PowerMode.Normal)
        assertEquals(PowerMode.Normal, takeWaitingPowerMode())
        leaveWindowsPowerModeForTest(PowerMode.Unknown)
        assertEquals(PowerMode.Unknown, takeWaitingPowerMode())
        assertNull(takeWaitingPowerMode())
    }
}
