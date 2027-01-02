package dev.darkpyonix.composerust.ui.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.Image
import android.media.ImageReader
import android.media.MediaDataSource
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.darkpyonix.composerust.foundation.BitmapMediaFrame
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.MediaErrorCode

/**
 * What the playback needs of a platform player: MediaPlayer on a device, a stand-in in a
 * test. Every call is made on the UI thread, and the listener is called there too.
 */
interface AndroidPlayer {
    fun setListener(listener: AndroidPlayerListener)

    /** Points the player at [source]; throws what MediaPlayer throws for a source it refuses. */
    fun setSource(source: MediaSourceSpec)
    fun prepareAsync()
    fun start()
    fun pause()
    val isPlaying: Boolean
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Float)
    fun setLooping(looping: Boolean)
    val isLooping: Boolean
    fun setSpeed(rate: Float)
    val currentPositionMs: Int
    val durationMs: Int

    /** The newest decoded picture, or null when there is none newer. */
    fun frame(): ImageBitmap?

    /** Out of view nobody asks for a [frame]. */
    fun setInView(inView: Boolean) {}
    fun release()
}

interface AndroidPlayerListener {
    fun prepared()
    fun completed()
    fun error(what: Int, extra: Int)
    fun bufferingStarted()
    fun bufferingEnded()
    fun videoSize(width: Int, height: Int)
}

/**
 * The playback on Android: what MediaPlayer reports, turned into the renderer's states, and
 * the renderer's commands held until the player can take them. It names nothing of Android,
 * so the JVM tests drive it with a stand-in player.
 */
class AndroidPlaybackMachine(
    private val player: AndroidPlayer,
    private val events: MediaEngineEvents,
) : MediaEngine, AndroidPlayerListener {
    private var prepared = false
    private var playing = false
    private var rate = 1f
    private var volume = 1f
    private var muted = false

    init {
        player.setListener(this)
    }

    override fun open(source: MediaSourceSpec) {
        try {
            player.setSource(source)
            player.prepareAsync()
        } catch (failure: Exception) {
            events.failed(MediaErrorCode.Unsupported, failure.message ?: "MediaPlayer could not open the media")
        }
    }

    override fun prepared() {
        prepared = true
        events.ready()
    }

    override fun completed() {
        if (!player.isLooping) {
            playing = false
            events.ended()
        }
    }

    override fun error(what: Int, extra: Int) {
        val code = when (extra) {
            ERROR_IO, ERROR_TIMED_OUT -> MediaErrorCode.Network
            ERROR_UNSUPPORTED, ERROR_MALFORMED -> MediaErrorCode.Unsupported
            else -> MediaErrorCode.Decode
        }
        playing = false
        events.failed(code, "MediaPlayer error $what/$extra")
    }

    override fun bufferingStarted() = events.buffering()

    override fun bufferingEnded() {
        if (playing) events.playing()
    }

    override fun videoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) events.videoSize(width, height)
    }

    override fun play() {
        if (!prepared) return
        player.start()
        player.setSpeed(rate)
        playing = true
        events.playing()
    }

    override fun pause() {
        if (!prepared) return
        if (player.isPlaying) player.pause()
        if (playing) {
            playing = false
            events.paused()
        }
    }

    override fun seek(positionMs: Long) {
        if (prepared) player.seekTo(positionMs)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        player.setVolume(if (muted) 0f else volume)
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        if (!muted) player.setVolume(volume)
    }

    override fun setLooping(looping: Boolean) = player.setLooping(looping)

    override fun setRate(rate: Float) {
        this.rate = rate
        if (prepared && player.isPlaying) player.setSpeed(rate)
    }

    override val positionMs: Long get() = if (prepared) player.currentPositionMs.toLong() else 0L

    override val durationMs: Long
        get() = if (prepared) player.durationMs.toLong().takeIf { it > 0 } ?: -1L else -1L

    override fun frame(): MediaFrame? = player.frame()?.let(::BitmapMediaFrame)

    override fun setInView(inView: Boolean) = player.setInView(inView)

    override fun release() = player.release()

    private companion object {
        // MediaPlayer's `extra` codes, as android.media.MediaPlayer defines them.
        const val ERROR_IO = -1004
        const val ERROR_MALFORMED = -1007
        const val ERROR_UNSUPPORTED = -1010
        const val ERROR_TIMED_OUT = -110
    }
}

/**
 * MediaPlayer behind the renderer's media players on Android.
 *
 * A video decodes into an [ImageReader]'s surface in RGBA, and the newest image is copied
 * into a [Bitmap] drawn by Compose: the same CPU path every platform has, so the node's clip,
 * corners and transforms apply to the video as they do elsewhere.
 */
class MediaPlayerAndroidPlayer(private val context: Context, private val video: Boolean) : AndroidPlayer {
    private val main = Handler(Looper.getMainLooper())
    private val player = MediaPlayer()
    private var reader: ImageReader? = null
    private var bitmap: Bitmap? = null
    @Volatile private var fresh = false
    private var inView = true

    /** The newest picture that came out of view, for when the player is seen again. */
    private var kept: Image? = null

    init {
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(if (video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
    }

    override fun setListener(listener: AndroidPlayerListener) {
        player.setOnPreparedListener { listener.prepared() }
        player.setOnCompletionListener { listener.completed() }
        player.setOnErrorListener { _, what, extra ->
            listener.error(what, extra)
            true
        }
        player.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> listener.bufferingStarted()
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> listener.bufferingEnded()
            }
            false
        }
        player.setOnVideoSizeChangedListener { _, width, height ->
            if (width > 0 && height > 0) attachReader(width, height)
            listener.videoSize(width, height)
        }
    }

