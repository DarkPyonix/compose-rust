@file:OptIn(
    kotlin.native.concurrent.ObsoleteWorkersApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.LentMediaFrame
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
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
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
 * frame server mode: the engine renders nothing itself, and each new frame is converted into a
 * WIC bitmap in BGRA whose memory Skia then draws from.
 *
 * Everything is reached through COM vtables by index, as the Windows SDK headers lay them
 * out, so nothing beyond the system's own DLLs is linked. All of it belongs to [mediaThread]:
 * nothing Microsoft has written says the media engine may be called from two threads.
 */
internal object MediaFoundation {
    private val started: Boolean by lazy { mediaThread.execute(TransferMode.SAFE, {}) { MediaFoundation.start() }.result }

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

    /** Whether this machine has Media Foundation. The first call waits while it is started. */
    fun load(): Boolean = started

    private fun start(): Boolean {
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
        // Multithreaded, the mode Media Foundation recommends for a thread with no windows.
        coInitializeEx(null, 0x0u)
        if (mfStartup(0x20070u, 0u) < 0) return false
        memScoped {
            val out = alloc<COpaquePointerVar>()
            // CLSCTX_INPROC_SERVER
            if (coCreateInstance(CLSID_MFMediaEngineClassFactory, null, 1u, IID_IMFMediaEngineClassFactory, out.ptr) < 0) return false
            factory = out.value
            if (coCreateInstance(CLSID_WICImagingFactory, null, 1u, IID_IWICImagingFactory, out.ptr) < 0) return false
            wic = out.value
        }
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

/**
 * The one thread that makes, calls and closes every media engine and every bitmap. Converting
 * a 1080p picture takes two milliseconds of it, which a window's thread does not have.
 */
private val mediaThread: Worker by lazy { Worker.start(name = "media") }

/** The open players by the number their engine reports under. Only [mediaThread] touches it. */
private val players = HashMap<Int, MediaThreadPlayer>()

private fun onMediaThread(work: () -> Unit) = mediaThread.executeAfter(0L, work)

// MF_MEDIA_ENGINE_EVENT values.
private const val EVENT_ERROR = 5
private const val EVENT_PLAY = 8
private const val EVENT_PAUSE = 9
private const val EVENT_LOADEDMETADATA = 10
private const val EVENT_WAITING = 12
private const val EVENT_PLAYING = 13
private const val EVENT_CANPLAY = 14
private const val EVENT_SEEKED = 17
private const val EVENT_ENDED = 19
private const val EVENT_FORMATCHANGE = 1000

private val heardEvents = setOf(
    EVENT_ERROR, EVENT_PLAY, EVENT_PAUSE, EVENT_LOADEDMETADATA, EVENT_WAITING, EVENT_PLAYING,
    EVENT_CANPLAY, EVENT_SEEKED, EVENT_ENDED, EVENT_FORMATCHANGE,
)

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
 * vtable pointer, the number of its player. The engine calls it on threads of its own, so it
 * only passes the news on to [mediaThread]. It is never freed: the engine may still hold it.
 */
private fun notifyObject(number: Int): COpaquePointer {
    val vtable = nativeHeap.allocArray<COpaquePointerVar>(4)
    vtable[0] = staticCFunction { self: COpaquePointer?, _: COpaquePointer?, out: CPointer<COpaquePointerVar>? ->
        out?.pointed?.value = self
        0
    }
    vtable[1] = staticCFunction { _: COpaquePointer? -> 1u }
    vtable[2] = staticCFunction { _: COpaquePointer? -> 1u }
    vtable[3] = staticCFunction { self: COpaquePointer?, event: UInt, param1: Long, param2: UInt ->
        val from = self!!.reinterpret<LongVar>()[1].toInt()
        val code = event.toInt()
        if (code in heardEvents) onMediaThread { players[from]?.heard(code, param1.toInt(), param2.toInt()) }
        0
    }
    val self = nativeHeap.allocArray<LongVar>(2)
    self[0] = vtable.toLong()
    self[1] = number.toLong()
    return self
}

/** A WIC bitmap, locked for reading while Skia draws from its memory. */
private class PictureMemory(val bitmap: COpaquePointer, val width: Int, val height: Int) {
    var lock: COpaquePointer? = null
}

/** A converted picture on its way to the window: the pixels are [memory]'s, at [address]. */
private class Picture(
    val memory: PictureMemory,
    val address: COpaquePointer,
    val rowBytes: Int,
    /** Which of the window's seeks it comes after. */
    val seeks: Int,
    val convertNanos: Long,
)

/** What the window's thread and [mediaThread] leave for each other. Neither waits for it. */
private class MediaExchange {
    /** The newest picture the window has not taken. */
    val picture = AtomicReference<Picture?>(null)

    /** The window has asked for a picture since the last one was made. */
    val pictureWanted = AtomicInt(0)

    /** A look at the engine is on its way, so another need not be asked for. */
    val lookComing = AtomicInt(0)

    /** Where the media is, in the low 48 bits, and the seek it was read after, above them. */
    val position = AtomicLong(0L)
    val duration = AtomicLong(-1L)

    private val said = AtomicReference<List<MediaEngineEvents.() -> Unit>>(emptyList())

    fun say(what: MediaEngineEvents.() -> Unit) {
        while (true) {
            val before = said.value
            if (said.compareAndSet(before, before + what)) break
        }
        RendererApi.requestFrame()
    }

    fun takeSaid(): List<MediaEngineEvents.() -> Unit> =
        if (said.value.isEmpty()) emptyList() else said.getAndSet(emptyList())
}

private const val POSITION_BITS = 48
private const val POSITION_MASK = (1L shl POSITION_BITS) - 1
private const val SEEKS_MASK = 0x7FFF

/**
 * How many bitmaps a player may have at once: the one on screen, two waiting until nothing
 * draws them, one the window has not taken and one being written, and one to spare. With all
 * of them in use the next picture waits.
 */
private const val MOST_PICTURES = 6

/** The media engine of one player. Every member is for [mediaThread] only. */
private class MediaThreadPlayer(private val video: Boolean, private val exchange: MediaExchange) {
    private val mf = MediaFoundation
    private var number = 0
    private var engine: COpaquePointer? = null
    private var temporaryFile: String? = null
    private var ready = false
    private var closed = false
    private var lastTick = Long.MIN_VALUE

    /** The engine has a picture that has not been converted yet. */
    private var pictureDue = false

    /** The newest of the window's seeks that has been carried out. */
    private var seeks = 0

    private val freeMemory = ArrayList<PictureMemory>()
    private var memories = 0

    /** Whether the sound goes on without being heard, because the machine has no output. */
    @Volatile
    var silent = false
        private set

    /** Keeps the time of a sound this machine has no output for, in the engine's place. */
    private var clock: SilentSound? = null

    /** The length for [clock] is being read, from [temporaryFile] where there is one. */
    private var readingLength = false

    // What was asked of the engine, for the clock that takes its place when there is no output.
    private var url: String? = null
    private var wantPlaying = false
    private var muted = false
    private var volume = 1f
    private var looping = false
    private var rate = 1f

    /** This engine knows its media, so it can be moved and played. */
    private var loaded = false

    /**
     * Where the media is to begin, while the engine does not know it yet: a position asked for
     * before that.
     */
    private var resumeAt: Long? = null

    /** The engine is on its way to another position, and its picture is still the old one. */
    private var seeking = false

    private fun makeEngine() {
        // A number of its own, so nothing the engine before it still says is read as this one's.
        number = nextNumber++
        players[number] = this
        val attributes = mf.createAttributes() ?: return
        method(attributes, 27).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Int>>()(
            attributes, mf.MF_MEDIA_ENGINE_CALLBACK, notifyObject(number),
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

    private inline fun <T> call(index: Int, body: (COpaquePointer, COpaquePointer) -> T): T? {
        val engine = engine ?: return null
        return body(engine, method(engine, index))
    }

    fun open(source: MediaSourceSpec) {
        makeEngine()
        if (engine == null) {
            exchange.say { failed(MediaErrorCode.Unavailable, "Media Foundation could not make a media engine") }
            return
        }
        applySettings()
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
    fun goOnSilently() {
        val url = url ?: return
        val at = enginePosition()
        shutDown()
        loaded = false
        val clock = SilentSound(ClockNews())
        clock.seek(at)
        clock.setLooping(looping)
        clock.setRate(rate)
        if (wantPlaying) clock.play()
        this.clock = clock
        silent = true
        if (readingLength) return
        readingLength = true
        // A thread of its own: a slow address would hold every other player up here.
        val reader = Worker.start(name = "sound length")
        reader.executeAfter(0L) {
            val read = MediaFoundation.onOwnThread { readSoundLength(url) }
            onMediaThread { lengthRead(read) }
        }
        reader.requestTermination()
    }

    private fun lengthRead(read: SoundLength) {
        readingLength = false
        if (closed) {
            removeTemporary()
            return
        }
        if (read.result < 0) {
            val message = "there is no sound output, and the sound's length could not be read " +
                "(0x${read.result.toUInt().toString(16)})"
            exchange.say { failed(mediaErrorCode(4, read.result), message) }
            return
        }
        clock?.opened(read.millis)
        exchange.duration.value = read.millis
        if (!ready) {
            ready = true
            exchange.say { ready() }
        }
        look()
    }

    /** What the clock says, on its way to the window. */
    private inner class ClockNews : MediaEngineEvents {
        override fun ready() = exchange.say { ready() }
        override fun playing() = exchange.say { playing() }
        override fun paused() = exchange.say { paused() }
        override fun buffering() = exchange.say { buffering() }
        override fun failed(code: MediaErrorCode, message: String) = exchange.say { failed(code, message) }
        override fun videoSize(width: Int, height: Int) = exchange.say { videoSize(width, height) }
        override fun ended() {
            // The position the window reads with the news is the end's.
            tellPosition()
            exchange.say { ended() }
        }
    }

    private fun removeTemporary() {
        temporaryFile?.let { platform.posix.remove(it) }
        temporaryFile = null
    }

    /** Moves a newly loaded engine to where the media was, and only then plays it. */
    private fun resume() {
        resumeAt?.let { if (!moveTo(it)) resumeAt = null }
        if (wantPlaying) startPlaying()
    }

    private fun writeTemporary(bytes: ByteArray): String {
        val directory = platform.posix.getenv("TEMP")?.toKString() ?: "."
        val path = "$directory\\compose-rust-media-$number-${hashCode()}"
        val file = platform.posix.fopen(path, "wb")
        if (file != null) {
            if (bytes.isNotEmpty()) {
                bytes.usePinned { platform.posix.fwrite(it.addressOf(0), 1u, bytes.size.toULong(), file) }
            }
            platform.posix.fclose(file)
        }
        temporaryFile = path
        return path
    }

    /** Takes one piece of news from the engine, in the order the engine gave it. */
    fun heard(event: Int, kind: Int, result: Int) {
        when (event) {
            EVENT_ERROR -> {
                if (result.toUInt() == CANNOT_CREATE_SINK && !video) {
                    goOnSilently()
                    return
                }
                val message = "Media Foundation reported error $kind (0x${result.toUInt().toString(16)})"
                exchange.say { failed(mediaErrorCode(kind, result), message) }
                return
            }
            // Playing says it as well: the engine plays only after it was told to move.
            EVENT_SEEKED -> arrived()
            EVENT_PLAYING -> {
                arrived()
                exchange.say { playing() }
            }
            EVENT_PLAY -> exchange.say { playing() }
            EVENT_PAUSE -> exchange.say { paused() }
            EVENT_WAITING -> exchange.say { buffering() }
            EVENT_ENDED -> {
                arrived()
                // The position the window reads with the news is the end's.
                tellPosition()
                exchange.say { ended() }
            }
            EVENT_LOADEDMETADATA, EVENT_CANPLAY, EVENT_FORMATCHANGE -> {
                if (event != EVENT_CANPLAY) tellVideoSize()
                exchange.duration.value = engineDuration()
                if (event != EVENT_FORMATCHANGE) mediaKnown()
            }
        }
        look()
    }

    private fun arrived() {
        if (!loaded) return
        resumeAt = null
        seeking = false
    }

    private fun mediaKnown() {
        if (!loaded) {
            loaded = true
            resume()
        }
        if (!ready) {
            ready = true
            exchange.say { ready() }
        }
    }

    private fun tellVideoSize() {
        val (width, height) = videoSize()
        if (width > 0 && height > 0) exchange.say { videoSize(width, height) }
    }

    private fun videoSize(): Pair<Int, Int> = memScoped {
        val w = alloc<UIntVar>()
        val h = alloc<UIntVar>()
        call(40) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>?, CPointer<UIntVar>?) -> Int>>()(e, w.ptr, h.ptr) }
        w.value.toInt() to h.value.toInt()
    }

    fun play() {
        wantPlaying = true
        clock?.let { return it.play() }
        // An engine still loading is played by [resume].
        if (loaded) startPlaying()
    }

    private fun startPlaying() {
        call(32) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
    }

    fun pause() {
        wantPlaying = false
        clock?.let { return it.pause() }
        call(33) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
    }

    fun seek(positionMs: Long, seeks: Int) {
        this.seeks = seeks
        clock?.let { return it.seek(positionMs) }
        if (loaded) {
            resumeAt = null
            moveTo(positionMs)
        } else {
            resumeAt = positionMs
        }
    }

    /** IMFMediaEngine::SetCurrentTime, which ends later, with [EVENT_SEEKED]. */
    private fun moveTo(positionMs: Long): Boolean {
        val result = call(17) { e, f ->
            f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, positionMs / 1000.0)
        }
        seeking = result != null && result >= 0
        return seeking
    }

    private fun applySettings() {
        setMuted(muted)
        setVolume(volume)
        setLooping(looping)
        setRate(rate)
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        call(35) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()(e, if (muted) 1 else 0) }
    }

    fun setVolume(volume: Float) {
        this.volume = volume
        call(37) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, volume.toDouble()) }
    }

    fun setLooping(looping: Boolean) {
        this.looping = looping
        clock?.let { return it.setLooping(looping) }
        call(31) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Int) -> Int>>()(e, if (looping) 1 else 0) }
    }

    fun setRate(rate: Float) {
        this.rate = rate
        clock?.let { return it.setRate(rate) }
        call(24) { e, f -> f.reinterpret<CFunction<(COpaquePointer?, Double) -> Int>>()(e, rate.toDouble()) }
    }

    private fun enginePosition(): Long = clock?.positionMs
        ?: resumeAt
        ?: call(16) { e, f -> (f.reinterpret<CFunction<(COpaquePointer?) -> Double>>()(e) * 1000.0).toLong() }
        ?: 0L

    private fun engineDuration(): Long {
        val seconds = call(19) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Double>>()(e) } ?: return -1L
        return if (seconds.isNaN() || seconds.isInfinite() || seconds < 0) -1L else (seconds * 1000.0).toLong()
    }

    private fun tellPosition() {
        exchange.position.value = (seeks.toLong() shl POSITION_BITS) or (enginePosition().coerceAtLeast(0L) and POSITION_MASK)
    }

    /** Moves the video on, says where it is, and makes the picture the window asked for. */
    fun look() {
        if (closed) return
        clock?.let {
            it.poll()
            return tellPosition()
        }
        if (engine == null) return
        tellPosition()
        if (!video || !ready) return
        // The engine hands out pictures only as it is asked, and a video nobody asks stands
        // still and never ends, so it is asked whether or not a picture is wanted.
        askForPicture()
        // A picture from before the media is where it was sent would show the wrong moment.
        if (!pictureDue || seeking || exchange.pictureWanted.value == 0) return
        val picture = convert() ?: return
        pictureDue = false
        exchange.pictureWanted.value = 0
        exchange.picture.getAndSet(picture)?.let { takeBack(it.memory) }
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

    /** The engine's current picture in memory of its own, or null when there is none to be had now. */
    private fun convert(): Picture? {
        val engine = engine ?: return null
        val (width, height) = videoSize()
        if (width <= 0 || height <= 0) return null
        val memory = memoryFor(width, height) ?: return null
        val picture = memScoped {
            val rect = allocArray<IntVar>(4)
            rect[0] = 0; rect[1] = 0; rect[2] = width; rect[3] = height
            val converting = kotlin.time.TimeSource.Monotonic.markNow()
            val transferred = method(engine, 43).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Int>>()(
                engine, memory.bitmap, null, rect, null,
            )
            if (transferred < 0) null else lend(memory, converting.elapsedNow().inWholeNanoseconds)
        }
        if (picture == null) takeBack(memory)
        return picture
    }

    /** Locks [memory] for reading: its address holds until [takeBack] lets the lock go. */
    private fun lend(memory: PictureMemory, convertNanos: Long): Picture? = memScoped {
        val out = alloc<COpaquePointerVar>()
        // IWICBitmap::Lock, WICBitmapLockRead, the whole bitmap.
        val locked = method(memory.bitmap, 8).reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, UInt, CPointer<COpaquePointerVar>?) -> Int>>()(
            memory.bitmap, null, 1u, out.ptr,
        )
        if (locked < 0) return@memScoped null
        val lock = out.value ?: return@memScoped null
        memory.lock = lock
        val stride = alloc<UIntVar>()
        val size = alloc<UIntVar>()
        val address = alloc<COpaquePointerVar>()
        // IWICBitmapLock::GetStride and GetDataPointer.
        if (method(lock, 4).reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>?) -> Int>>()(lock, stride.ptr) < 0) return@memScoped null
        if (method(lock, 5).reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>?, CPointer<COpaquePointerVar>?) -> Int>>()(lock, size.ptr, address.ptr) < 0) return@memScoped null
        val pixels = address.value ?: return@memScoped null
        // Skia reads whole rows; memory that is shorter is no picture.
        if (size.value.toLong() < stride.value.toLong() * (memory.height - 1) + memory.width * 4L) return@memScoped null
        Picture(memory, pixels, stride.value.toInt(), seeks, convertNanos)
    }

    private fun memoryFor(width: Int, height: Int): PictureMemory? {
        while (freeMemory.isNotEmpty()) {
            val memory = freeMemory.removeAt(freeMemory.lastIndex)
            if (memory.width == width && memory.height == height) return memory
            discard(memory)
        }
        if (memories >= MOST_PICTURES) return null
        val wic = mf.wic ?: return null
        return memScoped {
            val out = alloc<COpaquePointerVar>()
            // IWICImagingFactory::CreateBitmap, WICBitmapCacheOnDemand
            val made = method(wic, 17).reinterpret<CFunction<(COpaquePointer?, UInt, UInt, COpaquePointer?, Int, CPointer<COpaquePointerVar>?) -> Int>>()(
                wic, width.toUInt(), height.toUInt(), mf.GUID_WICPixelFormat32bppBGRA, 1, out.ptr,
            )
            val bitmap = out.value
            if (made < 0 || bitmap == null) return@memScoped null
            memories++
            PictureMemory(bitmap, width, height)
        }
    }

    /** Nothing reads [memory] any more, so the next picture may be written into it. */
    fun takeBack(memory: PictureMemory) {
        release(memory.lock)
        memory.lock = null
        if (closed) discard(memory) else freeMemory += memory
    }

    private fun discard(memory: PictureMemory) {
        release(memory.bitmap)
        memories--
    }

    /** IMFMediaEngine::Shutdown, and lets the engine go. */
    private fun shutDown() {
        players.remove(number)
        call(42) { e, f -> f.reinterpret<CFunction<(COpaquePointer?) -> Int>>()(e) }
        release(engine)
        engine = null
    }

    /** Closes the player. Pictures the window still draws give their memory back later. */
    fun close() {
        if (closed) return
        closed = true
        shutDown()
        exchange.picture.getAndSet(null)?.let { takeBack(it.memory) }
        freeMemory.forEach(::discard)
        freeMemory.clear()
        // While the length is read from it, the file goes when that is done.
        if (!readingLength) removeTemporary()
    }

    private companion object {
        var nextNumber = 1
    }
}

