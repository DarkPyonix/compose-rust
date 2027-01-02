@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CName
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer

/**
 * The entry point only the desktop renderers have, macOS and Windows through links to this file.
 * The others every Kotlin/Native renderer has are in `staticlib/src/IosEntryPoints.kt`.
 *
 * Draws one tree without a window, for a preview. The lengths are the C side's `uint32_t`, taken
 * as `Int` because the two have the same layout and one past `Int.MAX_VALUE` is refused anyway.
 */
@OptIn(ExperimentalNativeApi::class)
@CName("compose_rust_renderer_draw_offscreen")
fun rendererDrawOffscreen(
    batch: CPointer<ByteVar>?,
    batchLength: Int,
    widthPx: Int,
    heightPx: Int,
    scale: Float,
    atMillis: Long,
    rgba: CPointer<ByteVar>?,
    rgbaLength: Int,
): Int = OffscreenApi.draw(batch, batchLength, widthPx, heightPx, scale, atMillis, rgba, rgbaLength)
