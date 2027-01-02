package dev.darkpyonix.composerust.foundation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.FormatOp
import dev.darkpyonix.composerust.protocol.Paint

/** Character style bits, as the 24 byte run record carries them. */
internal const val RICH_BOLD = 1
internal const val RICH_ITALIC = 2
internal const val RICH_UNDERLINE = 4
internal const val RICH_STRIKETHROUGH = 8
private const val RICH_KNOWN_FLAGS = RICH_BOLD or RICH_ITALIC or RICH_UNDERLINE or RICH_STRIKETHROUGH

/** The deepest a paragraph may be indented. */
internal const val RICH_MAX_INDENT = 8

/** Paragraph role words: Body is the ordinary paragraph. */
internal const val ROLE_BODY = 1
internal const val ROLE_TITLE = 2
internal const val ROLE_HEADING = 3
internal const val ROLE_SUBHEADING = 4
internal const val ROLE_MONOSTYLED = 5

/** List kind words. */
internal const val LIST_NONE = 0
internal const val LIST_BULLETED = 1
internal const val LIST_DASHED = 2
internal const val LIST_NUMBERED = 3

private const val CHARACTER_RUN_BYTES = 24
private const val PARAGRAPH_BYTES = 16

/** The word a mixed list kind or indent is sent as. */
private const val MIXED_WORD = 0xFFFF

/** Bit 8 of the format flags: the selection has more than one colour. */
private const val COLOR_MIXED_BIT = 1 shl 8

/** What one paragraph is. Every paragraph of the text has one, in order. */
internal data class RichParagraph(
    val role: Int = ROLE_BODY,
    val list: Int = LIST_NONE,
    val indent: Int = 0,
    val quote: Boolean = false,
) {
    val isDefault: Boolean get() = role == ROLE_BODY && list == LIST_NONE && indent == 0 && !quote
}

/** The style of one letter: its style bits and its colour's paint word, 0 for none. */
internal data class RichStyle(val flags: Int, val paint: Long) {
    val isPlain: Boolean get() = flags == 0 && paint == 0L

    companion object {
        val Plain = RichStyle(0, 0L)
    }
}

/**
 * The formatting at a selection, as its wire words: two bits for each character style from
 * the lowest bit (0 none, 1 all, 2 mixed) and bit 8 for a mixed colour; the paragraph role,
 * 0 where the paragraphs differ; the list kind and the indent, 0xFFFF where they differ;
 * the quote as 0 none, 1 all, 2 mixed; and the shared colour's paint word.
 */
internal data class RichFormatWords(
    val flags: Int,
    val role: Int,
    val list: Int,
    val indent: Int,
    val quote: Int,
    val paint: Long,
)

/** A document as the wire carries it, read and checked: every offset in UTF-16 units. */
internal class RichDocumentRead(
    val text: String,
    val styles: Array<RichStyle>,
    val paragraphs: List<RichParagraph>,
)

/**
 * The formatting a rich text field keeps while it is edited.
 *
 * The field owns its formatting the way it owns its text, so a letter typed inside a bold
 * stretch is bold without a trip to the Host. This holds the text the field shows, one
 * style for each UTF-16 unit of it, and one paragraph format for each paragraph. Every
 * edit the field makes goes through [edit], which moves the styles with the text; the
 * Host's commands go through [format] and [load].
 *
 * Offsets here are UTF-16 units, as the field's are. The wire's are UTF-8 bytes, and only
 * [encodeCharacters], [encodeParagraphs] and [decode] convert.
 */
internal class RichTextModel(initialText: String = "") {
    var text: String = initialText
        private set

    private var styles: Array<RichStyle> = Array(initialText.length) { RichStyle.Plain }
    private val paragraphFormats = ArrayList<RichParagraph>().apply {
        repeat(paragraphCount(initialText)) { add(RichParagraph()) }
    }

    /**
     * The style the next letter typed takes, set by a character command made with nothing
     * selected. A typed letter takes it, and moving the caret forgets it.
     */
    var typing: RichStyle? = null
        private set

