package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.FontRef
import dev.darkpyonix.composerust.protocol.GenericFamily
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.DeclaredFaceStyle
import dev.darkpyonix.composerust.ui.node.decodeFontAsset
import dev.darkpyonix.composerust.ui.node.declaredFaceStyle
import dev.darkpyonix.composerust.ui.node.parseCmapRanges
import dev.darkpyonix.composerust.ui.node.TableError
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgr

/**
 * The fonts an application ships, used for every piece of text and not swapped for the
 * machine's own.
 *
 * Every face here is built by [TinyIconFont], whose glyph is a block of a width no installed
 * font gives the same letter. So a letter that comes out exactly that wide was drawn in the
 * shipped face, and one that does not came from a fallback. The Latin face has a glyph for
 * `A` and none for Hangul; the Hangul face has one for `가`. That is the shape of Inter and
 * Pretendard: a Korean letter in Latin text has to come from the Korean face the
 * application shipped, not from whichever Korean font the machine happens to have.
 *
 * These run on the desktop renderer's own interpreter, which the GraalVM image and the
 * Kotlin/Native renderers for macOS, Linux and Windows all compile from the same files.
 */
@OptIn(ExperimentalTestApi::class)
class FontStackTest {

    private val latin = TinyIconFont.build(codePoint = 0xEA60, family = "Tiny Latin")
    private val hangul = TinyIconFont.build(codePoint = 0xAC00, family = "Tiny Hangul")

    /** A stack asset's bytes, as compose-rust's `FontStack::to_bytes` writes them. */
    private fun stack(vararg families: List<Int>): ByteArray {
        val words = 3 + families.sumOf { 1 + it.size }
        val out = ByteBuffer.allocate(words * 4).order(ByteOrder.LITTLE_ENDIAN)
        out.put("CRFS".encodeToByteArray())
        out.putInt(1)
        out.putInt(families.size)
        for (family in families) {
            out.putInt(family.size)
            for (face in family) out.putInt(face)
        }
        return out.array()
    }

    private fun register(id: Int, bytes: ByteArray) =
        Mutation.RegisterAsset(id, AssetKind.Font.ordinal + 1, bytes)

    /** A theme with every role but code set in [font]. */
    private fun themeIn(font: Int) = Mutation.SetTheme(
        Theme(
            DesignSystem.Material3,
            DesignSystem.Material3,
            ColorScheme.Light,
            adaptive = false,
            fonts = TypeRole.entries.map { if (it == TypeRole.Mono) 0 else font },
        ),
    )

    /** The fonts, a theme set in [font], and one node of [kind] saying [text] in a column. */
    private fun screen(
        font: Int,
        kind: WidgetKind,
        text: String,
        vararg props: Pair<PropertyKind, PropertyValue>,
    ) = listOf(
        register(LATIN, latin),
        register(HANGUL, hangul),
        register(STACK, stack(listOf(LATIN), listOf(HANGUL))),
        themeIn(font),
        Mutation.Create(COLUMN, WidgetKind.Column),
        Mutation.Create(NODE, kind),
        Mutation.SetProp(NODE, PropertyKind.Text, PropertyValue.Text(text)),
    ) + props.map { (prop, value) -> Mutation.SetProp(NODE, prop, value) } +
        Mutation.Insert(COLUMN, NODE, 0)

    /** How wide the first line was set, against how wide [letters] glyphs of the tiny face would be. */
    private fun assertInShippedFace(layout: TextLayoutResult, letters: Int, case: String) {
        val size = layout.layoutInput.style.fontSize.value
        val width = layout.getLineRight(0) - layout.getLineLeft(0)
        val expected = letters * size * TinyIconFont.WIDTH_PER_SIZE
        // Each glyph's advance is rounded to the half pixel, so a line may be half a pixel
        // per letter off. A letter from a fallback face is many pixels off.
        assertTrue(abs(width - expected) <= letters * 0.5f + 0.01f, "$case: $width wide, the shipped face gives $expected")
    }

    private fun assertNotInShippedFace(layout: TextLayoutResult, case: String) {
        val size = layout.layoutInput.style.fontSize.value
        val width = layout.getLineRight(0) - layout.getLineLeft(0)
        assertTrue(abs(width - size * TinyIconFont.WIDTH_PER_SIZE) >= 0.5f, "$case: drawn in the tiny face")
    }

