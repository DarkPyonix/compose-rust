package dev.darkpyonix.composerust.test

/**
 * A TrueType font with one glyph, a filled block one and a half em wide, at one private use
 * code point the way an icon font such as codicon puts its glyphs, and at `A` as well.
 *
 * Built here rather than checked in, so a test of icon fonts carries no font file and no
 * licence with it, and so what the glyph is, and how wide, is written down where the test
 * can read it. One and a half em is a width no other face gives either character, so text
 * that comes out exactly that wide was set in this font and in no fallback.
 *
 * Common Kotlin with no `java.nio`, because the Kotlin/Native, iOS and web renderers run the
 * same font tests from this file as the desktop renderer.
 */
internal object TinyIconFont {
    const val UNITS_PER_EM = 1000

    /** How wide the glyph is, in units: one and a half em. */
    const val ADVANCE = 1500

    /** The glyph's width as a share of the font size. */
    const val WIDTH_PER_SIZE = ADVANCE.toFloat() / UNITS_PER_EM

    /** Where codicon puts its first glyph, which is as good a place as any. */
    const val CODE_POINT = 0xEA60

    private const val LATIN_A = 0x41

    /**
     * The font, with its one glyph at [codePoint] and at `A`.
     *
     * [family] is the family name the file gives, [weight] the weight it declares,
     * [italic] whether it declares itself italic, and [advance] how wide the glyph is in
     * units, so a test can tell two faces apart by the width of what they draw.
     */
    fun build(
        codePoint: Int = CODE_POINT,
        family: String = "Tiny Icons",
        weight: Int = 400,
        advance: Int = ADVANCE,
        italic: Boolean = false,
    ): ByteArray {
        return assemble(
            mapOf(
                "OS/2" to os2(codePoint, weight, advance, italic),
                "cmap" to cmap(codePoint),
                "glyf" to glyf(advance),
                "head" to head(advance),
                "hhea" to hhea(advance),
                "hmtx" to hmtx(advance),
                "loca" to loca(),
                "maxp" to maxp(),
                "name" to name(family),
                "post" to post(),
            ),
        )
    }

    /**
     * A variable TrueType font with a `wght` axis from [minWeight] to [maxWeight] (default
     * [defaultWeight]), where glyph 1 (`A` and [codePoint]) widens linearly along `wght`
     * by [deltaAtMin] at [minWeight] and [deltaAtMax] at [maxWeight].
     *
     * Both `gvar` (outline and phantom points) and `HVAR` (horizontal advance metrics) are
     * written so CoreText, FreeType and DirectWrite all produce the same varied advance.
     */
    fun buildVariable(
        codePoint: Int = CODE_POINT,
        family: String = "Tiny Variable",
        minWeight: Int = 100,
        defaultWeight: Int = 400,
        maxWeight: Int = 900,
        defaultAdvance: Int = 1200,
        deltaAtMin: Int = -600,
        deltaAtMax: Int = 1000,
    ): ByteArray {
        val maxAdvance = maxOf(defaultAdvance, defaultAdvance + deltaAtMin, defaultAdvance + deltaAtMax)
        return assemble(
            mapOf(
                "HVAR" to hvar(deltaAtMin, deltaAtMax),
                "OS/2" to os2(codePoint, defaultWeight, defaultAdvance, italic = false),
                "cmap" to cmap(codePoint),
                "fvar" to fvar(minWeight, defaultWeight, maxWeight),
                "glyf" to glyf(defaultAdvance),
                "gvar" to gvar(deltaAtMin, deltaAtMax),
                "head" to head(maxAdvance),
                "hhea" to hhea(maxAdvance),
                "hmtx" to hmtx(defaultAdvance),
                "loca" to loca(),
                "maxp" to maxp(),
                "name" to name(family, includeWeightAxis = true),
                "post" to post(),
            ),
        )
    }

    /**
     * The tables behind a directory, in the order of their tags as a font file lists them.
     */
    private fun assemble(unsorted: Map<String, ByteArray>): ByteArray {
        val tables = unsorted.entries.sortedBy { it.key }.map { it.key to it.value }
        val count = tables.size
        var power = 1
        var selector = 0
        while (power * 2 <= count) {
            power *= 2
            selector++
        }
        val directory = 12 + 16 * count
        val total = directory + tables.sumOf { padded(it.second.size) }
        val out = TableWriter(total)
        out.putInt(0x00010000)
        out.putShort(count.toShort())
        out.putShort((power * 16).toShort())
        out.putShort(selector.toShort())
        out.putShort((count * 16 - power * 16).toShort())
        var offset = directory
        for ((tag, data) in tables) {
            out.put(tag.encodeToByteArray())
            out.putInt(checksum(data))
            out.putInt(offset)
            out.putInt(data.size)
            offset += padded(data.size)
        }
        for ((_, data) in tables) {
            out.put(data)
            repeat(padded(data.size) - data.size) { out.put(0) }
        }
        return out.finish()
    }