    /** Changes whenever the text or its formatting does. Compose reads it. */
    var revision by mutableStateOf(0L)
        private set

    /** Changes whenever [typing] does, so the formatting at the caret is told again. */
    var typingRevision by mutableStateOf(0L)
        private set

    /** The style of the UTF-16 unit at [index]. */
    fun styleAt(index: Int): RichStyle = styles[index]

    /** The format of paragraph [index], counted from 0. */
    fun paragraph(index: Int): RichParagraph = paragraphFormats[index]

    val paragraphCount: Int get() = paragraphFormats.size

    /**
     * Takes an edit the field made: the whole text it now holds. The part that changed is
     * what lies between the longest common end and the common start before it, so typing,
     * deleting, pasting and an input method's composition are all one rule. A letter put
     * in takes [typing] if it is set, else the style of the first letter it replaces, else
     * that of the letter before it, else the one after it. A paragraph the edit split keeps
     * its format in both halves, except that a heading does not carry over into the line
     * after it.
     */
    fun edit(newText: String) {
        val old = text
        if (newText == old) return
        val oldLength = old.length
        val newLength = newText.length
        // The common end first, so where the change could be in more than one place it is
        // taken to be the earliest: a line break typed at the end of a line is a new line
        // after it, not a copy of the line break before the next one.
        val most = minOf(oldLength, newLength)
        var suffix = 0
        while (suffix < most && old[oldLength - 1 - suffix] == newText[newLength - 1 - suffix]) suffix++
        var prefix = 0
        while (prefix < most - suffix && old[prefix] == newText[prefix]) prefix++
        val removed = oldLength - prefix - suffix
        val inserted = newLength - prefix - suffix

        val takes = typing ?: when {
            // What replaces letters takes their style: an input method turning a jamo into a
            // syllable replaces one with the other, and the syllable stays as it was set.
            removed > 0 && old[prefix] != '\n' -> styles[prefix]
            prefix > 0 && old[prefix - 1] != '\n' -> styles[prefix - 1]
            prefix + removed < oldLength && old[prefix + removed] != '\n' -> styles[prefix + removed]
            prefix > 0 -> styles[prefix - 1]
            else -> RichStyle.Plain
        }
        val next = Array(newLength) { index ->
            when {
                index < prefix -> styles[index]
                index < prefix + inserted -> takes
                else -> styles[index - inserted + removed]
            }
        }

        val oldStarts = paragraphStarts(old)
        val split = paragraphFormats[paragraphIndexAt(oldStarts, prefix)]
        val formats = ArrayList<RichParagraph>(paragraphCount(newText))
        formats += paragraphFormats[0]
        for (index in 0 until newLength) {
            if (newText[index] != '\n') continue
            val start = index + 1
            formats += when {
                index < prefix -> paragraphFormats[oldStarts.searchSorted(start)]
                index >= prefix + inserted -> paragraphFormats[oldStarts.searchSorted(start - inserted + removed)]
                // A new line put in: the line after a heading is a body line, as a memo
                // application's is, and a list, an indent and a quote go on.
                split.role == ROLE_TITLE || split.role == ROLE_HEADING || split.role == ROLE_SUBHEADING ->
                    split.copy(role = ROLE_BODY)
                else -> split
            }
        }
        text = newText
        styles = next
        paragraphFormats.clear()
        paragraphFormats += formats
        if (inserted > 0) forgetTyping()
        revision++
    }

    /** The caret or the selection moved without an edit, so the next letter's style is forgotten. */
    fun selectionMoved() {
        forgetTyping()
    }

    private fun forgetTyping() {
        if (typing != null) {
            typing = null
            typingRevision++
        }
    }

