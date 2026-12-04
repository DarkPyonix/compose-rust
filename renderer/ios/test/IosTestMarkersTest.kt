package dev.darkpyonix.composerust.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `compose-rust-ios run` decides that an application came up from these lines alone, so
 * they have to appear once each, in order, and only when asked for.
 */
class IosTestMarkersTest {
    @Test
    fun fr95_ios_markers_print_only_when_asked() {
        val printed = mutableListOf<String>()
        val on = TestMarkers(enabled = true) { printed += it }
        on.hostInit()
        on.firstFrame(390, 844)
        on.hostInit()
        on.firstFrame(1, 1)
        on.protocolError(7)
        assertEquals(
            listOf(
                "compose-rust: host-init",
                "compose-rust: first-frame 390x844",
                "compose-rust: protocol-error 7",
            ),
            printed,
        )

        val silent = mutableListOf<String>()
        val off = TestMarkers(enabled = false) { silent += it }
        off.hostInit()
        off.firstFrame(390, 844)
        off.protocolError(7)
        assertTrue(silent.isEmpty())

        assertTrue(testMarkersRequested("1"))
        assertTrue(testMarkersRequested("yes"))
        assertFalse(testMarkersRequested(null))
        assertFalse(testMarkersRequested(""))
        assertFalse(testMarkersRequested("0"))
    }
}
