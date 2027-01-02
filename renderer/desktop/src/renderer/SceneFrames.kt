@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.hasInvalidations
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.runtime.FramePhase
import dev.darkpyonix.composerust.runtime.framePhase
import kotlin.coroutines.CoroutineContext

/**
 * Fills the registry through which Compose's graphics and text reach Skia. Every scene does
 * this as it is made; a renderer whose Host may send a picture that is drawn into a bitmap
 * before there is a scene does it first. Idempotent, and upstream's containers call it for
 * every window they open.
 */
fun connectGraphics() = registerSkikoComposeImplementation()

// A window's scene and the recomposer that drives it, made and drawn the way upstream's own
// containers do it. Compose's scene API is internal, and since Compose 1.13 the scene no longer
// owns its recomposer: a FrameRecomposer runs the frame clock and recomposition, the scene only
// lays out and draws, and graphics and text reach Skia through a registry the host fills. Every
// window that makes a scene of its own goes through this file, so the next change to those
// internals is made here once. It is pinned to Compose 1.13.0-rc01.
class SceneFrames(
    work: CoroutineContext = kotlinx.coroutines.Dispatchers.Unconfined,
    density: Density = Density(1f),
    size: IntSize? = null,
    platformContext: PlatformContext = PlatformContext.Empty(),
) : AutoCloseable {
    init {
        connectGraphics()
    }

    val recomposer = FrameRecomposer(work)

    val scene: ComposeScene = CanvasLayersComposeScene(
        frameRecomposer = recomposer,
        density = density,
        size = size,
        platformContext = platformContext,
    )

    /** Layout or drawing the scene owes, or work the recomposer has not done yet. */
    fun needsFrame(): Boolean = scene.hasInvalidations() || recomposer.hasPendingWork()

    /** One frame: the recomposer's frame at [nanos], then layout, then drawing into [canvas]. */
    fun render(canvas: Canvas, nanos: Long) {
        // Drawing settles the layout once more before it starts. Nothing runs between the two
        // calls here, so there is nothing left for it to lay out, and the layout's time is all
        // in the layout. The window adds handing the drawing to the GPU to the last phase.
        framePhase(FramePhase.Compose) { recomposer.performFrame(nanos) }
        framePhase(FramePhase.Layout) { scene.measureAndLayout() }
        framePhase(FramePhase.Draw) { scene.draw(canvas) }
    }

    private var closed = false

    /** The scene first, then the recomposer it composed with. Safe to call twice. */
    override fun close() {
        if (closed) return
        closed = true
        scene.close()
        recomposer.close()
    }
}
