package dev.darkpyonix.composerust.ui.node

import org.jetbrains.skia.Data

/**
 * Null: this renderer reads no font where the program has it. Its Compose makes a font from a
 * byte array, so each typeface has a copy of the file whatever the font was made from, and the
 * web's Skia has a memory of its own. The Host sends these renderers the bytes.
 */
@Suppress("UNUSED_PARAMETER")
internal fun skiaDataAt(address: Long, length: Int): Data? = null