    private fun padded(size: Int) = (size + 3) / 4 * 4

    private fun checksum(data: ByteArray): Int {
        val padded = data.copyOf(padded(data.size))
        var sum = 0
        for (at in padded.indices step 4) {
            sum += ((padded[at].toInt() and 0xFF) shl 24) or
                ((padded[at + 1].toInt() and 0xFF) shl 16) or
                ((padded[at + 2].toInt() and 0xFF) shl 8) or
                (padded[at + 3].toInt() and 0xFF)
        }
        return sum
    }

    private fun table(size: Int, write: TableWriter.() -> Unit): ByteArray {
        val writer = TableWriter(size)
        writer.write()
        return writer.finish()
    }

    /** UTF-16, high byte first, which is how a Windows `name` record spells a string. */
    private fun utf16be(text: String): ByteArray {
        val out = ByteArray(text.length * 2)
        for ((index, char) in text.withIndex()) {
            out[2 * index] = (char.code shr 8).toByte()
            out[2 * index + 1] = char.code.toByte()
        }
        return out
    }

    /** Big-endian writes into a table of a size declared up front. */
    private class TableWriter(private val size: Int) {
        private val bytes = ByteArray(size)
        private var at = 0

        fun put(value: Byte) {
            bytes[at++] = value
        }

        fun put(values: ByteArray) {
            values.copyInto(bytes, at)
            at += values.size
        }

        fun short(value: Int) {
            put((value shr 8).toByte())
            put(value.toByte())
        }

        fun putShort(value: Short) = short(value.toInt())

        fun putInt(value: Int) {
            short(value ushr 16)
            short(value)
        }

        fun putLong(value: Long) {
            putInt((value ushr 32).toInt())
            putInt(value.toInt())
        }

        fun finish(): ByteArray {
            check(at == size) { "a table was declared at $size bytes and written $at" }
            return bytes
        }
    }

    private fun head(advance: Int) = table(54) {
        putInt(0x00010000)
        putInt(0x00010000)
        putInt(0)
        putInt(0x5F0F3CF5)
        short(0x000B)
        short(UNITS_PER_EM)
        putLong(0)
        putLong(0)
        short(0)
        short(0)
        short(advance)
        short(800)
        short(0)
        short(8)
        short(2)
        short(0)
        short(0)
    }

    private fun hhea(advance: Int) = table(36) {
        putInt(0x00010000)
        short(800)
        short(-200)
        short(0)
        short(advance)
        short(0)
        short(0)
        short(advance)
        short(1)
        short(0)
        short(0)
        repeat(4) { short(0) }
        short(0)
        short(2)
    }

    private fun maxp() = table(32) {
        putInt(0x00010000)
        short(2)
        short(4)
        short(1)
        repeat(2) { short(0) }
        short(2)
        repeat(8) { short(0) }
    }

    /** The empty `.notdef` and the block, with no side bearing. */
    private fun hmtx(advance: Int) = table(8) {
        short(UNITS_PER_EM / 2)
        short(0)
        short(advance)
        short(0)
    }

    /** One contour, four points on the curve, from the origin to the advance by 800 units. */
    private fun glyf(advance: Int) = table(36) {
        short(1)
        short(0)
        short(0)
        short(advance)
        short(800)
        short(3)
        short(0)
        repeat(4) { put(1) }
        short(0)
        short(advance)
        short(0)
        short(-advance)
        short(0)
        short(0)
        short(800)
        short(0)
        short(0)
    }

    /** Short offsets, in halves: `.notdef` is empty and the square takes all 36 bytes. */
    private fun loca() = table(6) {
        short(0)
        short(0)
        short(18)
    }

    /** One Windows Unicode subtable: `A` and [codePoint] to the block, all else to nothing. */
    private fun cmap(codePoint: Int) = table(52) {
        short(0)
        short(1)
        short(3)
        short(1)
        putInt(12)
        // Format 4, three segments: `A`, the code point, and the closing 0xFFFF. A reader
        // looks for the first segment that ends at or after a letter, so they go in order.
        val (first, second) = listOf(LATIN_A, codePoint).sorted()
        short(4)
        short(40)
        short(0)
        short(6)
        short(4)
        short(1)
        short(2)
        short(first)
        short(second)
        short(0xFFFF)
        short(0)
        short(first)
        short(second)
        short(0xFFFF)
        short((1 - first) and 0xFFFF)
        short((1 - second) and 0xFFFF)
        short(1)
        short(0)
        short(0)
        short(0)
    }

