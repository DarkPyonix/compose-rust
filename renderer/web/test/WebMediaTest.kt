@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.drawVideoFrame
import dev.darkpyonix.composerust.test.MediaFixtures
import dev.darkpyonix.composerust.test.RecordedEvents
import dev.darkpyonix.composerust.test.VideoFrameCost
import androidx.compose.ui.graphics.toPixelMap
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

/** A promise settled after [ms] milliseconds, so a real element can decode in between. */
private fun after(ms: Int): Promise<JsAny?> = js("new Promise((resolve) => setTimeout(() => resolve(null), ms))")

/**
 * Polls [step] every 20 ms until it is true or [seconds] pass, then runs [then]. A real
 * `<video>` decodes on the browser's own time, so the test yields to it between polls.
 */
private fun pollUntil(seconds: Double, step: () -> Boolean, then: () -> Unit): Promise<JsAny?> {
    val start = kotlin.time.TimeSource.Monotonic.markNow()
    fun loop(): Promise<JsAny?> =
        if (step() || start.elapsedNow().inWholeMilliseconds > seconds * 1000) {
            then()
            after(0)
        } else {
            after(20).then { _ -> loop() }
        }
    return loop()
}

/** A `navigator.mediaSession` the test can read and press, in place of the browser's. */
private fun installFakeMediaSession(): Unit = js(
    """{ const handlers = {};
        const fake = { metadata: null, playbackState: 'none', position: null, handlers: handlers,
            setActionHandler: (action, handler) => { handlers[action] = handler; },
            setPositionState: (state) => { fake.position = state; } };
        globalThis.__composeRustSavedSession = Object.getOwnPropertyDescriptor(navigator, 'mediaSession');
        Object.defineProperty(navigator, 'mediaSession', { configurable: true, value: fake });
        if (typeof globalThis.MediaMetadata === 'undefined') {
            globalThis.__composeRustFakeMetadata = true;
            globalThis.MediaMetadata = class { constructor(init) { this.title = init.title; } };
        } }""",
)
private fun removeFakeMediaSession(): Unit = js(
    """{ const saved = globalThis.__composeRustSavedSession;
        if (saved) Object.defineProperty(navigator, 'mediaSession', saved); else delete navigator.mediaSession;
        if (globalThis.__composeRustFakeMetadata) { delete globalThis.MediaMetadata; delete globalThis.__composeRustFakeMetadata; } }""",
)
private fun sessionTitle(): String = js("navigator.mediaSession.metadata.title")
private fun sessionDuration(): Double = js("navigator.mediaSession.position.duration")
private fun sessionState(): String = js("navigator.mediaSession.playbackState")
private fun pressSessionKey(action: String): Unit = js("{ navigator.mediaSession.handlers[action]({ action: action }); }")

/** Hides the page as a switched-away tab does, and tells it so. */
private fun hidePage(): Unit = js(
    """{ Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' });
        Object.defineProperty(document, 'hidden', { configurable: true, get: () => true });
        document.dispatchEvent(new Event('visibilitychange'));
        delete document.visibilityState; delete document.hidden; }""",
)

/** Takes a global away from the page until [showGlobal] puts it back. */
private fun hideGlobal(name: String): Unit = js(
    """{ (globalThis.__composeRustHidden ||= {})[name] = globalThis[name]; globalThis[name] = undefined; }""",
)
private fun showGlobal(name: String): Unit = js(
    """{ globalThis[name] = globalThis.__composeRustHidden[name]; delete globalThis.__composeRustHidden[name]; }""",
)

/** Puts a `Worker` in the page that is refused, by an exception or by an event. */
private fun blockWorkers(atOnce: Boolean): Unit = js(
    """{ globalThis.Worker = function () {
        if (atOnce) { const e = new Error('blocked'); e.name = 'SecurityError'; throw e; }
        const worker = { terminate: () => {}, postMessage: () => {} };
        setTimeout(() => worker.onerror({ preventDefault: () => {} }), 0);
        return worker; }; }""",
)

/** The browser player's state machine, against a stand-in element. */
class WebMediaTest {
    @BeforeTest fun fake() = installFakeElement(refusePlay = false)
    @AfterTest fun unfake() = removeFakeElement()

