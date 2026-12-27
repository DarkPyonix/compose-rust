@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.native.concurrent.ObsoleteWorkersApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.SkiaMediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaTransportCalls
import dev.darkpyonix.composerust.foundation.MediaTransportControls
import dev.darkpyonix.composerust.foundation.WindowsMediaSession
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.native.concurrent.Future
import kotlin.native.concurrent.FutureState
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import org.jetbrains.skia.ColorAlphaType
import org.thisisthepy.compose.window.WindowEvent
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.windows.GetProcAddress
import platform.windows.LoadLibraryW

/**
 * Media Foundation's `IMFMediaEngine` behind the renderer's media players on Windows, in
 * frame server mode: the engine renders nothing itself, and each new frame is transferred
 * into a WIC bitmap in BGRA and copied into a Skia image, the CPU path every platform has.
 *
 * Everything is reached through COM vtables by index, as the Windows SDK headers lay them
 * out, so nothing beyond the system's own DLLs is linked. The engine's notifications arrive
 * on a Media Foundation thread; they are folded into a bit set per engine and read on the
 * UI thread when the player polls.
 */
internal object MediaFoundation {
    private var tried = false
    var available = false
        private set

    private lateinit var mfStartup: CPointer<CFunction<(UInt, UInt) -> Int>>
    private lateinit var mfCreateAttributes: CPointer<CFunction<(CPointer<COpaquePointerVar>?, UInt) -> Int>>
    private lateinit var coCreateInstance: CPointer<CFunction<(COpaquePointer?, COpaquePointer?, UInt, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>>
    private lateinit var coInitializeEx: CPointer<CFunction<(COpaquePointer?, UInt) -> Int>>
    private lateinit var coUninitialize: CPointer<CFunction<() -> Unit>>
    lateinit var createSourceResolver: CPointer<CFunction<(CPointer<COpaquePointerVar>?) -> Int>>
        private set
    lateinit var sysAllocString: CPointer<CFunction<(CPointer<kotlinx.cinterop.UShortVar>?) -> COpaquePointer?>>
    lateinit var sysFreeString: CPointer<CFunction<(COpaquePointer?) -> Unit>>

    var factory: COpaquePointer? = null
        private set
    var wic: COpaquePointer? = null
        private set

    val CLSID_MFMediaEngineClassFactory = guid("B44392DA-499B-446B-A4CB-005FEAD0E6D5")
    val IID_IMFMediaEngineClassFactory = guid("4D645ACE-26AA-4688-9BE1-DF3516990B93")
    val MF_MEDIA_ENGINE_CALLBACK = guid("C60381B8-83A4-41F8-A3D0-DE05076849A9")
    val MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT = guid("5066893C-8CF9-42BC-8B8A-472212E52726")
    val IID_IUnknown = guid("00000000-0000-0000-C000-000000000046")
    val IID_IMFMediaEngineNotify = guid("FEE7C112-E776-42B5-9BBF-0048524E2BD5")
    val IID_IMFMediaSource = guid("279A808D-AEC7-40C8-9C6B-A6B492C78A66")
    val MF_PD_DURATION = guid("6C990D33-BB8E-477A-8598-0D5D96FCD88A")
    val CLSID_WICImagingFactory = guid("CACAF262-9370-4615-A13B-9F5539DA4C0A")
    val IID_IWICImagingFactory = guid("EC5EC8A9-C395-4314-9C77-54D7A935FF70")
    val GUID_WICPixelFormat32bppBGRA = guid("6FDDC324-4E03-4BFE-B185-3D77768DC90F")

    fun load(): Boolean {
        if (tried) return available
        tried = true
        val mfplat = LoadLibraryW("mfplat.dll") ?: return false
        val ole32 = LoadLibraryW("ole32.dll") ?: return false
        val oleaut32 = LoadLibraryW("oleaut32.dll") ?: return false
        mfStartup = GetProcAddress(mfplat, "MFStartup")?.reinterpret() ?: return false
        mfCreateAttributes = GetProcAddress(mfplat, "MFCreateAttributes")?.reinterpret() ?: return false
        createSourceResolver = GetProcAddress(mfplat, "MFCreateSourceResolver")?.reinterpret() ?: return false
        coCreateInstance = GetProcAddress(ole32, "CoCreateInstance")?.reinterpret() ?: return false
        coInitializeEx = GetProcAddress(ole32, "CoInitializeEx")?.reinterpret() ?: return false
        coUninitialize = GetProcAddress(ole32, "CoUninitialize")?.reinterpret() ?: return false
        sysAllocString = GetProcAddress(oleaut32, "SysAllocString")?.reinterpret() ?: return false
        sysFreeString = GetProcAddress(oleaut32, "SysFreeString")?.reinterpret() ?: return false
        // Apartment threaded, as the window's thread already is; S_FALSE means it was.
        coInitializeEx(null, 0x2u)
        if (mfStartup(0x20070u, 0u) < 0) return false
        memScoped {
            val out = alloc<COpaquePointerVar>()
            // CLSCTX_INPROC_SERVER
            if (coCreateInstance(CLSID_MFMediaEngineClassFactory, null, 1u, IID_IMFMediaEngineClassFactory, out.ptr) < 0) return false
            factory = out.value
            if (coCreateInstance(CLSID_WICImagingFactory, null, 1u, IID_IWICImagingFactory, out.ptr) < 0) return false
            wic = out.value
        }
        available = true
        return true
    }

    /** Runs [body] on a thread of our own, which COM has to be told of first. */
    fun <T> onOwnThread(body: () -> T): T {
        val told = coInitializeEx(null, 0x0u) >= 0
        try {
            return body()
        } finally {
            if (told) coUninitialize()
        }
    }

    fun createAttributes(): COpaquePointer? = memScoped {
        val out = alloc<COpaquePointerVar>()
        if (mfCreateAttributes(out.ptr, 2u) < 0) null else out.value
    }

    /** A GUID in the layout COM expects, kept for the life of the process. */
    private fun guid(text: String): COpaquePointer {
        val hex = text.replace("-", "")
        val bytes = nativeHeap.allocArray<ByteVar>(16)
        val d1 = hex.substring(0, 8).toLong(16)
        val d2 = hex.substring(8, 12).toInt(16)
        val d3 = hex.substring(12, 16).toInt(16)
        for (i in 0 until 4) bytes[i] = (d1 ushr (8 * i)).toByte()
        for (i in 0 until 2) bytes[4 + i] = (d2 ushr (8 * i)).toByte()
        for (i in 0 until 2) bytes[6 + i] = (d3 ushr (8 * i)).toByte()
        for (i in 0 until 8) bytes[8 + i] = hex.substring(16 + 2 * i, 18 + 2 * i).toInt(16).toByte()
        return bytes
    }
}

/** The function at [index] in a COM object's vtable. */
private fun method(target: COpaquePointer, index: Int): COpaquePointer =
    target.reinterpret<COpaquePointerVar>().pointed.value!!.reinterpret<COpaquePointerVar>()[index]!!

private fun release(target: COpaquePointer?) {
    target ?: return
    method(target, 2).reinterpret<CFunction<(COpaquePointer?) -> UInt>>()(target)
}

/** Each engine's pending notifications, one bit per event, written from Media Foundation's thread. */
private val pendingEvents = Array(64) { AtomicLong(0L) }

/** The last error of each engine: its MF_MEDIA_ENGINE_ERR in the high half, its HRESULT in the low. */
private val pendingErrors = Array(64) { AtomicLong(0L) }
private val nextSlot = AtomicInt(0)

// MF_MEDIA_ENGINE_EVENT values.
private const val EVENT_ERROR = 5
private const val EVENT_PLAY = 8
private const val EVENT_PAUSE = 9
private const val EVENT_LOADEDMETADATA = 10
private const val EVENT_WAITING = 12
private const val EVENT_PLAYING = 13
private const val EVENT_CANPLAY = 14
private const val EVENT_ENDED = 19
private const val EVENT_FORMATCHANGE = 1000

/**
 * MF_E_CANNOT_CREATE_SINK. The engine makes one sink, the sound output, so this says the
 * machine has nothing to play sound on. It says nothing about the media.
 */
private const val CANNOT_CREATE_SINK = 0xC00D36FAu

// MF_MEDIA_ENGINE_CREATEFLAGS values.
private const val AUDIO_ONLY = 0x1u

// MF_RESOLUTION_MEDIASOURCE, and MF_RESOLUTION_CONTENT_DOES_NOT_HAVE_TO_MATCH_EXTENSION_OR_MIME_TYPE:
// the file our bytes are written to has no extension.
private const val RESOLVE_ANY_SOURCE = 0x11u

/** A sound's length in milliseconds, negative where it has none, or the HRESULT that kept it. */
private class SoundLength(val result: Int, val millis: Long)

/**
 * Reads the length of the sound at [url] from the media itself, which needs no sound output.
 * It opens the media, so it can take as long as a network does and is never called on the UI
 * thread.
 */
private fun readSoundLength(url: String): SoundLength = memScoped {
    fun failed(result: Int) = SoundLength(result, -1L)
    val out = alloc<COpaquePointerVar>()
    val made = MediaFoundation.createSourceResolver(out.ptr)
    if (made < 0) return failed(made)
    val resolver = out.value
    val type = alloc<IntVar>()
    out.value = null
    // IMFSourceResolver::CreateObjectFromURL
    val resolved = method(resolver!!, 3).reinterpret<CFunction<(COpaquePointer?, CPointer<kotlinx.cinterop.UShortVar>?, UInt, COpaquePointer?, CPointer<IntVar>?, CPointer<COpaquePointerVar>?) -> Int>>()(
        resolver, url.wcstr.ptr, RESOLVE_ANY_SOURCE, null, type.ptr, out.ptr,
    )
    release(resolver)
    if (resolved < 0) return failed(resolved)
    val unknown = out.value
    out.value = null
    // IUnknown::QueryInterface
    val asked = method(unknown!!, 0).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>>()(
        unknown, MediaFoundation.IID_IMFMediaSource, out.ptr,
    )
    release(unknown)
    if (asked < 0) return failed(asked)
    val source = out.value
    out.value = null
    // IMFMediaSource::CreatePresentationDescriptor
    val described = method(source!!, 8).reinterpret<CFunction<(COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>>()(source, out.ptr)
    val descriptor = out.value
    var millis = -1L
    if (described >= 0 && descriptor != null) {
        val length = alloc<LongVar>()
        // IMFAttributes::GetUINT64, in units of 100 ns. A live stream does not have it.
        val known = method(descriptor, 8).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, CPointer<LongVar>?) -> Int>>()(
            descriptor, MediaFoundation.MF_PD_DURATION, length.ptr,
        )
        if (known >= 0) millis = length.value / 10_000
        release(descriptor)
    }
    // IMFMediaSource::Shutdown
    method(source, 12).reinterpret<CFunction<(COpaquePointer?) -> Int>>()(source)
    release(source)
    if (described < 0) failed(described) else SoundLength(0, millis)
}

/**
 * What the Host is told for an error of the engine: [kind] is its MF_MEDIA_ENGINE_ERR, and
 * [result] the HRESULT that came with it.
 *
 * The engine calls both a file that is not there and bytes no parser knows "source not
 * supported", and only the HRESULT tells them apart.
 */
internal fun mediaErrorCode(kind: Int, result: Int): MediaErrorCode = when (kind) {
    // 1 aborted, 2 network, 3 decode, 4 source not supported, 5 encrypted.
    2 -> MediaErrorCode.Network
    4 -> when (result.toUInt()) {
        // ERROR_FILE_NOT_FOUND, ERROR_PATH_NOT_FOUND, ERROR_BAD_NETPATH, ERROR_BAD_NET_NAME.
        0x80070002u, 0x80070003u, 0x80070035u, 0x80070043u -> MediaErrorCode.Network
        // WinINet's and WinHTTP's own errors, 12000 to 12175.
        in 0x80072EE0u..0x80072F8Fu -> MediaErrorCode.Network
        // MF_E_UNSUPPORTED_BYTESTREAM_TYPE: no parser knows the bytes.
        0xC00D36C4u -> MediaErrorCode.Decode
        CANNOT_CREATE_SINK -> MediaErrorCode.Unavailable
        else -> MediaErrorCode.Unsupported
    }
    5 -> MediaErrorCode.NotAllowed
    else -> MediaErrorCode.Decode
}

/**
 * The IMFMediaEngineNotify the engine is given: a vtable of four functions and, after the
 * vtable pointer, the slot whose bit set it writes. It is never freed by reference count;
 * it lives as long as the slot.
 */
private fun notifyObject(slot: Int): COpaquePointer {
    val vtable = nativeHeap.allocArray<COpaquePointerVar>(4)
    vtable[0] = staticCFunction { self: COpaquePointer?, _: COpaquePointer?, out: CPointer<COpaquePointerVar>? ->
        out?.pointed?.value = self
        0
    }
    vtable[1] = staticCFunction { _: COpaquePointer? -> 1u }
    vtable[2] = staticCFunction { _: COpaquePointer? -> 1u }
    vtable[3] = staticCFunction { self: COpaquePointer?, event: UInt, param1: Long, param2: UInt ->
        val at = self!!.reinterpret<LongVar>()[1].toInt()
        val code = event.toInt()
        if (code == EVENT_ERROR) pendingErrors[at].value = (param1 shl 32) or param2.toLong()
        val bit = if (code == EVENT_FORMATCHANGE) 63 else code.coerceIn(0, 62)
        while (true) {
            val before = pendingEvents[at].value
            if (pendingEvents[at].compareAndSet(before, before or (1L shl bit))) break
        }
        RendererApi.requestFrame()
        0
    }
    val self = nativeHeap.allocArray<LongVar>(2)
    self[0] = vtable.toLong()
    self[1] = slot.toLong()
    return self
}

class WindowsMediaEngine(private val video: Boolean, private val events: MediaEngineEvents) : MediaEngine {
    private val mf = MediaFoundation
    private var slot = 0
    private var engine: COpaquePointer? = null
    private var bitmap: COpaquePointer? = null
    private var bitmapWidth = 0
    private var bitmapHeight = 0
    private var temporaryFile: String? = null
    private var ready = false
    private var lastTick = Long.MIN_VALUE

