package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.shape.CircleShape
import dev.darkpyonix.composerust.design.LocalDesignTheme
import dev.darkpyonix.composerust.ui.pressSurface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.fontSize
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import dev.darkpyonix.composerust.protocol.MediaOp
import dev.darkpyonix.composerust.protocol.MediaState
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.intProp
import dev.darkpyonix.composerust.ui.role as nodeRole
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.MEDIA_ASSET_LIMIT_BYTES
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.largePicture
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

/** What a player opens: a URL the platform fetches, or bytes the Host registered. */
sealed interface MediaSourceSpec {
    class Url(val url: String) : MediaSourceSpec
    class Bytes(val bytes: ByteArray) : MediaSourceSpec
}

/**
 * What a platform's player tells the playback it belongs to. Called on the UI thread; an
 * engine whose platform answers elsewhere moves the call there first.
 */
interface MediaEngineEvents {
    /** The engine knows the length (or that there is none) and can play. */
    fun ready()

    /** The engine is playing, after `play` or because the platform resumed it. */
    fun playing()

    /** The engine paused, after `pause` or because the platform paused it. */
    fun paused()

    /** The engine reached the end and did not loop. */
    fun ended()

    /** The engine is waiting for data. */
    fun buffering()

    /** The engine failed. Nothing more comes from it. */
    fun failed(code: MediaErrorCode, message: String)

    /** The video's own size became known or changed. */
    fun videoSize(width: Int, height: Int)
}

/**
 * One platform player. Every call is made on the UI thread.
 *
 * Frames come by asking: the playback calls [frame] once per drawn frame while it plays,
 * and the engine answers the newest picture the platform decoded, copied into an
 * [ImageBitmap], or null when there is nothing newer than the last one. The copy is the
 * one cost the CPU path has; it is measured against the frame budget.
 */
interface MediaEngine {
    fun open(source: MediaSourceSpec)
    fun play()
    fun pause()
    fun seek(positionMs: Long)
    fun setMuted(muted: Boolean)
    fun setVolume(volume: Float)
    fun setLooping(looping: Boolean)
    fun setRate(rate: Float)

    /** Where the player is, in milliseconds. */
    val positionMs: Long

    /** How long the media is, or -1 when the engine does not know. */
    val durationMs: Long

    /** The newest decoded picture, or null when there is none newer. Audio answers null. */
    fun frame(): MediaFrame?

    fun release()

    /**
     * Reads what the platform said since the last call, for an engine whose platform reports
     * by being asked rather than by calling back. Called about ten times a second while the
     * player is open, whatever its state.
     */
    fun poll() {}

    /**
     * Whether anybody can see the player. Out of view [frame] is not called, while the media
     * plays on to its end. An engine whose platform stops when its pictures are not taken
     * lets them go by itself then, and keeps the newest for when the player is seen again.
     */
    fun setInView(inView: Boolean) {}
}

/** Makes a platform's players. */
fun interface MediaEngineFactory {
    /**
     * A player for video when [video] is true, otherwise for sound only. Null when this
     * platform cannot make one (Linux without GStreamer, for example); the node then draws
     * its fallback content and reports `Unavailable`.
     */
    fun create(video: Boolean, events: MediaEngineEvents): MediaEngine?
}

/** What the system's media keys and now playing display can ask a player to do. */
interface MediaSystemCommands {
    fun play()
    fun pause()
    fun toggle()
    fun seek(positionMs: Long)
    fun skipBy(deltaMs: Long)
}

/**
 * The system's media keys and now playing display: MPNowPlayingInfoCenter and
 * MPRemoteCommandCenter on Apple platforms, MediaSession on Android, the system media
 * transport controls on Windows, MPRIS on Linux, `navigator.mediaSession` on the web.
 *
 * One player owns it at a time: the one that most recently started playing.
 */
interface MediaSystemControls {
    /** [commands] now owns the keys; [title] is what the display shows. */
    fun claim(commands: MediaSystemCommands, title: String, video: Boolean)

    /** Says what the owner is doing now. */
    fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float)

    /** The owner went away; the display is cleared. */
    fun release(commands: MediaSystemCommands)

    /**
     * Whether this application may keep playing in the background. iOS and Android ask
     * the application to declare it; elsewhere it is always allowed.
     */
    fun backgroundAllowed(): Boolean = true

    /** Called with true when a player that asked to play in the background starts. */
    fun keepAlive(playing: Boolean) {}
}

