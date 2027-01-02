package dev.darkpyonix.composerust.test

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.FontLoadResult
import dev.darkpyonix.composerust.design.BundledFace
import dev.darkpyonix.composerust.design.bundledFamily
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.SkiaFontFile
import dev.darkpyonix.composerust.ui.node.TableError
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.Typeface

/**
 * A font file the application registers is held in memory once.
 *
 * The renderer copies the file into Skia when it is registered, and every typeface Compose
 * makes for the face is made from that copy. A font made from the byte array instead keeps
 * the array alive as long as the face is registered, and Skia makes its own copy beside it
 * when Compose loads the face: a measured macOS process held 7.1 MB of font files in the
 * Kotlin heap and 6.4 MB of the same files again in Skia.
 *
 * Compose lets a typeface go from its own cache a minute after it was last asked for, and
 * loads the face again from the font when it is next needed. So a font that dropped its
 * bytes after the first load would fail later, and the tests here load each face from a
 * resolver of its own after the byte array has been collected.
 */
class FontSingleCopyTest {

    @Test
    fun nfr3_a_registered_font_file_is_not_kept_as_a_byte_array() {
        val cache = AssetCache()
        val file = registerFont(cache, FACE, TinyIconFont.build(family = "Tiny Once"))
        assertTrue(collected(file), "the registered font's byte array is still reachable after registration")
        assertNotNull(cache.asset(FACE) as? Asset.Font, "the face is still registered")
    }

    @Test
    fun nfr3_a_font_whose_byte_array_is_gone_still_loads_in_compose() {
        val cache = AssetCache()
        val file = registerFont(cache, FACE, TinyIconFont.build(family = "Tiny Reload"))
        assertTrue(collected(file), "the registered font's byte array is still reachable after registration")
        val font = cache.asset(FACE) as Asset.Font
        // Twice, each from a resolver of its own: the second is Compose loading the face
        // again after its cache let the first typeface go.
        repeat(2) { round ->
            val typeface = load(font.family, FontWeight.Normal, FontStyle.Normal)
            assertNotEquals(0.toShort(), typeface.getUTF32Glyph('A'.code), "load ${round + 1} has the face's glyph for A")
            assertNotEquals(0.toShort(), typeface.getUTF32Glyph(TinyIconFont.CODE_POINT), "load ${round + 1} has the icon glyph")
        }
        assertTrue(font.face!!.hasGlyph('A'.code))
    }

    /**
     * Each face of a family keeps an identity of its own, so a regular, a bold and an italic
     * of one family name are three faces Compose chooses between by weight and slant, with
     * their byte arrays gone.
     */
    @Test
    fun fr48_the_faces_of_a_family_resolve_to_their_own_typefaces_without_their_bytes() {
        val cache = AssetCache()
        val files = listOf(
            registerFont(cache, REGULAR, TinyIconFont.build(family = "Tiny Faces", weight = 400, advance = 1500)),
            registerFont(cache, BOLD, TinyIconFont.build(family = "Tiny Faces", weight = 700, advance = 1000)),
            registerFont(cache, ITALIC, TinyIconFont.build(family = "Tiny Faces", weight = 400, advance = 1250, italic = true)),
        )
        assertNull(cache.register(STACK, AssetKind.Font.ordinal + 1, stack(listOf(REGULAR, BOLD, ITALIC))))
        files.forEachIndexed { at, file -> assertTrue(collected(file), "face ${at + 1}'s byte array is still reachable") }

        val family = (cache.asset(STACK) as Asset.Font).family
        val regular = load(family, FontWeight.Normal, FontStyle.Normal)
        val bold = load(family, FontWeight.Bold, FontStyle.Normal)
        val italic = load(family, FontWeight.Normal, FontStyle.Italic)
        assertEquals(400, regular.fontStyle.weight.value)
        assertEquals(700, bold.fontStyle.weight.value)
        assertEquals(3, setOf(regular.uniqueId, bold.uniqueId, italic.uniqueId).size, "three faces, three typefaces")
        // Each face's glyph has its own width, so the width says which file the typeface is.
        assertEquals(1500f, advance(regular), 1f, "the regular face")
        assertEquals(1000f, advance(bold), 1f, "the bold face")
        assertEquals(1250f, advance(italic), 1f, "the italic face")
    }

