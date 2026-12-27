package dev.darkpyonix.composerust.test

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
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
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.RendererMeasure
import dev.darkpyonix.composerust.ui.node.TableError
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fonts the Host registers as bytes, drawn and measured by every renderer the interpreter
 * runs in.
 *
 * This file is common Kotlin. The desktop renderer runs it on the JVM, and the macOS, Linux,
 * Windows, iOS and web renderers run the same file (each module's `test/` links to it), so the
 * same bytes are read by CoreText, FreeType, DirectWrite and the browser's Skia and have to
 * come out the same. It uses nothing a renderer module does not have: an offscreen scene of
 * the content, the measure call the Host makes, and the pixels the scene drew.
 *
 * Every face is built by [TinyIconFont], whose glyph is a solid block from the origin to the
 * advance. So the widest run of ink on a line is the advance the face gave, and a letter that
 * comes out at a face's width was drawn in that face and in no fallback.
 */
class RegisteredFontTest {

    private val icon = TinyIconFont.build()
    private val latin = TinyIconFont.build(family = "Tiny Latin", advance = 1000)
    private val hangul = TinyIconFont.build(codePoint = 0xAC00, family = "Tiny Hangul")

    @Test
    fun fr48_registered_icon_font_draws_private_use_glyph() {
        val fonts = listOf(FontRef.Asset(ICON), FontRef.Generic(GenericFamily.SansSerif))
        onStage(listOf(register(ICON, icon)) + column(text(NODE, ICON_GLYPH, fonts))) { stage ->
            val ink = stage.bands().single()
            // One and a half em at 20: the block of the icon face, not a box or nothing.
            assertNear(30, ink.width, "the private use glyph in the icon face")
            assertTrue(ink.height > 0, "the glyph has a height")
            // The glyph's shape is where it was drawn: a solid block, filled to its edges.
            assertTrue(stage.isInk(ink.left + ink.width / 2, ink.top + ink.height / 2), "no ink at the block's centre")
            assertTrue(ink.filled >= 0.9f, "the block is ${ink.filled} filled, a glyph of the face is solid")
            assertEquals(emptyList(), stage.fontErrors(), "nothing to report")
        }
        // Without the icon face, the same letter is not drawn as that block.
        val withoutIcon = listOf(FontRef.Generic(GenericFamily.SansSerif))
        onStage(column(text(NODE, ICON_GLYPH, withoutIcon))) { stage ->
            val width = stage.bands().singleOrNull()?.width ?: 0
            assertTrue(abs(width - 30) > 1, "sans serif drew the icon block ($width wide)")
        }
    }

    @Test
    fun fr48_weight_comes_from_the_font_file() {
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
        val batch = listOf(
            register(LIGHT, light),
            register(BOLD, bold),
            register(VARIABLE, variable),
        ) + column(
            text(NODE, "A", listOf(FontRef.Asset(LIGHT))),
            text(NODE + 1, "A", listOf(FontRef.Asset(BOLD))),
            text(NODE + 2, "A", listOf(FontRef.Asset(VARIABLE)), weight = 300),
            text(NODE + 3, "A", listOf(FontRef.Asset(VARIABLE)), weight = 700),
        )
        onStage(batch) { stage ->
            val widths = stage.bands().map { it.width }
            // The static files at 1.0 and 1.6 em; the variable one at 1.0 em for 300 and 1.8
            // em for 700, its `wght` axis set from the weight.
            assertEquals(4, widths.size, "four lines, drew $widths")
            assertNear(20, widths[0], "the light file")
            assertNear(32, widths[1], "the bold file")
            assertNear(20, widths[2], "the variable file at 300")
            assertNear(36, widths[3], "the variable file at 700")
        }
    }

    @Test
    fun fr48_slant_comes_from_the_font_file() {
        val upright = TinyIconFont.build(family = "Tiny Slant", advance = 1000)
        val italic = TinyIconFont.build(family = "Tiny Slant", advance = 1600, italic = true)
        val batch = listOf(
            register(LIGHT, upright),
            register(BOLD, italic),
            register(STACK, fontStack(listOf(LIGHT, BOLD))),
        ) + column(
            text(NODE, "A", listOf(FontRef.Asset(STACK))),
            text(NODE + 1, "A", listOf(FontRef.Asset(STACK)), italic = true),
        )
        onStage(batch) { stage ->
            val widths = stage.bands().map { it.width }
            assertEquals(2, widths.size, "two lines, drew $widths")
            assertNear(20, widths[0], "upright text in the upright file")
            assertNear(32, widths[1], "italic text in the italic file")
        }
    }

    @Test
    fun fr48_missing_glyph_falls_to_next_font() {
        val fonts = listOf(FontRef.Asset(LATIN), FontRef.Asset(HANGUL), FontRef.Generic(GenericFamily.SansSerif))
        val batch = listOf(register(LATIN, latin), register(HANGUL, hangul)) + column(text(NODE, "A가", fonts))
        onStage(batch) { stage ->
            // `A` from the Latin face at one em and `가` from the Hangul face at one and a
            // half: two blocks side by side, with nothing from the machine's fonts between.
            assertNear(50, stage.bands().single().width, "A in the first face, 가 in the second")
            val measured = stage.measure(TextRequest("A가", fonts)).single()
            assertEquals(MeasureRecords.STATUS_OK, measured.status)
            assertNear(50, measured.width.roundToInt(), "measured as drawn")
        }
    }

    @Test
    fun nfr7_garbage_font_bytes_are_a_protocol_error() {
        val garbage = "not a font".encodeToByteArray()
        val truncated = latin.copyOf(latin.size / 2)
        val batch = listOf(
            register(LATIN, latin),
            register(GARBAGE, garbage),
            register(TRUNCATED, truncated),
        ) + column(
            text(NODE, "A", listOf(FontRef.Asset(GARBAGE), FontRef.Asset(LATIN))),
            text(NODE + 1, "A", listOf(FontRef.Asset(TRUNCATED), FontRef.Asset(LATIN))),
        )
        onStage(batch) { stage ->
            for (id in listOf(GARBAGE, TRUNCATED)) {
                assertEquals(1, stage.registrationErrors(id).size, "asset $id: ${stage.errors()}")
                assertNull(stage.host.table.assets.asset(id), "asset $id was registered")
            }
            assertNotNull(stage.host.table.assets.asset(LATIN), "the good face is registered")
            // Each text moves on to the next font in its list.
            val widths = stage.bands().map { it.width }
            assertEquals(2, widths.size, "two lines, drew $widths")
            widths.forEach { assertNear(20, it, "a text naming refused bytes, then the Latin face") }
        }
    }

    @Test
    fun nfr7_woff_font_bytes_are_a_protocol_error() {
        // The signature of WOFF and WOFF2 ahead of an otherwise readable font: a Host that
        // forgot to decompress. Refused everywhere, also where the platform could read it.
        val woff = "wOFF".encodeToByteArray() + latin.copyOfRange(4, latin.size)
        val woff2 = "wOF2".encodeToByteArray() + latin.copyOfRange(4, latin.size)
        val batch = listOf(register(LATIN, latin), register(WOFF, woff), register(WOFF2, woff2)) +
            column(text(NODE, "A", listOf(FontRef.Asset(WOFF), FontRef.Asset(LATIN))))
        onStage(batch) { stage ->
            for (id in listOf(WOFF, WOFF2)) {
                val errors = stage.registrationErrors(id)
                assertEquals(1, errors.size, "asset $id: ${stage.errors()}")
                assertTrue("WOFF" in errors.single().message, errors.single().message)
                assertNull(stage.host.table.assets.asset(id), "asset $id was registered")
            }
            assertNear(20, stage.bands().single().width, "the text moves on to the Latin face")
        }
    }

    @Test
    fun fr48_measure_and_draw_agree_for_registered_font() {
        val variable = TinyIconFont.buildVariable(family = "Tiny Variable")
        val iconOnly = listOf(FontRef.Asset(ICON), FontRef.Generic(GenericFamily.SansSerif))
        val heavy = listOf(FontRef.Asset(VARIABLE))
        // Registered and not yet used by any text: the measure call reads the face before
        // anything has drawn with it.
        onStage(listOf(register(ICON, icon), register(VARIABLE, variable)) + column(), density = 1.5f) { stage ->
            val before = stage.measure(TextRequest(ICON_GLYPH, iconOnly), TextRequest("A", heavy, weight = 700))
            stage.send(texts(text(NODE, ICON_GLYPH, iconOnly), text(NODE + 1, "A", heavy, weight = 700)))
            val after = stage.measure(TextRequest(ICON_GLYPH, iconOnly), TextRequest("A", heavy, weight = 700))
            val drawn = stage.bands()
            assertEquals(2, drawn.size, "two lines, drew $drawn")
            for ((index, case) in listOf("the icon glyph", "the variable face at 700").withIndex()) {
                assertEquals(MeasureRecords.STATUS_OK, before[index].status, case)
                assertEquals(before[index], after[index], "$case: measured before any text used the face")
                assertEquals(1, after[index].lineCount, case)
                assertTrue(after[index].height > 0f, case)
                // The answer is in dp; the scene draws at one and a half pixels to the dp.
                assertNear((after[index].width * 1.5f).roundToInt(), drawn[index].width, "$case: measured as drawn")
            }
            // 20 at 1.5 em, and 20 at 1.8 em once `wght` is 700.
            assertNear(30, after[0].width.roundToInt(), "the icon glyph's advance")
            assertNear(36, after[1].width.roundToInt(), "the variable face's advance at 700")
            assertEquals(emptyList(), stage.fontErrors(), "nothing to report")
        }
    }

    private fun themeNaming(asset: Int, vararg roles: TypeRole) = Mutation.SetTheme(
        Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false).let { theme ->
            theme.copy(fonts = theme.fonts.toMutableList().also { for (role in roles) it[role.ordinal] = asset })
        },
    )

    @Test
    fun fr23_a_theme_naming_a_font_nobody_registered_is_reported_once() {
        val batch = listOf(themeNaming(ICON, TypeRole.Display, TypeRole.Body)) +
            column(text(NODE, "A", listOf(FontRef.Generic(GenericFamily.SansSerif))))
        onStage(batch) { stage ->
            val said = stage.fontErrors()
            assertEquals(listOf(TableError.UNKNOWN_ASSET), said.map { it.code }, "two roles name one missing font: $said")
            assertTrue("font asset $ICON " in said.single().message, "the report names the font: $said")
        }
    }

    /**
     * A title in the font the theme names for `Display`, and a body line under it that stays in
     * the system's. The faces' blocks are 1 em and 1.5 em wide, so the title's width says which
     * drew it at the role's own size, and the body's width is the same whatever the title is in.
     */
    @Test
    fun fr23_a_title_is_drawn_in_the_font_the_theme_names_and_the_body_is_not() {
        fun line(id: Int, role: TypeRole, at: Int) = listOf(
            Mutation.Create(id, WidgetKind.Text),
            Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text("A")),
            Mutation.SetProp(id, PropertyKind.TypeRole, PropertyValue.Integer(role.ordinal + 1L)),
            Mutation.Insert(COLUMN, id, at),
        )
        fun widths(font: Int?): List<Int> {
            var drawn = emptyList<Int>()
            val batch = listOf(register(LATIN, latin), register(ICON, icon)) + column() +
                listOfNotNull(font?.let { themeNaming(it, TypeRole.Display) }) +
                line(NODE, TypeRole.Display, 0) + line(NODE + 1, TypeRole.Body, 1)
            onStage(batch) { stage ->
                drawn = stage.bands().map { it.width }
                assertEquals(emptyList(), stage.fontErrors(), "nothing to report")
            }
            assertEquals(2, drawn.size, "a title and a body line, drew $drawn")
            return drawn
        }
        val system = widths(null)
        val inLatin = widths(LATIN)
        val inIcon = widths(ICON)
        assertNear((inLatin[0] * 1.5f).roundToInt(), inIcon[0], "the title in the wider face")
        assertTrue(abs(system[0] - inLatin[0]) > 1, "the title in the system font is the block too: $system")
        assertEquals(system[1], inLatin[1], "the body line changed with the title's font")
        assertEquals(system[1], inIcon[1], "the body line changed with the title's font")
    }

    @Test
    fun fr23_a_theme_before_its_font_in_the_same_batch_is_not_reported() {
        val batch = listOf(themeNaming(ICON, TypeRole.Display), register(ICON, icon)) +
            column(text(NODE, "A", listOf(FontRef.Generic(GenericFamily.SansSerif))))
        onStage(batch) { stage -> assertEquals(emptyList(), stage.fontErrors(), "the font came with the theme") }
    }

    /** One node of text with no role, set at 20 in [fonts]. */
    private class TextNode(
        val id: Int,
        val text: String,
        val fonts: List<FontRef>,
        val weight: Int?,
        val italic: Boolean,
    )

    private fun text(id: Int, text: String, fonts: List<FontRef>, weight: Int? = null, italic: Boolean = false) =
        TextNode(id, text, fonts, weight, italic)

    /** A light theme, a column, and [nodes] in it, top to bottom. */
    private fun column(vararg nodes: TextNode): List<Mutation> = listOf(
        Mutation.SetTheme(
            Theme(
                DesignSystem.Material3,
                DesignSystem.Material3,
                ColorScheme.Light,
                adaptive = false,
                fonts = TypeRole.entries.map { 0 },
            ),
        ),
        Mutation.Create(COLUMN, WidgetKind.Column),
    ) + texts(*nodes)

    /** [nodes] made and put in the column, top to bottom. */
    private fun texts(vararg nodes: TextNode): List<Mutation> = buildList {
        for ((at, node) in nodes.withIndex()) {
            add(Mutation.Create(node.id, WidgetKind.Text))
            add(Mutation.SetProp(node.id, PropertyKind.Text, PropertyValue.Text(node.text)))
            add(Mutation.SetProp(node.id, PropertyKind.TypeRole, PropertyValue.Integer(TYPE_ROLE_NONE.toLong())))
            add(Mutation.SetProp(node.id, PropertyKind.FontSize, PropertyValue.Float(SIZE)))
            add(Mutation.SetProp(node.id, PropertyKind.Font, PropertyValue.Bytes(fontList(node.fonts))))
            node.weight?.let { add(Mutation.SetProp(node.id, PropertyKind.FontWeight, PropertyValue.Integer(it.toLong()))) }
            // A node is italic through a run over the whole of it, as a Host writes `<em>`.
            if (node.italic) {
                val run = italicRun(node.text.encodeToByteArray().size)
                add(Mutation.SetProp(node.id, PropertyKind.Spans, PropertyValue.Bytes(run)))
            }
            add(Mutation.Insert(COLUMN, node.id, at))
        }
    }

    /** One 36 byte run record from the start over [length] UTF-8 bytes, italic and nothing else. */
    private fun italicRun(length: Int): ByteArray {
        val run = ByteArray(36)
        run.int(0, 0)
        run.int(4, length)
        run.short(10, SPAN_ITALIC)
        return run
    }

    private fun register(id: Int, bytes: ByteArray) = Mutation.RegisterAsset(id, AssetKind.Font.ordinal + 1, bytes)

    private fun assertNear(expected: Int, actual: Int, case: String) {
        // A block whose edge falls between two pixels leaves one partly covered pixel.
        assertTrue(abs(expected - actual) <= 1, "$case: $actual wide, expected $expected")
    }

    /** A text measure request with no role, at the size the texts are drawn. */
    private class TextRequest(
        val text: String,
        val fonts: List<FontRef>,
        val weight: Int = 0,
        val italic: Boolean = false,
    )

    private data class Measured(val width: Float, val height: Float, val lineCount: Int, val status: Int)

    /** One run of lines with ink: where it is, its widest run of ink, and how solid it is. */
    private data class Band(val left: Int, val top: Int, val width: Int, val height: Int, val filled: Float)

    /** The Host's half: a first batch, then one queued batch per frame, and what it was told. */
    private class FontHost(private val initial: List<Mutation>) : HostConnection {
        val events = mutableListOf<HostEvent>()
        private val queued = ArrayDeque<List<Mutation>>()

        fun queue(mutations: List<Mutation>) = queued.addLast(mutations)

        override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
            events += event
            return 0
        }

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
            queued.removeFirstOrNull()?.forEach(onMutation)
        }

        override fun shutdown() {}
    }

    /** The content drawn offscreen, as a window would draw it, with the Host behind it. */
    private class Stage(batch: List<Mutation>, density: Float) {
        val connection = FontHost(batch)
        val host = ComposeRustHost(connection)
        private val scene: ImageComposeScene
        private var frame = 0L
        private var pixels: PixelMap

        init {
            host.start()
            scene = ImageComposeScene(WIDTH, HEIGHT, Density(density)) { ComposeRustContent(host) }
            pixels = draw()
        }

        /** Two frames: one to compose what changed, one to draw it laid out. */
        fun draw(): PixelMap {
            scene.render(frame)
            frame += FRAME_NANOS
            pixels = scene.render(frame).toComposeImageBitmap().toPixelMap()
            frame += FRAME_NANOS
            return pixels
        }

        /** Hands the renderer [mutations] as the Host's next batch, and draws it. */
        fun send(mutations: List<Mutation>) {
            connection.queue(mutations)
            host.renderFrame(frame)
            draw()
        }

        fun close() {
            scene.close()
            host.shutdown()
        }

        /** What the renderer reported, which the Host hears as events. */
        fun errors(): List<HostEvent.ProtocolError> = connection.events.filterIsInstance<HostEvent.ProtocolError>()

        /** What the renderer reported about fonts and assets, leaving out anything a platform says about itself. */
        fun fontErrors(): List<HostEvent.ProtocolError> = errors().filter { "font" in it.message || "asset" in it.message }

        /** The reports that refused the registration of [assetId]. */
        fun registrationErrors(assetId: Int): List<HostEvent.ProtocolError> = errors().filter {
            it.code == TableError.UNREADABLE_ASSET && "asset $assetId " in it.message
        }

        fun isInk(x: Int, y: Int): Boolean {
            val pixel = pixels[x, y]
            return pixel.alpha > 0.5f && pixel.luminance() < 0.3f
        }

        /**
         * Each stretch of rows with ink, top to bottom, which is one line of text here, with
         * the widest run of ink in it: the advance of a block glyph, or of two side by side.
         */
        fun bands(): List<Band> {
            val bands = ArrayList<Band>()
            var y = 0
            while (y < pixels.height) {
                if (!rowHasInk(y)) {
                    y++
                    continue
                }
                val top = y
                while (y < pixels.height && rowHasInk(y)) y++
                bands += band(top, y)
            }
            return bands
        }

        private fun rowHasInk(y: Int): Boolean = (0 until pixels.width).any { isInk(it, y) }

        private fun band(top: Int, bottom: Int): Band {
            var widest = 0
            var left = 0
            for (y in top until bottom) {
                var x = 0
                while (x < pixels.width) {
                    if (!isInk(x, y)) {
                        x++
                        continue
                    }
                    val start = x
                    while (x < pixels.width && isInk(x, y)) x++
                    if (x - start > widest) {
                        widest = x - start
                        left = start
                    }
                }
            }
            // How much of the block inside its outermost pixels is ink.
            val inner = (left + 1 until left + widest - 1)
            val rows = (top + 1 until bottom - 1)
            val total = inner.count() * rows.count()
            val inked = if (total == 0) 0 else rows.sumOf { y -> inner.count { x -> isInk(x, y) } }
            val filled = if (total == 0) 0f else inked.toFloat() / total
            return Band(left, top, widest, bottom - top, filled)
        }

        /** Asks the renderer what the Host would ask, on the thread the content runs on. */
        fun measure(vararg requests: TextRequest): List<Measured> {
            val bytes = encode(requests.toList())
            val results = ByteArray(requests.size * MeasureRecords.RESULT_LENGTH)
            val status = RendererMeasure.measure(ByteBuffer.wrap(bytes), requests.size, ByteBuffer.wrap(results))
            assertEquals(MeasureRecords.CALL_OK, status, "the measure call")
            // What the call reported goes out with the next frame's batch.
            host.renderFrame(frame)
            return List(requests.size) { index ->
                val at = index * MeasureRecords.RESULT_LENGTH
                Measured(
                    width = Float.fromBits(results.int(at + MeasureRecords.RESULT_WIDTH_AT)),
                    height = Float.fromBits(results.int(at + MeasureRecords.RESULT_HEIGHT_AT)),
                    lineCount = results.int(at + MeasureRecords.RESULT_LINE_COUNT_AT),
                    status = results.int(at + MeasureRecords.RESULT_STATUS_AT),
                )
            }
        }

        /** The records, then what they point at, laid out the way the Host lays them out. */
        private fun encode(requests: List<TextRequest>): ByteArray {
            val recordsEnd = requests.size * MeasureRecords.RECORD_LENGTH
            val payload = ArrayList<Byte>()
            fun add(data: ByteArray): Int {
                val at = recordsEnd + payload.size
                data.forEach { payload += it }
                return at
            }
            val records = ByteArray(recordsEnd)
            for ((index, request) in requests.withIndex()) {
                val at = index * MeasureRecords.RECORD_LENGTH
                val utf8 = request.text.encodeToByteArray()
                records.short(at + MeasureRecords.KIND_AT, MeasureRecords.KIND_TEXT)
                records.short(at + MeasureRecords.TEXT_TYPE_ROLE_AT, 0)
                records.int(at + MeasureRecords.TEXT_TEXT_OFFSET_AT, add(utf8))
                records.int(at + MeasureRecords.TEXT_TEXT_LENGTH_AT, utf8.size)
                records.int(at + MeasureRecords.TEXT_SPANS_OFFSET_AT, recordsEnd + payload.size)
                records.int(at + MeasureRecords.TEXT_SPANS_COUNT_AT, 0)
                records.int(at + MeasureRecords.TEXT_SPAN_FONTS_OFFSET_AT, recordsEnd + payload.size)
                records.int(at + MeasureRecords.TEXT_SPAN_FONTS_COUNT_AT, 0)
                // The list's records without its count: what a measure request carries.
                val list = fontList(request.fonts)
                records.int(at + MeasureRecords.TEXT_FONT_OFFSET_AT, add(list.copyOfRange(4, list.size)))
                records.int(at + MeasureRecords.TEXT_FONT_COUNT_AT, request.fonts.size)
                records.int(at + MeasureRecords.TEXT_FONT_SIZE_AT, SIZE.toRawBits())
                records.short(at + MeasureRecords.TEXT_FONT_WEIGHT_AT, request.weight)
                records[at + MeasureRecords.TEXT_ITALIC_AT] = if (request.italic) 1 else 0
                records[at + MeasureRecords.TEXT_WRAP_AT] = 1
                records.int(at + MeasureRecords.TEXT_LETTER_SPACING_AT, Float.NaN.toRawBits())
                records.int(at + MeasureRecords.TEXT_LINE_HEIGHT_AT, Float.NaN.toRawBits())
                records.int(at + MeasureRecords.TEXT_MAX_LINES_AT, 0)
                records[at + MeasureRecords.TEXT_TAB_SIZE_AT] = 8
                records.int(at + MeasureRecords.TEXT_CONSTRAINT_AT, MeasureRecords.CONSTRAINT_AT_MOST)
                records.int(at + MeasureRecords.TEXT_WIDTH_AT, WIDTH.toFloat().toRawBits())
                records.int(at + MeasureRecords.TEXT_ZOOM_AT, 0)
                records.int(at + MeasureRecords.TEXT_FONT_FEATURES_OFFSET_AT, recordsEnd + payload.size)
                records.int(at + MeasureRecords.TEXT_FONT_FEATURES_COUNT_AT, 0)
                records.int(at + MeasureRecords.TEXT_SPAN_FEATURES_OFFSET_AT, recordsEnd + payload.size)
                records.int(at + MeasureRecords.TEXT_SPAN_FEATURES_LENGTH_AT, 0)
            }
            return records + payload.toByteArray()
        }
    }

    private fun <T> onStage(batch: List<Mutation>, density: Float = 1f, body: (Stage) -> T): T {
        val stage = Stage(batch, density)
        try {
            return body(stage)
        } finally {
            stage.close()
        }
    }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 300
        const val FRAME_NANOS = 16_000_000L
        const val SIZE = 20f
        const val ICON_GLYPH = "\uEA60"
        const val SPAN_ITALIC = 2

        const val COLUMN = 1
        const val NODE = 2
        const val ICON = 41
        const val LATIN = 42
        const val HANGUL = 43
        const val LIGHT = 44
        const val BOLD = 45
        const val VARIABLE = 46
        const val STACK = 47
        const val GARBAGE = 48
        const val TRUNCATED = 49
        const val WOFF = 50
        const val WOFF2 = 51
    }
}

