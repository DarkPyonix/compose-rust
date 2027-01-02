package dev.darkpyonix.composerust.ui.platform

// Named outright: the JVM imports java.lang on its own and Kotlin/Native does not, where this
// is the shim each native renderer carries.
import java.lang.System

/**
 * How much Skia may keep on the graphics device between frames, for each window's context.
 *
 * Skia's own limit is 256 MB. It is what Skia may hold on to, not what a frame needs: what a
 * frame is using is kept whatever the limit is, and what does not fit is made again when it
 * is drawn again. A blur leaves a scratch texture of its size there for each size it was
 * drawn at, so a window that is used for a while grows toward the limit.
 */
private const val SKIA_CACHE_MB = 16L

/**
 * The limit every window of this renderer gives its Skia context. DXC_SKIA_CACHE_MB names
 * another number of megabytes, for a run that measures how much of a window is this cache.
 */
internal fun skiaCacheLimitBytes(asked: String? = System.getenv("DXC_SKIA_CACHE_MB")): Long =
    (asked?.toLongOrNull()?.takeIf { it > 0L } ?: SKIA_CACHE_MB) * 1_048_576L
