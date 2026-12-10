package dev.darkpyonix.composerust.test

import androidx.compose.ui.text.TextRange
import dev.darkpyonix.composerust.foundation.LIST_BULLETED
import dev.darkpyonix.composerust.foundation.LIST_NONE
import dev.darkpyonix.composerust.foundation.LIST_NUMBERED
import dev.darkpyonix.composerust.foundation.RICH_BOLD
import dev.darkpyonix.composerust.foundation.RICH_ITALIC
import dev.darkpyonix.composerust.foundation.RICH_MAX_INDENT
import dev.darkpyonix.composerust.foundation.ROLE_BODY
import dev.darkpyonix.composerust.foundation.ROLE_HEADING
import dev.darkpyonix.composerust.foundation.ROLE_TITLE
import dev.darkpyonix.composerust.foundation.RichTextModel
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.FormatOp
import dev.darkpyonix.composerust.protocol.Paint
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The formatting a rich text field keeps while it is edited: how a command lands on the
 * selection, how the formatting moves with an edit, what the field says about the
 * selection, and the records it writes.
 */
class RichTextModelTest {

    private fun bold(model: RichTextModel, at: Int) = (model.styleAt(at).flags and RICH_BOLD) != 0

    private fun boldUnits(model: RichTextModel) = model.text.indices.filter { bold(model, it) }

    @Test
    fun fr26_1_bold_on_a_selection_bolds_only_that_stretch() {
        val model = RichTextModel("hello world")
        model.format(FormatOp.Bold, 2, null, TextRange(0, 5))
        assertEquals((0 until 5).toList(), boldUnits(model))
    }

    @Test
    fun fr26_1_letters_typed_inside_and_right_after_a_bold_stretch_are_bold() {
        val model = RichTextModel("hello world")
        model.format(FormatOp.Bold, 1, null, TextRange(0, 5))
        model.edit("helXlo world")
        assertTrue(bold(model, 3), "typed inside")
        model.edit("helXloY world")
        assertTrue(bold(model, 6), "typed right after")
        assertEquals((0 until 7).toList(), boldUnits(model))
    }

    @Test
    fun fr26_1_bold_with_nothing_selected_bolds_only_the_next_letter_typed() {
        val model = RichTextModel("ab")
        model.format(FormatOp.Bold, 2, null, TextRange(1))
        assertTrue(boldUnits(model).isEmpty(), "no letter there yet changes")
        model.edit("aXb")
        assertEquals(listOf(1), boldUnits(model))
        // The next one after that continues from the letter before it, which is bold.
        model.edit("aXYb")
        assertEquals(listOf(1, 2), boldUnits(model))
        // Moving the caret forgets a style set for a letter not yet typed.
        model.format(FormatOp.Italic, 1, null, TextRange(0))
        model.selectionMoved()
        model.edit("ZaXYb")
        assertEquals(0, model.styleAt(0).flags and RICH_ITALIC)
    }

    @Test
    fun fr26_1_hangul_composed_inside_a_bold_stretch_is_bold() {
        // An input method's composition reaches the model as ordinary edits: the jamo, then
        // the syllable replacing it, then the committed syllable.
        val model = RichTextModel("가나")
        model.format(FormatOp.Bold, 1, null, TextRange(0, 2))
        model.edit("가ㅎ나")
        model.edit("가하나")
        model.edit("가한나")
        assertEquals(listOf(0, 1, 2), boldUnits(model))
    }

    @Test
    fun fr26_1_paragraph_commands_reach_every_paragraph_the_selection_touches() {
        val model = RichTextModel("one\ntwo\nthree")
        // From inside the first line to inside the second.
        model.format(FormatOp.Paragraph, ROLE_HEADING, null, TextRange(1, 5))
        assertEquals(ROLE_HEADING, model.paragraph(0).role)
        assertEquals(ROLE_HEADING, model.paragraph(1).role)
        assertEquals(ROLE_BODY, model.paragraph(2).role)
        // A selection that ends just after a line break does not reach the line after it.
        model.format(FormatOp.List, LIST_BULLETED, null, TextRange(0, 4))
        assertEquals(LIST_BULLETED, model.paragraph(0).list)
        assertEquals(LIST_NONE, model.paragraph(1).list)
        // A caret reaches its own paragraph.
        model.format(FormatOp.List, LIST_NUMBERED, null, TextRange(10))
        assertEquals(LIST_NUMBERED, model.paragraph(2).list)
    }

    @Test
    fun fr26_1_indent_and_outdent_stay_between_zero_and_eight() {
        val model = RichTextModel("line")
        repeat(RICH_MAX_INDENT + 3) { model.format(FormatOp.Indent, 0, null, TextRange(0)) }
        assertEquals(RICH_MAX_INDENT, model.paragraph(0).indent)
        repeat(RICH_MAX_INDENT + 3) { model.format(FormatOp.Outdent, 0, null, TextRange(0)) }
        assertEquals(0, model.paragraph(0).indent)
    }

