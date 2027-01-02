package dev.darkpyonix.composerust.test

import androidx.compose.ui.text.TextRange
import dev.darkpyonix.composerust.foundation.RICH_BOLD
import dev.darkpyonix.composerust.foundation.ROLE_HEADING
import dev.darkpyonix.composerust.foundation.RichTextModel
import dev.darkpyonix.composerust.protocol.FormatOp
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A rich text field's formatting, written and read back by the Android build of the shared
 * model.
 *
 * The model is the one file every renderer compiles, so this is the desktop case run again on
 * this platform's compiler. The field on screen is not here: a `ComposeView` needs its
 * libraries' resources, and a unit test has none.
 */
class AndroidRichTextTest {
    @Test
    fun fr26_1_android_formatting_reads_back_as_it_was_written() {
        val text = "굵게 보통\nplain"
        val model = RichTextModel(text)
        model.format(FormatOp.Bold, 1, null, TextRange(0, 2))
        model.format(FormatOp.Paragraph, ROLE_HEADING, null, TextRange(0))

        val read = RichTextModel()
        read.load(RichTextModel.decode(text, model.encodeCharacters(), model.encodeParagraphs()).getOrThrow())

        assertEquals(text, read.text)
        assertEquals(listOf(0, 1), read.text.indices.filter { (read.styleAt(it).flags and RICH_BOLD) != 0 })
        assertEquals(ROLE_HEADING, read.paragraph(0).role)
        assertEquals(model.paragraph(1), read.paragraph(1))
    }
}