    /**
     * Applies one command to [selection]. [value] and [paint] are as the command carries
     * them and were checked when it arrived. Answers whether anything changed.
     */
    fun format(op: FormatOp, value: Int, paint: Paint?, selection: TextRange): Boolean {
        val start = selection.min.coerceIn(0, text.length)
        val end = selection.max.coerceIn(0, text.length)
        when (op) {
            FormatOp.Bold -> return character(start, end, styleBit = RICH_BOLD, value = value)
            FormatOp.Italic -> return character(start, end, styleBit = RICH_ITALIC, value = value)
            FormatOp.Underline -> return character(start, end, styleBit = RICH_UNDERLINE, value = value)
            FormatOp.Strikethrough -> return character(start, end, styleBit = RICH_STRIKETHROUGH, value = value)
            FormatOp.Color -> return colour(start, end, paint?.let { paintBits(it) } ?: 0L)
            FormatOp.Paragraph -> paragraphs(start, end) { it.copy(role = value) }
            FormatOp.List -> paragraphs(start, end) { it.copy(list = value) }
            FormatOp.Indent -> paragraphs(start, end) { it.copy(indent = minOf(RICH_MAX_INDENT, it.indent + 1)) }
            FormatOp.Outdent -> paragraphs(start, end) { it.copy(indent = maxOf(0, it.indent - 1)) }
            FormatOp.Quote -> {
                val touched = touchedParagraphs(start, end)
                val on = when (value) {
                    0 -> false
                    1 -> true
                    else -> !touched.all { paragraphFormats[it].quote }
                }
                paragraphs(start, end) { it.copy(quote = on) }
            }
        }
        revision++
        return true
    }

    private fun character(start: Int, end: Int, styleBit: Int, value: Int): Boolean {
        if (start == end) {
            val base = typing ?: caretStyle(start)
            val on = when (value) {
                0 -> false
                1 -> true
                else -> (base.flags and styleBit) == 0
            }
            typing = base.copy(flags = if (on) base.flags or styleBit else base.flags and styleBit.inv())
            typingRevision++
            return true
        }
        val on = when (value) {
            0 -> false
            1 -> true
            else -> !(start until end).all { text[it] == '\n' || (styles[it].flags and styleBit) != 0 }
        }
        for (index in start until end) {
            val style = styles[index]
            styles[index] = style.copy(flags = if (on) style.flags or styleBit else style.flags and styleBit.inv())
        }
        revision++
        return true
    }

    private fun colour(start: Int, end: Int, bits: Long): Boolean {
        if (start == end) {
            typing = (typing ?: caretStyle(start)).copy(paint = bits)
            typingRevision++
            return true
        }
        for (index in start until end) styles[index] = styles[index].copy(paint = bits)
        revision++
        return true
    }

    private inline fun paragraphs(start: Int, end: Int, change: (RichParagraph) -> RichParagraph) {
        for (index in touchedParagraphs(start, end)) paragraphFormats[index] = change(paragraphFormats[index])
    }

    /** The paragraphs a selection reaches. A caret reaches the one it is in. */
    private fun touchedParagraphs(start: Int, end: Int): IntRange {
        val starts = paragraphStarts(text)
        val first = paragraphIndexAt(starts, start)
        // A selection that ends just after a line break does not reach the line after it.
        val last = if (end > start) paragraphIndexAt(starts, end - 1) else first
        return first..last
    }

    /** The style a caret at [offset] types in: the letter before it, else the one after it. */
    private fun caretStyle(offset: Int): RichStyle = when {
        offset > 0 && text[offset - 1] != '\n' -> styles[offset - 1]
        offset < text.length && text[offset] != '\n' -> styles[offset]
        else -> RichStyle.Plain
    }

    /**
     * Replaces the whole document with one the Host loaded. [document] was checked when it
     * arrived, so it is taken as it is.
     */
    fun load(document: RichDocumentRead) {
        text = document.text
        styles = document.styles.copyOf()
        paragraphFormats.clear()
        paragraphFormats += document.paragraphs
        forgetTyping()
        revision++
    }