    private fun name(familyName: String, includeWeightAxis: Boolean = false): ByteArray {
        val family = utf16be(familyName)
        val style = utf16be("Regular")
        val records = buildList {
            add(Triple(1, family, 0))
            add(Triple(2, style, family.size))
            if (includeWeightAxis) {
                add(Triple(256, utf16be("Weight"), family.size + style.size))
            }
        }
        val stringsSize = records.sumOf { it.second.size }
        val headerAndRecords = 6 + 12 * records.size
        return table(headerAndRecords + stringsSize) {
            short(0)
            short(records.size)
            short(headerAndRecords)
            for ((id, text, at) in records) {
                short(3)
                short(1)
                short(0x409)
                short(id)
                short(text.size)
                short(at)
            }
            for ((_, text, _) in records) put(text)
        }
    }

    /** Font Variations table with one `wght` axis and no named instances. */
    private fun fvar(minWeight: Int, defaultWeight: Int, maxWeight: Int) = table(36) {
        short(1)
        short(0)
        short(16)
        short(2)
        short(1)
        short(20)
        short(0)
        short(8)
        put("wght".encodeToByteArray())
        putInt(minWeight shl 16)
        putInt(defaultWeight shl 16)
        putInt(maxWeight shl 16)
        short(0)
        short(256)
    }

    /** Horizontal Metrics Variations table: direct glyph-id mapping for the two glyphs. */
    private fun hvar(deltaAtMin: Int, deltaAtMax: Int) = table(66) {
        // Header (20 bytes)
        short(1)
        short(0)
        putInt(20)
        putInt(0)
        putInt(0)
        putInt(0)
        // ItemVariationStore (12 bytes)
        short(1)
        putInt(12)
        short(1)
        putInt(28)
        // VariationRegionList (16 bytes): 1 axis, 2 regions ([-1,-1,0] and [0,1,1] in F2DOT14)
        short(1)
        short(2)
        short(-0x4000)
        short(-0x4000)
        short(0)
        short(0)
        short(0x4000)
        short(0x4000)
        // ItemVariationData (18 bytes): 2 items, 2 word deltas, 2 regions [0, 1]
        short(2)
        short(2)
        short(2)
        short(0)
        short(1)
        // Glyph 0 (.notdef)
        short(0)
        short(0)
        // Glyph 1 (block)
        short(deltaAtMin)
        short(deltaAtMax)
    }

    /** Glyph Variations table: widens glyph 1's right edge and right phantom point along `wght`. */
    private fun gvar(deltaAtMin: Int, deltaAtMax: Int) = table(80) {
        // Header (20 bytes)
        short(1)
        short(0)
        short(1)
        short(2)
        putInt(26)
        short(2)
        short(0)
        putInt(30)
        // glyphVariationDataOffsets (6 bytes, uint16 in half-bytes): glyph 0 empty, glyph 1 = 50 bytes
        short(0)
        short(0)
        short(25)
        // sharedTuples (4 bytes): peak -1.0, peak +1.0 in F2DOT14
        short(-0x4000)
        short(0x4000)
        // GlyphVariationData for glyph 1 (50 bytes): 2 tuples, data at +12
        short(2)
        short(12)
        // Each tuple says which points it moves, in point numbers of its own (0x2000). A tuple
        // with no point numbers at all is read as "every point" by CoreText and skipped by
        // FreeType, which then varies the advance from HVAR and leaves the outline as it is.
        // TupleVariationHeader 0 (19 bytes of serialized data, shared tuple 0)
        short(19)
        short(0x2000)
        // TupleVariationHeader 1 (19 bytes of serialized data, shared tuple 1)
        short(19)
        short(0x2001)
        for (delta in listOf(deltaAtMin, deltaAtMax)) {
            // Packed point numbers: a count of 0 is every point of the glyph.
            put(0)
            // 8 points (4 contour + 4 phantom): X deltas as 16-bit run, Y deltas all zero.
            put(0x47.toByte())
            short(0)
            short(delta)
            short(delta)
            short(0)
            short(0)
            short(delta)
            short(0)
            short(0)
            put(0x87.toByte())
        }
    }

    private fun post() = table(32) {
        putInt(0x00030000)
        putInt(0)
        short(-100)
        short(50)
        putInt(0)
        repeat(4) { putInt(0) }
    }

    private fun os2(codePoint: Int, weight: Int, advance: Int, italic: Boolean) = table(96) {
        short(4)
        short(advance)
        short(weight)
        short(5)
        short(0)
        for (value in listOf(650, 600, 0, 75, 650, 600, 0, 350, 50, 300)) short(value)
        short(0)
        repeat(10) { put(0) }
        // Bit 0 of the Unicode ranges is Basic Latin, and bit 60 the Private Use Area.
        putInt(1)
        putInt(1 shl 28)
        putInt(0)
        putInt(0)
        put("NONE".encodeToByteArray())
        // fsSelection: bit 0 is italic, bit 6 regular.
        short(if (italic) 0x0001 else 0x0040)
        short(LATIN_A)
        short(codePoint)
        short(800)
        short(-200)
        short(0)
        short(800)
        short(200)
        putInt(1)
        putInt(0)
        short(500)
        short(700)
        short(0)
        short(32)
        short(1)
    }
}
