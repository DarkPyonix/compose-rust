@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Said : MediaEngineEvents {
    val said = ArrayList<String>()
    var failure: MediaErrorCode? = null
    var width = 0
    var height = 0
    override fun ready() { said += "ready" }
    override fun playing() { said += "playing" }
    override fun paused() { said += "paused" }
    override fun ended() { said += "ended" }
    override fun buffering() { said += "buffering" }
    override fun failed(code: MediaErrorCode, message: String) { said += "failed"; failure = code }
    override fun videoSize(width: Int, height: Int) { this.width = width; this.height = height }
}

/**
 * Installs a stand-in for `<video>` and `<audio>`: an EventTarget with the properties the
 * engine sets and reads, whose `play()` answers as [refusePlay] says, and which keeps the
 * last one made where the test can fire events at it.
 */
private fun installFakeElement(refusePlay: Boolean): Unit = js(
    """{ globalThis.__composeRustMediaElement = (video) => {
        const element = new EventTarget();
        Object.assign(element, { video: video, src: '', currentTime: 0, duration: 4, paused: true, ended: false,
            muted: false, volume: 1, loop: false, playbackRate: 1, readyState: 0, videoWidth: 0, videoHeight: 0,
            error: null, loads: 0, preload: '', playsInline: false, crossOrigin: '' });
        element.load = () => { element.loads += 1; };
        element.removeAttribute = () => { element.src = ''; };
        element.play = () => {
            if (refusePlay) { const e = new Error('no gesture'); e.name = 'NotAllowedError'; return Promise.reject(e); }
            element.paused = false; element.dispatchEvent(new Event('playing')); return Promise.resolve(); };
        element.pause = () => { element.paused = true; element.dispatchEvent(new Event('pause')); };
        globalThis.__composeRustLastElement = element;
        return element; }; }""",
)

/** A promise settled after the current microtasks and one macrotask have run. */
private fun afterMicrotasks(): Promise<JsAny?> = js("new Promise((resolve) => setTimeout(() => resolve(null), 0))")

private fun removeFakeElement(): Unit = js("""{ delete globalThis.__composeRustMediaElement; }""")
private fun fire(name: String): Unit = js("""{ globalThis.__composeRustLastElement.dispatchEvent(new Event(name)); }""")
private fun setMetadata(width: Int, height: Int): Unit = js(
    """{ const e = globalThis.__composeRustLastElement; e.videoWidth = width; e.videoHeight = height; e.readyState = 1; }""",
)
private fun setError(code: Int): Unit = js("""{ globalThis.__composeRustLastElement.error = { code: code, message: 'fake' }; }""")
private fun elementSrc(): String = js("""globalThis.__composeRustLastElement.src""")
private fun elementCurrentTime(): Double = js("""globalThis.__composeRustLastElement.currentTime""")
private fun elementMuted(): Boolean = js("""globalThis.__composeRustLastElement.muted""")
private fun elementRate(): Double = js("""globalThis.__composeRustLastElement.playbackRate""")
private fun elementLoop(): Boolean = js("""globalThis.__composeRustLastElement.loop""")

/** Hides the page as a switched-away tab does, and tells it so. */
private fun hidePage(): Unit = js(
    """{ Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' });
        Object.defineProperty(document, 'hidden', { configurable: true, get: () => true });
        document.dispatchEvent(new Event('visibilitychange'));
        delete document.visibilityState; delete document.hidden; }""",
)

/** The browser player's state machine, against a stand-in element. */
class WebMediaTest {
    @BeforeTest fun fake() = installFakeElement(refusePlay = false)
    @AfterTest fun unfake() = removeFakeElement()

    @Test
    fun fr96_web_player_reports_ready_size_and_length() {
        val said = Said()
        val engine = WebMediaEngine(video = true, events = said)
        engine.open(MediaSourceSpec.Url("https://example.com/clip.mp4"))
        assertEquals("https://example.com/clip.mp4", elementSrc())
        setMetadata(64, 36)
        fire("loadedmetadata")
        assertEquals(listOf("ready"), said.said)
        assertEquals(64, said.width)
        assertEquals(36, said.height)
        assertEquals(4000L, engine.durationMs)
        engine.release()
    }

    @Test
    fun fr96_web_player_follows_play_pause_seek_and_settings() {
        val said = Said()
        val engine = WebMediaEngine(video = false, events = said)
        engine.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        engine.play()
        assertTrue("playing" in said.said)
        engine.seek(1500)
        assertEquals(1.5, elementCurrentTime())
        engine.setMuted(true)
        engine.setRate(1.5f)
        engine.setLooping(true)
        assertTrue(elementMuted())
        assertEquals(1.5, elementRate())
        assertTrue(elementLoop())
        engine.pause()
        assertEquals("paused", said.said.last())
        fire("ended")
        assertEquals("ended", said.said.last())
        engine.release()
    }

    @Test
    fun fr96_web_player_maps_element_errors() {
        val said = Said()
        val engine = WebMediaEngine(video = true, events = said)
        engine.open(MediaSourceSpec.Url("https://example.com/missing.mp4"))
        setError(4)
        fire("error")
        assertEquals(MediaErrorCode.Unsupported, said.failure)
        engine.release()
    }

    @Test
    fun fr96_web_bytes_open_as_a_blob_url() {
        val said = Said()
        val engine = WebMediaEngine(video = false, events = said)
        engine.open(MediaSourceSpec.Bytes(ByteArray(64) { it.toByte() }))
        assertTrue(elementSrc().startsWith("blob:"), "src ${elementSrc()}")
        engine.release()
    }

    @Test
    fun fr96_web_audio_has_no_frames() {
        val engine = WebMediaEngine(video = false, events = Said())
        assertNull(engine.frame())
        engine.release()
    }

    @Test
    fun fr96_web_refused_autoplay_reports_not_allowed(): Promise<JsAny?> {
        installFakeElement(refusePlay = true)
        val said = Said()
        val engine = WebMediaEngine(video = true, events = said)
        engine.open(MediaSourceSpec.Url("https://example.com/clip.mp4"))
        engine.play()
        // The refusal is a rejected promise, handled on a later microtask.
        assertNull(said.failure, "nothing is reported before the promise settles")
        return afterMicrotasks().then { _ ->
            assertEquals(MediaErrorCode.NotAllowed, said.failure)
            assertTrue("playing" !in said.said, "a refused play never reports playing")
            engine.release()
            null
        }
    }

    @Test
    fun fr96_hidden_page_keeps_playing_web() {
        // A hidden tab is not a background: the page's players go on, as the browser's do.
        installWebMedia()
        try {
            MediaPlatform.enteredForeground()
            hidePage()
            assertTrue(!MediaPlatform.inBackground, "hiding the page must not pause its players")
        } finally {
            MediaPlatform.engines = null
            MediaPlatform.system = null
        }
    }
}
