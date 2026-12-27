@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.SkiaFontFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.Rect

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

    /**
     * `include_bytes!` puts a file at any address, odd ones too, where a copy of it always
     * started at an aligned one. Glyphs, widths and outlines have to be the aligned file's.
     */
    @Test
    fun nfr3_a_font_at_an_odd_address_draws_as_an_aligned_one() {
        val bytes = TinyIconFont.build(family = "Tiny Odd", advance = 1100)
        val aligned = glyphA(Data.makeFromBytes(bytes))
        assertTrue(aligned.outline.width > 0f && aligned.outline.height > 0f, "the test face has an outline for A")
        for (offset in 1..3) {
            // Never freed, as above. The block is aligned, so the file is not.
            val block = nativeHeap.allocArray<ByteVar>(bytes.size + offset)
            bytes.forEachIndexed { at, byte -> block[offset + at] = byte }
            val cache = AssetCache()
            assertNull(cache.registerStaticFont(FACE, block.toLong() + offset, bytes.size), "at +$offset")
            val font = cache.asset(FACE) as Asset.Font
            assertEquals(aligned, glyphA((font.files.single() as SkiaFontFile).read()), "at +$offset")
        }
    }

    private data class Glyph(val id: Short, val width: Float, val outline: Rect)

    /** The face's `A`, read through a typeface made from [file]. */
    private fun glyphA(file: Data): Glyph {
        val typeface = assertNotNull(FontMgr.default.makeFromData(file), "the file is a font")
        val id = typeface.getUTF32Glyph('A'.code)
        val font = Font(typeface, TinyIconFont.UNITS_PER_EM.toFloat())
        return Glyph(id, font.getWidths(shortArrayOf(id))[0], assertNotNull(font.getPath(id), "A has an outline").bounds)
    }

    private companion object {
        const val FACE = 61
    }
}