/**
 * One player as the window's thread sees it. A command is handed to [mediaThread] and takes
 * effect a moment later; the position, the news and the pictures are the last ones it left.
 */
class WindowsMediaEngine(private val video: Boolean, private val events: MediaEngineEvents) : MediaEngine {
    private val exchange = MediaExchange()
    private val player = MediaThreadPlayer(video, exchange)
    private val look: () -> Unit = {
        exchange.lookComing.value = 0
        player.look()
    }

    private var current: LentMediaFrame? = null
    private var released = false

    /** Counts the seeks, so that a position or a picture from before the last one is not shown. */
    private var seeks = 0
    private var soughtMs = 0L

    // What the player was last told. The properties are followed at every recomposition.
    private var muted = false
    private var volume = 1f
    private var looping = false
    private var rate = 1f

    /** Told how long Media Foundation took to convert each picture taken, for the check of a frame's cost. */
    internal var onPictureTaken: ((convertNanos: Long) -> Unit)? = null

    internal val silent: Boolean get() = player.silent

    private fun tell(what: MediaThreadPlayer.() -> Unit) {
        if (!released) onMediaThread { player.what() }
    }

    /** Has the engine looked at soon, once however often it is asked for meanwhile. */
    private fun askForLook() {
        if (!released && exchange.lookComing.compareAndSet(0, 1)) onMediaThread(look)
    }