    @Test
    fun fr52_text_in_a_stack_takes_hangul_from_the_shipped_korean_face() = runComposeUiTest {
        startHost(FakeHostConnection(screen(STACK, WidgetKind.Text, "A가")), Density(1f))
        assertInShippedFace(drawnLayout(NODE), 2, "Latin and Hangul in a stack")
    }

    @Test
    fun fr52_without_the_korean_face_hangul_comes_from_the_machine() = runComposeUiTest {
        startHost(FakeHostConnection(screen(LATIN, WidgetKind.Text, "가")), Density(1f))
        assertNotInShippedFace(drawnLayout(NODE), "Hangul with only the Latin face")
    }

    @Test
    fun fr52_a_button_label_in_a_stack_uses_both_faces() = runComposeUiTest {
        startHost(FakeHostConnection(screen(STACK, WidgetKind.Button, "A가")), Density(1f))
        assertInShippedFace(drawnLayout(NODE), 2, "button label")
    }

    @Test
    fun fr52_a_chip_label_in_a_stack_uses_both_faces() = runComposeUiTest {
        startHost(FakeHostConnection(screen(STACK, WidgetKind.Chip, "A가")), Density(1f))
        assertInShippedFace(drawnLayout(NODE), 2, "chip label")
    }

    @Test
    fun fr52_a_text_field_in_a_stack_uses_both_faces() = runComposeUiTest {
        startHost(FakeHostConnection(screen(STACK, WidgetKind.TextField, "A가")), Density(1f))
        assertInShippedFace(drawnLayout(NODE), 2, "text field")
    }

    @Test
    fun fr52_a_text_field_with_no_role_uses_its_own_font_list() = runComposeUiTest {
        val fonts = listOf(FontRef.Asset(LATIN), FontRef.Asset(HANGUL), FontRef.Generic(GenericFamily.SansSerif))
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        // The theme names no shipped font, so only the field's own list can explain the width.
        startHost(
            FakeHostConnection(
                screen(0, WidgetKind.TextField, "A가", noRole, PropertyKind.Font to PropertyValue.Bytes(fontBlob(fonts))),
            ),
            Density(1f),
        )
        assertInShippedFace(drawnLayout(NODE), 2, "text field with its own fonts")
    }

