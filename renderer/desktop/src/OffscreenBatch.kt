package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.LocalSystemDarkObserver
import dev.darkpyonix.composerust.runtime.WindowContent
import dev.darkpyonix.composerust.runtime.onProtocolError
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.ui.node.LocalImageDecoding
import dev.darkpyonix.composerust.ui.node.TableError
import java.nio.ByteBuffer
import kotlin.coroutines.EmptyCoroutineContext

/** `compose_rust_renderer_draw_offscreen` was given something it cannot draw from or into. */
internal const val OFFSCREEN_BAD_ARGUMENT = -1

/** `compose_rust_renderer_draw_offscreen` could not draw; standard error says why. */
internal const val OFFSCREEN_FAILED = -2

/** The `at_ms` that asks for the picture once nothing moves any more. */
internal const val OFFSCREEN_UNTIL_SETTLED = -1L

/** Whether the numbers of a draw call fit each other: a whole picture, and room for exactly it. */
internal fun offscreenArgumentsFit(
    batchLength: Int,
    width: Int,
    height: Int,
    scale: Float,
    atMillis: Long,
    rgbaLength: Int,
): Boolean = batchLength > 0 && width > 0 && height > 0 &&
    // Divided rather than multiplied: two sizes at the top of their range overflow a Long's
    // four bytes a pixel.
    width.toLong() * height <= Int.MAX_VALUE / 4 &&
    width * height * 4 == rgbaLength &&
    scale.isFinite() && scale > 0f &&
    atMillis >= OFFSCREEN_UNTIL_SETTLED && atMillis <= Int.MAX_VALUE

/** A Host that sent one tree and has nothing more to say: a preview's whole life. */
private class OneBatchHost(private val tree: List<Mutation>) : HostConnection {
    override fun init(onMutation: (Mutation) -> Unit) = tree.forEach(onMutation)

    /** Nothing in a picture is pressed. A mutation the tree refused is said, and the rest drawn. */
    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        if (event is HostEvent.ProtocolError) onProtocolError(TableError(event.code, event.message))
        return 0L
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) = Unit
    override fun shutdown() = Unit
}

/**
 * The picture of the tree in [batch], which is read before anything is drawn. One that cannot be
 * read throws: a window reports it and stays empty, but an empty picture would pass for a good one.
 */
internal fun drawOffscreenBatch(
    batch: ByteBuffer,
    width: Int,
    height: Int,
    scale: Float,
    atMillis: Long,
    runMainWork: () -> Unit = {},
): OffscreenFrame {
    val tree = ArrayList<Mutation>()
    Protocol.decode(batch) { tree += it }
    return drawOffscreenHost(
        OneBatchHost(tree),
        width,
        height,
        scale,
        atMillis.takeIf { it != OFFSCREEN_UNTIL_SETTLED },
        runMainWork,
    )
}

/**
 * The picture of what [connection] sends, drawn by the interpreter a window draws with. What a
 * window takes from the machine it is on is fixed instead: the system counts as light, the text
 * cursor does not blink, and an animated image is decoded in the frame that asks for it.
 */
internal fun drawOffscreenHost(
    connection: HostConnection,
    width: Int,
    height: Int,
    scale: Float,
    atMillis: Long? = null,
    runMainWork: () -> Unit = {},
): OffscreenFrame {
    val frames = FrameRequestSource()
    return drawOffscreen(width, height, scale, atMillis, runMainWork) {
        CompositionLocalProvider(
            LocalFrameRequests provides frames,
            LocalSystemDarkObserver provides { false },
            LocalCursorBlinkEnabled provides false,
            LocalImageDecoding provides EmptyCoroutineContext,
        ) {
            WindowContent(rememberComposeRustHost(connection))
        }
    }
}