    /** A variable face is several fonts of one file, and they share the one copy. */
    @Test
    fun nfr3_a_variable_font_file_is_not_kept_as_a_byte_array_and_still_varies() {
        val cache = AssetCache()
        val file = registerFont(cache, FACE, TinyIconFont.buildVariable(family = "Tiny Varied"))
        assertTrue(collected(file), "the variable font's byte array is still reachable after registration")
        val family = (cache.asset(FACE) as Asset.Font).family
        val light = advance(load(family, FontWeight(300), FontStyle.Normal))
        val bold = advance(load(family, FontWeight.Bold, FontStyle.Normal))
        assertTrue(bold > light, "weight 700 draws wider than 300: $bold against $light")
    }

    /**
     * Compose's own caches may still hold the font after the Host let go of it, so the font
     * must not lead to the file any more, nor to one that is closed.
     */
    @Test
    fun nfr3_a_released_font_lets_go_of_skias_copy_too() {
        val cache = AssetCache()
        registerFont(cache, FACE, TinyIconFont.build(family = "Tiny Released"))
        val font = cache.asset(FACE) as Asset.Font
        val file = font.files.single() as SkiaFontFile
        val copy = file.read()
        assertTrue(copy.size > 0, "Skia has the file while the font is registered")
        cache.release(FACE)
        assertTrue(copy.isClosed, "Skia's copy is closed with the release")
        assertEquals(0, file.read().size, "a late loader reads an empty file, not a closed one")
    }

    /** A font that is part of the program, named by its address, is not copied by either side. */
    @Test
    fun nfr3_a_font_sent_by_address_is_read_in_place() {
        val cache = AssetCache()
        val program = inProgram(TinyIconFont.build(family = "Tiny Placed"))
        assertNull(cache.registerStaticFont(FACE, program.writableData(), program.size))
        val font = cache.asset(FACE) as Asset.Font
        val read = (font.files.single() as SkiaFontFile).read()
        assertEquals(program.writableData(), read.writableData(), "Skia has the program's own bytes")
        assertEquals(program.size, read.size)
        repeat(2) { round ->
            val typeface = load(font.family, FontWeight.Normal, FontStyle.Normal)
            assertNotEquals(0.toShort(), typeface.getUTF32Glyph('A'.code), "load ${round + 1} has the face's glyph for A")
        }
        assertTrue(font.face!!.hasGlyph('A'.code))
    }

    /**
     * After a release nothing new is read from the address. A typeface made before it may still
     * look there, and finds the program's bytes.
     */
    @Test
    fun nfr3_a_released_font_is_not_read_from_its_address_again() {
        val cache = AssetCache()
        val program = inProgram(TinyIconFont.build(family = "Tiny Left", advance = 1100))
        assertNull(cache.registerStaticFont(FACE, program.writableData(), program.size))
        val font = cache.asset(FACE) as Asset.Font
        val file = font.files.single() as SkiaFontFile
        val before = load(font.family, FontWeight.Normal, FontStyle.Normal)
        assertNull(cache.release(FACE))
        assertNull(cache.asset(FACE), "the id is nobody's")
        assertEquals(0, file.read().size, "a late loader reads an empty file, not the address")
        assertEquals(1100f, advance(before), 1f, "the typeface made before the release")
    }

    /** The id's new font is read at its own address, and the old address is not read again. */
    @Test
    fun nfr3_a_font_registered_again_is_read_from_its_new_address() {
        val cache = AssetCache()
        val first = inProgram(TinyIconFont.build(family = "Tiny Moved", advance = 1000))
        val second = inProgram(TinyIconFont.build(family = "Tiny Moved", advance = 1500))
        assertNull(cache.registerStaticFont(FACE, first.writableData(), first.size))
        val old = (cache.asset(FACE) as Asset.Font).files.single() as SkiaFontFile
        assertNull(cache.registerStaticFont(FACE, second.writableData(), second.size))
        assertEquals(0, old.read().size, "the first file was let go of")
        val font = cache.asset(FACE) as Asset.Font
        assertEquals(second.writableData(), (font.files.single() as SkiaFontFile).read().writableData())
        assertEquals(1500f, advance(load(font.family, FontWeight.Normal, FontStyle.Normal)), 1f)

        // Bytes the application owns, under the same id: Skia has a copy of its own again.
        assertNull(cache.register(FACE, AssetKind.Font.ordinal + 1, TinyIconFont.build(family = "Tiny Moved", advance = 1250)))
        val owned = cache.asset(FACE) as Asset.Font
        assertNotEquals(second.writableData(), (owned.files.single() as SkiaFontFile).read().writableData())
        assertEquals(1250f, advance(load(owned.family, FontWeight.Normal, FontStyle.Normal)), 1f)
    }