/**
 * The renderer's media: the factory a platform installs at start, the system controls,
 * and whether the application is in the background.
 */
object MediaPlatform {
    /** Installed by each platform's renderer before the first frame; null means none. */
    var engines: MediaEngineFactory? = null

    /** Installed where the platform has media keys and a now playing display. */
    var system: MediaSystemControls? = null

    private val players = mutableListOf<MediaPlayback>()
    private var owner: MediaPlayback? = null

    /** True while the application is in the background. */
    var inBackground: Boolean = false
        private set

    internal fun register(playback: MediaPlayback) {
        players += playback
    }

    internal fun unregister(playback: MediaPlayback) {
        players -= playback
        if (owner === playback) {
            system?.release(playback.commands)
            system?.keepAlive(false)
            owner = null
        }
    }

    internal fun started(playback: MediaPlayback) {
        if (owner !== playback) {
            owner?.let { system?.release(it.commands) }
            owner = playback
            system?.claim(playback.commands, playback.title, playback.video)
        }
        report(playback)
    }

    internal fun report(playback: MediaPlayback) {
        if (owner !== playback) return
        system?.update(
            playback.title,
            playback.state == MediaState.Playing,
            playback.knownPosition,
            playback.durationMs,
            playback.rate,
        )
        system?.keepAlive(playback.state == MediaState.Playing && playback.background)
    }

    /** The application went to the background: players that did not ask to keep playing pause. */
    fun enteredBackground() {
        inBackground = true
        for (player in players.toList()) player.enteredBackground()
    }

    fun enteredForeground() {
        inBackground = false
    }

    /** The owner of the media keys, for a test. */
    internal val currentOwner: MediaPlayback? get() = owner
}

/**
 * One player's playback, kept on its node so that a node moved to another parent goes on
 * playing. The engine is made when the node first composes and released with the node.
 */
