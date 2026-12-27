package dev.darkpyonix.composerust.ui.platform

import java.lang.System
import java.nio.ByteBuffer
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.memcpy

/**
 * What `compose_rust_renderer_draw_offscreen` calls, the same on macOS, Linux and Windows: one
 * tree drawn into the Host's memory without a window. See `staticlib-linux/src/DesktopEntryPoints.kt`
 * for the symbol.
 */
object OffscreenApi {
    private var prepared = false

    /**
     * Reads the tree in [batch] and writes [width] by [height] pixels into [rgba], four bytes
     * each. Answers the moment drawn in milliseconds, or a negative status. Nothing unwinds
     * into C.
     */
    fun draw(
        batch: CPointer<ByteVar>?,
        batchLength: Int,
        width: Int,
        height: Int,
        scale: Float,
        atMillis: Long,
        rgba: CPointer<ByteVar>?,
        rgbaLength: Int,
    ): Int {
        if (batch == null || rgba == null ||
            !offscreenArgumentsFit(batchLength, width, height, scale, atMillis, rgbaLength)
        ) {
            return OFFSCREEN_BAD_ARGUMENT
        }
        return try {
            if (!prepared) {
                prepared = true
                prepareOffscreen()
            }
            val frame = drawOffscreenBatch(
                ByteBuffer.wrapPointer(batch, batchLength),
                width,
                height,
                scale,
                atMillis,
            )
            frame.pixels.usePinned { memcpy(rgba, it.addressOf(0), rgbaLength.convert()) }
            frame.atMillis.toInt()
        } catch (error: Throwable) {
            System.err.println("compose-rust: the picture could not be drawn: ${error.message}")
            OFFSCREEN_FAILED
        }
    }
}
