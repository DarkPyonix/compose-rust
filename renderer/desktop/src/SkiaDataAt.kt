package dev.darkpyonix.composerust.ui.node

import org.jetbrains.skia.Data

/**
 * The [length] bytes at [address] as Skia's data, read in place. They have to outlive every
 * typeface made from them, which bytes that are part of the program do.
 */
internal fun skiaDataAt(address: Long, length: Int): Data? = Data.makeWithoutCopy(address, length, NoOwner)

/** Bytes that are part of the program are nobody's to free. */
private val NoOwner = Data.makeEmpty()
