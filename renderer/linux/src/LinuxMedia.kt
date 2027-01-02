@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.LentMediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.thisisthepy.compose.window.atspi.BusConnection
import org.thisisthepy.compose.window.atspi.DBusMessage
import org.thisisthepy.compose.window.atspi.DBusReader
import org.thisisthepy.compose.window.atspi.DBusWriter
import org.thisisthepy.compose.window.atspi.Destination
import org.thisisthepy.compose.window.linux.PosixBusConnection
import platform.posix.RTLD_LAZY
import platform.posix.RTLD_LOCAL
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.memcpy

/**
 * GStreamer, opened at run time with `dlopen`, so an application runs on a machine without
 * it and its players draw their fallback content and report Unavailable there.
 *
 * Nothing is linked: every function is looked up by name from `libgstreamer-1.0.so.0`,
 * `libgstapp-1.0.so.0` and GLib, which every desktop distribution that plays video ships.
 * No variadic function is called: properties are set one at a time through a `GValue`
 * with `g_object_set_property`, because calling a variadic C function through a
 * fixed-argument pointer passes a double in the wrong register on x86_64.
 */
internal object GStreamer {
    /**
     * The core library's name. A test points it at a name no machine has, to stand for a
     * machine without GStreamer, and calls [forget] so the next player looks again.
     */
    internal var coreLibrary = "libgstreamer-1.0.so.0"

    internal fun forget() {
        tried = false
        available = false
    }

    private var tried = false
    var available = false
        private set