    /** A picture is due that [frame] has not taken yet. */
    private var pictureDue = false

    /**
     * Told of each picture taken, for the check of a frame's cost: the nanoseconds Media
     * Foundation took to convert it into the bitmap, and those of copying it out of there.
     */
    internal var onPictureTaken: ((convertNanos: Long, copyNanos: Long) -> Unit)? = null

    /** Keeps the time of a sound this machine has no output for, in the engine's place. */
    private var clock: SilentSound? = null

    /** Whether the sound goes on without being heard, because the machine has no output. */
    internal val silent: Boolean get() = clock != null

    /** The thread that reads the length for [clock], and what it was asked, until it answers. */
    private var lengthReader: Worker? = null
    private var length: Future<SoundLength>? = null

    // What was asked of the engine, for the clock that takes its place when there is no output.
    private var url: String? = null
    private var wantPlaying = false
    private var looping = false
    private var rate = 1f
    private var lastPositionMs = 0L

    init {
        makeEngine()
    }

    private fun makeEngine() {
        // A slot of its own, so nothing the engine before it still says is read as this one's.
        slot = nextSlot.incrementAndGet() % 64
        pendingEvents[slot].value = 0L
        val attributes = mf.createAttributes()
        if (attributes != null) {
            method(attributes, 27).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Int>>()(
                attributes, mf.MF_MEDIA_ENGINE_CALLBACK, notifyObject(slot),
            )
            // DXGI_FORMAT_B8G8R8A8_UNORM
            method(attributes, 21).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, UInt) -> Int>>()(
                attributes, mf.MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, 87u,
            )
            memScoped {
                val out = alloc<COpaquePointerVar>()
                val factory = mf.factory!!
                val flags = if (video) 0u else AUDIO_ONLY
                if (method(factory, 3).reinterpret<CFunction<(COpaquePointer?, UInt, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>>()(
                        factory, flags, attributes, out.ptr,
                    ) >= 0
                ) {
                    engine = out.value
                }
            }
            release(attributes)
        }
    }

