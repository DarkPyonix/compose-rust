package dev.darkpyonix.composerust.ui.node

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer
import org.jetbrains.skia.Data

/**
 * The [length] bytes at [address] as Skia's data, read in place. They have to outlive every
 * typeface made from them, which bytes that are part of the program do.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun skiaDataAt(address: Long, length: Int): Data? =
    address.toCPointer<ByteVar>()?.let { Data.makeWithoutCopy(it.rawValue, length, NoOwner) }

/** Bytes that are part of the program are nobody's to free. */
private val NoOwner = Data.makeEmpty()