class MediaPlayback internal constructor(
    private val node: Node,
    internal val video: Boolean,
    private val dispatcher: EventDispatcher,
    private val factory: MediaEngineFactory?,
) {
    var state by mutableStateOf(MediaState.Loading)
        private set
    var durationMs by mutableLongStateOf(-1L)
        private set

    /** Where the controls stand. Out of view nothing draws them, so it stays where it was. */
    var positionMs by mutableLongStateOf(0L)
        private set
    var frame by mutableStateOf<MediaFrame?>(null)
        private set
    var videoWidth by mutableIntStateOf(0)
        private set
    var videoHeight by mutableIntStateOf(0)
        private set

    /** Whether the player is muted now, by the Host or by the mute button. */
    var muted by mutableStateOf(false)
        private set
    private var appliedMutedProp: Boolean? = null

    /** True when no engine could be made, or it failed: the fallback content is drawn. */
    var unavailable by mutableStateOf(false)
        private set

    /** Whether the player can be seen anywhere. False until it is laid out. */
    var inView by mutableStateOf(false)
        private set

    /** The places the node is drawn in, and whether each can be seen. */
    private val places = HashMap<Any, Boolean>()

    /** Whether the open source has played, after which a picture takes the poster's place. */
    private var hasPlayed = false

    private var engine: MediaEngine? = null
    private var openedSource: String? = null
    private var wantPlaying = false
    // A player starts out not playing, so a first `playing = false` changes nothing.
    private var appliedPlayingProp = false
    internal var rate = 1f
        private set
    internal var title = ""
        private set
    internal var background = false
        private set
    private var looping = false
    private var released = false

    /** A picture of the open source could not be read, so no more are asked for. */
    private var picturesBroken = false

    internal val commands = object : MediaSystemCommands {
        override fun play() = userPlay()
        override fun pause() = userPause()
        override fun toggle() = if (state == MediaState.Playing) userPause() else userPlay()
        override fun seek(positionMs: Long) = seekTo(positionMs)
        override fun skipBy(deltaMs: Long) = seekTo(currentPosition() + deltaMs)
    }

    private val events = object : MediaEngineEvents {
        override fun ready() {
            refreshDuration()
            if (state == MediaState.Loading) changeState(MediaState.Ready)
            if (wantPlaying) engine?.play()
        }

        override fun playing() {
            hasPlayed = true
            changeState(MediaState.Playing)
        }

        override fun paused() {
            if (state != MediaState.Ended && state != MediaState.Error) changeState(MediaState.Paused)
        }

        override fun ended() {
            wantPlaying = false
            positionMs = durationMs.coerceAtLeast(0L)
            changeState(MediaState.Ended)
        }

        override fun buffering() {
            if (state != MediaState.Playing) changeState(MediaState.Loading)
        }

        override fun failed(code: MediaErrorCode, message: String) = fail(code, message)

        override fun videoSize(width: Int, height: Int) {
            videoWidth = width
            videoHeight = height
        }
    }

    init {
        MediaPlatform.register(this)
    }

    /** Opens [source] if it is not the one already open. */
    internal fun open(source: MediaSourceSpec?, key: String?) {
        if (key == openedSource) return
        openedSource = key
        frame = null
        picturesBroken = false
        hasPlayed = false
        engine?.release()
        engine = null
        durationMs = -1L
        positionMs = 0L
        unavailable = false
        if (source == null) {
            changeState(MediaState.Loading)
            return
        }
        val made = factory?.create(video, events)
        if (made == null) {
            fail(MediaErrorCode.Unavailable, "this platform has no media player")
            return
        }
        engine = made
        changeState(MediaState.Loading)
        made.setLooping(looping)
        made.setRate(rate)
        made.setInView(inView)
        made.open(source)
    }

    /** Follows the properties the Host set. */
    internal fun follow(
        playing: Boolean,
        muted: Boolean,
        volume: Float,
        looping: Boolean,
        rate: Float,
        title: String,
        background: Boolean,
    ) {
        val engine = engine
        this.looping = looping
        this.title = title
        this.background = background
        if (this.rate != rate) this.rate = rate
        // The mute button and the Host's `muted` both move it; the Host's only when it changes.
        if (appliedMutedProp != muted) {
            appliedMutedProp = muted
            this.muted = muted
        }
        engine?.setMuted(this.muted)
        engine?.setVolume(volume.coerceIn(0f, 1f))
        engine?.setLooping(looping)
        engine?.setRate(rate)
        // Only a change of the property moves the player, so a user's pause is not undone
        // by the next batch that happens to carry the same `playing`.
        if (appliedPlayingProp != playing) {
            appliedPlayingProp = playing
            if (playing) userPlay() else userPause()
        }
        MediaPlatform.report(this)
    }

    /** Carries out the commands queued on the node, oldest first. */
    internal fun runCommands(queue: ArrayDeque<Mutation.MediaAction>) {
        while (queue.isNotEmpty()) {
            val command = queue.removeFirst()
            when (command.op) {
                MediaOp.Play -> userPlay()
                MediaOp.Pause -> userPause()
                MediaOp.Seek -> seekTo(command.positionMs)
                MediaOp.SeekBy -> seekTo(currentPosition() + command.positionMs)
            }
        }
    }

    internal fun userPlay() {
        if (MediaPlatform.inBackground && !background) return
        wantPlaying = true
        val engine = engine ?: return
        if (state == MediaState.Ended) engine.seek(0L)
        if (state != MediaState.Loading) engine.play()
        MediaPlatform.started(this)
    }

    internal fun userMute(muted: Boolean) {
        this.muted = muted
        engine?.setMuted(muted)
    }

    internal fun userPause() {
        wantPlaying = false
        engine?.pause()
    }

    internal fun seekTo(target: Long) {
        val end = if (durationMs >= 0) durationMs else Long.MAX_VALUE
        val clamped = target.coerceIn(0L, end)
        engine?.seek(clamped)
        positionMs = clamped
        if (state == MediaState.Ended && clamped < end) changeState(MediaState.Paused)
        MediaPlatform.report(this)
    }

    internal fun currentPosition(): Long = engine?.positionMs ?: positionMs

    /** [positionMs] where it is kept up to date, which is in view, and the engine's own elsewhere. */
    internal val knownPosition: Long get() = if (inView) positionMs else currentPosition()

    /** Says whether the player can be seen where [place] draws it, or, with null, that it is gone. */
    internal fun seenIn(place: Any, visible: Boolean?) {
        if (visible == null) places.remove(place) else places[place] = visible
        val seen = places.values.any { it }
        if (seen == inView) return
        inView = seen
        engine?.setInView(seen)
        if (seen) positionMs = currentPosition()
    }

    /** One drawn frame's work: the newest picture and the position, read without allocating. */
    internal fun onFrame() {
        val engine = engine ?: return
        takePicture(engine)
        positionMs = engine.positionMs
    }

    internal fun poll() {
        val engine = engine ?: return
        engine.poll()
        // A picture can come after the player stopped: the last one before a pause, where the
        // platform hands pictures over late, or the one a seek moved to. Before the first
        // picture there is the poster, which stays until the player plays.
        if (inView && state != MediaState.Playing && hasPlayed) takePicture(engine)
    }

    /**
     * Takes the newest picture. One that cannot be read is this video's error, and the last
     * picture stays: let out of the frame callback it runs in, it would end the application.
     */
    private fun takePicture(engine: MediaEngine) {
        if (picturesBroken) return
        try {
            engine.frame()?.let { frame = it }
        } catch (unreadable: Throwable) {
            picturesBroken = true
            fail(MediaErrorCode.Decode, "a picture of the video could not be read: ${unreadable.message ?: "unreadable"}")
            engine.pause()
        }
    }

    /** Sends the position report, at the interval the Host chose. */
    internal fun reportPosition() {
        val handler = node.handler(PropertyKind.OnMediaStateChanged) ?: return
        val now = currentPosition()
        // Out of view the Host is told all the same, and the controls are not composed again.
        if (inView) positionMs = now
        dispatcher.dispatch(HostEvent.MediaPosition(node.id, handler, state, durationMs, now))
        MediaPlatform.report(this)
    }

    internal fun enteredBackground() {
        if (state != MediaState.Playing) return
        if (background && MediaPlatform.system?.backgroundAllowed() != false) return
        userPause()
        if (background) {
            fail(MediaErrorCode.NotAllowed, "the application does not declare background audio")
        }
    }

    fun release() {
        if (released) return
        released = true
        // An engine may let its pictures go with itself, so none is left to draw.
        frame = null
        engine?.release()
        engine = null
        MediaPlatform.unregister(this)
    }

    internal fun refuse(message: String) = fail(MediaErrorCode.Unsupported, message)

    private fun refreshDuration() {
        durationMs = engine?.durationMs ?: -1L
    }

    private fun changeState(next: MediaState) {
        if (state == next) return
        state = next
        positionMs = currentPosition()
        if (next != MediaState.Loading) refreshDuration()
        val handler = node.handler(PropertyKind.OnMediaStateChanged)
        if (handler != null) {
            dispatcher.dispatch(HostEvent.MediaStateChanged(node.id, handler, next, durationMs, positionMs))
        }
        MediaPlatform.report(this)
    }

    private fun fail(code: MediaErrorCode, message: String) {
        wantPlaying = false
        if (code == MediaErrorCode.Unavailable) unavailable = true
        changeState(MediaState.Error)
        val handler = node.handler(PropertyKind.OnMediaError) ?: return
        dispatcher.dispatch(HostEvent.MediaError(node.id, handler, code, message))
    }
}

