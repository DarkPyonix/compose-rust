package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.SkiaMediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * The browser's own `<video>` and `<audio>` behind the renderer's media players.
 *
 * The element is never in the page: the canvas Compose draws on is the page. A video's
 * current picture goes to a worker, which reads its pixels in the order Skia draws in, and
 * the pixels come back to be copied once into Skia's memory. Reading them takes most of a
 * 60 Hz frame whichever way it is done, so it is not done on this thread. The picture is
 * later by that time, about 10 ms for a 1080p one.
 *
 * [worker] is the worker's program, a parameter so that a test can take a browser's
 * abilities away from it.
 */
@OptIn(UnsafeWasmMemoryApi::class)
class WebMediaEngine internal constructor(
    private val video: Boolean,
    private val events: MediaEngineEvents,
    worker: String,
) : MediaEngine {
    constructor(video: Boolean, events: MediaEngineEvents) : this(video, events, FRAME_WORKER)

    private val id = nextId++

    private var current: SkiaMediaFrame? = null
    private var previous: SkiaMediaFrame? = null

    init {
        mediaCreate(
            id,
            video,
            worker,
            onReady = { events.ready() },
            onPlaying = { events.playing() },
            onPaused = { events.paused() },
            onEnded = { events.ended() },
            onWaiting = { events.buffering() },
            onError = { code, message -> events.failed(errorCode(code), message) },
            onSize = { w, h -> events.videoSize(w, h) },
        )
    }

    override fun open(source: MediaSourceSpec) = when (source) {
        is MediaSourceSpec.Url -> mediaOpenUrl(id, source.url)
        is MediaSourceSpec.Bytes -> withScopedMemoryAllocator { allocator ->
            // Into linear memory inside the module, then one slice out of it into a Blob:
            // no call across to JavaScript per byte.
            val bytes = source.bytes
            val at = allocator.allocate(bytes.size)
            for (index in bytes.indices) (at + index).storeByte(bytes[index])
            mediaOpenBytes(id, at.address.toInt(), bytes.size)
        }
    }

    override fun play() = mediaPlay(id)
    override fun pause() = mediaPause(id)
    override fun seek(positionMs: Long) = mediaSeek(id, positionMs.toDouble() / 1000.0)
    override fun setMuted(muted: Boolean) = mediaSetMuted(id, muted)
    override fun setVolume(volume: Float) = mediaSetVolume(id, volume.toDouble())
    override fun setLooping(looping: Boolean) = mediaSetLooping(id, looping)
    override fun setRate(rate: Float) = mediaSetRate(id, rate.toDouble())

    override val positionMs: Long get() = (mediaPosition(id) * 1000.0).toLong()

    override val durationMs: Long
        get() {
            val seconds = mediaDuration(id)
            return if (seconds.isNaN() || seconds.isInfinite() || seconds < 0) -1L else (seconds * 1000.0).toLong()
        }

    override fun frame(): MediaFrame? {
        if (!video) return null
        val frame = if (mediaFrameArrived(id)) takeArrived() else null
        // After taking, so that the buffer just emptied goes back to the worker with the next picture.
        mediaSendFrame(id)
        return frame
    }

    private fun takeArrived(): MediaFrame {
        val width = mediaFrameWidth(id)
        val height = mediaFrameHeight(id)
        // The browser copies the pixels once, into a buffer in Skia's own memory, and the
        // image is made of that buffer. Nothing in this module touches a pixel.
        val pixels = Data.makeUninitialized(width * height * 4)
        mediaCopyFrame(id, loadedWasm, pixels.writableData())
        // Skia draws in BGRA, and converts any other order each time it draws the picture. A
        // video has no transparency, and saying so lets Skia copy the pixels rather than blend them.
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val frame = SkiaMediaFrame(Image.makeRaster(info, pixels, width * 4))
        // The image holds the buffer from here on.
        pixels.close()
        // The node draws the newest frame only. The one before it is kept a frame longer, so
        // that nothing still about to draw it finds it gone.
        previous?.close()
        previous = current
        current = frame
        return frame
    }

    override fun release() {
        mediaRelease(id)
        previous?.close()
        current?.close()
        previous = null
        current = null
    }

    private fun errorCode(code: Int): MediaErrorCode = when (code) {
        // MediaError codes: 1 aborted, 2 network, 3 decode, 4 source not supported.
        2 -> MediaErrorCode.Network
        3 -> MediaErrorCode.Decode
        4 -> MediaErrorCode.Unsupported
        // This file's own: 5 refused without a gesture, 6 no way to read a video's pictures.
        5 -> MediaErrorCode.NotAllowed
        6 -> MediaErrorCode.Unavailable
        else -> MediaErrorCode.Decode
    }

    private companion object {
        var nextId = 1
    }
}