    override fun open(source: MediaSourceSpec) = tell { open(source) }

    internal fun goOnSilently() = tell { goOnSilently() }

    override fun poll() {
        askForLook()
        for (news in exchange.takeSaid()) {
            // What it is told may make the owner release the player.
            if (released) return
            events.news()
        }
    }

    override fun play() = tell { play() }

    override fun pause() = tell { pause() }

    override fun seek(positionMs: Long) {
        seeks = (seeks + 1) and SEEKS_MASK
        soughtMs = positionMs
        val count = seeks
        tell { seek(positionMs, count) }
    }

    override fun setMuted(muted: Boolean) {
        if (this.muted == muted) return
        this.muted = muted
        tell { setMuted(muted) }
    }

    override fun setVolume(volume: Float) {
        if (this.volume == volume) return
        this.volume = volume
        tell { setVolume(volume) }
    }

    override fun setLooping(looping: Boolean) {
        if (this.looping == looping) return
        this.looping = looping
        tell { setLooping(looping) }
    }

    override fun setRate(rate: Float) {
        if (this.rate == rate) return
        this.rate = rate
        tell { setRate(rate) }
    }

    override val positionMs: Long
        get() {
            val told = exchange.position.value
            return if ((told shr POSITION_BITS).toInt() == seeks) told and POSITION_MASK else soughtMs
        }