    private fun attachReader(width: Int, height: Int) {
        val current = reader
        if (current != null && current.width == width && current.height == height) return
        val made = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        made.setOnImageAvailableListener({ from ->
            if (from === reader) {
                if (inView) fresh = true else keepNewest(from)
            }
        }, main)
        player.setSurface(made.surface)
        kept?.close()
        kept = null
        current?.close()
        reader = made
    }

    override fun setSource(source: MediaSourceSpec) {
        when (source) {
            is MediaSourceSpec.Url -> player.setDataSource(context, android.net.Uri.parse(source.url))
            is MediaSourceSpec.Bytes -> player.setDataSource(BytesSource(source.bytes))
        }
        // A first surface before the size is known, so the decoder has somewhere to go.
        if (video) attachReader(16, 16)
    }

    override fun prepareAsync() = player.prepareAsync()
    override fun start() = player.start()
    override fun pause() = player.pause()
    override val isPlaying: Boolean get() = player.isPlaying
    override fun seekTo(positionMs: Long) = player.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST)
    override fun setVolume(volume: Float) = player.setVolume(volume, volume)
    override fun setLooping(looping: Boolean) { player.isLooping = looping }
    override val isLooping: Boolean get() = player.isLooping
    override fun setSpeed(rate: Float) { player.playbackParams = PlaybackParams().setSpeed(rate) }
    override val currentPositionMs: Int get() = player.currentPosition
    override val durationMs: Int get() = player.duration

    override fun frame(): ImageBitmap? {
        if (!fresh) return null
        fresh = false
        val image = reader?.acquireLatestImage()?.also { kept?.close() } ?: kept ?: return null
        kept = null
        try {
            val plane = image.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            val target = bitmap?.takeIf { it.width == rowPixels && it.height == image.height }
                ?: Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
            target.copyPixelsFromBuffer(plane.buffer)
            bitmap = target
            val visible = if (rowPixels == image.width) target else Bitmap.createBitmap(target, 0, 0, image.width, image.height)
            return visible.asImageBitmap()
        } finally {
            image.close()
        }
    }

    /**
     * The reader holds two pictures, and a decoder that finds no room for the next one waits.
     * With nobody asking for a picture, each is let go here as the next one comes.
     */
    override fun setInView(inView: Boolean) {
        this.inView = inView
        if (!inView && fresh) reader?.let(::keepNewest)
    }

    private fun keepNewest(from: ImageReader) {
        val newest = from.acquireLatestImage() ?: return
        kept?.close()
        kept = newest
        fresh = true
    }

    override fun release() {
        player.release()
        kept?.close()
        kept = null
        reader?.close()
        reader = null
    }

    private class BytesSource(private val bytes: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(size.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, count)
            return count
        }

        override fun getSize(): Long = bytes.size.toLong()
        override fun close() {}
    }
}

/**
 * The system's media controls on Android: a [MediaSession], which the notification shade,
 * the lock screen, headset buttons and Bluetooth controls all speak to.
 */
class AndroidMediaSystem(private val context: Context) : MediaSystemControls {
    private var session: MediaSession? = null
    private var owner: MediaSystemCommands? = null

    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        val made = session ?: MediaSession(context, "compose-rust").also { session = it }
        made.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { owner?.play() }
            override fun onPause() { owner?.pause() }
            override fun onSeekTo(pos: Long) { owner?.seek(pos) }
            override fun onFastForward() { owner?.skipBy(15_000) }
            override fun onRewind() { owner?.skipBy(-15_000) }
        })
        made.isActive = true
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {
        val session = session ?: return
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs.coerceAtLeast(-1L))
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND,
                )
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, positionMs, if (playing) rate else 0f)
                .build(),
        )
    }

    override fun release(commands: MediaSystemCommands) {
        if (owner !== commands) return
        owner = null
        session?.isActive = false
        session?.release()
        session = null
    }

    /**
     * Android keeps a process playing in the background through a foreground service of the
     * media playback type, which the application declares: [MediaPlaybackService] in its
     * manifest, with the FOREGROUND_SERVICE_MEDIA_PLAYBACK permission.
     */
    override fun backgroundAllowed(): Boolean = try {
        context.packageManager.getServiceInfo(ComponentName(context, MediaPlaybackService::class.java), 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    override fun keepAlive(playing: Boolean) {
        if (!backgroundAllowed()) return
        val intent = Intent(context, MediaPlaybackService::class.java)
        if (playing) {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        } else {
            context.stopService(intent)
        }
    }
}

/**
 * Keeps the process alive while a player that asked for background playback plays. The
 * application declares it in its manifest to allow that; without the declaration the
 * player pauses in the background and reports NotAllowed.
 */
class MediaPlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private companion object {
        const val CHANNEL = "compose-rust-playback"
        const val NOTIFICATION_ID = 0x4d45
    }
}

object AndroidMedia {
    /** Installs MediaPlayer and the media session, once. Called by the generated Activity. */
    fun install(context: Context) {
        if (MediaPlatform.engines != null) return
        val app = context.applicationContext
        MediaPlatform.engines = MediaEngineFactory { video, events -> AndroidPlaybackMachine(MediaPlayerAndroidPlayer(app, video), events) }
        MediaPlatform.system = AndroidMediaSystem(app)
    }
}
