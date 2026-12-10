package dev.darkpyonix.composerust.test

import java.io.File

/**
 * Where the pangram screen's widths and pictures go, from [TEXT_CAPTURE_ENV], or null where
 * nothing asked for them.
 *
 * The desktop's half of a pair: `renderer/macos/test/TextCapture.kt` answers the same two
 * calls for the Kotlin/Native renderer, which has no `java.io`.
 */
internal fun textCaptureDirectory(): String? = System.getenv(TEXT_CAPTURE_ENV)?.takeIf { it.isNotEmpty() }

/** Writes [bytes] to [name] in [directory], making the directory where it is missing. */
internal fun writeTextCapture(directory: String, name: String, bytes: ByteArray) {
    val dir = File(directory)
    dir.mkdirs()
    File(dir, name).writeBytes(bytes)
}