    override val durationMs: Long get() = exchange.duration.value

    override fun frame(): MediaFrame? {
        if (released) return null
        if (!video) {
            askForLook()
            return null
        }
        LentMediaFrame.freeUnused()
        val picture = exchange.picture.getAndSet(null)
        exchange.pictureWanted.value = 1
        askForLook()
        if (picture == null) return null
        if (picture.seeks != seeks) {
            giveBack(picture.memory)
            return null
        }
        onPictureTaken?.invoke(picture.convertNanos)
        val memory = picture.memory
        val info = ImageInfo(memory.width, memory.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        // A view of the bitmap's memory, which this frame keeps until nothing draws it.
        val length = picture.rowBytes * (memory.height - 1) + memory.width * 4
        val data = Data.makeWithoutCopy(picture.address.rawValue, length, NoOwner)
        val image = try {
            Image.makeRaster(info, data, picture.rowBytes)
        } catch (unreadable: Throwable) {
            giveBack(memory)
            throw unreadable
        } finally {
            data.close()
        }
        val made = LentMediaFrame(image) { giveBack(memory) }
        current?.retire()
        current = made
        return made
    }

    /** Also after the release: the bitmap is let go then. */
    private fun giveBack(memory: PictureMemory) = onMediaThread { player.takeBack(memory) }

    override fun release() {
        if (released) return
        tell { close() }
        released = true
        // The owner has stopped drawing; what still holds a frame is a picture about to go.
        current?.retire()
        current = null
        LentMediaFrame.freeUnused()
    }
}

/** `Data.makeWithoutCopy` wants an object to keep alive; the frame is what does. */
private val NoOwner = Data.makeEmpty()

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
