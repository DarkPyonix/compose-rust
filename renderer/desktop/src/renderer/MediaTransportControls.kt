package dev.darkpyonix.composerust.foundation

/**
 * The calls of the Windows media transport controls in the Compose fork's
 * `windows-shared/c/win32_media_controls.c` (`dxc_media_controls_*`). The Kotlin/Native
 * renderer and the native image reach the same C by different means, and a test stands in
 * for both, so the logic over them is written once in [MediaTransportControls].
 */
interface MediaTransportCalls {
    /** Attaches to the shown window. False while there is none yet; asked again later. */
    fun start(): Boolean

    /** What plays now. A [durationMs] of 0 or less is a stream that cannot be sought. */
    fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Double)

    /** Turns the controls off and clears the flyout. */
    fun clear()

    /** Hands every waiting press, oldest first, to [onPress] as its kind and value. */
    fun drain(onPress: (kind: Int, value: Long) -> Unit)
}

/**
 * The media keys and the Now Playing flyout on Windows, over [MediaTransportCalls].
 *
 * The controls attach to the application's window, and a window that is not shown yet is not
 * found, so attaching is tried again on every [poll] and when a window is shown, until it
 * works. What the owner said before then is kept and given once it does. Presses arrive on a
 * queue the C fills from the system's threads; [poll] takes them on the UI thread.
 */
class MediaTransportControls(private val calls: MediaTransportCalls) : MediaSystemControls {
    private var started = false
    private var owner: MediaSystemCommands? = null
    private var now: NowPlaying? = null

    private class NowPlaying(
        val title: String,
        val playing: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val rate: Double,
    )

    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        // The previous owner's title is not this one's; the update that follows says it.
        now = null
        attach()
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {
        now = NowPlaying(title, playing, positionMs, durationMs, rate.toDouble())
        if (attach()) send()
    }

    override fun release(commands: MediaSystemCommands) {
        if (owner !== commands) return
        owner = null
        now = null
        if (started) calls.clear()
    }

    /** Attaches if it has not yet, then hands the presses that arrived to the owner. */
    fun poll() {
        attach()
        if (!started) return
        calls.drain { kind, value -> press(kind, value) }
    }

    /** A window was shown: the one the controls could not find before may be there now. */
    fun windowShown() = poll()

    /** Whether the controls are attached to a window, for a test. */
    val attached: Boolean get() = started

    private fun attach(): Boolean {
        if (started) return true
        if (owner == null || !calls.start()) return false
        started = true
        // What the owner said while there was no window to say it to.
        send()
        return true
    }

    private fun send() {
        val now = now ?: return
        calls.update(now.title, now.playing, now.positionMs, now.durationMs, now.rate)
    }

    private fun press(kind: Int, value: Long) {
        val commands = owner ?: return
        when (kind) {
            PRESS_PLAY -> commands.play()
            PRESS_PAUSE -> commands.pause()
            PRESS_TOGGLE -> commands.toggle()
            PRESS_SEEK -> commands.seek(value.coerceAtLeast(0L))
            PRESS_SKIP -> commands.skipBy(value)
        }
    }

    companion object {
        // The press kinds `dxc_media_controls_next_event` answers with. Windows sends no
        // toggle: it turns its play/pause key into play or pause by the status last given.
        const val PRESS_PLAY = 1
        const val PRESS_PAUSE = 2
        const val PRESS_TOGGLE = 3
        const val PRESS_SEEK = 4
        const val PRESS_SKIP = 5
    }
}

/**
 * Whether every window of the application is hidden, from the window's hidden and shown
 * events (minimised, or behind a locked session). Windows has no application background of
 * its own, so this is it: when the last window is hidden the application has gone to the
 * background, and when one is shown again it has come back.
 */
class WindowVisibility(
    private val enteredBackground: () -> Unit,
    private val enteredForeground: () -> Unit,
) {
    private val hidden = mutableMapOf<Any, Boolean>()
    private var background = false

    fun opened(window: Any) {
        hidden[window] = false
        settle()
    }

    fun hidden(window: Any) {
        hidden[window] = true
        settle()
    }

    fun shown(window: Any) {
        hidden[window] = false
        settle()
    }

    fun closed(window: Any) {
        hidden.remove(window)
        settle()
    }

    private fun settle() {
        val now = hidden.isNotEmpty() && hidden.values.all { it }
        if (now == background) return
        background = now
        if (now) enteredBackground() else enteredForeground()
    }
}

/**
 * The Windows renderers' media keys and window visibility, one per process. Installed by the
 * renderer that has the controls; the window loops feed it and poll it every turn.
 */
object WindowsMediaSession {
    /** The controls, once installed. */
    var controls: MediaTransportControls? = null
        private set

    val visibility = WindowVisibility(
        enteredBackground = { MediaPlatform.enteredBackground() },
        enteredForeground = {
            // A player paused by going to the background stays paused: playing is the
            // renderer's state, and the application or the user plays it again.
            MediaPlatform.enteredForeground()
            controls?.windowShown()
        },
    )

    fun install(calls: MediaTransportCalls) {
        val made = MediaTransportControls(calls)
        controls = made
        MediaPlatform.system = made
    }

    /** One turn of a window loop: attach if it can now, and take the presses. */
    fun poll() {
        controls?.poll()
    }
}