/** How often the position is reported: the Host's interval, at least 100 ms, or never. */
internal fun mediaReportInterval(node: Node): Long? {
    val raw = (node.props[PropertyKind.MediaPositionIntervalMs]
        as? dev.darkpyonix.composerust.protocol.PropertyValue.Integer)?.value ?: 1000L
    if (raw == 0L) return null
    return max(raw, 100L)
}

/** What the node says to open, and a key that changes exactly when the source does. */
internal fun mediaSource(node: Node, table: NodeTable): Pair<MediaSourceSpec?, String?> {
    val url = node.text(PropertyKind.MediaUrl)
    if (url.isNotEmpty()) return MediaSourceSpec.Url(url) to "url:$url"
    val assetId = node.intProp(PropertyKind.MediaAsset)?.toInt() ?: return null to null
    val asset = table.assets.asset(assetId) as? Asset.Bytes
    if (asset == null || asset.bytes.size > MEDIA_ASSET_LIMIT_BYTES) return null to "bad-asset:$assetId"
    return MediaSourceSpec.Bytes(asset.bytes) to "asset:$assetId"
}

/**
 * A `VideoPlayer` or an `AudioPlayer`.
 *
 * The platform decodes; this draws. A video's frames are copied into an [ImageBitmap] and
 * drawn into the node like a picture, so the node's clip, corners, alpha and transforms
 * apply and whatever is laid over it draws over it. The controls are the design system's
 * slider and buttons drawn here; nothing crosses the boundary while a frame is drawn, and
 * the position goes to the Host only at the interval it chose.
 */