    /** A record that names no memory is refused before anything is read, and so is a file that is no font. */
    @Test
    fun nfr3_a_static_font_that_cannot_be_read_is_reported() {
        val cache = AssetCache()
        val program = inProgram(ByteArray(64) { 7 })
        for ((address, length) in listOf(0L to 64, program.writableData() to 0, program.writableData() to -1, program.writableData() to 64)) {
            val error = assertNotNull(cache.registerStaticFont(FACE, address, length), "$length bytes at $address")
            assertEquals(TableError.UNREADABLE_ASSET, error.code)
            assertNull(cache.asset(FACE))
        }
    }

    @Test
    fun nfr3_a_bundled_family_does_not_keep_its_files() {
        val (family, file) = bundled(TinyIconFont.build(family = "Tiny Bundled", weight = 700))
        assertTrue(collected(file), "the bundled face's byte array is still reachable")
        val typeface = load(family, FontWeight.Bold, FontStyle.Normal)
        assertEquals(700, typeface.fontStyle.weight.value)
        assertNotEquals(0.toShort(), typeface.getUTF32Glyph('A'.code))
    }

    /**
     * Registers [bytes] as a font and returns a weak reference to them. The array is a
     * parameter here, so once this returns nothing in the test holds it.
     */
    private fun registerFont(cache: AssetCache, id: Int, bytes: ByteArray): WeakReference<ByteArray> {
        assertNull(cache.register(id, AssetKind.Font.ordinal + 1, bytes), "asset $id registers")
        return WeakReference(bytes)
    }

    /** [bytes] in native memory, standing for a file the program was built with. */
    private fun inProgram(bytes: ByteArray): Data = Data.makeFromBytes(bytes).also(program::add)

    /** Kept for as long as the test, as a program's own bytes are. */
    private val program = ArrayList<Data>()

    private fun bundled(bytes: ByteArray): Pair<FontFamily, WeakReference<ByteArray>> =
        bundledFamily(listOf(BundledFace("Tiny-Bold.ttf", 700, italic = false) to bytes)) to WeakReference(bytes)

    /** The typeface a resolver that has never loaded [family] gives for the weight and slant. */
    private fun load(family: FontFamily, weight: FontWeight, style: FontStyle): Typeface {
        val result = createFontFamilyResolver().resolve(family, weight, style).value
        val loaded = assertNotNull(result as? FontLoadResult, "the family resolves to a loaded font, not $result")
        return assertNotNull(loaded.typeface, "the loaded font has a typeface")
    }

    /** How wide [typeface] draws `A`, in font units (the test faces have 1000 to the em). */
    private fun advance(typeface: Typeface): Float {
        val font = Font(typeface, TinyIconFont.UNITS_PER_EM.toFloat())
        return try {
            font.getWidths(shortArrayOf(typeface.getUTF32Glyph('A'.code)))[0]
        } finally {
            font.close()
        }
    }

    /** Whether [reference] is cleared once the collector has been asked to run. */
    private fun collected(reference: WeakReference<*>): Boolean {
        repeat(50) {
            if (reference.get() == null) return true
            System.gc()
            Thread.sleep(20)
        }
        return reference.get() == null
    }

    /** A stack asset of one family, as compose-rust's `FontStack::to_bytes` writes it. */
    private fun stack(faces: List<Int>): ByteArray {
        val out = ByteBuffer.allocate((4 + faces.size) * 4).order(ByteOrder.LITTLE_ENDIAN)
        out.put("CRFS".encodeToByteArray())
        out.putInt(1)
        out.putInt(1)
        out.putInt(faces.size)
        for (face in faces) out.putInt(face)
        return out.array()
    }

    private companion object {
        const val FACE = 51
        const val REGULAR = 52
        const val BOLD = 53
        const val ITALIC = 54
        const val STACK = 55
    }
}