    private inline fun <T> call(index: Int, body: (COpaquePointer, COpaquePointer) -> T): T? {
        val engine = engine ?: return null
        return body(engine, method(engine, index))
    }

    override fun open(source: MediaSourceSpec) {
        if (engine == null) {
            events.failed(MediaErrorCode.Unavailable, "Media Foundation could not make a media engine")
            return
        }
        val url = when (source) {
            is MediaSourceSpec.Url -> source.url
            is MediaSourceSpec.Bytes -> "file:///" + writeTemporary(source.bytes).replace('\\', '/')
        }
        this.url = url
        load(url)
    }

    private fun load(url: String) {
        memScoped {
            val bstr = mf.sysAllocString(url.wcstr.ptr)
            call(6) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Int>>()(e, bstr) }
            mf.sysFreeString(bstr)
        }
        call(12) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
    }

    /**
     * Goes on without the engine, which makes a sound output for a sound even when it is told to
     * stay mute. The time passes from where the sound was, and nothing is heard.
     */
    private fun goOnSilently(url: String) {
        shutDown()
        val clock = SilentSound(events)
        clock.seek(lastPositionMs)
        clock.setLooping(looping)
        clock.setRate(rate)
        if (wantPlaying) clock.play()
        this.clock = clock
        val reader = Worker.start(name = "sound length")
        lengthReader = reader
        length = reader.execute(TransferMode.SAFE, { url }) { asked ->
            MediaFoundation.onOwnThread { readSoundLength(asked) }
        }
    }