    /** The formatting at [selection], which is what a format sheet shows. */
    fun formatAt(selection: TextRange): RichFormatWords {
        val start = selection.min.coerceIn(0, text.length)
        val end = selection.max.coerceIn(0, text.length)
        val letters = (start until end).filter { text[it] != '\n' }
        val seen = if (letters.isEmpty()) listOf(typing ?: caretStyle(start)) else letters.map { styles[it] }
        fun tri(bit: Int): Int {
            val count = seen.count { (it.flags and bit) != 0 }
            return when (count) {
                0 -> 0
                seen.size -> 1
                else -> 2
            }
        }
        val paints = seen.mapTo(HashSet()) { it.paint }
        val colourMixed = paints.size > 1
        val flags = tri(RICH_BOLD) or (tri(RICH_ITALIC) shl 2) or (tri(RICH_UNDERLINE) shl 4) or
            (tri(RICH_STRIKETHROUGH) shl 6) or (if (colourMixed) COLOR_MIXED_BIT else 0)
        val touched = touchedParagraphs(start, end).map { paragraphFormats[it] }
        val role = touched.map { it.role }.distinct().singleOrNull() ?: 0
        val list = touched.map { it.list }.distinct().singleOrNull() ?: MIXED_WORD
        val indent = touched.map { it.indent }.distinct().singleOrNull() ?: MIXED_WORD
        val quotes = touched.count { it.quote }
        val quote = when (quotes) {
            0 -> 0
            touched.size -> 1
            else -> 2
        }
        return RichFormatWords(flags, role, list, indent, quote, if (colourMixed) 0L else paints.single())
    }

    /**
     * The character runs as the wire carries them, 24 bytes each, offsets in UTF-8 bytes.
     * A run never crosses a line break and two neighbours never look the same, which is
     * what lets the Host's markdown give the same document back.
     */
    fun encodeCharacters(): ByteArray {
        val out = ByteArrayBuilder()
        var byte = 0
        var runStart = -1
        var runStyle = RichStyle.Plain
        var index = 0
        fun close(at: Int) {
            if (runStart >= 0) {
                out.int(runStart)
                out.int(at - runStart)
                out.int(runStyle.flags)
                out.long(runStyle.paint)
                out.int(0)
                runStart = -1
            }
        }
        while (index < text.length) {
            val codePoint = codePointAt(text, index)
            val units = (if (codePoint >= 0x10000) 2 else 1)
            val style = if (codePoint == '\n'.code) RichStyle.Plain else styles[index]
            if (style != runStyle || runStart < 0) {
                close(byte)
                if (!style.isPlain) {
                    runStart = byte
                }
                runStyle = style
            }
            byte += utf8Length(codePoint)
            index += units
        }
        close(byte)
        return out.bytes()
    }

    /** The paragraphs that are not ordinary body paragraphs, 16 bytes each. */
    fun encodeParagraphs(): ByteArray {
        val out = ByteArrayBuilder()
        var byte = 0
        var paragraph = 0
        var index = 0
        var atStart = true
        while (true) {
            if (atStart) {
                val format = paragraphFormats[paragraph]
                if (!format.isDefault) {
                    out.int(byte)
                    out.short(format.role)
                    out.short(format.list)
                    out.short(format.indent)
                    out.short(if (format.quote) 1 else 0)
                    out.int(0)
                }
                atStart = false
            }
            if (index >= text.length) break
            val codePoint = codePointAt(text, index)
            byte += utf8Length(codePoint)
            index += (if (codePoint >= 0x10000) 2 else 1)
            if (codePoint == '\n'.code) {
                paragraph++
                atStart = true
            }
        }
        return out.bytes()
    }

