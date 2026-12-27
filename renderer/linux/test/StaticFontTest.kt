@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.SkiaFontFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong

/**
 * A font named by its address, in the Kotlin/Native renderers. The macOS, Linux and Windows
 * modules run this one file. The desktop renderer's tests have the same on the JVM, where an
 * address is a number and not a pointer.
 */
class StaticFontTest {

    @Test
    fun nfr3_a_font_sent_by_address_is_read_in_place() {
        val bytes = TinyIconFont.build(family = "Tiny Native")
        // Never freed: it stands for a file the program was built with.
        val program = nativeHeap.allocArray<ByteVar>(bytes.size)
        bytes.forEachIndexed { at, byte -> program[at] = byte }
        val address = program.toLong()

        val cache = AssetCache()
        assertNull(cache.registerStaticFont(FACE, address, bytes.size))
        val font = cache.asset(FACE) as Asset.Font
        assertTrue(font.face!!.hasGlyph('A'.code))
        val file = font.files.single() as SkiaFontFile
        // Skia has no copy, so it sees a byte that changes in the program's memory.
        val last = bytes.size - 1
        program[last] = (bytes[last] + 1).toByte()
        assertEquals((bytes[last] + 1).toByte(), file.read().bytes[last], "Skia reads the program's own bytes")

        assertNull(cache.release(FACE))
        assertEquals(0, file.read().size, "nothing is read from the address after the release")
    }

    private companion object {
        const val FACE = 61
    }
}