/** `navigator.mediaSession`: the browser's media keys and its now playing display. */
class WebMediaSystem : MediaSystemControls {
    private var owner: MediaSystemCommands? = null

    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        sessionInstall(
            onPlay = { owner?.play() },
            onPause = { owner?.pause() },
            onSeek = { seconds -> owner?.seek((seconds * 1000.0).toLong()) },
            onSkip = { seconds -> owner?.skipBy((seconds * 1000.0).toLong()) },
        )
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) =
        sessionUpdate(title, playing, positionMs / 1000.0, durationMs / 1000.0, rate.toDouble())

    override fun release(commands: MediaSystemCommands) {
        if (owner !== commands) return
        owner = null
        sessionClear()
    }
}

/**
 * Installs the browser's players. A hidden tab is not a background: the page's players keep
 * playing, as the browser's own do, so the page's visibility is not watched.
 */
fun installWebMedia() {
    MediaPlatform.engines = MediaEngineFactory { video, events ->
        if (video && !canReadVideoFrames()) null else WebMediaEngine(video, events)
    }
    MediaPlatform.system = WebMediaSystem()
}

/** Whether the browser has what a video's pictures are read with. Sound needs none of it. */
private fun canReadVideoFrames(): Boolean = js(
    """typeof VideoFrame !== 'undefined' && typeof Worker !== 'undefined' && typeof OffscreenCanvas !== 'undefined'""",
)

/**
 * The program of the worker that reads a video's pictures: a `VideoFrame` in, the same
 * picture as BGRA bytes out, in the buffer that came with it when that has the right size.
 *
 * `copyTo` converts to BGRA by itself where it knows its `format` option. A browser that
 * does not know the option ignores it and says nothing, so the size it announces is
 * compared with BGRA's first; a picture already in an RGB order would have that size
 * either way, so it does not take this route. A picture shown turned or stretched does not
 * either, because `copyTo` gives it as stored. The rest are drawn to a canvas and read back,
 * and red and blue change places.
 */
internal const val FRAME_WORKER = """
let canvas = null, context = null;
const direct = (frame, width, height, size) => {
    const visible = frame.visibleRect;
    if (!visible || visible.width !== width || visible.height !== height || frame.rotation || frame.flip) return false;
    if (!frame.format || frame.format.startsWith('RGB') || frame.format.startsWith('BGR')) return false;
    try { return frame.allocationSize({ format: 'BGRA' }) === size; } catch (_) { return false; }
};
onmessage = async (event) => {
    const frame = event.data.frame;
    try {
        const width = frame.displayWidth, height = frame.displayHeight, size = width * height * 4;
        let buffer = event.data.buffer;
        if (!buffer || buffer.byteLength !== size) buffer = new ArrayBuffer(size);
        if (direct(frame, width, height, size)) {
            await frame.copyTo(buffer, { format: 'BGRA' });
        } else {
            if (!canvas || canvas.width !== width || canvas.height !== height) {
                canvas = new OffscreenCanvas(width, height);
                context = canvas.getContext('2d', { willReadFrequently: true });
            }
            context.drawImage(frame, 0, 0, width, height);
            const from = new Uint32Array(context.getImageData(0, 0, width, height).data.buffer);
            const to = new Uint32Array(buffer);
            for (let i = 0; i < from.length; i++) {
                const p = from[i];
                to[i] = (p & 0xff00ff00) | ((p & 0xff) << 16) | ((p >>> 16) & 0xff);
            }
        }
        postMessage({ buffer: buffer, width: width, height: height }, [buffer]);
    } catch (error) {
        postMessage({ failed: String(error) });
    } finally {
        frame.close();
    }
};
"""

