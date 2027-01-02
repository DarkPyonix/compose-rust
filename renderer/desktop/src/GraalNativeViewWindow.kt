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
 * The platform view slot of one GraalVM window (X11 on Linux, AppKit on macOS, Win32 on Windows): the renderer's
 * [NativeViewWindow] over the fork's `nativeViews` of that window, the way the Kotlin/Native
 * windows adapt theirs. The fork puts each view into the window above the scene, places, clips
 * and focuses it; a `WebView` node's view is made against [parentHandle] and attached here.
 *
 * The slots and the scale are read through [slots] and [measuredScale] each time, so a window
 * that has closed answers with no slots and a parent handle of 0. The window loop passes on
 * what the window says with [onWindowEvent] and [onScaleChanged].
 */
internal class GraalNativeViewWindow(
    private val slots: () -> NativeViews?,
    override val parentKind: Int,
    private val measuredScale: () -> Float,
) : NativeViewWindow {
    private val views: NativeViews? get() = slots()

    override var events: NativeViewWindowEvents? = null

    override val parentHandle: Long
        get() = views?.parentHandle ?: 0L

    override val scale: Float
        get() = measuredScale().takeIf { it > 0f } ?: 1f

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

    /** The window's scale changed: the renderer reports the new one to the Host with the parent handle. */
    fun onScaleChanged(scale: Float) {
        events?.scaleChanged(scale.takeIf { it > 0f } ?: 1f)
    }

    /** Passes on what the window says about its slots' keyboard focus; everything else is the scene's. */
    fun onWindowEvent(event: WindowEvent) {
        when (event.kind) {
            WindowEvent.NATIVE_VIEW_FOCUS_IN -> events?.focusChanged(event.nativeViewId, true)
            WindowEvent.NATIVE_VIEW_FOCUS_OUT -> events?.focusChanged(event.nativeViewId, false)
        }
    }

    private fun pixelHoles(holes: List<NativeHole>): List<PixelRoundRect> =
        if (holes.isEmpty()) emptyList()
        else holes.map { PixelRoundRect(it.rect.x, it.rect.y, it.rect.width, it.rect.height, it.cornerRadius) }
}