    private fun pollSilently(clock: SilentSound) {
        val answer = length
        if (answer != null) {
            if (answer.state == FutureState.SCHEDULED) return
            length = null
            lengthReader?.requestTermination()
            lengthReader = null
            val read = answer.result
            if (read.result < 0) {
                events.failed(
                    mediaErrorCode(4, read.result),
                    "there is no sound output, and the sound's length could not be read (0x${read.result.toUInt().toString(16)})",
                )
                return
            }
            clock.opened(read.millis)
            if (!ready) {
                ready = true
                events.ready()
            }
        }
        clock.poll()
    }

    private fun writeTemporary(bytes: ByteArray): String {
        val directory = platform.posix.getenv("TEMP")?.toKString() ?: "."
        val path = "$directory\\compose-rust-media-$slot-${hashCode()}"
        val file = platform.posix.fopen(path, "wb")
        if (file != null) {
            bytes.usePinned { platform.posix.fwrite(it.addressOf(0), 1u, bytes.size.toULong(), file) }
            platform.posix.fclose(file)
        }
        temporaryFile = path
        return path
    }

    override fun poll() {
        // The engine hands out pictures only as it is asked, and a video nobody asks stands
        // still and never ends. Nothing is drawn while the window is hidden, so the poll asks.
        if (video && ready) askForPicture()
        clock?.let { return pollSilently(it) }
        val bits = pendingEvents[slot].getAndSet(0L)
        fun has(event: Int) = bits and (1L shl event) != 0L
        if (ready && !has(EVENT_ERROR)) lastPositionMs = positionMs
        if (bits == 0L) return
        if (has(EVENT_ERROR)) {
            val error = pendingErrors[slot].value
            val kind = (error ushr 32).toInt()
            val result = error.toInt()
            val opened = url
            if (result.toUInt() == CANNOT_CREATE_SINK && !video && opened != null) {
                goOnSilently(opened)
                return
            }
            events.failed(
                mediaErrorCode(kind, result),
                "Media Foundation reported error $kind (0x${result.toUInt().toString(16)})",
            )
            return
        }
        if (has(EVENT_LOADEDMETADATA) || has(63)) readVideoSize()
        if ((has(EVENT_CANPLAY) || has(EVENT_LOADEDMETADATA)) && !ready) {
            ready = true
            events.ready()
        }
        if (has(EVENT_WAITING)) events.buffering()
        if (has(EVENT_PLAYING) || has(EVENT_PLAY)) events.playing()
        if (has(EVENT_PAUSE)) events.paused()
        if (has(EVENT_ENDED)) events.ended()
    }