/** The blob a `Font` property carries: a count, then a record for each font (assets and generic families only). */
internal fun fontList(refs: List<FontRef>): ByteArray {
    val out = ByteArray(4 + refs.size * 12)
    out.int(0, refs.size)
    for ((index, ref) in refs.withIndex()) {
        val at = 4 + index * 12
        when (ref) {
            is FontRef.Asset -> {
                out.int(at, 1)
                out.int(at + 4, ref.assetId)
            }
            is FontRef.Generic -> {
                out.int(at, 3)
                out.int(at + 4, ref.family.ordinal + 1)
            }
            is FontRef.LazyAsset -> {
                out.int(at, 4)
                out.int(at + 4, ref.assetId)
            }
            is FontRef.System -> error("installed families are not used by these tests")
        }
    }
    return out
}

/** A stack asset's bytes, as compose-rust's `FontStack::to_bytes` writes them. */
internal fun fontStack(vararg families: List<Int>): ByteArray {
    val words = 3 + families.sumOf { 1 + it.size }
    val out = ByteArray(words * 4)
    "CRFS".encodeToByteArray().copyInto(out)
    var at = 4
    fun word(value: Int) {
        out.int(at, value)
        at += 4
    }
    word(1)
    word(families.size)
    for (family in families) {
        word(family.size)
        for (face in family) word(face)
    }
    return out
}

private fun ByteArray.int(at: Int, value: Int) {
    for (byte in 0 until 4) this[at + byte] = (value ushr (8 * byte)).toByte()
}

private fun ByteArray.short(at: Int, value: Int) {
    this[at] = value.toByte()
    this[at + 1] = (value ushr 8).toByte()
}

private fun ByteArray.int(at: Int): Int =
    (0 until 4).fold(0) { word, byte -> word or ((this[at + byte].toInt() and 0xFF) shl (8 * byte)) }