    /** A field with a role does not use a font list sent for it, and the Host is told so. */
    @Test
    fun fr40_an_ignored_font_on_a_text_field_is_reported() = runComposeUiTest {
        val fonts = PropertyKind.Font to PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(LATIN))))
        val withRole = FakeHostConnection(screen(0, WidgetKind.TextField, "A", fonts))
        startHost(withRole, Density(1f))
        val reported = withRole.events.filterIsInstance<HostEvent.ProtocolError>()
        assertEquals(1, reported.size, "$reported")
        assertEquals(NODE, reported.single().nodeId)
        assertTrue(reported.single().message.contains("ignored"), reported.single().message)
    }

    @Test
    fun fr40_a_font_on_a_text_field_with_no_role_is_not_reported() = runComposeUiTest {
        val fonts = PropertyKind.Font to PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(LATIN))))
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        val connection = FakeHostConnection(screen(0, WidgetKind.TextField, "A", noRole, fonts))
        startHost(connection, Density(1f))
        assertEquals(emptyList(), connection.events.filterIsInstance<HostEvent.ProtocolError>())
    }

    @Test
    fun fr48_weight_comes_from_the_font_file() = runComposeUiTest {
        val light = TinyIconFont.build(family = "Tiny Static", weight = 300, advance = 1000)
        val bold = TinyIconFont.build(family = "Tiny Static", weight = 700, advance = 1600)
        val variable = TinyIconFont.buildVariable(
            family = "Tiny Variable",
            minWeight = 100,
            defaultWeight = 400,
            maxWeight = 900,
            defaultAdvance = 1200,
            deltaAtMin = -600,
            deltaAtMax = 1000,
        )
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        val size = 20f
        val staticLightNode = NODE + 20
        val staticBoldNode = NODE + 21
        val varLightNode = NODE + 22
        val varBoldNode = NODE + 23
        val varAsset = SECOND_FACE + 1
        val batch = listOf(
            register(LATIN, light),
            register(HANGUL, bold),
            register(varAsset, variable),
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.Create(staticLightNode, WidgetKind.Text),
            Mutation.SetProp(staticLightNode, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(staticLightNode, noRole.first, noRole.second),
            Mutation.SetProp(staticLightNode, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(staticLightNode, PropertyKind.Font, PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(LATIN))))),
            Mutation.Create(staticBoldNode, WidgetKind.Text),
            Mutation.SetProp(staticBoldNode, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(staticBoldNode, noRole.first, noRole.second),
            Mutation.SetProp(staticBoldNode, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(staticBoldNode, PropertyKind.Font, PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(HANGUL))))),
            Mutation.Create(varLightNode, WidgetKind.Text),
            Mutation.SetProp(varLightNode, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(varLightNode, noRole.first, noRole.second),
            Mutation.SetProp(varLightNode, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(varLightNode, PropertyKind.FontWeight, PropertyValue.Integer(300L)),
            Mutation.SetProp(varLightNode, PropertyKind.Font, PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(varAsset))))),
            Mutation.Create(varBoldNode, WidgetKind.Text),
            Mutation.SetProp(varBoldNode, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(varBoldNode, noRole.first, noRole.second),
            Mutation.SetProp(varBoldNode, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(varBoldNode, PropertyKind.FontWeight, PropertyValue.Integer(700L)),
            Mutation.SetProp(varBoldNode, PropertyKind.Font, PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(varAsset))))),
            Mutation.Insert(COLUMN, staticLightNode, 0),
            Mutation.Insert(COLUMN, staticBoldNode, 1),
            Mutation.Insert(COLUMN, varLightNode, 2),
            Mutation.Insert(COLUMN, varBoldNode, 3),
        )
        startHost(FakeHostConnection(batch), Density(1f))

        val staticLightWidth = drawnLayout(staticLightNode).let { it.getLineRight(0) - it.getLineLeft(0) }
        val staticBoldWidth = drawnLayout(staticBoldNode).let { it.getLineRight(0) - it.getLineLeft(0) }
        assertTrue(
            abs(staticLightWidth - 1.0f * size) <= 0.51f,
            "static light face should draw 1.0em (${1.0f * size}), drew $staticLightWidth",
        )
        assertTrue(
            abs(staticBoldWidth - 1.6f * size) <= 0.51f,
            "static bold face should draw 1.6em (${1.6f * size}), drew $staticBoldWidth",
        )
        assertTrue(staticBoldWidth > staticLightWidth + 5f, "two static weight files must draw differently")

        // Variable font: default 400 -> 1.2em (24px); wght=300 -> 1.0em (20px); wght=700 -> 1.8em (36px).
        val varLightWidth = drawnLayout(varLightNode).let { it.getLineRight(0) - it.getLineLeft(0) }
        val varBoldWidth = drawnLayout(varBoldNode).let { it.getLineRight(0) - it.getLineLeft(0) }
        assertTrue(
            abs(varLightWidth - 1.0f * size) <= 0.51f,
            "variable font at weight 300 should draw 1.0em (${1.0f * size}), drew $varLightWidth",
        )
        assertTrue(
            abs(varBoldWidth - 1.8f * size) <= 0.51f,
            "variable font at weight 700 should draw 1.8em (${1.8f * size}), drew $varBoldWidth",
        )
        assertTrue(
            varBoldWidth > varLightWidth + 10f,
            "variable font at weights 300 ($varLightWidth) and 700 ($varBoldWidth) must draw differently",
        )
    }

    /**
     * An upright and an italic file of one family, in a stack: italic text is set in the
     * italic file, which here is wider, rather than in the upright one slanted by Compose.
     */
    @Test
    fun fr48_slant_comes_from_the_font_file() = runComposeUiTest {
        val upright = TinyIconFont.build(family = "Tiny Slant", advance = 1000)
        val italic = TinyIconFont.build(family = "Tiny Slant", advance = 1600, italic = true)
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        val fonts = PropertyValue.Bytes(fontBlob(listOf(FontRef.Asset(STACK))))
        val size = 20f
        val batch = listOf(
            register(LATIN, upright),
            register(HANGUL, italic),
            register(STACK, stack(listOf(LATIN, HANGUL))),
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.Create(NODE, WidgetKind.Text),
            Mutation.SetProp(NODE, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(NODE, noRole.first, noRole.second),
            Mutation.SetProp(NODE, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(NODE, PropertyKind.Font, fonts),
            Mutation.Create(SECOND, WidgetKind.Text),
            Mutation.SetProp(SECOND, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(SECOND, noRole.first, noRole.second),
            Mutation.SetProp(SECOND, PropertyKind.FontSize, PropertyValue.Float(size)),
            Mutation.SetProp(SECOND, PropertyKind.Font, fonts),
            // Italic through a run over the whole text, the way a Host writes `<em>`.
            Mutation.SetProp(SECOND, PropertyKind.Spans, PropertyValue.Bytes(spanRecord(0, 1, flags = SPAN_ITALIC))),
            Mutation.Insert(COLUMN, NODE, 0),
            Mutation.Insert(COLUMN, SECOND, 1),
        )
        startHost(FakeHostConnection(batch), Density(1f))
        val uprightWidth = drawnLayout(NODE).let { it.getLineRight(0) - it.getLineLeft(0) }
        val italicWidth = drawnLayout(SECOND).let { it.getLineRight(0) - it.getLineLeft(0) }
        assertTrue(abs(uprightWidth - 1.0f * size) <= 0.51f, "upright text is set in the upright file, drew $uprightWidth")
        assertTrue(abs(italicWidth - 1.6f * size) <= 0.51f, "italic text is set in the italic file, drew $italicWidth")
    }

    @Test
    fun fr48_missing_glyph_falls_to_next_font() = runComposeUiTest {
        val fonts = listOf(FontRef.Asset(LATIN), FontRef.Asset(HANGUL), FontRef.Generic(GenericFamily.SansSerif))
        val noRole = PropertyKind.TypeRole to PropertyValue.Integer(TYPE_ROLE_NONE.toLong())
        startHost(
            FakeHostConnection(
                screen(
                    0,
                    WidgetKind.Text,
                    "A가",
                    noRole,
                    PropertyKind.Font to PropertyValue.Bytes(fontBlob(fonts)),
                    PropertyKind.FontSize to PropertyValue.Float(20f),
                ),
            ),
            Density(1f),
        )
        val drawn = drawnLayout(NODE)
        assertInShippedFace(drawn, 2, "the list's second font")
        // Measured as it is drawn, so a Host laying out a page gets the width it will see.
        val (status, results) = measure(
            MeasureRequests().text("A가", role = 0, fontSize = 20f, fonts = fonts, width = 400f),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        assertSameAsDrawn(results.single(), drawn, 1f, "fallback to the next font")
    }

    @Test
    fun fr52_two_weights_of_one_family_stay_two_faces() = runComposeUiTest {
        // Same family name, different weights and different widths. Registered by family
        // name, the second would have drawn as the first.
        val regular = TinyIconFont.build(family = "Tiny Weights", weight = 400, advance = 1500)
        val bold = TinyIconFont.build(family = "Tiny Weights", weight = 700, advance = 1000)
        val batch = listOf(
            register(LATIN, regular),
            register(HANGUL, bold),
            Mutation.SetTheme(
                Theme(
                    DesignSystem.Material3,
                    DesignSystem.Material3,
                    ColorScheme.Light,
                    adaptive = false,
                    fonts = TypeRole.entries.map { if (it == TypeRole.Display) LATIN else if (it == TypeRole.Body) HANGUL else 0 },
                ),
            ),
            Mutation.Create(COLUMN, WidgetKind.Column),
            Mutation.Create(NODE, WidgetKind.Text),
            Mutation.SetProp(NODE, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(NODE, PropertyKind.TypeRole, PropertyValue.Integer(TypeRole.Display.ordinal + 1L)),
            Mutation.Create(SECOND, WidgetKind.Text),
            Mutation.SetProp(SECOND, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(SECOND, PropertyKind.TypeRole, PropertyValue.Integer(TypeRole.Body.ordinal + 1L)),
            Mutation.Insert(COLUMN, NODE, 0),
            Mutation.Insert(COLUMN, SECOND, 1),
        )
        startHost(FakeHostConnection(batch), Density(1f))
        assertInShippedFace(drawnLayout(NODE), 1, "the regular face")
        val second = drawnLayout(SECOND)
        val size = second.layoutInput.style.fontSize.value
        val width = second.getLineRight(0) - second.getLineLeft(0)
        assertTrue(abs(width - size) <= 0.5f + 0.01f, "the bold face is one em wide, drew $width at $size")
    }

    /**
     * A family the way an application ships Inter or Pretendard: a file for each weight,
     * here 400, 500 and 600 and no 700. Each face's glyph has its own width, so the width of
     * a line says which face drew it.
     *
     * Bold has no face of its own, and CSS sets it in the nearest heavier face there is,
     * then the nearest lighter one: 600. A family that set every weight in its regular
     * face, which is what Android did when it could not group faces by weight, draws all
     * four lines one and a half em wide.
     */
    @Test
    fun fr48_each_weight_of_a_family_is_set_in_its_own_face() = runComposeUiTest {
        val regular = TinyIconFont.build(family = "Tiny Family", weight = 400, advance = 1500)
        val medium = TinyIconFont.build(family = "Tiny Family", weight = 500, advance = 1250)
        val semibold = TinyIconFont.build(family = "Tiny Family", weight = 600, advance = 1000)
        val weights = listOf(400, 500, 600, 700)
        val nodes = weights.indices.map { NODE + 10 + it }
        val batch = buildList {
            add(register(LATIN, regular))
            add(register(HANGUL, medium))
            add(register(SECOND_FACE, semibold))
            add(register(STACK, stack(listOf(LATIN, HANGUL, SECOND_FACE))))
            add(themeIn(STACK))
            add(Mutation.Create(COLUMN, WidgetKind.Column))
            weights.zip(nodes).forEachIndexed { at, (weight, node) ->
                add(Mutation.Create(node, WidgetKind.Text))
                add(Mutation.SetProp(node, PropertyKind.Text, PropertyValue.Text("A")))
                add(Mutation.SetProp(node, PropertyKind.TypeRole, PropertyValue.Integer(TypeRole.Body.ordinal + 1L)))
                add(Mutation.SetProp(node, PropertyKind.FontWeight, PropertyValue.Integer(weight.toLong())))
                add(Mutation.Insert(COLUMN, node, at))
            }
        }
        startHost(FakeHostConnection(batch), Density(1f))
        val expected = listOf(1.5f, 1.25f, 1f, 1f)
        weights.zip(nodes).zip(expected) { (weight, node), ems ->
            val layout = drawnLayout(node)
            val size = layout.layoutInput.style.fontSize.value
            val width = layout.getLineRight(0) - layout.getLineLeft(0)
            assertTrue(abs(width - ems * size) <= 0.5f + 0.01f, "weight $weight: drew $width at $size, its face gives ${ems * size}")
        }
    }

    /** What a face is, read from the file, which every platform takes the same way. */
    @Test
    fun fr48_a_font_file_declares_its_own_weight_and_slant() {
        for (weight in listOf(100, 400, 500, 600, 700, 900)) {
            val style = assertNotNull(declaredFaceStyle(TinyIconFont.build(weight = weight)), "weight $weight")
            assertEquals(weight, style.weight)
            assertEquals(false, style.italic)
        }
        assertEquals(DeclaredFaceStyle(600, true), declaredFaceStyle(TinyIconFont.build(weight = 600, italic = true)))
        assertNull(declaredFaceStyle("not a font at all".encodeToByteArray()))
        assertNull(declaredFaceStyle(ByteArray(0)))
    }

    /** A collection is read by its first face, the one a loader opens when given the file. */
    @Test
    fun fr48_a_font_collection_declares_its_first_face() {
        val face = TinyIconFont.build(weight = 700)
        val header = 16
        val collection = ByteBuffer.allocate(header + face.size).order(ByteOrder.BIG_ENDIAN)
        collection.put("ttcf".encodeToByteArray())
        collection.putInt(0x00010000)
        collection.putInt(1)
        collection.putInt(header)
        // The face's own table offsets count from the start of its file, so they move by
        // the header as well.
        val moved = face.copyOf()
        val tables = ((moved[4].toInt() and 0xFF) shl 8) or (moved[5].toInt() and 0xFF)
        val view = ByteBuffer.wrap(moved).order(ByteOrder.BIG_ENDIAN)
        for (at in 0 until tables) {
            val record = 12 + 16 * at
            view.putInt(record + 8, view.getInt(record + 8) + header)
        }
        collection.put(moved)
        assertEquals(DeclaredFaceStyle(700, false), declaredFaceStyle(collection.array()))
    }

    @Test
    fun fr52_a_stack_naming_an_unregistered_face_is_refused() {
        val cache = AssetCache()
        assertNull(cache.register(LATIN, AssetKind.Font.ordinal + 1, latin))
        val error = cache.register(STACK, AssetKind.Font.ordinal + 1, stack(listOf(LATIN), listOf(99)))
        assertNotNull(error)
        assertEquals(TableError.UNREADABLE_ASSET, error.code)
        assertTrue("99" in error.message, error.message)
        assertNull(cache.asset(STACK))
    }

    @Test
    fun fr52_a_stack_is_read_into_a_chain_of_its_families() {
        val cache = AssetCache()
        cache.register(LATIN, AssetKind.Font.ordinal + 1, latin)
        cache.register(HANGUL, AssetKind.Font.ordinal + 1, hangul)
        assertNull(cache.register(STACK, AssetKind.Font.ordinal + 1, stack(listOf(LATIN), listOf(HANGUL))))
        val font = cache.asset(STACK) as Asset.Font
        val chain = assertNotNull(font.chain)
        assertEquals(2, chain.members.size)
        assertTrue(chain.primary === font.family, "the stack's family is its first family")
        // Only the Hangul letter goes to the second family.
        val spans = chain.spans("AA가A")
        assertEquals(listOf(2 to 3), spans.map { it.start to it.end })
    }

    @Test
    fun nfr17_decoded_font_keeps_glyph_ranges_without_retaining_skia_typeface() {
        val decoded = assertNotNull(decodeFontAsset(latin))
        val face = assertNotNull(decoded.face)
        // `hasGlyph` is bound to `GlyphRanges`, not a closure capturing a Skia `Typeface`.
        for (field in face.hasGlyph.javaClass.declaredFields) {
            assertFalse(
                org.jetbrains.skia.Typeface::class.java.isAssignableFrom(field.type),
                "hasGlyph must not retain a Skia Typeface (${field.name}: ${field.type})",
            )
        }
        assertTrue(face.hasGlyph('A'.code))
        assertTrue(face.hasGlyph(0xEA60))
        assertFalse(face.hasGlyph('B'.code))
        assertFalse(face.hasGlyph(0xAC00))

        // Verify `parseCmapRanges` matches Skia's own glyph lookup across the bundled fonts.
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "renderer/web/resources/fonts").isDirectory) {
            dir = dir.parentFile
        }
        val fontsDir = assertNotNull(dir).resolve("renderer/web/resources/fonts")
        for (name in listOf("Roboto-Regular.ttf", "NotoSansSymbols2-Subset.ttf")) {
            val bytes = File(fontsDir, name).readBytes()
            val ranges = assertNotNull(parseCmapRanges(bytes), name)
            val skia = assertNotNull(FontMgr.default.makeFromData(Data.makeFromBytes(bytes)), name)
            try {
                for (cp in listOf(0x20, 'A'.code, '0'.code, 0x00D7, 0x2212, 0x232B, 0x25B6, 0x25BE, 0xAC00, 0x1F600)) {
                    assertEquals(
                        skia.getUTF32Glyph(cp) != 0.toShort(),
                        ranges.contains(cp),
                        "$name U+${cp.toString(16)}",
                    )
                }
            } finally {
                skia.close()
            }
        }
    }

    private companion object {
        const val COLUMN = 1
        const val NODE = 2
        const val SECOND = 3
        const val LATIN = 41
        const val HANGUL = 42
        const val STACK = 43
        const val SECOND_FACE = 44
        const val SPAN_ITALIC = 2
    }
}