@Composable
internal fun HostMediaPlayer(
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    video: Boolean,
    fallback: @Composable () -> Unit,
) {
    val playback = remember(node) {
        node.media ?: MediaPlayback(node, video, dispatcher, MediaPlatform.engines).also { node.media = it }
    }

    val (source, key) = mediaSource(node, table)
    val badAsset = key != null && key.startsWith("bad-asset:")
    // Opening is idempotent per source, so a recomposition that keeps the source keeps
    // the player; a bad asset (registered later as something other than bytes, or too
    // large) opens nothing and is reported once.
    playback.open(if (badAsset) null else source, key)
    if (badAsset) {
        LaunchedEffect(key) { playback.refuse("the asset is not bytes a player can keep") }
    }

    val playing = node.flag(PropertyKind.MediaPlaying, default = false)
    val muted = node.flag(PropertyKind.MediaMuted, default = false)
    val volume = node.number(PropertyKind.MediaVolume) ?: 1f
    val looping = node.flag(PropertyKind.MediaLooping, default = false)
    val rate = (node.number(PropertyKind.MediaRate) ?: 1f).coerceIn(0.5f, 2f)
    // What the now playing display shows: the description, or the last part of the URL's path.
    val title = node.text(PropertyKind.MediaDescription).ifEmpty {
        node.text(PropertyKind.MediaUrl).substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
    }
    val background = node.flag(PropertyKind.MediaBackground, default = false)
    playback.follow(playing, muted, volume, looping, rate, title, background)

    val revision = node.mediaCommandRevision
    LaunchedEffect(node, revision) { node.mediaCommands?.let(playback::runCommands) }

    val interval = mediaReportInterval(node)
    val state = playback.state
    LaunchedEffect(node, state == MediaState.Playing, interval) {
        if (state != MediaState.Playing || interval == null) return@LaunchedEffect
        while (true) {
            delay(interval)
            playback.reportPosition()
        }
    }
    // Waiting for a frame keeps the window drawing, so a player out of view does not wait for
    // one: the platform plays on, and the poll below hears what it says.
    val inView = playback.inView
    LaunchedEffect(node, state == MediaState.Playing, inView) {
        if (state != MediaState.Playing || !inView) return@LaunchedEffect
        while (true) withFrameNanos { playback.onFrame() }
    }
    val place = remember(playback) { Any() }
    DisposableEffect(playback, place) { onDispose { playback.seenIn(place, null) } }
    LaunchedEffect(node) {
        while (true) {
            delay(MEDIA_POLL_MS)
            playback.poll()
        }
    }

    if (playback.unavailable) {
        Box(modifier) { fallback() }
        return
    }

    val controls = node.flag(PropertyKind.MediaControls, default = true)
    val watched = modifier.onGloballyPositioned { coordinates ->
        // What the scrolling and clipping around the node leave of it.
        val bounds = coordinates.boundsInWindow()
        playback.seenIn(place, bounds.width > 0f && bounds.height > 0f)
    }
    if (video) {
        VideoSurface(node, playback, watched, table, theme, controls)
    } else {
        AudioRow(playback, watched, theme, controls, title)
    }
}

@Composable
private fun VideoSurface(
    node: Node,
    playback: MediaPlayback,
    modifier: Modifier,
    table: NodeTable,
    theme: ResolvedTheme,
    controls: Boolean,
) {
    val ratio = if (playback.videoWidth > 0 && playback.videoHeight > 0) {
        playback.videoWidth.toFloat() / playback.videoHeight
    } else {
        16f / 9f
    }
    val fit = node.nodeRole(PropertyKind.ContentScale, ContentScale.entries.toTypedArray()) ?: ContentScale.Fit
    val poster = node.intProp(PropertyKind.VideoPoster)?.toInt()
        ?.let { table.assets.asset(it) as? Asset.Raster }
    val surface = theme.color(ColorRole.SurfaceContainer).copy(alpha = 1f)
    var shownAt by remember { mutableLongStateOf(0L) }
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(shownAt, playback.state == MediaState.Playing) {
        visible = true
        if (playback.state == MediaState.Playing) {
            delay(CONTROLS_HIDE_MS)
            visible = false
        }
    }
    Box(
        modifier
            .videoAspectRatio(ratio)
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        shownAt += 1
                    }
                }
            }
            .semantics {
                role = Role.Image
                val title = node.text(PropertyKind.MediaDescription)
                if (title.isNotEmpty()) contentDescription = title
                stateDescription = playback.state.name
            },
    ) {
        val posterPixels = poster?.drawn
        val posterFrame = remember(posterPixels) { posterPixels?.let(::BitmapMediaFrame) }
        val picture = playback.frame ?: posterFrame
        // A film that plays has no use for its poster's pixels, so they are not read then.
        Canvas(Modifier.fillMaxSize().largePicture(poster.takeIf { playback.frame == null }, fit)) {
            if (picture == null) {
                drawRect(surface)
            } else {
                drawVideoFrame(picture, fit)
            }
        }
        if (controls && visible) {
            Controls(
                playback,
                theme,
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                onVideo = true,
            )
        }
    }
}

