package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.Typeface as ComposeTypeface
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.foundation.codeEditorLook
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.NodeTable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontFeature
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Point
import org.jetbrains.skia.shaper.Shaper
import org.jetbrains.skia.shaper.ShapingOptions

/**
 * OpenType features on a `CodeEditor`: the editor's text is set with them, so a coding font's
 * ligatures can be turned off and `->` drawn as two glyphs, while the line numbers keep the
 * design system's features and an editor that asks for none is set as before.
 */
class CodeEditorFontFeatureTest {
    private val theme = resolveTheme(
        Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false),
        HostPlatform.Unknown,
        systemDark = false,
        highContrast = { false },
    )

    private fun records(vararg features: Pair<String, Int>): ByteArray {
        val buffer = ByteBuffer.allocate(8 * features.size).order(ByteOrder.LITTLE_ENDIAN)
        for ((tag, value) in features) buffer.put(tag.encodeToByteArray()).putInt(value)
        return buffer.array()
    }

    @Test
    fun fr83_code_editor_sets_its_text_with_the_features_it_is_given() {
        val table = NodeTable()
        table.apply(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        table.apply(
            Mutation.SetProp(
                EDITOR,
                PropertyKind.FontFeatureSettings,
                PropertyValue.Bytes(records("liga" to 0, "calt" to 0)),
            ),
        )
        assertEquals(emptyList(), table.drainErrors(), "a code editor takes font features")
        val node = table.node(EDITOR)!!
        assertEquals("liga 0, calt 0", node.fontFeatures)

        val look = codeEditorLook(node, theme, tabWidth = null)
        assertEquals("liga 0, calt 0", look.textStyle.fontFeatureSettings)
        // The gutter's digits keep what the design system sets them with.
        val plainType = codeEditorLook(plainEditor(), theme, tabWidth = null).textStyle
        assertEquals(plainType.fontFeatureSettings, look.lineNumberFeatures)
    }

    @Test
    fun fr83_code_editor_without_features_is_set_as_before() {
        val look = codeEditorLook(plainEditor(), theme, tabWidth = null)
        assertNull(look.textStyle.fontFeatureSettings)
        assertNull(look.lineNumberFeatures)
    }

    @Test
    fun fr83_code_editor_draws_arrow_as_two_glyphs() {
        // JetBrains Mono joins `->` through `calt`. No copy of it ships with the repository.
        // CI installs a pinned release (.github/scripts/install-jetbrains-mono.sh), so there a
        // missing font is a broken job, not a reason to skip. Elsewhere the check runs where the
        // machine has the font and says so where it does not.
        val face = FontMgr.default.matchFamilyStyle("JetBrains Mono", FontStyle.NORMAL)
        if (face == null || !face.familyName.equals("JetBrains Mono", ignoreCase = true)) {
            if (System.getenv("CI") == "true") {
                fail(
                    "JetBrains Mono was not installed on this CI machine; " +
                        "install-jetbrains-mono.sh must run before the renderer tests",
                )
            }
            println("JetBrains Mono is not installed; the arrow check did not run")
            return
        }
        val table = NodeTable()
        table.apply(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        table.apply(
            Mutation.SetProp(
                EDITOR,
                PropertyKind.FontFeatureSettings,
                PropertyValue.Bytes(records("liga" to 0, "calt" to 0)),
            ),
        )
        val settings = codeEditorLook(table.node(EDITOR)!!, theme, tabWidth = null)
            .textStyle.fontFeatureSettings
        assertEquals("liga 0, calt 0", settings)

        // Shaped with the editor's features, `->` is the font's own `-` and `>`, one cell each.
        val font = Font(face, 20f)
        val features = settings!!.split(",").map { part ->
            val (tag, value) = part.trim().split(" ")
            FontFeature(tag, value.toInt())
        }.toTypedArray()
        val blob = Shaper.makeShapeDontWrapOrReorder().use { shaper ->
            shaper.shape("->", font, ShapingOptions.DEFAULT.withFeatures(features), Float.POSITIVE_INFINITY, Point.ZERO)
        }
        val glyphs = blob!!.glyphs
        assertEquals(2, glyphs.size, "the arrow is two glyphs")
        assertEquals(font.getUTF32Glyph('-'.code), glyphs[0])
        assertEquals(font.getUTF32Glyph('>'.code), glyphs[1])
        val advance = font.getWidths(shortArrayOf(glyphs[0]))[0]
        val positions = blob.positions
        assertEquals(advance, positions[2] - positions[0], 0.01f, "the second glyph starts one cell on")

        // The caret can stop between the two characters.
        val style = codeEditorLook(table.node(EDITOR)!!, theme, tabWidth = null).textStyle
            .copy(fontFamily = FontFamily(ComposeTypeface(face)))
        val paragraph = Paragraph(
            text = "->",
            style = style,
            constraints = Constraints(maxWidth = 1000),
            density = Density(1f),
            fontFamilyResolver = createFontFamilyResolver(),
        )
        val first = paragraph.getBoundingBox(0)
        val second = paragraph.getBoundingBox(1)
        assertTrue(first.width > 0f && second.width > 0f, "each character has its own cell")
        assertEquals(first.right, second.left, 0.5f)
        val y = (paragraph.getLineTop(0) + paragraph.getLineBottom(0)) / 2f
        assertEquals(1, paragraph.getOffsetForPosition(Offset(first.right, y)))
    }

    private fun plainEditor() = NodeTable().run {
        apply(Mutation.Create(EDITOR, WidgetKind.CodeEditor))
        drainErrors()
        node(EDITOR)!!
    }

    private companion object {
        const val EDITOR = 7
    }
}
