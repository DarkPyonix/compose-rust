package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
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
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * The browser's own `<video>` and `<audio>` behind the renderer's media players.
 *
 * The element is never in the page: the canvas Compose draws on is the page. A video's
 * current frame is drawn into an offscreen canvas and its pixels are read back into a
 * Skia image, the same CPU path every platform has.
 */
@OptIn(UnsafeWasmMemoryApi::class)
class WebMediaEngine(private val video: Boolean, private val events: MediaEngineEvents) : MediaEngine {
    private val id = nextId++

    init {
        mediaCreate(
            id,
            video,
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

    override fun frame(): ImageBitmap? {
        if (!video || !mediaCaptureFrame(id)) return null
        val width = mediaFrameWidth(id)
        val height = mediaFrameHeight(id)
        val size = width * height * 4
        // One bulk copy of the frame's pixels into this module's linear memory, done by the
        // browser with a typed array over `wasmExports.memory`; then a loop inside the module
        // moves them into the array Skia takes. No call crosses to JavaScript per pixel.
        val bytes = ByteArray(size)
        withScopedMemoryAllocator { allocator ->
            val at = allocator.allocate(size)
            mediaCopyFrame(id, at.address.toInt())
            for (index in 0 until size) bytes[index] = (at + index).loadByte()
        }
        val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
        return Image.makeRaster(info, bytes, width * 4).toComposeImageBitmap()
    }

    override fun release() = mediaRelease(id)

    private fun errorCode(code: Int): MediaErrorCode = when (code) {
        // MediaError codes: 1 aborted, 2 network, 3 decode, 4 source not supported.
        2 -> MediaErrorCode.Network
        3 -> MediaErrorCode.Decode
        4 -> MediaErrorCode.Unsupported
        5 -> MediaErrorCode.NotAllowed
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

/** Installs the browser's players, and the page's visibility as the background. */
fun installWebMedia() {
    MediaPlatform.engines = MediaEngineFactory { video, events -> WebMediaEngine(video, events) }
    MediaPlatform.system = WebMediaSystem()
    observeVisibility(
        hidden = { MediaPlatform.enteredBackground() },
        shown = { MediaPlatform.enteredForeground() },
    )
}

private fun mediaCreate(
    id: Int,
    video: Boolean,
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
        const entry = { element: element, canvas: null, context: null, pixels: null, bytes: null, url: null, lastTime: -1 };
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
        all.set(id, entry); }""",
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

/** Draws the current frame into the offscreen canvas; false when there is no new one. */
private fun mediaCaptureFrame(id: Int): Boolean = js(
    """(() => { const entry = globalThis.__composeRustMedia.get(id);
        const element = entry.element;
        if (element.readyState < 2 || element.videoWidth === 0) return false;
        if (element.currentTime === entry.lastTime) return false;
        entry.lastTime = element.currentTime;
        if (!entry.canvas || entry.canvas.width !== element.videoWidth || entry.canvas.height !== element.videoHeight) {
            entry.canvas = new OffscreenCanvas(element.videoWidth, element.videoHeight);
            entry.context = entry.canvas.getContext('2d', { willReadFrequently: true });
        }
        entry.context.drawImage(element, 0, 0);
        entry.pixels = entry.context.getImageData(0, 0, entry.canvas.width, entry.canvas.height).data;
        return true; })()""",
)

private fun mediaFrameWidth(id: Int): Int = js("""globalThis.__composeRustMedia.get(id).canvas.width""")
private fun mediaFrameHeight(id: Int): Int = js("""globalThis.__composeRustMedia.get(id).canvas.height""")
/** Copies the captured frame's RGBA bytes to [address] in linear memory in one `set`. */
private fun mediaCopyFrame(id: Int, address: Int): Unit = js(
    """{ const entry = globalThis.__composeRustMedia.get(id);
        new Uint8Array(wasmExports.memory.buffer, address, entry.pixels.length).set(entry.pixels);
        entry.pixels = null; }""",
)

private fun mediaRelease(id: Int): Unit = js(
    """{ const all = globalThis.__composeRustMedia; const entry = all.get(id); if (!entry) return;
        entry.element.pause(); entry.element.removeAttribute('src'); entry.element.load();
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

private fun observeVisibility(hidden: () -> Unit, shown: () -> Unit): Unit = js(
    """{ document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'hidden') hidden(); else shown(); }); }""",
)
