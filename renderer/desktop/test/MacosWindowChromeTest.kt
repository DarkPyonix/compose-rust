package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.Chrome
import dev.darkpyonix.composerust.protocol.TitleBar
import dev.darkpyonix.composerust.ui.platform.MacosWindowChrome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a macOS window is asked to be for each of the chromes and title bars. */
class MacosWindowChromeTest {

    @Test
    fun fr19_the_ordinary_window_runs_the_content_under_a_unified_toolbar() {
        val chrome = MacosWindowChrome.of(Chrome.Modern, TitleBar.Normal)
        assertTrue(chrome.fullSizeContentView)
        assertTrue(chrome.titlebarAppearsTransparent)
        assertTrue(chrome.titleHidden, "the title is carried but not drawn")
        assertTrue(chrome.unifiedToolbar, "the toolbar gives the bar its height and the window its radius")
    }

    @Test
    fun fr19_7_the_simple_window_keeps_the_plain_bar_height_and_radius() {
        val normal = MacosWindowChrome.of(Chrome.Modern, TitleBar.Normal)
        val simple = MacosWindowChrome.of(Chrome.Modern, TitleBar.Simple)
        assertFalse(simple.unifiedToolbar)
        assertTrue(simple.fullSizeContentView)
        assertTrue(normal != simple, "the two modes build different windows")
    }

    @Test
    fun fr19_4_system_chrome_keeps_the_platform_title_bar_in_either_mode() {
        for (mode in TitleBar.entries) {
            val chrome = MacosWindowChrome.of(Chrome.System, mode)
            assertEquals(MacosWindowChrome(false, false, false, false), chrome, "at $mode")
        }
    }
}