    @Test
    fun fr26_1_a_new_line_in_a_list_continues_it_and_after_a_heading_is_body() {
        val model = RichTextModel("item\ntitle")
        model.format(FormatOp.List, LIST_NUMBERED, null, TextRange(0))
        model.format(FormatOp.Paragraph, ROLE_TITLE, null, TextRange(6))
        model.edit("item\nnext\ntitle")
        assertEquals(LIST_NUMBERED, model.paragraph(1).list, "the new item")
        assertEquals(ROLE_TITLE, model.paragraph(2).role, "the title moved down with its line")
        model.edit("item\nnext\ntitle\n")
        assertEquals(ROLE_BODY, model.paragraph(3).role)
        // Joining two lines keeps the first one's format.
        model.edit("itemnext\ntitle\n")
        assertEquals(3, model.paragraphCount)
        assertEquals(LIST_NUMBERED, model.paragraph(0).list)
    }

    @Test
    fun fr26_1_a_selection_across_bold_and_plain_reports_bold_as_mixed() {
        val model = RichTextModel("bold plain")
        model.format(FormatOp.Bold, 1, null, TextRange(0, 4))
        assertEquals(1, model.formatAt(TextRange(0, 4)).flags and 3, "all bold")
        assertEquals(2, model.formatAt(TextRange(2, 7)).flags and 3, "mixed")
        assertEquals(0, model.formatAt(TextRange(6, 9)).flags and 3, "none")
        // A caret answers for the letter it would type.
        assertEquals(1, model.formatAt(TextRange(4)).flags and 3)
    }

    @Test
    fun fr26_1_the_format_reports_mixed_paragraphs_and_colours() {
        val model = RichTextModel("a\nb")
        model.format(FormatOp.Paragraph, ROLE_TITLE, null, TextRange(0))
        model.format(FormatOp.Color, 0, Paint.Role(ColorRole.Primary), TextRange(0, 1))
        val mixed = model.formatAt(TextRange(0, 3))
        assertEquals(0, mixed.role)
        assertEquals(1 shl 8, mixed.flags and (1 shl 8))
        assertEquals(0L, mixed.paint)
        val first = model.formatAt(TextRange(0, 1))
        assertEquals(ROLE_TITLE, first.role)
        assertEquals(RichTextModel.paintBits(Paint.Role(ColorRole.Primary)), first.paint)
    }

    @Test
    fun fr26_1_what_the_field_writes_loads_back_to_the_same_document() {
        val model = RichTextModel("제목\n굵게 보통\n항목")
        model.format(FormatOp.Paragraph, ROLE_TITLE, null, TextRange(0))
        model.format(FormatOp.Bold, 1, null, TextRange(3, 5))
        model.format(FormatOp.Italic, 1, null, TextRange(6, 8))
        model.format(FormatOp.Color, 0, Paint.Literal(0xFFCC3300.toInt()), TextRange(6, 8))
        model.format(FormatOp.List, LIST_NUMBERED, null, TextRange(10))
        model.format(FormatOp.Quote, 2, null, TextRange(10))
        val characters = model.encodeCharacters()
        val paragraphs = model.encodeParagraphs()
        // The same bytes the Host's test reads (fr26_1_what_the_field_writes_is_read_and_stored_by_the_host).
        val expectedCharacters = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).also { buffer ->
            for ((start, flags, paint) in listOf(Triple(7, 1, 0L), Triple(14, 2, (2L shl 32) or 0xFFCC3300L))) {
                buffer.putInt(start).putInt(6).putInt(flags).putLong(paint).putInt(0)
            }
        }.array()
        val expectedParagraphs = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).also { buffer ->
            buffer.putInt(0).putShort(2).putShort(0).putShort(0).putShort(0).putInt(0)
            buffer.putInt(21).putShort(1).putShort(3).putShort(0).putShort(1).putInt(0)
        }.array()
        assertEquals(expectedCharacters.toList(), characters.toList())
        assertEquals(expectedParagraphs.toList(), paragraphs.toList())

        val again = RichTextModel()
        again.load(RichTextModel.decode(model.text, characters, paragraphs).getOrThrow())
        assertEquals(model.text, again.text)
        for (index in model.text.indices) assertEquals(model.styleAt(index), again.styleAt(index), "unit $index")
        for (index in 0 until model.paragraphCount) assertEquals(model.paragraph(index), again.paragraph(index))
        assertEquals(characters.toList(), again.encodeCharacters().toList())
        assertEquals(paragraphs.toList(), again.encodeParagraphs().toList())
    }

    @Test
    fun fr26_1_a_run_never_crosses_a_line_break() {
        val model = RichTextModel("ab\ncd")
        model.format(FormatOp.Bold, 1, null, TextRange(0, 5))
        // Two runs, one a line, each two bytes, so the Host's markdown gives them back.
        assertEquals(48, model.encodeCharacters().size)
    }

    @Test
    fun fr26_1_a_plain_document_writes_no_records() {
        val model = RichTextModel("plain\ntext")
        assertEquals(0, model.encodeCharacters().size)
        assertEquals(0, model.encodeParagraphs().size)
    }

    @Test
    fun fr26_1_records_that_do_not_hold_together_are_refused() {
        assertTrue(RichTextModel.decode("ab", ByteArray(24), ByteArray(0)).isFailure)
        assertTrue(RichTextModel.decode("ab", ByteArray(0), ByteArray(15)).isFailure)
        assertNull(RichTextModel.paintFromBits(0L))
        assertNull(RichTextModel.paintFromBits(9L shl 32))
    }
}