    private fun readVideoSize() = memScoped {
        val w = alloc<UIntVar>()
        val h = alloc<UIntVar>()
        call(40) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>?, CPointer<UIntVar>?) -> Int>>()(e, w.ptr, h.ptr) }
        if (w.value > 0u && h.value > 0u) events.videoSize(w.value.toInt(), h.value.toInt())
    }

    override fun play() {
        wantPlaying = true
        clock?.let { return it.play() }
        call(32) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
    }

    override fun pause() {
        wantPlaying = false
        clock?.let { return it.pause() }
        call(33) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
    }

    override fun seek(positionMs: Long) {
        lastPositionMs = positionMs
        clock?.let { return it.seek(positionMs) }
        call(17) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, positionMs / 1000.0) }
    }

    override fun setMuted(muted: Boolean) {
        call(35) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()(e, if (muted) 1 else 0) }
    }

    override fun setVolume(volume: Float) {
        call(37) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, volume.toDouble()) }
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
        clock?.let { return it.setLooping(looping) }
        call(31) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()(e, if (looping) 1 else 0) }
    }

    override fun setRate(rate: Float) {
        this.rate = rate
        clock?.let { return it.setRate(rate) }
        call(24) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, rate.toDouble()) }
    }

    override val positionMs: Long
        get() = clock?.positionMs
            ?: call(16) { e, f -> (f.reinterpret<CFunction<(COpaquePointer?) -> Double>>()(e) * 1000.0).toLong() }
            ?: 0L

    override val durationMs: Long
        get() {
            clock?.let { return it.durationMs }
            val seconds = call(19) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Double>>()(e) } ?: return -1L
            return if (seconds.isNaN() || seconds.isInfinite() || seconds < 0) -1L else (seconds * 1000.0).toLong()
        }

    /** IMFMediaEngine::OnVideoStreamTick, which also moves the video on. */
    private fun askForPicture() {
        val engine = engine ?: return
        memScoped {
            val tick = alloc<LongVar>()
            val fresh = method(engine, 44).reinterpret<CFunction<(COpaquePointer?, CPointer<LongVar>?) -> Int>>()(engine, tick.ptr)
            // S_OK with a new time is a new frame; S_FALSE is none.
            if (fresh == 0 && tick.value != lastTick) {
                lastTick = tick.value
                pictureDue = true
            }
        }
    }

    override fun frame(): MediaFrame? {
        if (!video) return null
        val engine = engine ?: return null
        askForPicture()
        if (!pictureDue) return null
        pictureDue = false
        return memScoped {
            val w = alloc<UIntVar>()
            val h = alloc<UIntVar>()
            method(engine, 40).reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>?, CPointer<UIntVar>?) -> Int>>()(engine, w.ptr, h.ptr)
            val width = w.value.toInt()
            val height = h.value.toInt()
            if (width <= 0 || height <= 0) return@memScoped null
            val target = bitmapFor(width, height) ?: return@memScoped null
            val rect = allocArray<IntVar>(4)
            rect[0] = 0; rect[1] = 0; rect[2] = width; rect[3] = height
            val converting = kotlin.time.TimeSource.Monotonic.markNow()
            val transferred = method(engine, 43).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Int>>()(
                engine, target, null, rect, null,
            )
            val convertNanos = converting.elapsedNow().inWholeNanoseconds
            if (transferred < 0) return@memScoped null
            val stride = width * 4
            // Copied once, into memory Skia owns: the image takes it as it is, where an array
            // would be cleared first and copied again.
            val copying = kotlin.time.TimeSource.Monotonic.markNow()
            val pixels = Data.makeUninitialized(stride * height)
            try {
                val copied = method(target, 7).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, UInt, UInt, COpaquePointer?) -> Int>>()(
                    target, null, stride.toUInt(), (stride * height).toUInt(), interpretCPointer<ByteVar>(pixels.writableData()),
                )
                val copyNanos = copying.elapsedNow().inWholeNanoseconds
                if (copied < 0) return@memScoped null
                onPictureTaken?.invoke(convertNanos, copyNanos)
                SkiaMediaFrame(
                    Image.makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, stride),
                )
            } finally {
                // The image holds Skia's own reference to it.
                pixels.close()
            }
        }
    }

    private fun bitmapFor(width: Int, height: Int): COpaquePointer? {
        if (bitmap != null && width == bitmapWidth && height == bitmapHeight) return bitmap
        release(bitmap)
        bitmap = null
        val wic = mf.wic ?: return null
        memScoped {
            val out = alloc<COpaquePointerVar>()
            // IWICImagingFactory::CreateBitmap, WICBitmapCacheOnLoad
            val made = method(wic, 17).reinterpret<CFunction<(COpaquePointer?, UInt, UInt, COpaquePointer?, Int, CPointer<COpaquePointerVar>?) -> Int>>()(
                wic, width.toUInt(), height.toUInt(), mf.GUID_WICPixelFormat32bppBGRA, 1, out.ptr,
            )
            if (made >= 0) {
                bitmap = out.value
                bitmapWidth = width
                bitmapHeight = height
            }
        }
        return bitmap
    }

    /** IMFMediaEngine::Shutdown, and lets the engine go. */
    private fun shutDown() {
        call(42) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
        release(engine)
        engine = null
    }

    override fun release() {
        shutDown()
        release(bitmap)
        bitmap = null
        val file = temporaryFile
        temporaryFile = null
        val reader = lengthReader
        if (reader == null) {
            file?.let { platform.posix.remove(it) }
            return
        }
        // The length is still being read, from this very file: it goes when that is done.
        if (file != null) reader.execute(TransferMode.SAFE, { file }) { platform.posix.remove(it) }
        reader.requestTermination()
        lengthReader = null
        length = null
    }
}

