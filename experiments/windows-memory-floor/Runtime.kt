// The Kotlin/Native runtime and nothing else.
@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

import kotlin.native.CName
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar

private val kept = mutableListOf<String>()

@CName("floor_start")
fun start(run: Int, width: Int, height: Int, scale: Int): Int {
    kept += "run $run at ${width}x$height, scale $scale"
    return if (kept.size == 1) 0 else 1
}

/** There is nothing to draw with. */
@CName("floor_frame")
fun frame(pixels: COpaquePointer?, rowBytes: Int, frame: Int, changed: CPointer<IntVar>?): Int = 1
