@file:JvmName("RendererEntryPoints")

package dev.darkpyonix.composerust.ui.platform

import org.graalvm.nativeimage.IsolateThread
import org.graalvm.nativeimage.Platform
import org.graalvm.nativeimage.c.function.CEntryPoint
import org.graalvm.nativeimage.c.type.CCharPointer
import org.graalvm.nativeimage.c.type.CTypeConversion
import dev.darkpyonix.composerust.ui.platform.NativeHostConnection
import dev.darkpyonix.composerust.ui.platform.bringNativeWindowToFront
import dev.darkpyonix.composerust.ui.platform.runAppKitWindow
import dev.darkpyonix.composerust.ui.platform.runWin32Window
import dev.darkpyonix.composerust.ui.platform.runX11Window
import org.graalvm.nativeimage.c.function.CFunction
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.runtime.RendererMeasure

// C entry points of the renderer shared library.
//
// The public symbols `compose_rust_renderer_run` and `compose_rust_renderer_request_frame`
// take no isolate argument; the C shim in `c/renderer_entry.c` owns the isolate and calls
// these `_impl` functions with the current isolate thread.
//
// These are top-level functions because @CEntryPoint needs genuinely static methods: an
// `object` with @JvmStatic compiles to a static bridge that passes the word-typed isolate
// thread on to an instance method, which native-image rejects.
//
// Word-typed parameters are declared nullable for the same reason: Kotlin inserts a
// `checkNotNullParameter` call for every non-null reference parameter, and that call would
// pass the word value as an Object.

// Implemented in the C shim this library is entered through, which is the only code that
// can put a layer behind the window: the window belongs to it. Declared here rather than
// beside the renderer so that a development run on a JVM, which has no shim and no such
// window, never loads a GraalVM type.
@CFunction("dxc_set_window_material")
private external fun setWindowMaterial(asked: Int)

@CEntryPoint(name = "compose_rust_renderer_run_impl")
fun rendererRun(thread: IsolateThread?, libraryDir: CCharPointer?): Int =
    try {
        configureRuntimeLayout(CTypeConversion.toJavaString(libraryDir))
        // Which window this platform opens. Each desktop opens one of its own, made from the
        // platform's windowing and graphics APIs with no toolkit between: AppKit and Metal,
        // Win32 and Direct3D 12, X11 and GLX. The choice is Platform.includedIn, which
        // native-image folds while it builds the image, so the other platforms' windows are
        // never parsed and none of their C functions is named by this platform's image. A
        // check on os.name is made when the library runs, and kept every window reachable,
        // so each image named the C of all three and a new AppKit or Win32 function broke the
        // Linux link and the macOS load.
        val platform = System.getProperty("os.name", "")
        val isMac = Platform.includedIn(Platform.MACOS::class.java)
        val isWindows = Platform.includedIn(Platform.WINDOWS::class.java)
        val isLinux = Platform.includedIn(Platform.LINUX::class.java)
        val autoExitMillis =
            (System.getenv("COMPOSE_RUST_AUTOEXIT_MS") ?: System.getenv("DIOXUS_COMPOSE_AUTOEXIT_MS"))
                ?.toLongOrNull()
        // The notification centre, before the Host starts: its first batch may already post
        // one. macOS and Windows reach theirs through the C this image was linked with;
        // Linux speaks to the notification daemon over the session bus. A development run on
        // a JVM never comes through here and keeps the default, which shows nothing and says
        // so.
        // The AVIF decoders this image was linked with: libavif and dav1d on every desktop,
        // and Windows' WIC first where it has the AV1 extension.
        installGraalAvif()
        // Web content, in an image built with it: the system's webview library is opened at
        // the first `WebView` node.
        installWebViews(applicationIdentity(ProcessHandle.current().info().command().orElse(null)), platform)
        Notifications.platform = when {
            isMac || isWindows -> NativeDesktopNotifications()
            isLinux -> DBusNotifications(
                open = { JvmBusConnection.open(wake = FrameRequests::request) },
                bringToFront = ::bringNativeWindowToFront,
                applicationName = JvmBusConnection.applicationName(),
            )
            else -> UnsupportedNotifications
        }
        if (isMac) {
            // Before anything else on this path. The toolkit, if it is ever woken, asks
            // the main thread to run the application, and this thread is the one drawing
            // the frames: that request is delivered on the first frame and never comes
            // back. Saying up front that there is no display to open keeps the toolkit
            // from asking, and nothing on this path wants one.
            System.setProperty("java.awt.headless", "true")
            // Compose's main-thread work runs in this window's frame, not on Swing's queue.
            FrameMainDispatcher.install()
            runAppKitWindow(autoExitMillis)
            return@rendererRun 0
        }
        if (isWindows) {
            // As on macOS and Linux, there is no display for the toolkit to open, and saying so
            // keeps it from being woken.
            System.setProperty("java.awt.headless", "true")
            // Compose's main-thread work runs in this window's frame loop, not on Swing's queue.
            FrameMainDispatcher.install()
            runWin32Window(autoExitMillis)
            return@rendererRun 0
        }
        if (isLinux) {
            // As on macOS, there is no display for the toolkit to open, and saying so keeps
            // it from being woken.
            System.setProperty("java.awt.headless", "true")
            // Compose's main-thread work runs in this window's frame loop, not on Swing's queue.
            FrameMainDispatcher.install()
            runX11Window(autoExitMillis)
            return@rendererRun 0
        }
        dev.darkpyonix.composerust.ui.node.platformWindowMaterial = { asked ->
            setWindowMaterial(if (asked) 1 else 0)
        }
        // Whether asking for a material actually put anything behind the window. The
        // toolkit's window cannot, on any platform that still opens one, so its design
        // system draws for an opaque window rather than for a desktop that never shows
        // through.
        dev.darkpyonix.composerust.runtime.platformBacksWindowWithMaterial = { false }
        // The toolkit's window: development runs on a JVM only. An image built
        // without it (see ToolkitWindow) has no way to get here and says so.
        if (!ToolkitWindow.available) {
            error("this renderer was built without the Java toolkit's window, and $platform has no other")
        }
        // Lets automated smoke tests close the window; unset in normal use.
        runRenderer(autoExitMillis) {
            NativeHostConnection()
        }
        0
    } catch (t: Throwable) {
        // Nothing may unwind across the C boundary: a Kotlin exception crossing into C is
        // undefined behaviour, and a protocol error must never abort the process. Report it
        // as a non-zero status instead.
        t.printStackTrace()
        1
    }