// The media transport controls of the Compose fork's
// `extended/window/windows-shared/c/win32_media_controls.c`, compiled for MSVC and linked into
// the same executable, called by symbol name as the toasts are. The native image reaches the
// same C through the fork's graalvm-windows module.

@SymbolName("dxc_media_controls_set_wake")
private external fun mediaControlsSetWake(wake: CPointer<CFunction<() -> Unit>>?)

@SymbolName("dxc_media_controls_start")
private external fun mediaControlsStart(): Int

@SymbolName("dxc_media_controls_update")
private external fun mediaControlsUpdate(
    title: CPointer<ByteVar>?,
    playing: Int,
    positionMs: Long,
    durationMs: Long,
    rate: Double,
)

@SymbolName("dxc_media_controls_clear")
private external fun mediaControlsClear()

@SymbolName("dxc_media_controls_next_event")
private external fun mediaControlsNextEvent(value: CPointer<LongVar>?): Int

/** Thread-safe: a press asks for the frame whose window turn takes it. */
private fun wakeForPress() = RendererApi.requestFrame()

/**
 * The system media transport controls of the application's window, through the fork's C.
 * Every call is made on the UI thread; a press arrives on a thread of the system's, is queued
 * by the C, and asks for a frame, and the window loop drains it through [MediaTransportControls.poll].
 */