    companion object {
        /**
         * Reads a document as the wire carries it, or answers why it cannot be: records
         * that are not whole, reserved words that are not zero, style bits or words nobody
         * defined, runs out of range, empty, overlapping, splitting a character or saying
         * nothing, paragraphs out of order, not at the start of a line or saying nothing.
         * These are the rules the Host checks, so a document one side refuses the other
         * refuses too.
         */
        fun decode(text: String, characters: ByteArray, paragraphs: ByteArray): Result<RichDocumentRead> {
            fun refuse(message: String) = Result.failure<RichDocumentRead>(IllegalArgumentException(message))
            if (characters.size % CHARACTER_RUN_BYTES != 0) {
                return refuse("character runs are ${characters.size} bytes, not whole 24 byte records")
            }
            if (paragraphs.size % PARAGRAPH_BYTES != 0) {
                return refuse("paragraphs are ${paragraphs.size} bytes, not whole 16 byte records")
            }
            // Where each UTF-8 byte offset lands in UTF-16 units, -1 inside a character.
            val bytes = utf8Positions(text)
            val byteLength = bytes.size - 1
            val styles = Array(text.length) { RichStyle.Plain }
            var endOfLast = 0L
            for (index in 0 until characters.size / CHARACTER_RUN_BYTES) {
                val at = index * CHARACTER_RUN_BYTES
                val start = characters.int32(at).toLong() and 0xFFFF_FFFFL
                val length = characters.int32(at + 4).toLong() and 0xFFFF_FFFFL
                val flags = characters.int32(at + 8)
                val paint = characters.int64(at + 12)
                if ((flags and RICH_KNOWN_FLAGS.inv()) != 0) return refuse("run $index has unknown style bits $flags")
                if (characters.int32(at + 20) != 0) return refuse("run $index has a reserved word that is not zero")
                if (paint != 0L && paintFromBits(paint) == null) return refuse("run $index has no real paint")
                val end = start + length
                if (length == 0L || end > byteLength) return refuse("run $index is outside the text")
                if (start < endOfLast) return refuse("run $index overlaps the one before it")
                val from = bytes[start.toInt()]
                val to = bytes[end.toInt()]
                if (from < 0 || to < 0) return refuse("run $index splits a character")
                if (flags == 0 && paint == 0L) return refuse("run $index says nothing")
                val style = RichStyle(flags, paint)
                for (unit in from until to) styles[unit] = style
                endOfLast = end
            }
            val formats = ArrayList<RichParagraph>()
            repeat(paragraphCount(text)) { formats += RichParagraph() }
            val starts = paragraphStarts(text)
            var last = -1L
            for (index in 0 until paragraphs.size / PARAGRAPH_BYTES) {
                val at = index * PARAGRAPH_BYTES
                val start = paragraphs.int32(at).toLong() and 0xFFFF_FFFFL
                val role = paragraphs.int16(at + 4)
                val list = paragraphs.int16(at + 6)
                val indent = paragraphs.int16(at + 8)
                val quote = paragraphs.int16(at + 10)
                if (paragraphs.int32(at + 12) != 0) return refuse("paragraph $index has a reserved word that is not zero")
                if (role !in ROLE_BODY..ROLE_MONOSTYLED) return refuse("paragraph $index has an unknown role $role")
                if (list !in LIST_NONE..LIST_NUMBERED) return refuse("paragraph $index has an unknown list kind $list")
                if (indent > RICH_MAX_INDENT) return refuse("paragraph $index is indented $indent levels, more than $RICH_MAX_INDENT")
                if (quote > 1) return refuse("paragraph $index has a quote word $quote")
                if (start <= last) return refuse("paragraph $index is not after the one before it")
                if (start > byteLength) return refuse("paragraph $index is outside the text")
                val unit = bytes[start.toInt()]
                if (unit < 0 || (unit != 0 && text[unit - 1] != '\n')) {
                    return refuse("paragraph $index does not start a line")
                }
                val format = RichParagraph(role, list, indent, quote == 1)
                if (format.isDefault) return refuse("paragraph $index says nothing")
                formats[starts.searchSorted(unit)] = format
                last = start
            }
            return Result.success(RichDocumentRead(text, styles, formats))
        }

        /** A paint as its wire word: the kind in the high word and the value in the low. */
        fun paintBits(paint: Paint): Long = when (paint) {
            is Paint.Role -> (1L shl 32) or (paint.role.ordinal + 1).toLong()
            is Paint.Literal -> (2L shl 32) or (paint.argb.toLong() and 0xFFFF_FFFFL)
            is Paint.Asset -> (3L shl 32) or (paint.assetId.toLong() and 0xFFFF_FFFFL)
        }

        /** A paint word read back, or null for 0 and for a word that is not a paint. */
        fun paintFromBits(bits: Long): Paint? {
            val value = bits.toInt()
            return when ((bits ushr 32).toInt()) {
                1 -> ColorRole.entries.getOrNull(value - 1)?.let { Paint.Role(it) }
                2 -> Paint.Literal(value)
                3 -> Paint.Asset(value)
                else -> null
            }
        }
    }
}