@CEntryPoint(name = "compose_rust_renderer_request_frame_impl")
fun rendererRequestFrame(thread: IsolateThread?) {
    dev.darkpyonix.composerust.ui.platform.LatencyTrace.mark("request_frame")
    FrameRequests.request()
}

/**
 * Measures for the Host, which calls in from inside a call this side made into it.
 *
 * The C shim has already refused a thread the isolate has never seen and a null buffer, so
 * what reaches here is two readable regions of the Host's memory. Both are wrapped where
 * they lie, and the thread is checked against the composition's before anything is read.
 */
@CEntryPoint(name = "compose_rust_renderer_measure_impl")
fun rendererMeasure(
    thread: IsolateThread?,
    requests: CCharPointer?,
    length: Int,
    count: Int,
    results: CCharPointer?,
): Int =
    try {
        if (count < 0 || count > Int.MAX_VALUE / MeasureRecords.RESULT_LENGTH) {
            MeasureRecords.CALL_UNREADABLE
        } else {
            RendererMeasure.measure(
                CTypeConversion.asByteBuffer(requests, length),
                count,
                CTypeConversion.asByteBuffer(results, count * MeasureRecords.RESULT_LENGTH),
            )
        }
    } catch (t: Throwable) {
        // Nothing may unwind into C. A measure call that failed as a whole is a refused
        // call, which the Host carries on past.
        MeasureRecords.CALL_UNREADABLE
    }

/**
 * Draws one tree without a window, for a preview. The C shim has already refused null buffers.
 * What it was given is read and written where it lies, inside this call only.
 */
@CEntryPoint(name = "compose_rust_renderer_draw_offscreen_impl")
fun rendererDrawOffscreen(
    thread: IsolateThread?,
    libraryDir: CCharPointer?,
    batch: CCharPointer?,
    batchLength: Int,
    width: Int,
    height: Int,
    scale: Float,
    atMillis: Long,
    rgba: CCharPointer?,
    rgbaLength: Int,
): Int =
    try {
        if (!offscreenArgumentsFit(batchLength, width, height, scale, atMillis, rgbaLength)) {
            OFFSCREEN_BAD_ARGUMENT
        } else {
            prepareOffscreen(CTypeConversion.toJavaString(libraryDir))
            val frame = drawOffscreenBatch(
                CTypeConversion.asByteBuffer(batch, batchLength),
                width,
                height,
                scale,
                atMillis,
                runMainWork = FrameMainDispatcher::runPending,
            )
            CTypeConversion.asByteBuffer(rgba, rgbaLength).put(frame.pixels)
            frame.atMillis.toInt()
        }
    } catch (t: Throwable) {
        // Nothing may unwind into C.
        t.printStackTrace()
        OFFSCREEN_FAILED
    }

private var offscreenPrepared = false

/** What a window sets up before its first frame, as far as a picture without one needs it. */
private fun prepareOffscreen(libraryDir: String) {
    if (offscreenPrepared) return
    offscreenPrepared = true
    configureRuntimeLayout(libraryDir)
    // No toolkit is woken for a picture, and Compose's main-thread work waits for this renderer.
    System.setProperty("java.awt.headless", "true")
    FrameMainDispatcher.install()
    installGraalAvif()
    dev.darkpyonix.composerust.design.installPlatformUiFamily()
}
