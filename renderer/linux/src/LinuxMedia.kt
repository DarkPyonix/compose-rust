@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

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
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.posix.RTLD_LAZY
import platform.posix.RTLD_LOCAL
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getpid

/**
 * GStreamer, opened at run time with `dlopen`, so an application runs on a machine without
 * it and its players draw their fallback content and report Unavailable there.
 *
 * Nothing is linked: every function is looked up by name from `libgstreamer-1.0.so.0` and
 * `libgstapp-1.0.so.0`, which every desktop distribution that plays video ships.
 */
internal object GStreamer {
    private var tried = false
    var available = false
        private set

    lateinit var init: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var elementFactoryMake: CPointer<CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?) -> COpaquePointer?>>
    lateinit var capsFromString: CPointer<CFunction<(CPointer<ByteVar>?) -> COpaquePointer?>>
    lateinit var objectSetString: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?, COpaquePointer?) -> Unit>>
    lateinit var objectSetPointer: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, COpaquePointer?, COpaquePointer?) -> Unit>>
    lateinit var objectSetDouble: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Double, COpaquePointer?) -> Unit>>
    lateinit var objectSetBool: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, Int, COpaquePointer?) -> Unit>>
    lateinit var setState: CPointer<CFunction<(COpaquePointer?, Int) -> Int>>
    lateinit var queryPosition: CPointer<CFunction<(COpaquePointer?, Int, CPointer<LongVar>?) -> Int>>
    lateinit var queryDuration: CPointer<CFunction<(COpaquePointer?, Int, CPointer<LongVar>?) -> Int>>
    lateinit var seekSimple: CPointer<CFunction<(COpaquePointer?, Int, Int, Long) -> Int>>
    lateinit var seek: CPointer<CFunction<(COpaquePointer?, Double, Int, Int, Int, Long, Int, Long) -> Int>>
    lateinit var getBus: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var busPop: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var messageUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var objectUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var parseError: CPointer<CFunction<(COpaquePointer?, CPointer<kotlinx.cinterop.CPointerVar<ByteVar>>?, CPointer<kotlinx.cinterop.CPointerVar<ByteVar>>?) -> Unit>>
    lateinit var appSinkTryPull: CPointer<CFunction<(COpaquePointer?, Long) -> COpaquePointer?>>
    lateinit var sampleGetBuffer: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var sampleGetCaps: CPointer<CFunction<(COpaquePointer?) -> COpaquePointer?>>
    lateinit var capsGetStructure: CPointer<CFunction<(COpaquePointer?, UInt) -> COpaquePointer?>>
    lateinit var structureGetInt: CPointer<CFunction<(COpaquePointer?, CPointer<ByteVar>?, CPointer<IntVar>?) -> Int>>
    lateinit var bufferExtractDup: CPointer<CFunction<(COpaquePointer?, ULong, ULong, CPointer<kotlinx.cinterop.COpaquePointerVar>?, CPointer<kotlinx.cinterop.ULongVar>?) -> Unit>>
    lateinit var sampleUnref: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var gFree: CPointer<CFunction<(COpaquePointer?) -> Unit>>
    lateinit var errorFree: CPointer<CFunction<(COpaquePointer?) -> Unit>>

    fun load(): Boolean {
        if (tried) return available
        tried = true
        val core = dlopen("libgstreamer-1.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        val app = dlopen("libgstapp-1.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        val glib = dlopen("libglib-2.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        val gobject = dlopen("libgobject-2.0.so.0", RTLD_LAZY or RTLD_LOCAL) ?: return false
        fun <T : kotlinx.cinterop.CPointed> find(library: COpaquePointer, name: String): CPointer<T>? =
            dlsym(library, name)?.reinterpret()
        init = find(core, "gst_init") ?: return false
        elementFactoryMake = find(core, "gst_element_factory_make") ?: return false
        capsFromString = find(core, "gst_caps_from_string") ?: return false
        objectSetString = find(gobject, "g_object_set") ?: return false
        objectSetPointer = find(gobject, "g_object_set") ?: return false
        objectSetDouble = find(gobject, "g_object_set") ?: return false
        objectSetBool = find(gobject, "g_object_set") ?: return false
        setState = find(core, "gst_element_set_state") ?: return false
        queryPosition = find(core, "gst_element_query_position") ?: return false
        queryDuration = find(core, "gst_element_query_duration") ?: return false
        seekSimple = find(core, "gst_element_seek_simple") ?: return false
        seek = find(core, "gst_element_seek") ?: return false
        getBus = find(core, "gst_element_get_bus") ?: return false
        busPop = find(core, "gst_bus_pop") ?: return false
        messageUnref = find(core, "gst_message_unref") ?: return false
        objectUnref = find(core, "gst_object_unref") ?: return false
        parseError = find(core, "gst_message_parse_error") ?: return false
        appSinkTryPull = find(app, "gst_app_sink_try_pull_sample") ?: return false
        sampleGetBuffer = find(core, "gst_sample_get_buffer") ?: return false
        sampleGetCaps = find(core, "gst_sample_get_caps") ?: return false
        capsGetStructure = find(core, "gst_caps_get_structure") ?: return false
        structureGetInt = find(core, "gst_structure_get_int") ?: return false
        bufferExtractDup = find(core, "gst_buffer_extract_dup") ?: return false
        sampleUnref = find(core, "gst_sample_unref") ?: return false
        gFree = find(glib, "g_free") ?: return false
        errorFree = find(glib, "g_error_free") ?: return false
        init(null, null)
        available = true
        return true
    }

    // GstState
    const val STATE_NULL = 1
    const val STATE_PAUSED = 3
    const val STATE_PLAYING = 4

    // GstFormat
    const val FORMAT_TIME = 3

    // GstSeekFlags: FLUSH | ACCURATE
    const val SEEK_FLAGS = 1 or 2

    // GstMessageType bits, read from the message's own `type` field.
    const val MESSAGE_EOS = 1
    const val MESSAGE_ERROR = 2
    const val MESSAGE_BUFFERING = 32
    const val MESSAGE_STATE_CHANGED = 64
    const val MESSAGE_ASYNC_DONE = 1 shl 21
}

/**
 * One `playbin`, with an `appsink` as its video sink asking for RGBA. Frames are pulled
 * without waiting and copied into a Skia image.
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
    private var temporaryFile: String? = null
    private var width = 0
    private var height = 0

    init {
        memScoped {
            if (sink != null && playbin != null) {
                val caps = g.capsFromString("video/x-raw,format=RGBA".cstr.ptr)
                g.objectSetPointer(sink, "caps".cstr.ptr, caps, null)
                g.objectSetBool(sink, "max-buffers".cstr.ptr, 2, null)
                g.objectSetBool(sink, "drop".cstr.ptr, 1, null)
                g.objectSetPointer(playbin, "video-sink".cstr.ptr, sink, null)
            } else if (playbin != null && !video) {
                // Sound only: a fake video sink so a file with a picture does not open a window.
                val none = g.elementFactoryMake("fakesink".cstr.ptr, null)
                g.objectSetPointer(playbin, "video-sink".cstr.ptr, none, null)
            }
        }
    }

    override fun open(source: MediaSourceSpec) {
        if (playbin == null) {
            events.failed(MediaErrorCode.Unavailable, "GStreamer has no playbin element")
            return
        }
        val uri = when (source) {
            is MediaSourceSpec.Url -> source.url
            is MediaSourceSpec.Bytes -> "file://" + writeTemporary(source.bytes)
        }
        memScoped { g.objectSetString(playbin, "uri".cstr.ptr, uri.cstr.ptr, null) }
        g.setState(playbin, GStreamer.STATE_PAUSED)
    }

    private fun writeTemporary(bytes: ByteArray): String {
        val path = "/tmp/compose-rust-media-${getpid()}-${hashCode()}"
        val file = platform.posix.fopen(path, "wb")
        if (file != null) {
            bytes.usePinned { pinned ->
                platform.posix.fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), file)
            }
            platform.posix.fclose(file)
        }
        temporaryFile = path
        return path
    }

    override fun poll() {
        val bus = bus ?: return
        while (true) {
            val message = g.busPop(bus) ?: return
            // GstMessage starts with a GstMiniObject (64 bytes on 64-bit), then `type`.
            val type = message.reinterpret<IntVar>()[16]
            when {
                type and GStreamer.MESSAGE_ERROR != 0 -> {
                    val text = memScoped {
                        val error = alloc<kotlinx.cinterop.CPointerVar<ByteVar>>()
                        val debug = alloc<kotlinx.cinterop.CPointerVar<ByteVar>>()
                        g.parseError(message, error.ptr, debug.ptr)
                        // GError: domain u32, code i32, message char*.
                        val gerror = error.value
                        val said = gerror?.reinterpret<kotlinx.cinterop.CPointerVar<ByteVar>>()?.get(1)?.toKString()
                        gerror?.let { g.errorFree(it) }
                        debug.value?.let { g.gFree(it) }
                        said ?: "GStreamer could not play the media"
                    }
                    val code = when {
                        "resource" in text.lowercase() || "http" in text.lowercase() -> MediaErrorCode.Network
                        "codec" in text.lowercase() || "decoder" in text.lowercase() -> MediaErrorCode.Unsupported
                        else -> MediaErrorCode.Decode
                    }
                    events.failed(code, text)
                }
                type and GStreamer.MESSAGE_EOS != 0 -> if (looping) {
                    seek(0)
                } else {
                    playing = false
                    events.ended()
                }
                type and GStreamer.MESSAGE_ASYNC_DONE != 0 -> if (!ready) {
                    ready = true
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
        applyRate()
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

    private fun applyRate() {
        val playbin = playbin ?: return
        g.seek(playbin, rate, GStreamer.FORMAT_TIME, GStreamer.SEEK_FLAGS, 1, positionMs * 1_000_000L, 0, -1L)
    }

    override fun setMuted(muted: Boolean) {
        memScoped { playbin?.let { g.objectSetBool(it, "mute".cstr.ptr, if (muted) 1 else 0, null) } }
    }

    override fun setVolume(volume: Float) {
        memScoped { playbin?.let { g.objectSetDouble(it, "volume".cstr.ptr, volume.toDouble(), null) } }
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

    override fun frame(): ImageBitmap? {
        val sink = sink ?: return null
        val sample = g.appSinkTryPull(sink, 0L) ?: return null
        try {
            return memScoped {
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
                val data = alloc<kotlinx.cinterop.COpaquePointerVar>()
                val size = alloc<kotlinx.cinterop.ULongVar>()
                g.bufferExtractDup(g.sampleGetBuffer(sample), 0u, ULong.MAX_VALUE, data.ptr, size.ptr)
                val pointer = data.value ?: return@memScoped null
                val bytes = pointer.reinterpret<ByteVar>().readBytes(size.value.toInt())
                g.gFree(pointer)
                val rowBytes = if (height > 0) bytes.size / height else width * 4
                Image.makeRaster(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE), bytes, rowBytes)
                    .toComposeImageBitmap()
            }
        } finally {
            g.sampleUnref(sample)
        }
    }

    override fun release() {
        playbin?.let {
            g.setState(it, GStreamer.STATE_NULL)
            g.objectUnref(it)
        }
        bus?.let { g.objectUnref(it) }
        temporaryFile?.let { platform.posix.remove(it) }
        temporaryFile = null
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