@Composable
private fun AudioRow(
    playback: MediaPlayback,
    modifier: Modifier,
    theme: ResolvedTheme,
    controls: Boolean,
    title: String,
) {
    Box(
        modifier.semantics {
            if (title.isNotEmpty()) contentDescription = title
            stateDescription = playback.state.name
        },
    ) {
        if (controls) {
            Controls(playback, theme, Modifier.fillMaxWidth(), onVideo = false, title = title)
        } else if (title.isNotEmpty()) {
            BasicText(title, style = textStyle(theme, theme.color(ColorRole.OnSurface)))
        }
    }
}

@Composable
private fun Controls(
    playback: MediaPlayback,
    theme: ResolvedTheme,
    modifier: Modifier,
    onVideo: Boolean,
    title: String = "",
) {
    val ink = if (onVideo) Color.White else theme.color(ColorRole.OnSurface)
    val isPlaying = playback.state == MediaState.Playing
    val muted = playback.muted
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GlyphButton(
            label = if (isPlaying) "Pause" else "Play",
            ink = ink,
            onClick = { if (isPlaying) playback.userPause() else playback.userPlay() },
        ) { if (isPlaying) drawPauseGlyph(it) else drawPlayGlyph(it) }
        if (!onVideo && title.isNotEmpty()) {
            BasicText(title, Modifier.widthIn(max = 200.dp), style = textStyle(theme, ink), maxLines = 1)
        }
        val duration = playback.durationMs
        val known = duration > 0
        Box(Modifier.weight(1f)) {
            theme.rules.controlWidgets.Slider(
                value = if (known) playback.positionMs.coerceIn(0L, duration).toFloat() else 0f,
                range = 0f..(if (known) duration.toFloat() else 1f),
                steps = 0,
                enabled = known,
                named = null,
                onChange = { playback.seekTo(it.roundToInt().toLong()) },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Position" },
                theme = theme,
            )
        }
        BasicText(
            formatMediaTime(playback.positionMs) + if (known) " / " + formatMediaTime(duration) else "",
            style = textStyle(theme, ink),
            maxLines = 1,
        )
        GlyphButton(label = if (muted) "Unmute" else "Mute", ink = ink, onClick = {
            playback.userMute(!muted)
        }) { drawSpeakerGlyph(it, muted) }
    }
}

@Composable
private fun GlyphButton(label: String, ink: Color, onClick: () -> Unit, glyph: DrawScope.(Color) -> Unit) {
    Canvas(
        Modifier
            .size(32.dp)
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .pressSurface(LocalDesignTheme.current, CircleShape, ink = ink, onClick = onClick),
    ) { glyph(ink) }
}

private fun textStyle(theme: ResolvedTheme, color: Color): TextStyle =
    TextStyle(color = color, fontSize = theme.type(TypeRole.Caption).fontSize)

private fun DrawScope.drawPlayGlyph(ink: Color) {
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(w * 0.32f, h * 0.22f)
        lineTo(w * 0.78f, h * 0.5f)
        lineTo(w * 0.32f, h * 0.78f)
        close()
    }
    drawPath(path, ink)
}

private fun DrawScope.drawPauseGlyph(ink: Color) {
    val w = size.width
    val h = size.height
    drawRect(ink, Offset(w * 0.28f, h * 0.22f), Size(w * 0.14f, h * 0.56f))
    drawRect(ink, Offset(w * 0.58f, h * 0.22f), Size(w * 0.14f, h * 0.56f))
}