    lateinit var init: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var elementFactoryMake: CPointer<CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?) -> COpaquePointer?>>
    lateinit var capsFromString: CPointer<CFunction<(CPointer<ByteVar>?) -> COpaquePointer?>>
    lateinit var capsUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var setState: CPointer<CFunction<(COpaquePointer?, Int) -> Int>>
    lateinit var queryPosition: CPointer<CFunction<(COpaquePointer?, Int, CPointer<LongVar>?) -> Int>>
    lateinit var queryDuration: CPointer<CFunction<(COpaquePointer?, Int, CPointer<LongVar>?) -> Int>>
    lateinit var seek: CPointer<CFunction<(COpaquePointer?, Double, Int, Int, Int, Long, Int, Long) -> Int>>
    lateinit var getBus: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var busPop: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var messageUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var messageNewEos: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var messageNewBuffering: CPointer<CFunction<(COpaquePointer?, Int) -> COpaquePointer?>>
    lateinit var objectUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var parseError: CPointer<CFunction<(COpaquePointer?, CPointer<COpaquePointerVar>?, CPointer<CPointerVar<ByteVar>>?) -> Unit>>
    lateinit var appSinkTryPull: CPointer<CFunction<(COpaquePointer?, Long) -> COpaquePointer?>>
    lateinit var appSinkTryPullPreroll: CPointer<CFunction<(COpaquePointer?, Long) -> COpaquePointer?>>
    lateinit var appSrcPushBuffer: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Int>>
    lateinit var appSrcEndOfStream: CPointer<CFunction<(COpaquePointer?) -> Int>>
    lateinit var bufferNewAllocate: CPointer<CFunction<(COpaquePointer?, ULong, COpaquePointer?) -> COpaquePointer?>>
    lateinit var bufferFill: CPointer<CFunction<(COpaquePointer?, ULong, COpaquePointer?, ULong) -> ULong>>
    lateinit var sampleGetBuffer: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var sampleGetCaps: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var capsGetStructure: CPointer<CFunction<(COpaquePointer?, UInt) -> COpaquePointer?>>
    lateinit var structureGetInt: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<IntVar>?) -> Int>>
    lateinit var bufferMap: CPointer<CFunction<(COpaquePointer?, COpaquePointer?, Int) -> Int>>
    lateinit var bufferUnmap: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var sampleUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var gFree: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var errorFree: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var coreErrorQuark: CPointer<CFunction<() -> UInt>>
    lateinit var resourceErrorQuark: CPointer<CFunction<() -> UInt>>
    lateinit var streamErrorQuark: CPointer<CFunction<() -> UInt>>
    lateinit var valueInit: CPointer<CFunction<(COpaquePointer?, ULong) -> COpaquePointer?>>
    lateinit var valueUnset: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var valueSetBoolean: CPointer<CFunction<(COpaquePointer?, Int) -> Unit>>
    lateinit var valueSetInt: CPointer<CFunction<(COpaquePointer?, Int) -> Unit>>
    lateinit var valueSetUint: CPointer<CFunction<(COpaquePointer?, UInt) -> Unit>>
    lateinit var valueSetInt64: CPointer<CFunction<(COpaquePointer?, Long) -> Unit>>
    lateinit var valueSetUint64: CPointer<CFunction<(COpaquePointer?, ULong) -> Unit>>
    lateinit var valueSetDouble: CPointer<CFunction<(COpaquePointer?, Double) -> Unit>>
    lateinit var valueSetEnum: CPointer<CFunction<(COpaquePointer?, Int) -> Unit>>
    lateinit var valueSetString: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?) -> Unit>>
    lateinit var valueSetObject: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var valueSetBoxed: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var objectSetProperty: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, COpaquePointer?) -> Unit>>
    lateinit var classFindProperty: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?) -> COpaquePointer?>>
    lateinit var typeFundamental: CPointer<CFunction<(ULong) -> ULong>>
    lateinit var signalConnectData: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, COpaquePointer?, COpaquePointer?, COpaquePointer?, Int) -> ULong>>

    fun load(): Boolean {
        if (tried) return available
        tried = true
        val core = dlopen(coreLibrary, RTLD_LAZY or RTLD_LOCAL) ?: return false
        val app = dlopen("libgstapp-1.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        val glib = dlopen("libglib-2.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        val gobject = dlopen("libgobject-2.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        fun <T : kotlinx.cinterop.CPointed> find(library: COpaquePointer, name: String): CPointer<T>? =
            dlsym(library, name)?.reinterpret()
        init = find(core, "gst_init") ?: return false
        elementFactoryMake = find(core, "gst_element_factory_make") ?: return false
        capsFromString = find(core, "gst_caps_from_string") ?: return false
        capsUnref = find(core, "gst_mini_object_unref") ?: return false
        setState = find(core, "gst_element_set_state") ?: return false
        queryPosition = find(core, "gst_element_query_position") ?: return false
        queryDuration = find(core, "gst_element_query_duration") ?: return false
        seek = find(core, "gst_element_seek") ?: return false
        getBus = find(core, "gst_element_get_bus") ?: return false
        busPop = find(core, "gst_bus_pop") ?: return false
        messageUnref = find(core, "gst_mini_object_unref") ?: return false
        messageNewEos = find(core, "gst_message_new_eos") ?: return false
        messageNewBuffering = find(core, "gst_message_new_buffering") ?: return false
        objectUnref = find(core, "gst_object_unref") ?: return false
        parseError = find(core, "gst_message_parse_error") ?: return false
        appSinkTryPull = find(app, "gst_app_sink_try_pull_sample") ?: return false
        appSinkTryPullPreroll = find(app, "gst_app_sink_try_pull_preroll") ?: return false
        appSrcPushBuffer = find(app, "gst_app_src_push_buffer") ?: return false
        appSrcEndOfStream = find(app, "gst_app_src_end_of_stream") ?: return false
        bufferNewAllocate = find(core, "gst_buffer_new_allocate") ?: return false
        bufferFill = find(core, "gst_buffer_fill") ?: return false
        sampleGetBuffer = find(core, "gst_sample_get_buffer") ?: return false
        sampleGetCaps = find(core, "gst_sample_get_caps") ?: return false
        capsGetStructure = find(core, "gst_caps_get_structure") ?: return false
        structureGetInt = find(core, "gst_structure_get_int") ?: return false
        bufferMap = find(core, "gst_buffer_map") ?: return false
        bufferUnmap = find(core, "gst_buffer_unmap") ?: return false
        sampleUnref = find(core, "gst_mini_object_unref") ?: return false
        gFree = find(glib, "g_free") ?: return false
        errorFree = find(glib, "g_error_free") ?: return false
        coreErrorQuark = find(core, "gst_core_error_quark") ?: return false
        resourceErrorQuark = find(core, "gst_resource_error_quark") ?: return false
        streamErrorQuark = find(core, "gst_stream_error_quark") ?: return false
        valueInit = find(gobject, "g_value_init") ?: return false
        valueUnset = find(gobject, "g_value_unset") ?: return false
        valueSetBoolean = find(gobject, "g_value_set_boolean") ?: return false
        valueSetInt = find(gobject, "g_value_set_int") ?: return false
        valueSetUint = find(gobject, "g_value_set_uint") ?: return false
        valueSetInt64 = find(gobject, "g_value_set_int64") ?: return false
        valueSetUint64 = find(gobject, "g_value_set_uint64") ?: return false
        valueSetDouble = find(gobject, "g_value_set_double") ?: return false
        valueSetEnum = find(gobject, "g_value_set_enum") ?: return false
        valueSetString = find(gobject, "g_value_set_string") ?: return false
        valueSetObject = find(gobject, "g_value_set_object") ?: return false
        valueSetBoxed = find(gobject, "g_value_set_boxed") ?: return false
        objectSetProperty = find(gobject, "g_object_set_property") ?: return false
        classFindProperty = find(gobject, "g_object_class_find_property") ?: return false
        typeFundamental = find(gobject, "g_type_fundamental") ?: return false
        signalConnectData = find(gobject, "g_signal_connect_data") ?: return false
        init(null, null)
        if (!messageTypeOffsetHolds()) return false
        available = true
        return true
    }

    /**
     * Where a GstMessage keeps its type: right after the GstMiniObject it starts with. On
     * LP64 that header is 64 bytes (GType 8, refcount 4, lockstate 4, flags 4 and 4 of
     * padding, the copy, dispose and free pointers 24, priv_uint 4 and 4 of padding,
     * priv_pointer 8). The headers are not here to take `sizeof` from, so the offset is
     * checked once against two messages whose types are known; a GStreamer laid out
     * otherwise is treated as absent rather than read wrongly.
     */
    const val MESSAGE_TYPE_OFFSET = 64

    private fun messageTypeOffsetHolds(): Boolean {
        val eos = messageNewEos(null) ?: return false
        val buffering = messageNewBuffering(null, 50) ?: run { messageUnref(eos); return false }
        val holds = messageType(eos) == MESSAGE_EOS && messageType(buffering) == MESSAGE_BUFFERING
        messageUnref(eos)
        messageUnref(buffering)
        return holds
    }

    fun messageType(message: COpaquePointer): Int =
        message.reinterpret<IntVar>()[MESSAGE_TYPE_OFFSET / 4]

    /**
     * Sets one property on a GObject through a GValue of the property's own type. The value
     * is taken as the fundamental type asks: a Boolean, a number, a String, or a pointer to
     * an object or boxed value.
     */
    fun setProperty(target: COpaquePointer, name: String, value: Any?) = memScoped {
        // G_OBJECT_GET_CLASS: the first word of an instance is its class.
        val klass = target.reinterpret<COpaquePointerVar>()[0]
        val spec = classFindProperty(klass, name.cstr.ptr) ?: return@memScoped
        // GParamSpec: GTypeInstance 8, name 8, flags 4 and 4 of padding, then value_type.
        val type = spec.reinterpret<ULongVar>()[3]
        // GValue is a GType and two 8 byte words, and must start zeroed.
        val gvalue = allocArray<LongVar>(3)
        gvalue[0] = 0L; gvalue[1] = 0L; gvalue[2] = 0L
        valueInit(gvalue, type)
        when (typeFundamental(type)) {
            TYPE_BOOLEAN -> valueSetBoolean(gvalue, if (value == true) 1 else 0)
            TYPE_INT -> valueSetInt(gvalue, (value as Number).toInt())
            TYPE_UINT -> valueSetUint(gvalue, (value as Number).toInt().toUInt())
            TYPE_INT64 -> valueSetInt64(gvalue, (value as Number).toLong())
            TYPE_UINT64 -> valueSetUint64(gvalue, (value as Number).toLong().toULong())
            TYPE_ENUM -> valueSetEnum(gvalue, (value as Number).toInt())
            TYPE_DOUBLE -> valueSetDouble(gvalue, (value as Number).toDouble())
            TYPE_STRING -> valueSetString(gvalue, (value as String).cstr.ptr)
            TYPE_OBJECT -> valueSetObject(gvalue, value as COpaquePointer?)
            TYPE_BOXED -> valueSetBoxed(gvalue, value as COpaquePointer?)
            else -> { valueUnset(gvalue); return@memScoped }
        }
        objectSetProperty(target, name.cstr.ptr, gvalue)
        valueUnset(gvalue)
    }

    // Fundamental GTypes, which are their number shifted left by two (G_TYPE_BOOLEAN is 5,
    // so 20). Written out, because a shift of an unsigned number is not a constant to Kotlin.
    private const val TYPE_BOOLEAN = 20uL
    private const val TYPE_INT = 24uL
    private const val TYPE_UINT = 28uL
    private const val TYPE_INT64 = 40uL
    private const val TYPE_UINT64 = 44uL
    private const val TYPE_ENUM = 48uL
    private const val TYPE_DOUBLE = 60uL
    private const val TYPE_STRING = 64uL
    private const val TYPE_BOXED = 72uL
    private const val TYPE_OBJECT = 80uL

    // GstState
    const val STATE_NULL = 1
    const val STATE_PAUSED = 3
    const val MAP_READ = 1

    /** `GstMapInfo` on a 64-bit machine, in longs: how many, and where its `data` and `size` are. */
    const val MAP_INFO_LONGS = 13
    const val MAP_INFO_DATA = 2
    const val MAP_INFO_SIZE = 3
    const val STATE_PLAYING = 4

    // GstFormat
    const val FORMAT_TIME = 3

    // GstSeekFlags: FLUSH | ACCURATE
    const val SEEK_FLAGS = 1 or 2

    // GstMessageType bits.
    const val MESSAGE_EOS = 1
    const val MESSAGE_ERROR = 2
    const val MESSAGE_BUFFERING = 32
    const val MESSAGE_ASYNC_DONE = 1 shl 21

    // GstCoreError and GstStreamError: what is missing is a plugin that reads the media.
    private const val CORE_MISSING_PLUGIN = 12
    private const val STREAM_CODEC_NOT_FOUND = 6

    /**
     * What an error is, by its GError domain and code. Its text says it in words for a person:
     * a missing file is "No such file", with nothing in it that names a kind, and the words
     * are in the machine's language.
     */
    fun errorCode(domain: UInt, code: Int): MediaErrorCode = when {
        domain == resourceErrorQuark() -> MediaErrorCode.Network
        domain == coreErrorQuark() && code == CORE_MISSING_PLUGIN -> MediaErrorCode.Unsupported
        domain == streamErrorQuark() && code == STREAM_CODEC_NOT_FOUND -> MediaErrorCode.Unsupported
        else -> MediaErrorCode.Decode
    }

    // GstAppStreamType: seekable, so a bytes asset can be sought in.
    const val APP_STREAM_SEEKABLE = 1
}

/** `Data.makeWithoutCopy` wants an object to keep alive; the frame is what does. */
private val NoOwner = Data.makeEmpty()

/*
 * A bytes asset fed to playbin through `appsrc://`, with no file written. The bytes are
 * copied once into native memory the engine owns, laid out as [address, size, position],
 * and the appsrc's signals, which arrive on a streaming thread, read from it there.
 */
private const val FEED_ADDRESS = 0
private const val FEED_SIZE = 1
private const val FEED_POSITION = 2

private fun feedPush(appsrc: COpaquePointer?, feed: CPointer<LongVar>) {
    val g = GStreamer
    val size = feed[FEED_SIZE]
    val position = feed[FEED_POSITION]
    if (position < size) {
        val count = (size - position).toULong()
        val buffer = g.bufferNewAllocate(null, count, null)
        if (buffer != null) {
            val from = feed[FEED_ADDRESS].toCPointer<ByteVar>()!! + position
            g.bufferFill(buffer, 0u, from, count)
            g.appSrcPushBuffer(appsrc, buffer)
            feed[FEED_POSITION] = size
        }
    }
    g.appSrcEndOfStream(appsrc)
}

private val needData = staticCFunction { appsrc: COpaquePointer?, _: UInt, feed: COpaquePointer? ->
    feedPush(appsrc, feed!!.reinterpret())
}

private val seekData = staticCFunction { _: COpaquePointer?, offset: ULong, feed: COpaquePointer? ->
    val at = feed!!.reinterpret<LongVar>()
    if (offset.toLong() > at[FEED_SIZE]) 0 else { at[FEED_POSITION] = offset.toLong(); 1 }
}

private val sourceSetup = staticCFunction { _: COpaquePointer?, source: COpaquePointer?, feed: COpaquePointer? ->
    val g = GStreamer
    val at = feed!!.reinterpret<LongVar>()
    if (source != null) {
        g.setProperty(source, "stream-type", GStreamer.APP_STREAM_SEEKABLE)
        g.setProperty(source, "size", at[FEED_SIZE])
        memScoped {
            g.signalConnectData(source, "need-data".cstr.ptr, needData, feed, null, 0)
            g.signalConnectData(source, "seek-data".cstr.ptr, seekData, feed, null, 0)
        }
    }
}

/**
 * One `playbin`, with an `appsink` as its video sink asking for BGRA. Frames are pulled
 * without waiting and drawn from the player's own memory, with no copy ([LentMediaFrame]).
 */
class GStreamerMediaEngine(private val video: Boolean, private val events: MediaEngineEvents) : MediaEngine {
    private val g = GStreamer
    private val playbin: COpaquePointer? = memScoped { g.elementFactoryMake("playbin".cstr.ptr, null) }
    private val sink: COpaquePointer? = if (video) memScoped { g.elementFactoryMake("appsink".cstr.ptr, null) } else null
    private val bus: COpaquePointer? = playbin?.let { g.getBus(it) }
    private var ready = false
    private var playing = false
    private var looping = false
    private var rate = 1.0
    private var feed: CPointer<LongVar>? = null
    private var feedBytes: CPointer<ByteVar>? = null
    private var width = 0
    private var height = 0
    private var failed = false

    /** The picture handed over last, which the player's memory backs until a newer one comes. */
    private var current: LentMediaFrame? = null

    /** The first picture, taken for its size when the player got ready and not drawn yet. */
    private var firstSample: COpaquePointer? = null

    init {
        if (playbin != null) {
            if (sink != null) {
                val caps = memScoped { g.capsFromString("video/x-raw,format=BGRA".cstr.ptr) }
                g.setProperty(sink, "caps", caps)
                g.capsUnref(caps)
                g.setProperty(sink, "max-buffers", 2)
                g.setProperty(sink, "drop", true)
                // A video nobody draws takes no pictures, and has to reach its end all the
                // same. By default the sink holds the end back until the last one is taken.
                g.setProperty(sink, "wait-on-eos", false)
                g.setProperty(playbin, "video-sink", sink)
            } else {
                // Sound only: a fake video sink so a file with a picture does not open a window.
                val none = memScoped { g.elementFactoryMake("fakesink".cstr.ptr, null) }
                g.setProperty(playbin, "video-sink", none)
            }
        }
    }

    override fun open(source: MediaSourceSpec) {
        val playbin = playbin
        if (playbin == null) {
            events.failed(MediaErrorCode.Unavailable, "GStreamer has no playbin element")
            return
        }
        when (source) {
            is MediaSourceSpec.Url -> g.setProperty(playbin, "uri", source.url)
            is MediaSourceSpec.Bytes -> {
                val bytes = source.bytes
                val copy = nativeHeap.allocArray<ByteVar>(bytes.size.coerceAtLeast(1))
                if (bytes.isNotEmpty()) bytes.usePinned { memcpy(copy, it.addressOf(0), bytes.size.toULong()) }
                val block = nativeHeap.allocArray<LongVar>(3)
                block[FEED_ADDRESS] = copy.toLong()
                block[FEED_SIZE] = bytes.size.toLong()
                block[FEED_POSITION] = 0L
                feed = block
                feedBytes = copy
                memScoped { g.signalConnectData(playbin, "source-setup".cstr.ptr, sourceSetup, block, null, 0) }
                g.setProperty(playbin, "uri", "appsrc://")
            }
        }
        g.setState(playbin, GStreamer.STATE_PAUSED)
    }

    override fun poll() {
        val bus = bus ?: return
        while (true) {
            val message = g.busPop(bus) ?: return
            val type = g.messageType(message)
            when {
                type and GStreamer.MESSAGE_ERROR != 0 -> {
                    var code = MediaErrorCode.Decode
                    val text = memScoped {
                        val error = alloc<COpaquePointerVar>()
                        val debug = alloc<CPointerVar<ByteVar>>()
                        g.parseError(message, error.ptr, debug.ptr)
                        // GError: domain u32, code i32, then the message.
                        val gerror = error.value
                        gerror?.reinterpret<IntVar>()?.let { code = g.errorCode(it[0].toUInt(), it[1]) }
                        val said = gerror?.reinterpret<CPointerVar<ByteVar>>()?.get(1)?.toKString()
                        gerror?.let { g.errorFree(it) }
                        debug.value?.let { g.gFree(it) }
                        said ?: "GStreamer could not play the media"
                    }
                    // The first is the cause. What the rest of the pipeline says after it
                    // only follows from it.
                    if (!failed) {
                        failed = true
                        events.failed(code, text)
                    }
                }
                type and GStreamer.MESSAGE_EOS != 0 -> if (looping) {
                    seek(0)
                } else {
                    playing = false
                    events.ended()
                }
                type and GStreamer.MESSAGE_ASYNC_DONE != 0 -> if (!ready) {
                    ready = true
                    readSize()
                    events.ready()
                }
                type and GStreamer.MESSAGE_BUFFERING != 0 -> events.buffering()
            }
            g.messageUnref(message)
        }
    }

    override fun play() {
        val playbin = playbin ?: return
        g.setState(playbin, GStreamer.STATE_PLAYING)
        playing = true
        if (rate != 1.0) applyRate()
        events.playing()
    }

    override fun pause() {
        val playbin = playbin ?: return
        g.setState(playbin, GStreamer.STATE_PAUSED)
        if (playing) {
            playing = false
            events.paused()
        }
    }

    override fun seek(positionMs: Long) {
        val playbin = playbin ?: return
        g.seek(playbin, rate, GStreamer.FORMAT_TIME, GStreamer.SEEK_FLAGS, 1, positionMs * 1_000_000L, 0, -1L)
    }

    private fun applyRate() = seek(positionMs)

    override fun setMuted(muted: Boolean) {
        playbin?.let { g.setProperty(it, "mute", muted) }
    }

    override fun setVolume(volume: Float) {
        playbin?.let { g.setProperty(it, "volume", volume.toDouble()) }
    }

    override fun setLooping(looping: Boolean) { this.looping = looping }

    override fun setRate(rate: Float) {
        if (this.rate == rate.toDouble()) return
        this.rate = rate.toDouble()
        if (playing) applyRate()
    }

    override val positionMs: Long
        get() = memScoped {
            val at = alloc<LongVar>()
            if (playbin != null && g.queryPosition(playbin, GStreamer.FORMAT_TIME, at.ptr) != 0) at.value / 1_000_000L else 0L
        }

    override val durationMs: Long
        get() = memScoped {
            val length = alloc<LongVar>()
            if (playbin != null && g.queryDuration(playbin, GStreamer.FORMAT_TIME, length.ptr) != 0 && length.value >= 0) {
                length.value / 1_000_000L
            } else {
                -1L
            }
        }

    /**
     * Says how large the video is once it is ready, played or not: a paused player lays its
     * box out too. The picture that says it is kept for the first [frame].
     */
    private fun readSize() {
        val sink = sink ?: return
        val sample = g.appSinkTryPullPreroll(sink, 0L) ?: return
        firstSample?.let { g.sampleUnref(it) }
        firstSample = sample
        reportSize(sample)
    }

    private fun reportSize(sample: COpaquePointer) = memScoped {
        val structure = g.capsGetStructure(g.sampleGetCaps(sample), 0u)
        val w = alloc<IntVar>()
        val h = alloc<IntVar>()
        g.structureGetInt(structure, "width".cstr.ptr, w.ptr)
        g.structureGetInt(structure, "height".cstr.ptr, h.ptr)
        if (w.value != width || h.value != height) {
            width = w.value
            height = h.value
            events.videoSize(width, height)
        }
    }

    /**
     * The newest picture not taken yet. A paused player hands pictures over apart from the
     * ones it plays: the first, and the one a seek moved to.
     */
    private fun nextSample(sink: COpaquePointer): COpaquePointer? {
        val first = firstSample
        firstSample = null
        val played = g.appSinkTryPull(sink, 0L) ?: if (playing) null else g.appSinkTryPullPreroll(sink, 0L)
        if (played == null) return first
        first?.let { g.sampleUnref(it) }
        return played
    }

    override fun frame(): MediaFrame? {
        LentMediaFrame.freeUnused()
        val sink = sink ?: return null
        val sample = nextSample(sink) ?: return null
        reportSize(sample)
        val made = lent(sample, width, height)
        if (made == null) {
            g.sampleUnref(sample)
            return null
        }
        current?.retire()
        current = made
        return made
    }

    /**
     * A frame over the memory of [sample], which it takes over; null when it has no BGRA rows.
     * The buffer stays mapped for reading until the frame gives it back.
     *
     * BGRA because that is how the surface keeps its pixels: Skia copies the rows as they are,
     * where any other order is converted pixel by pixel on the UI thread.
     */
    private fun lent(sample: COpaquePointer, width: Int, height: Int): LentMediaFrame? {
        if (width <= 0 || height <= 0) return null
        val buffer = g.sampleGetBuffer(sample) ?: return null
        val map = nativeHeap.allocArray<LongVar>(GStreamer.MAP_INFO_LONGS)
        if (g.bufferMap(buffer, map, GStreamer.MAP_READ) == 0) {
            nativeHeap.free(map)
            return null
        }
        val giveBack = {
            g.bufferUnmap(buffer, map)
            nativeHeap.free(map)
        }
        val address = map[GStreamer.MAP_INFO_DATA]
        val size = map[GStreamer.MAP_INFO_SIZE]
        val rowBytes = size / height
        if (address == 0L || rowBytes < width * 4L) {
            giveBack()
            return null
        }
        // The data is a view with no owner of its own; the image keeps Skia's reference to it,
        // and the frame keeps the memory.
        val pixels = Data.makeWithoutCopy(address.toCPointer<ByteVar>()!!.rawValue, size.toInt(), NoOwner)
        val image = try {
            Image.makeRaster(
                ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
                pixels,
                rowBytes.toInt(),
            )
        } catch (error: Throwable) {
            giveBack()
            g.sampleUnref(sample)
            throw error
        } finally {
            pixels.close()
        }
        return LentMediaFrame(image) {
            giveBack()
            g.sampleUnref(sample)
        }
    }

    override fun release() {
        // Whatever still holds a frame is a picture about to be dropped, and the memory goes
        // back when it has been. A sample outlives the pipeline it came from.
        current?.retire()
        current = null
        LentMediaFrame.freeUnused()
        firstSample?.let { g.sampleUnref(it) }
        firstSample = null
        playbin?.let {
            g.setState(it, GStreamer.STATE_NULL)
            g.objectUnref(it)
        }
        bus?.let { g.objectUnref(it) }
        // After the pipeline is at NULL, no streaming thread reads the feed any more.
        feed?.let { nativeHeap.free(it) }
        feedBytes?.let { nativeHeap.free(it) }
        feed = null
        feedBytes = null
    }
}

/**
 * MPRIS on the session bus: `org.mpris.MediaPlayer2.<application>`, which GNOME's and KDE's
 * media controls, the media keys they handle and `playerctl` all speak to.
 */
class MprisMediaSystem(
    private val open: () -> BusConnection?,
    private val applicationName: String,
) : MediaSystemControls {
    private var connection: BusConnection? = null
    private var owner: MediaSystemCommands? = null
    private var serial = 0
    private var title = ""
    private var playing = false
    private var positionMs = 0L
    private var durationMs = -1L

    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        this.title = title
        if (connection != null) return
        val opened = open() ?: return
        connection = opened
        send(DBusMessage.methodCall(++serial, BUS, "Hello", null, ByteArray(0)))
        val name = "org.mpris.MediaPlayer2." + applicationName.ifEmpty { "compose_rust" }.replace(Regex("[^A-Za-z0-9_]"), "_")
        send(DBusMessage.methodCall(++serial, BUS, "RequestName", "su", DBusWriter().apply { string(name); u32(4) }.bytes()))
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {
        this.title = title
        this.playing = playing
        this.positionMs = positionMs
        this.durationMs = durationMs
        pump()
        propertiesChanged()
    }

    override fun release(commands: MediaSystemCommands) {
        if (owner !== commands) return
        owner = null
        connection?.close()
        connection = null
    }

    /** Answers the calls that arrived since the last update. */
    private fun pump() {
        val connection = connection ?: return
        while (true) {
            val bytes = connection.receive(0) ?: return
            val message = DBusMessage.parse(bytes) ?: continue
            if (message.type != DBusMessage.METHOD_CALL) continue
            val commands = owner
            var reply: ByteArray? = ByteArray(0)
            var signature: String? = null
            when (message.interfaceName to message.member) {
                PLAYER to "Play" -> commands?.play()
                PLAYER to "Pause", PLAYER to "Stop" -> commands?.pause()
                PLAYER to "PlayPause" -> commands?.toggle()
                PLAYER to "Seek" -> commands?.skipBy(readInt64(message) / 1000L)
                PLAYER to "SetPosition" -> {
                    val reader = message.body()
                    reader.string()
                    reader.align(8)
                    commands?.seek(readInt64At(reader) / 1000L)
                }
                PROPERTIES to "Get", PROPERTIES to "GetAll" -> {
                    signature = "a{sv}"
                    reply = DBusWriter().apply { properties(this) }.bytes()
                }
                else -> reply = null
            }
            if (reply != null) send(methodReturn(message, signature, reply))
        }
    }

    private fun readInt64(message: DBusMessage): Long {
        val reader = message.body()
        reader.align(8)
        return readInt64At(reader)
    }

    private fun readInt64At(reader: DBusReader): Long {
        val low = reader.u32()
        val high = reader.u32()
        return (high shl 32) or low
    }

    private fun DBusWriter.properties(writer: DBusWriter) {
        array(8) {
            struct {
                string("PlaybackStatus")
                signature("s")
                string(if (playing) "Playing" else "Paused")
            }
            struct {
                string("CanPlay"); signature("b"); u32(1)
            }
            struct {
                string("CanPause"); signature("b"); u32(1)
            }
            struct {
                string("CanSeek"); signature("b"); u32(1)
            }
            struct {
                string("CanControl"); signature("b"); u32(1)
            }
            struct {
                string("Position"); signature("x"); align(8)
                val micros = positionMs * 1000L
                u32(micros and 0xffff_ffffL); u32(micros ushr 32)
            }
            struct {
                string("Metadata"); signature("a{sv}")
                array(8) {
                    struct { string("mpris:trackid"); signature("o"); string("/org/mpris/MediaPlayer2/Track/1") }
                    struct { string("xesam:title"); signature("s"); string(title) }
                    if (durationMs >= 0) {
                        struct {
                            string("mpris:length"); signature("x"); align(8)
                            val micros = durationMs * 1000L
                            u32(micros and 0xffff_ffffL); u32(micros ushr 32)
                        }
                    }
                }
            }
        }
    }

    private fun propertiesChanged() {
        val body = DBusWriter().apply {
            string(PLAYER)
            properties(this)
            array(4) {}
        }.bytes()
        send(signal(OBJECT, PROPERTIES, "PropertiesChanged", "sa{sv}as", body))
    }

    private fun send(message: ByteArray) {
        if (connection?.send(message) == false) {
            connection?.close()
            connection = null
        }
    }

    private fun methodReturn(call: DBusMessage, signature: String?, body: ByteArray): ByteArray = header(
        DBusMessage.METHOD_RETURN,
        body,
    ) {
        field(5, "u") { u32(call.serial) }
        call.sender?.let { sender -> field(6, "s") { string(sender) } }
        if (signature != null) field(8, "g") { signature(signature) }
    }

    private fun signal(path: String, interfaceName: String, member: String, signature: String, body: ByteArray) = header(
        DBusMessage.SIGNAL,
        body,
    ) {
        field(1, "o") { string(path) }
        field(2, "s") { string(interfaceName) }
        field(3, "s") { string(member) }
        field(8, "g") { signature(signature) }
    }

    private fun header(type: Int, body: ByteArray, fields: DBusWriter.() -> Unit): ByteArray {
        val message = DBusWriter()
        message.byte('l'.code)
        message.byte(type)
        message.byte(1)
        message.byte(1)
        message.u32(body.size.toLong())
        message.u32((++serial).toLong())
        message.array(8) { fields() }
        message.align(8)
        message.raw(body)
        return message.bytes()
    }

    private fun DBusWriter.field(code: Int, signature: String, value: DBusWriter.() -> Unit) {
        struct {
            byte(code)
            signature(signature)
            value()
        }
    }

    private companion object {
        val BUS = Destination("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus")
        const val OBJECT = "/org/mpris/MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"
        const val PROPERTIES = "org.freedesktop.DBus.Properties"
    }
}

/** Installs GStreamer where it is on the machine, and MPRIS where there is a session bus. */
fun installLinuxMedia() {
    MediaPlatform.engines = MediaEngineFactory { video, events ->
        if (GStreamer.load()) GStreamerMediaEngine(video, events) else null
    }
    MediaPlatform.system = MprisMediaSystem({ PosixBusConnection.open() }, PosixBusConnection.applicationName())
}