/** How many paragraphs [text] has: one more than its line breaks. */
private fun paragraphCount(text: String): Int = text.count { it == '\n' } + 1

/** Where each paragraph of [text] starts, in UTF-16 units, ascending. */
internal fun paragraphStarts(text: String): IntArray {
    val starts = IntArray(paragraphCount(text))
    var paragraph = 1
    for (index in text.indices) if (text[index] == '\n') starts[paragraph++] = index + 1
    return starts
}

/**
 * Where [value] is in this ascending array, or `-(insertion point) - 1` when it is not there.
 * The standard library's `IntArray.binarySearch` exists on the JVM only, and this file is
 * compiled for Kotlin/Native too.
 */
private fun IntArray.searchSorted(value: Int): Int {
    var low = 0
    var high = size - 1
    while (low <= high) {
        val middle = (low + high) ushr 1
        val at = this[middle]
        when {
            at < value -> low = middle + 1
            at > value -> high = middle - 1
            else -> return middle
        }
    }
    return -(low + 1)
}

/** The paragraph [offset] is in. */
private fun paragraphIndexAt(starts: IntArray, offset: Int): Int {
    val found = starts.searchSorted(offset)
    return if (found >= 0) found else -found - 2
}

/** The code point at [index], or the lone surrogate there as it is. */
private fun codePointAt(text: String, index: Int): Int {
    val high = text[index]
    if (high.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
        return 0x10000 + ((high.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
    }
    return high.code
}

private fun ByteArray.int16(at: Int): Int = (this[at].toInt() and 0xFF) or ((this[at + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.int32(at: Int): Int = int16(at) or (int16(at + 2) shl 16)

private fun ByteArray.int64(at: Int): Long = (int32(at).toLong() and 0xFFFF_FFFFL) or (int32(at + 4).toLong() shl 32)

private fun utf8Length(codePoint: Int): Int = when {
    codePoint < 0x80 -> 1
    codePoint < 0x800 -> 2
    codePoint < 0x10000 -> 3
    else -> 4
}

/**
 * For each UTF-8 byte offset of [text] from 0 to its length, the UTF-16 offset it is, or -1
 * where the byte is inside a character.
 */
private fun utf8Positions(text: String): IntArray {
    var length = 0
    var index = 0
    while (index < text.length) {
        val codePoint = codePointAt(text, index)
        length += utf8Length(codePoint)
        index += (if (codePoint >= 0x10000) 2 else 1)
    }
    val positions = IntArray(length + 1) { -1 }
    var byte = 0
    index = 0
    while (index < text.length) {
        positions[byte] = index
        val codePoint = codePointAt(text, index)
        byte += utf8Length(codePoint)
        index += (if (codePoint >= 0x10000) 2 else 1)
    }
    positions[byte] = text.length
    return positions
}

/** A little-endian byte list that grows as it is written. */
private class ByteArrayBuilder {
    private var buffer = ByteArray(64)
    private var size = 0

    private fun room(count: Int) {
        if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + count))
    }

    fun short(value: Int) {
        room(2)
        buffer[size++] = value.toByte()
        buffer[size++] = (value shr 8).toByte()
    }

    fun int(value: Int) {
        room(4)
        for (shift in 0 until 32 step 8) buffer[size++] = (value shr shift).toByte()
    }

    fun long(value: Long) {
        room(8)
        for (shift in 0 until 64 step 8) buffer[size++] = (value shr shift).toByte()
    }

    fun bytes(): ByteArray = buffer.copyOf(size)
}