    @Test
    fun fr96_video_reports_ready_and_duration_web() {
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
    fun fr96_seek_moves_the_position_web() {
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
    fun fr96_errors_are_events_not_aborts_web() {
        // A URL that is not there is the element's network error, bytes it cannot decode its
        // decode error; each is an event and the next player still opens.
        for ((code, expected) in listOf(2 to MediaErrorCode.Network, 3 to MediaErrorCode.Decode, 4 to MediaErrorCode.Unsupported)) {
            val said = Said()
            val engine = WebMediaEngine(video = true, events = said)
            engine.open(MediaSourceSpec.Url("https://example.com/missing.mp4"))
            setError(code)
            fire("error")
            assertEquals(expected, said.failure)
            engine.release()
        }
        val after = Said()
        val next = WebMediaEngine(video = false, events = after)
        next.open(MediaSourceSpec.Url("https://example.com/a.mp3"))
        fire("loadedmetadata")
        assertEquals(listOf("ready"), after.said)
        next.release()
    }

    @Test
    fun fr96_video_ends_or_loops_web() {
        val said = Said()
        val engine = WebMediaEngine(video = true, events = said)
        engine.open(MediaSourceSpec.Url("https://example.com/clip.mp4"))
        engine.play()
        fire("ended")
        assertEquals("ended", said.said.last())
        // Looping is the element's own: a looping element goes back to 0 and never ends.
        engine.setLooping(true)
        assertTrue(elementLoop())
        engine.release()
    }

    @Test
    fun fr96_audio_player_plays_and_is_named_web() {
        val said = Said()
        val engine = WebMediaEngine(video = false, events = said)
        engine.open(MediaSourceSpec.Bytes(ByteArray(64) { it.toByte() }))
        fire("loadedmetadata")
        assertEquals(listOf("ready"), said.said)
        assertEquals(4000L, engine.durationMs)
        engine.seek(1500)
        assertEquals(1.5, elementCurrentTime())
        engine.play()
        fire("ended")
        assertEquals("ended", said.said.last())
        assertNull(engine.frame(), "a sound has no picture")
        engine.release()
    }

    @Test
    fun fr96_media_keys_and_now_playing_web() {
        installFakeMediaSession()
        try {
            val heard = ArrayList<String>()
            val system = WebMediaSystem()
            val commands = object : MediaSystemCommands {
                override fun play() { heard += "play" }
                override fun pause() { heard += "pause" }
                override fun toggle() { heard += "toggle" }
                override fun seek(positionMs: Long) { heard += "seek $positionMs" }
                override fun skipBy(deltaMs: Long) { heard += "skip $deltaMs" }
            }
            system.claim(commands, "Episode 12", video = false)
            system.update("Episode 12", playing = true, positionMs = 500, durationMs = 2000, rate = 1f)
            assertEquals("Episode 12", sessionTitle())
            assertEquals(2.0, sessionDuration())
            assertEquals("playing", sessionState())
            pressSessionKey("pause")
            assertEquals(listOf("pause"), heard)
            system.release(commands)
            assertEquals("none", sessionState())
        } finally {
            removeFakeMediaSession()
        }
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
    fun fr96_video_is_unavailable_without_video_frames_web() {
        installWebMedia()
        hideGlobal("VideoFrame")
        try {
            val factory = assertNotNull(MediaPlatform.engines)
            assertNull(factory.create(video = true, events = Said()), "no picture can be read")
            assertNotNull(factory.create(video = false, events = Said()), "sound needs no picture").release()
        } finally {
            showGlobal("VideoFrame")
            MediaPlatform.engines = null
            MediaPlatform.system = null
        }
    }

    /** A security policy stops the worker in one of two ways: at once, or with an event later. */
    @Test
    fun fr96_video_is_unavailable_where_workers_are_blocked_web(): Promise<JsAny?> {
        val atOnce = Said()
        val later = Said()
        hideGlobal("Worker")
        val engines = try {
            blockWorkers(atOnce = true)
            val first = WebMediaEngine(video = true, events = atOnce)
            assertNull(atOnce.failure, "nothing is reported while the player is being made")
            blockWorkers(atOnce = false)
            listOf(first, WebMediaEngine(video = true, events = later))
        } finally {
            showGlobal("Worker")
        }
        return afterMicrotasks().then { _ ->
            afterMicrotasks().then { _ ->
                assertEquals(MediaErrorCode.Unavailable, atOnce.failure)
                assertEquals(MediaErrorCode.Unavailable, later.failure)
                engines.forEach { it.play() }
                assertTrue("playing" !in atOnce.said && "playing" !in later.said, "no sound without the picture")
                engines.forEach { it.release() }
                null
            }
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

/**
 * The browser's own `<video>` decoding the fixture, no stand-in. The formats every player promises are MP4
 * with H.264 and MP3, so the browser running these must decode H.264. Chromium built without
 * its proprietary codecs cannot, and fails here with a decode or unsupported error; Google
 * Chrome, Safari and Firefox can.
 */
class WebMediaDecodingTest {
    @Test
    fun fr96_video_draws_decoded_frames_web(): Promise<JsAny?> {
        val events = RecordedEvents()
        val engine = WebMediaEngine(video = true, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.clip))
        var frame: androidx.compose.ui.graphics.ImageBitmap? = null
        return pollUntil(5.0, { "ready" in events.said || events.failure != null }) {
            assertNull(events.failure, "the browser could not open MP4 with H.264: ${events.failure}")
            engine.setMuted(true)
            engine.play()
        }.then { _ ->
            pollUntil(4.0, {
                engine.frame()?.let { frame = it.toImageBitmap() }
                engine.positionMs >= 1200 && frame != null
            }) {
                assertTrue("playing" in events.said, "said ${events.said}")
                val drawn = assertNotNull(frame, "a frame came out")
                assertEquals(MediaFixtures.CLIP_WIDTH, drawn.width)
                assertEquals(MediaFixtures.CLIP_HEIGHT, drawn.height)
                val pixel = drawn.toPixelMap()[drawn.width / 2, drawn.height / 2]
                assertTrue(pixel.green > 0.7f && pixel.red < 0.3f, "the frame at 1 s is green, got $pixel")
                engine.release()
            }
        }
    }

    /** The clip's first second is red. The picture's bytes are BGRA, and one mistake there makes it blue. */
    private fun firstSecondIsRed(engine: WebMediaEngine, events: RecordedEvents): Promise<JsAny?> {
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.clip))
        var frame: androidx.compose.ui.graphics.ImageBitmap? = null
        return pollUntil(5.0, { "ready" in events.said || events.failure != null }) {
            assertNull(events.failure, "the browser could not open MP4 with H.264: ${events.failure}")
            engine.setMuted(true)
            engine.play()
        }.then { _ ->
            pollUntil(4.0, {
                if (frame == null) engine.frame()?.let { frame = it.toImageBitmap() }
                frame != null || events.failure != null
            }) {
                assertNull(events.failure, "the picture could not be read: ${events.failure}")
                val drawn = assertNotNull(frame, "a frame came out")
                val pixel = drawn.toPixelMap()[drawn.width / 2, drawn.height / 2]
                assertTrue(pixel.red > 0.7f && pixel.blue < 0.3f && pixel.green < 0.3f,
                    "the first frame is red, got $pixel")
                engine.release()
            }
        }
    }

    @Test
    fun fr96_video_keeps_red_and_blue_apart_web(): Promise<JsAny?> {
        val events = RecordedEvents()
        return firstSecondIsRed(WebMediaEngine(video = true, events = events), events)
    }

    /** The same picture where the browser does not convert to BGRA, as Safari does not. */
    @Test
    fun fr96_video_keeps_red_and_blue_apart_without_bgra_copies_web(): Promise<JsAny?> {
        val events = RecordedEvents()
        val without = "VideoFrame.prototype.allocationSize = () => 0;" +
            "VideoFrame.prototype.copyTo = () => Promise.reject(new Error('copyTo was used'));" + FRAME_WORKER
        return firstSecondIsRed(WebMediaEngine(video = true, events = events, worker = without), events)
    }

    /** The 1080p30 frame cost in this browser; the printed line is the record. */
    @Test
    fun fr96_video_frame_cost_is_recorded_web(): Promise<JsAny?> {
        val events = RecordedEvents()
        val engine = WebMediaEngine(video = true, events = events)
        engine.open(MediaSourceSpec.Bytes(MediaFixtures.hdClip))
        engine.setMuted(true)
        engine.setLooping(true)
        val target = androidx.compose.ui.graphics.ImageBitmap(1920, 1080)
        val canvas = androidx.compose.ui.graphics.Canvas(target)
        val scope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
        var picture: dev.darkpyonix.composerust.foundation.MediaFrame? = null
        fun drawScreen(video: Boolean) {
            scope.draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvas,
                androidx.compose.ui.geometry.Size(1920f, 1080f)) {
                drawRect(androidx.compose.ui.graphics.Color.Black)
                if (video) picture?.let { drawVideoFrame(it, dev.darkpyonix.composerust.protocol.ContentScale.Fit) }
            }
        }
        var withVideo = 0L
        var taking = 0L
        var frames = 0
        val began = kotlin.time.TimeSource.Monotonic.markNow()
        return pollUntil(5.0, { "ready" in events.said || events.failure != null }) {
            assertNull(events.failure, "the browser could not open MP4 with H.264: ${events.failure}")
            engine.play()
        }.then { _ ->
            pollUntil(4.0, {
                val start = kotlin.time.TimeSource.Monotonic.markNow()
                val fresh = engine.frame()
                // Every call counts, also one that only sends a picture to the worker.
                taking += start.elapsedNow().inWholeNanoseconds
                if (fresh != null) {
                    picture = fresh
                    drawScreen(video = true)
                    frames++
                }
                withVideo += start.elapsedNow().inWholeNanoseconds
                began.elapsedNow().inWholeMilliseconds > 3000 && frames >= 30
            }) {
                assertTrue(frames > 0, "no picture came while playing")
                val plainStart = kotlin.time.TimeSource.Monotonic.markNow()
                repeat(frames) { drawScreen(video = false) }
                val result = VideoFrameCost.Result("web", withVideo / 1e6 / frames,
                    plainStart.elapsedNow().inWholeNanoseconds / 1e6 / frames, frames, taking / 1e6 / frames)
                println(result.line)
                engine.release()
                assertTrue(result.overheadMs <= VideoFrameCost.BUDGET_MS, result.line)
            }
        }
    }
}
