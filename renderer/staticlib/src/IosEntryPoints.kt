@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CName
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer

/**
 * C entry points of the renderer static library, on iOS, macOS, Linux and Windows.
 *
 * `@CName` puts the public symbol straight on the Kotlin function, so there is no C shim: the
 * Kotlin/Native runtime initialises thread state on a foreign thread's first call into Kotlin,
 * and the Host sees argument-free symbols.
 *
 * **The main thread rule.** On iOS and macOS, `UIApplicationMain` and `NSApplication` must run on
 * the process main thread. Compose composes and draws on that thread, so the VirtualDom and every
 * `compose_rust_host_*` call run there too, which is also why neither side needs a lock. Called
 * anywhere else, `run` returns `RUN_NOT_MAIN_THREAD` without starting anything.
 *
 * **Memory model.** Kotlin/Native's current memory model has no freezing and no per-thread
 * object ownership, so `request_frame` may touch `FrameRequests` from a Host worker thread
 * without hopping to the main queue. The batch arena is Host memory, read through
 * `CPointer` inside the call that produced it, so no Kotlin object refers to it after
 * the call returns and the Kotlin garbage collector never sees it.
 */

@OptIn(ExperimentalNativeApi::class)
@CName("compose_rust_renderer_run")
fun rendererRun(): Int {
    keepBundledAvif()
    return RendererApi.run()
}

/**
 * The AVIF decoder the renderer's build links into this archive (libavif with dav1d, from
 * `desktop/c/dxc_avif.c`). It puts itself into the renderer's slot when the program starts
 * and nothing else names it, so a linker taking members from the archive by name would leave
 * it out. Naming it here is what keeps it in every application the renderer is linked into.
 */
@SymbolName("dxc_avif_anchor")
private external fun keepBundledAvif(): Int

@OptIn(ExperimentalNativeApi::class)
@CName("compose_rust_renderer_request_frame")
fun rendererRequestFrame() = RendererApi.requestFrame()

/**
 * Measures for the Host, which calls in from inside a call this side made into it. The two
 * pointers are the Host's request buffer and its room for the results, read and written
 * where they lie. The length and the count are the C side's `uint32_t`, taken as `Int`
 * because the two have the same layout and a count past `Int.MAX_VALUE` is refused anyway.
 */
@OptIn(ExperimentalNativeApi::class)
@CName("compose_rust_renderer_measure")
fun rendererMeasure(
    requests: CPointer<ByteVar>?,
    length: Int,
    count: Int,
    results: CPointer<ByteVar>?,
): Int = RendererApi.measure(requests, length, count, results)