private fun mediaCreate(
    id: Int,
    video: Boolean,
    worker: String,
    onReady: () -> Unit,
    onPlaying: () -> Unit,
    onPaused: () -> Unit,
    onEnded: () -> Unit,
    onWaiting: () -> Unit,
    onError: (Int, String) -> Unit,
    onSize: (Int, Int) -> Unit,
): Unit = js(
    """{ const all = globalThis.__composeRustMedia || (globalThis.__composeRustMedia = new Map());
        // A test puts a stand-in for the element here; a page never does.
        const make = globalThis.__composeRustMediaElement;
        const element = make ? make(video) : document.createElement(video ? 'video' : 'audio');
        element.preload = 'auto';
        element.playsInline = true;
        element.crossOrigin = 'anonymous';
        const entry = { element: element, worker: null, sending: false, arrived: null, spare: null, failed: false, url: null, program: null, lastTime: -1 };
        element.addEventListener('loadedmetadata', () => {
            if (video && element.videoWidth > 0) onSize(element.videoWidth, element.videoHeight);
            onReady(); });
        element.addEventListener('playing', () => onPlaying());
        element.addEventListener('pause', () => { if (!element.ended) onPaused(); });
        element.addEventListener('ended', () => onEnded());
        element.addEventListener('waiting', () => onWaiting());
        element.addEventListener('resize', () => { if (element.videoWidth > 0) onSize(element.videoWidth, element.videoHeight); });
        element.addEventListener('error', () => {
            const error = element.error;
            onError(error ? error.code : 3, error && error.message ? error.message : 'the browser could not play the media'); });
        entry.onError = onError;
        entry.fail = (code, message) => {
            if (entry.failed) return;
            entry.failed = true;
            if (entry.worker) { entry.worker.terminate(); entry.worker = null; }
            onError(code, message);
            // No picture will come, so the sound does not go on without it.
            element.pause(); element.removeAttribute('src'); element.load(); };
        all.set(id, entry);
        if (!video) return;
        const blocked = 'the page does not allow the worker that reads video pictures (worker-src blob:)';
        const address = URL.createObjectURL(new Blob([worker], { type: 'text/javascript' }));
        try {
            entry.worker = new Worker(address);
            // Only a program that could not be loaded comes here: the program reports its own errors.
            entry.worker.onerror = (event) => { event.preventDefault(); entry.fail(6, blocked); };
            entry.worker.onmessage = (event) => {
                entry.sending = false;
                if (event.data.failed) entry.fail(3, event.data.failed); else entry.arrived = event.data; };
        } catch (_) {
            // Some browsers refuse here and some with the event above. The player is still
            // being made, so it hears of it when that is done.
            queueMicrotask(() => { if (all.get(id) === entry) entry.fail(6, blocked); });
        }
        // The worker fetches its program on its own time, so the address outlives this call.
        entry.program = address; }""",
)

private fun mediaOpenUrl(id: Int, url: String): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id); entry.element.src = url; entry.element.load(); }""",
)

/** Opens [length] bytes at [address] in linear memory, copied once into a Blob. */
private fun mediaOpenBytes(id: Int, address: Int, length: Int): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id);
        entry.url = URL.createObjectURL(new Blob([new Uint8Array(wasmExports.memory.buffer, address, length).slice()]));
        entry.element.src = entry.url; entry.element.load(); }""",
)

private fun mediaPlay(id: Int): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id);
        if (entry.failed) return;
        const started = entry.element.play();
        if (started) started.catch((error) => {
            if (error && error.name === 'NotAllowedError') entry.onError(5, 'the browser refused to play without a user gesture');
        }); }""",
)

private fun mediaPause(id: Int): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.pause(); }""")
private fun mediaSeek(id: Int, seconds: Double): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.currentTime = seconds; }""")
private fun mediaSetMuted(id: Int, muted: Boolean): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.muted = muted; }""")
private fun mediaSetVolume(id: Int, volume: Double): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.volume = volume; }""")
private fun mediaSetLooping(id: Int, looping: Boolean): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.loop = looping; }""")
private fun mediaSetRate(id: Int, rate: Double): Unit = js("""{ globalThis.__composeRustMedia.get(id).element.playbackRate = rate; }""")
private fun mediaPosition(id: Int): Double = js("""globalThis.__composeRustMedia.get(id).element.currentTime""")
private fun mediaDuration(id: Int): Double = js("""globalThis.__composeRustMedia.get(id).element.duration""")

