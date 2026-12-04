package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.runtime.HostConnection
import kotlinx.cinterop.toKString
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.stderr

/**
 * The environment variable that turns the test markers on. `compose-rust-ios run` sets it
 * for the application it launches; nothing else does.
 */
internal const val TEST_MARKERS_ENV = "COMPOSE_RUST_TEST_MARKERS"

/** On when the variable is set to anything but nothing or `0`. */
internal fun testMarkersRequested(value: String?): Boolean = !value.isNullOrEmpty() && value != "0"

/**
 * Fixed lines on standard error that tell a test harness what the renderer has done, so a
 * harness waits on facts rather than on a fixed sleep or on whatever an application
 * happens to log.
 *
 * - `compose-rust: host-init` once the Host has started and its first batch is applied,
 * - `compose-rust: first-frame <width>x<height>` once Compose has drawn that batch, in points,
 * - `compose-rust: protocol-error <code>` every time the renderer reports one to the Host.
 *
 * The application's own `compose_rust::test_marker` writes `compose-rust: mark <name>` on
 * the same stream. Off, none of this prints anything and each call is one branch.
 */
internal class TestMarkers(val enabled: Boolean, private val sink: (String) -> Unit) {
    private var hostInitSent = false
    private var firstFrameSent = false

    fun hostInit() {
        if (!enabled || hostInitSent) return
        hostInitSent = true
        sink("compose-rust: host-init")
    }

    fun firstFrame(widthPoints: Int, heightPoints: Int) {
        if (!enabled || firstFrameSent) return
        firstFrameSent = true
        sink("compose-rust: first-frame ${widthPoints}x$heightPoints")
    }

    fun protocolError(code: Int) {
        if (!enabled) return
        sink("compose-rust: protocol-error $code")
    }
}

/** The process's markers, read from the environment once. */
internal val iosTestMarkers: TestMarkers by lazy {
    TestMarkers(testMarkersRequested(getenv(TEST_MARKERS_ENV)?.toKString()), ::writeToStandardError)
}

private fun writeToStandardError(line: String) {
    fputs("$line\n", stderr)
    // A harness reads the console as the application runs, so a line held in a buffer
    // until exit is a line that arrives after the harness has given up.
    fflush(stderr)
}

/**
 * The Host connection with the protocol-error marker in front of it.
 *
 * Every protocol error the renderer finds reaches the Host as a `ProtocolError` event
 * through its connection, so this is the one place that sees all of them without the
 * shared interpreter knowing that markers exist.
 */
internal class MarkingHostConnection(
    private val inner: HostConnection,
    private val markers: TestMarkers,
) : HostConnection by inner {
    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        if (event is HostEvent.ProtocolError) markers.protocolError(event.code)
        return inner.dispatchEvent(event, onMutation)
    }
}

/**
 * Prints the first-frame marker once the content has been drawn.
 *
 * The first `withFrameNanos` runs inside the first frame, before it is drawn; the second
 * runs in the frame after, by which time the first one is on screen.
 */
@Composable
internal fun FirstFrameMarker(markers: TestMarkers, sizeInPoints: () -> Pair<Int, Int>) {
    if (!markers.enabled) return
    LaunchedEffect(Unit) {
        withFrameNanos { }
        withFrameNanos { }
        val (width, height) = sizeInPoints()
        markers.firstFrame(width, height)
    }
}
