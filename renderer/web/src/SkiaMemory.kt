@file:JsModule("./skiko.mjs")
@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

/**
 * Skia's own WebAssembly module, whose memory is not this module's. JavaScript reaches that
 * memory as `loadedWasm._.memory`, which is how pixels go straight into a Skia buffer.
 */
internal external val loadedWasm: JsAny
