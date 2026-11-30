package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.foundation.NativeHole
import dev.darkpyonix.composerust.foundation.NativeRect
import dev.darkpyonix.composerust.foundation.NativeViewWindow
import dev.darkpyonix.composerust.foundation.NativeViewWindowEvents
import org.thisisthepy.compose.window.NativeViews
import org.thisisthepy.compose.window.PixelRect
import org.thisisthepy.compose.window.PixelRoundRect
import org.thisisthepy.compose.window.WindowEvent

/**
 * The platform view slot of a native image window: the renderer's [NativeViewWindow] over the
 * fork's `WindowPlatform.nativeViews`, whatever the platform.
 *
 * The window layer does the placing, clipping, ordering and focusing; this passes the renderer's
 * calls on and the window's focus and scale reports back. A window whose layer has no slot
 * ([slots] answers null) has a parent handle of 0 and refuses every view, and the renderer
 * then says so for the whole process before its Host starts ([hasSlots]).
 *
 * [parentKind] is one of the `NativeViewWire.PARENT_*` values, and [measuredScale] the window's
 * backing scale now.
 */
internal class PlatformNativeViewWindow(
    private val slots: () -> NativeViews?,
    override val parentKind: Int,
    private val measuredScale: () -> Float,
) : NativeViewWindow {
    private val views: NativeViews? get() = slots()

    /** Whether the window layer can place a platform view at all. */
    val hasSlots: Boolean get() = views != null

    override var events: NativeViewWindowEvents? = null

    /** One event the window heard, after the scene had it: a slot's focus is passed on. */
    fun receive(event: WindowEvent) {
        when (event.kind) {
            WindowEvent.NATIVE_VIEW_FOCUS_IN -> events?.focusChanged(event.nativeViewId, true)
            WindowEvent.NATIVE_VIEW_FOCUS_OUT -> events?.focusChanged(event.nativeViewId, false)
        }
    }

    /** The window's scale changed: the Host hears the new one with the parent handle. */
    fun scaleChanged(scale: Float) {
        events?.scaleChanged(scale.takeIf { it > 0f } ?: 1f)
    }

    override val parentHandle: Long get() = views?.parentHandle ?: 0L

    override val scale: Float get() = measuredScale().takeIf { it > 0f } ?: 1f

    override fun attach(id: Int, handle: Long): Boolean = views?.attach(id, handle) ?: false

    override fun setFrame(id: Int, x: Int, y: Int, width: Int, height: Int) {
        views?.setFrame(id, x, y, width, height)
    }

    override fun setVisibleRegion(id: Int, clip: NativeRect?, holes: List<NativeHole>) {
        views?.setVisibleRegion(id, clip?.let { PixelRect(it.x, it.y, it.width, it.height) }, pixelHoles(holes))
    }

    override fun setFrameAndVisibleRegion(id: Int, frame: NativeRect, clip: NativeRect?, holes: List<NativeHole>) {
        views?.setFrameAndVisibleRegion(
            id,
            frame.x,
            frame.y,
            frame.width,
            frame.height,
            clip?.let { PixelRect(it.x, it.y, it.width, it.height) },
            pixelHoles(holes),
        )
    }

    /** The holes in the window's own type; none, the usual case while scrolling, makes no list. */
    private fun pixelHoles(holes: List<NativeHole>): List<PixelRoundRect> =
        if (holes.isEmpty()) emptyList()
        else holes.map { PixelRoundRect(it.rect.x, it.rect.y, it.rect.width, it.rect.height, it.cornerRadius) }

    override fun setVisible(id: Int, visible: Boolean) {
        views?.setVisible(id, visible)
    }

    override fun focus(id: Int) {
        views?.focus(id)
    }

    override fun focusScene() {
        views?.focusScene()
    }

    override fun detach(id: Int) {
        views?.detach(id)
    }
}