internal object WindowsMediaCalls : MediaTransportCalls {
    override fun start(): Boolean = mediaControlsStart() != 0

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Double) {
        memScoped {
            mediaControlsUpdate(title.cstr.ptr, if (playing) 1 else 0, positionMs, durationMs, rate)
        }
    }

    override fun clear() = mediaControlsClear()

    override fun drain(onPress: (kind: Int, value: Long) -> Unit) {
        memScoped {
            val value = alloc<LongVar>()
            while (true) {
                value.value = 0L
                val kind = mediaControlsNextEvent(value.ptr)
                if (kind == 0) return
                onPress(kind, value.value)
            }
        }
    }
}

/**
 * Installs Media Foundation's players, and the media keys and Now Playing flyout of the
 * system media transport controls on the application's window.
 */
fun installWindowsMedia() {
    MediaPlatform.engines = MediaEngineFactory { video, events ->
        if (MediaFoundation.load()) WindowsMediaEngine(video, events) else null
    }
    mediaControlsSetWake(staticCFunction(::wakeForPress))
    WindowsMediaSession.install(WindowsMediaCalls)
}

/**
 * Hands a window's hidden and shown events (minimised, or behind a locked session) to the
 * media session. Playback goes on while hidden, as on every desktop; a shown window lets the
 * controls attach.
 */
internal fun receiveVisibility(window: Any, event: WindowEvent) {
    when {
        event.isWindowHidden -> WindowsMediaSession.visibility.hidden(window)
        event.isWindowShown -> WindowsMediaSession.visibility.shown(window)
    }
}
