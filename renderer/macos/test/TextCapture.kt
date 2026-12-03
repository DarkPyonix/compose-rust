package dev.darkpyonix.composerust.test

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.mkdir

/**
 * Where the pangram screen's widths and pictures go, from [TEXT_CAPTURE_ENV], or null where
 * nothing asked for them.
 *
 * This renderer's half of a pair: `renderer/desktop/test/TextCapture.kt` answers the same two
 * calls on the desktop with `java.io`, which Kotlin/Native does not have.
 */
internal fun textCaptureDirectory(): String? = getenv(TEXT_CAPTURE_ENV)?.toKString()?.takeIf { it.isNotEmpty() }

/**
 * Writes [bytes] to [name] in [directory], making the directory where it is missing (one
 * level: CI makes the parents).
 */
internal fun writeTextCapture(directory: String, name: String, bytes: ByteArray) {
    // An existing directory is the usual answer and not a failure, so the result is not read;
    // opening the file below says whether the directory is there.
    mkdir(directory, 493u)
    val path = "$directory/$name"
    val file = fopen(path, "wb") ?: error("could not open $path for writing")
    try {
        if (bytes.isEmpty()) return
        val written = bytes.usePinned { pinned -> fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), file) }
        check(written == bytes.size.toULong()) { "wrote $written of ${bytes.size} bytes to $path" }
    } finally {
        fclose(file)
    }
}