private fun DrawScope.drawSpeakerGlyph(ink: Color, muted: Boolean) {
    val w = size.width
    val h = size.height
    val body = Path().apply {
        moveTo(w * 0.18f, h * 0.4f)
        lineTo(w * 0.32f, h * 0.4f)
        lineTo(w * 0.5f, h * 0.24f)
        lineTo(w * 0.5f, h * 0.76f)
        lineTo(w * 0.32f, h * 0.6f)
        lineTo(w * 0.18f, h * 0.6f)
        close()
    }
    drawPath(body, ink)
    val stroke = Stroke(width = w * 0.06f)
    if (muted) {
        drawLine(ink, Offset(w * 0.6f, h * 0.38f), Offset(w * 0.82f, h * 0.62f), stroke.width)
        drawLine(ink, Offset(w * 0.82f, h * 0.38f), Offset(w * 0.6f, h * 0.62f), stroke.width)
    } else {
        drawArc(ink, -45f, 90f, false, Offset(w * 0.42f, h * 0.32f), Size(w * 0.3f, h * 0.36f), style = stroke)
    }
}

/**
 * A decoded picture, which the node draws.
 *
 * Not an `ImageBitmap`: making one copies the picture into a bitmap, and a 1080p picture is
 * eight megabytes thirty times a second. An engine whose platform hands the picture over as
 * memory it can lend gives a frame that draws from that memory; the others wrap the bitmap
 * they already have in a [BitmapMediaFrame].
 */
interface MediaFrame {
    val width: Int
    val height: Int

    /** Draws the whole picture into the rectangle at [dstOffset] of [dstSize]. */
    fun DrawScope.draw(dstOffset: IntOffset, dstSize: IntSize)

    /** The picture as a bitmap of its own. A copy: for a reader that needs the pixels. */
    fun toImageBitmap(): ImageBitmap
}

/** A frame that is a bitmap already. */
class BitmapMediaFrame(private val bitmap: ImageBitmap) : MediaFrame {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height

    override fun DrawScope.draw(dstOffset: IntOffset, dstSize: IntSize) {
        drawImage(
            bitmap,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(bitmap.width, bitmap.height),
            dstOffset = dstOffset,
            dstSize = dstSize,
        )
    }

    override fun toImageBitmap(): ImageBitmap = bitmap
}

/**
 * The video's own shape for a player the screen leaves free to choose its size, the box the
 * screen gave it when that box is fixed on both sides. `aspectRatio` alone would shrink a
 * fixed box to the video's shape, so `Crop` and `Fit` would place the picture the same way.
 */
private fun Modifier.videoAspectRatio(ratio: Float): Modifier = layout { measurable, constraints ->
    val inner = if (constraints.hasFixedWidth && constraints.hasFixedHeight) {
        constraints
    } else {
        val width = when {
            constraints.hasFixedWidth || constraints.hasBoundedWidth -> constraints.maxWidth
            constraints.hasBoundedHeight -> (constraints.maxHeight * ratio).roundToInt()
            else -> constraints.minWidth
        }
        val height = constraints.constrainHeight((width / ratio).roundToInt())
        Constraints.fixed(constraints.constrainWidth((height * ratio).roundToInt()), height)
    }
    val placeable = measurable.measure(inner)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** Draws a frame placed the way an `Image` places its picture. */
internal fun DrawScope.drawVideoFrame(picture: MediaFrame, fit: ContentScale) {
    val box = size
    val pw = picture.width.toFloat()
    val ph = picture.height.toFloat()
    if (pw <= 0f || ph <= 0f) return
    var sx = box.width / pw
    var sy = box.height / ph
    when (fit) {
        ContentScale.Fit -> { val f = minOf(sx, sy); sx = f; sy = f }
        ContentScale.Crop -> { val f = maxOf(sx, sy); sx = f; sy = f }
        ContentScale.FillBounds -> {}
    }
    val dw = (pw * sx).roundToInt()
    val dh = (ph * sy).roundToInt()
    with(picture) {
        draw(
            dstOffset = IntOffset(((box.width - dw) / 2f).roundToInt(), ((box.height - dh) / 2f).roundToInt()),
            dstSize = IntSize(dw, dh),
        )
    }
}

/** `m:ss`, or `h:mm:ss` from an hour on. */
internal fun formatMediaTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    val ss = s.toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$ss" else "$m:$ss"
}

/** How often an engine that is asked rather than calling back is asked. */
internal const val MEDIA_POLL_MS = 100L

/** How long the controls stay after the last pointer while a video plays. */
internal const val CONTROLS_HIDE_MS = 3000L
