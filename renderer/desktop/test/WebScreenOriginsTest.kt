package dev.darkpyonix.composerust.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Where the page of an Android web screen may go (renderer/android/webview/WebScreenOrigins.kt,
// linked into these tests): it names no Android type, so it runs here. The addresses are the
// ones the Host's own tests use, because the two sides have to read an address the same way.

class WebScreenOriginsTest {
    @Test
    fun fr92_web_screen_origin_is_scheme_host_and_port() {
        assertEquals("http://localhost", webOrigin("HTTP://LocalHost:80/a?b#c"))
        assertEquals("https://127.0.0.1", webOrigin("https://127.0.0.1:/x"))
        assertEquals("http://[::1]:8080", webOrigin("http://[::1]:8080?q=http://x"))
    }

    @Test
    fun fr92_web_screen_refuses_an_address_a_browser_reads_differently() {
        for (address in listOf(
            "http://127.0.0.1@example.com/",
            "http://127.0.0.1\\@example.com/",
            "http://127.0.0.1\t.example.com/",
            "http://127.0.0.1:80x/",
            "http://127.0.0.1:99999/",
            "http://[::1/",
            "http://[::1]x/",
            "http://",
            "file:///sdcard/page.html",
            "javascript:alert(1)",
            "127.0.0.1:8080",
        )) {
            assertNull(webOrigin(address), address)
        }
    }

    @Test
    fun fr92_web_screen_page_stays_within_its_origins() {
        val origins = WebScreenOrigins(listOf("http://127.0.0.1:8080", "http://127.0.0.1:9000"), loopbackOnly = true)
        assertTrue(origins.allows("http://127.0.0.1:8080/ide?folder=a"))
        assertTrue(origins.allows("http://127.0.0.1:9000/"))
        for (address in listOf(
            "http://127.0.0.1:8081/",
            "https://127.0.0.1:8080/",
            "http://localhost:8080/",
            "http://127.0.0.1.example.com:8080/",
            "https://example.com/",
            "about:blank",
            "intent://scan/#Intent;end",
        )) {
            assertFalse(origins.allows(address), address)
        }
    }

    @Test
    fun fr92_web_screen_loopback_only_closes_a_named_origin_too() {
        val named = listOf("http://localhost:1", "http://[::1]:1", "https://example.com")
        val here = WebScreenOrigins(named, loopbackOnly = true)
        assertTrue(here.allows("http://localhost:1/"))
        assertTrue(here.allows("http://[::1]:1/"))
        assertFalse(here.allows("https://example.com/"))
        assertTrue(WebScreenOrigins(named, loopbackOnly = false).allows("https://example.com/"))
    }
}