/**
 * Sends the element's picture to the worker when it is a new one and the worker is free. One
 * picture is on its way at a time, so what a slow worker misses is skipped, never queued.
 */
private fun mediaSendFrame(id: Int): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id);
        const element = entry.element;
        if (!entry.worker || entry.sending || element.readyState < 2 || element.videoWidth === 0) return;
        if (element.currentTime === entry.lastTime) return;
        let frame;
        try { frame = new VideoFrame(element); } catch (error) {
            // Between two sources the element has no picture for a moment; the next call asks again.
            if (error && error.name === 'InvalidStateError') return;
            entry.fail(3, String(error)); return;
        }
        entry.lastTime = element.currentTime;
        entry.sending = true;
        const buffer = entry.spare; entry.spare = null;
        entry.worker.postMessage({ frame: frame, buffer: buffer }, buffer ? [frame, buffer] : [frame]); }""",
)

private fun mediaFrameArrived(id: Int): Boolean = js("""globalThis.__composeRustMedia.get(id).arrived !== null""")
private fun mediaFrameWidth(id: Int): Int = js("""globalThis.__composeRustMedia.get(id).arrived.width""")
private fun mediaFrameHeight(id: Int): Int = js("""globalThis.__composeRustMedia.get(id).arrived.height""")

/** Copies the arrived picture's bytes to [address] in the memory of [skia]'s module in one `set`. */
@Suppress("UNUSED_PARAMETER")
private fun mediaCopyFrame(id: Int, skia: JsAny, address: Int): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id);
        const buffer = entry.arrived.buffer;
        new Uint8Array(skia._.memory.buffer, address, buffer.byteLength).set(new Uint8Array(buffer));
        entry.spare = buffer; entry.arrived = null; }""",
)

private fun mediaRelease(id: Int): Unit = js(
    """{ const all = globalThis.__composeRustMedia; const entry = all.get(id); if (!entry) return;
        entry.element.pause(); entry.element.removeAttribute('src'); entry.element.load();
        if (entry.worker) entry.worker.terminate();
        if (entry.program) URL.revokeObjectURL(entry.program);
        if (entry.url) URL.revokeObjectURL(entry.url);
        all.delete(id); }""",
)

private fun sessionInstall(onPlay: () -> Unit, onPause: () -> Unit, onSeek: (Double) -> Unit, onSkip: (Double) -> Unit): Unit = js(
    """{ if (!('mediaSession' in navigator)) return;
        const session = navigator.mediaSession;
        const set = (action, handler) => { try { session.setActionHandler(action, handler); } catch (_) {} };
        set('play', () => onPlay());
        set('pause', () => onPause());
        set('seekto', (details) => onSeek(details.seekTime || 0));
        set('seekforward', (details) => onSkip(details.seekOffset || 15));
        set('seekbackward', (details) => onSkip(-(details.seekOffset || 15))); }""",
)

private fun sessionUpdate(title: String, playing: Boolean, position: Double, duration: Double, rate: Double): Unit = js(
    """{ if (!('mediaSession' in navigator)) return;
        const session = navigator.mediaSession;
        session.metadata = new MediaMetadata({ title: title });
        session.playbackState = playing ? 'playing' : 'paused';
        if (duration > 0 && session.setPositionState) {
            try { session.setPositionState({ duration: duration, position: Math.min(position, duration), playbackRate: rate || 1 }); } catch (_) {}
        } }""",
)

private fun sessionClear(): Unit = js(
    """{ if (!('mediaSession' in navigator)) return;
        const session = navigator.mediaSession;
        session.metadata = null; session.playbackState = 'none';
        for (const action of ['play', 'pause', 'seekto', 'seekforward', 'seekbackward']) {
            try { session.setActionHandler(action, null); } catch (_) {} } }""",
)

