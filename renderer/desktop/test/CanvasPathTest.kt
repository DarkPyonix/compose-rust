package dev.darkpyonix.composerust.test

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.foundation.prepareCanvas
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.DrawCommand
import dev.darkpyonix.composerust.protocol.DrawCommands
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Canvas paths and anchored text, drawn by the interpreter every desktop renderer compiles
 * from: the checked-in vector read on this side, the pixels the commands produce, what is
 * reported for a command that cannot be drawn, and what a redraw costs.
 *
 * Everything draws at a density of 1, so a dp is a pixel and a coordinate on the wire is a
 * pixel in the captured image.
 */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class CanvasPathTest {
    init {
        // Something here draws before any scene is open, and a scene or a window is what fills
        // the registry that graphics reach Skia through. Idempotent.
        registerSkikoComposeImplementation()
    }

    @Test
    fun fr17_path_vector_decodes_the_same_on_both_sides() {
        val bytes = vectorFile("canvas_path.bin").readBytes()
        val problems = mutableListOf<String>()

        val commands = DrawCommands.decode(bytes, problems)

        assertEquals(emptyList(), problems)
        assertEquals(
            listOf(
                DrawCommand.Path(Paint.Asset(9), 108, 3, 4, 0f, style(EVEN_ODD, BUTT, MITER), 0),
                DrawCommand.Path(Paint.Role(ColorRole.Primary), 108, 3, 4, 2f, style(EVEN_ODD, ROUND, ROUND), 0),
                DrawCommand.TextAt(Paint.Role(ColorRole.OnSurfaceVariant), 143, 3, 50f, 25f, TypeRole.Caption, CENTER_END),
            ),
            commands,
        )
        assertEquals(108, DrawCommands.recordsEnd(bytes))
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val points = FloatArray(8) { data.getFloat(108 + it * 4) }
        assertEquals(listOf(0f, 100f, 0f, 0f, 100f, 0f, 100f, 100f), points.toList())
        assertEquals(listOf(MOVE_TO, CUBIC_TO, CLOSE), (140 until 143).map { bytes[it].toInt() })
        assertEquals("축", DrawCommands.textOf(bytes, commands[2] as DrawCommand.TextAt))
    }

    @Test
    fun fr17_cubic_path_draws_a_curve() = runComposeUiTest {
        val list = CanvasList().path(RED, curve(), strokeWidth = 4f).build()

        val pixels = canvasPixels(list)

        assertTrue(pixels.isRed(50, 25), "the curve's middle is at (50, 25): ${pixels[50, 25]}")
        assertTrue(!pixels.isRed(50, 98), "a straight line would pass (50, 98): ${pixels[50, 98]}")
    }

    @Test
    fun fr17_quadratic_path_matches_its_cubic_elevation() = runComposeUiTest {
        val quadratic = CanvasList()
            .path(RED, Shape().moveTo(0f, 100f).quadraticTo(50f, 0f, 100f, 100f), strokeWidth = 4f)
            .build()
        // The same curve raised to a cubic: each control point two thirds of the way from
        // its end to the quadratic's one control point.
        val cubic = CanvasList()
            .path(
                RED,
                Shape().moveTo(0f, 100f).cubicTo(100f / 3f, 100f / 3f, 200f / 3f, 100f / 3f, 100f, 100f),
                strokeWidth = 4f,
            )
            .build()

        val first = canvasPixels(quadratic, node = 1)
        val second = canvasPixels(cubic, node = 2)

        var differing = 0
        for (x in 0 until first.width) for (y in 0 until first.height) {
            if (first.isRed(x, y) != second.isRed(x, y)) differing++
        }
        assertTrue(first.isRed(50, 50), "the quadratic's middle is at (50, 50)")
        // Antialiasing may round an edge pixel either way; a different curve differs by
        // whole stroke widths.
        assertTrue(differing <= 20, "$differing pixels differ between a quadratic and its cubic elevation")
    }

    @Test
    fun fr17_filled_area_under_a_line() = runComposeUiTest {
        val area = Shape().moveTo(0f, 50f).lineTo(100f, 30f).lineTo(100f, 100f).lineTo(0f, 100f).close()
        val pixels = canvasPixels(CanvasList().path(RED, area, strokeWidth = 0f).build())

        assertTrue(pixels.isRed(50, 80), "under the line is filled: ${pixels[50, 80]}")
        assertTrue(pixels.isRed(5, 95), "the closed corner is filled: ${pixels[5, 95]}")
        assertTrue(!pixels.isRed(50, 10), "above the line is empty: ${pixels[50, 10]}")
    }

    @Test
    fun fr17_even_odd_leaves_the_inner_ring_empty() = runComposeUiTest {
        fun rings() = Shape()
            .moveTo(10f, 10f).lineTo(90f, 10f).lineTo(90f, 90f).lineTo(10f, 90f).close()
            .moveTo(30f, 30f).lineTo(70f, 30f).lineTo(70f, 70f).lineTo(30f, 70f).close()
        val evenOdd = CanvasList().path(RED, rings(), strokeWidth = 0f, style = style(EVEN_ODD, 0, 0)).build()
        val nonZero = CanvasList().path(RED, rings(), strokeWidth = 0f, style = style(NON_ZERO, 0, 0)).build()

        val even = canvasPixels(evenOdd, node = 1)
        val non = canvasPixels(nonZero, node = 2)

        assertTrue(even.isRed(20, 20), "between the rings is filled")
        assertTrue(!even.isRed(50, 50), "EvenOdd leaves the inner ring empty: ${even[50, 50]}")
        assertTrue(non.isRed(50, 50), "NonZero fills it: ${non[50, 50]}")
    }

    @Test
    fun fr17_path_fill_takes_a_registered_brush() = runComposeUiTest {
        val square = Shape().moveTo(0f, 0f).lineTo(100f, 0f).lineTo(100f, 100f).lineTo(0f, 100f).close()
        val list = CanvasList().path(assetPaint(GRADIENT), square, strokeWidth = 0f).build()

        val pixels = canvasPixels(list, before = listOf(Mutation.RegisterAsset(GRADIENT, BRUSH_KIND, verticalGradient())))

        val top = pixels[50, 3]
        val bottom = pixels[50, 96]
        assertTrue(top.red > 0.8f && top.blue < 0.2f, "the top takes the first stop, red: $top")
        assertTrue(bottom.blue > 0.8f && bottom.red < 0.2f, "the bottom takes the last stop, blue: $bottom")
    }

    @Test
    fun fr17_path_points_scale_with_the_view_box_but_stroke_stays_dp() = runComposeUiTest {
        // Across the middle, as a share of the canvas, 10 dp thick.
        val list = CanvasList().path(RED, Shape().moveTo(0f, 0.5f).lineTo(1f, 0.5f), strokeWidth = 10f).build()
        val fractional = listOf(PropertyKind.Min to 1f, PropertyKind.Max to 1f)

        val small = canvasPixels(list, node = 1, size = 80f, viewBox = fractional)
        val large = canvasPixels(list, node = 2, size = 160f, viewBox = fractional)

        assertTrue(small.isRed(40, 40), "the middle of the 80 dp canvas")
        assertTrue(large.isRed(80, 80), "the middle of the 160 dp canvas")
        val smallThickness = (0 until small.height).count { small.isRed(40, it) }
        val largeThickness = (0 until large.height).count { large.isRed(80, it) }
        assertTrue(abs(smallThickness - 10) <= 1, "10 dp at 80 dp, measured $smallThickness")
        assertTrue(abs(largeThickness - 10) <= 1, "still 10 dp at 160 dp, measured $largeThickness")
    }

    @Test
    fun fr17_text_alignment_center_end_sits_left_of_the_point() = runComposeUiTest {
        val list = CanvasList().text(RED, "100", 150f, 50f, TypeRole.Caption, CENTER_END).build()

        val pixels = canvasPixels(list, size = 200f)

        val ink = pixels.ink()
        assertTrue(abs(ink.right + 1 - 150) <= 1, "the text's right edge is at x = 150, its ink ends at ${ink.right + 1}")
        val middle = (ink.top + ink.bottom + 1) / 2f
        assertTrue(abs(middle - 50f) <= 1f, "the text is centred on y = 50, its ink on $middle")
    }

    @Test
    fun fr17_text_without_alignment_keeps_top_start() = runComposeUiTest {
        val unset = CanvasList().text(RED, "100", 20f, 30f, TypeRole.Caption, 0).build()
        val topStart = CanvasList().text(RED, "100", 20f, 30f, TypeRole.Caption, TOP_START).build()

        val before = canvasPixels(unset, node = 1)
        val after = canvasPixels(topStart, node = 2)

        val ink = before.ink()
        assertTrue(ink.left >= 20 && ink.top >= 30, "the box's top-left is on the point; ink starts at (${ink.left}, ${ink.top})")
        assertEquals(ink, after.ink(), "alignment 0 is TopStart")
    }

    /**
     * A canvas label in a role whose theme names a font stack takes its Hangul from the
     * shipped Korean face, as a Text node in the same role does. The face's glyph is a block
     * no installed font draws, so the two come out the same width only if both used it.
     */
    @Test
    fun fr17_canvas_text_uses_the_role_font() = runComposeUiTest {
        val latin = TinyIconFont.build(codePoint = 0xEA60, family = "Tiny Latin")
        val hangul = TinyIconFont.build(codePoint = 0xAC00, family = "Tiny Hangul")
        val list = CanvasList().text(Paint.Role(ColorRole.OnSurface), "가", 0f, 0f, TypeRole.Body, TOP_START).build()
        val connection = FakeHostConnection(
            listOf(
                Mutation.RegisterAsset(LATIN, AssetKind.Font.ordinal + 1, latin),
                Mutation.RegisterAsset(HANGUL, AssetKind.Font.ordinal + 1, hangul),
                Mutation.RegisterAsset(STACK, AssetKind.Font.ordinal + 1, fontStack(listOf(LATIN), listOf(HANGUL))),
                Mutation.SetTheme(
                    Theme(
                        DesignSystem.Material3,
                        DesignSystem.Material3,
                        ColorScheme.Light,
                        adaptive = false,
                        fonts = TypeRole.entries.map { if (it == TypeRole.Mono) 0 else STACK },
                    ),
                ),
                Mutation.Create(COLUMN, WidgetKind.Column),
                Mutation.Create(1, WidgetKind.Canvas),
                Mutation.SetModifier(1, 0, ProtocolModifier.Size(120f, 60f)),
                Mutation.SetProp(1, PropertyKind.Commands, PropertyValue.Bytes(list)),
                Mutation.Insert(COLUMN, 1, 0),
                Mutation.Create(2, WidgetKind.Text),
                Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("가")),
                Mutation.SetModifier(2, 0, ProtocolModifier.Size(120f, 60f)),
                Mutation.Insert(COLUMN, 2, 1),
            ),
        )
        startHost(connection, Density(1f))

        val canvas = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap().ink()
        val text = onNodeWithTag(nodeTestTag(2)).captureToImage().toPixelMap().ink()

        val canvasWidth = canvas.right - canvas.left + 1
        val textWidth = text.right - text.left + 1
        assertTrue(textWidth > 0 && abs(canvasWidth - textWidth) <= 1, "the canvas drew 가 $canvasWidth wide, the Text node $textWidth")
    }

    /** Every case the decoder or the preparation refuses, each reported once and skipped. */
    @Test
    fun fr17_bad_path_is_reported_once_and_skipped() = runComposeUiTest {
        val good = Shape().moveTo(0f, 0f).lineTo(10f, 10f)
        val list = CanvasList()
            .line(RED, 0f, 50f, 100f, 50f, 6f)
            .path(BLUE, Shape(verbs = intArrayOf(MOVE_TO, 9), points = floatArrayOf(0f, 0f, 1f, 1f)), 1f)
            .path(BLUE, good, 1f, pointCount = 3, extraPoints = floatArrayOf(5f, 5f))
            .path(BLUE, Shape().lineTo(1f, 1f).lineTo(2f, 2f), 1f)
            .path(BLUE, good, 1f, verbCount = 1_000)
            .path(BLUE, Shape().moveTo(Float.NaN, 0f).lineTo(1f, 1f), 1f)
            .path(BLUE, good, 1f, style = 7)
            .text(BLUE, "x", 0f, 0f, TypeRole.Caption, 42)
            .raw(9, BLUE)
            .raw(6, BLUE)
            .build()
        val connection = FakeHostConnection(canvasScreen(list, node = 1, size = 100f))
        val host = startHost(connection, Density(1f))

        fun reported() = connection.events.filterIsInstance<HostEvent.ProtocolError>()
        assertEquals(List(9) { TableError.INVALID_DRAW_COMMAND }, reported().map { it.code }, "${reported().map { it.message }}")
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        assertTrue(pixels.isRed(50, 50), "the good line is still drawn: ${pixels[50, 50]}")

        // A frame that resizes the canvas recomposes and redraws it with the same list.
        connection.scheduleFrame(listOf(Mutation.SetModifier(1, 0, ProtocolModifier.Size(110f, 100f))))
        host.renderFrame(0L)
        waitForIdle()
        onNodeWithTag(nodeTestTag(1)).captureToImage()

        assertEquals(9, reported().size, "a redraw reports nothing new: ${reported().map { it.message }}")
    }

    /**
     * The chart the Host sends most often, redrawn as a frame redraws it with an unchanged
     * list: three series of 240 points, each a curve filled underneath and stroked, and
     * twelve labels. Measured as bytes this thread allocates, the way [BoundaryCostTest] is.
     */
    @Test
    fun fr17_redrawn_chart_allocates_nothing_in_the_renderer() {
        val chart = CanvasList()
        for (series in 0 until 3) {
            val line = Shape().moveTo(0f, level(series, 0))
            for (index in 1 until 240) {
                val x0 = (index - 1) / 239f
                val x1 = index / 239f
                val third = (x1 - x0) / 3f
                line.cubicTo(x0 + third, level(series, index - 1), x1 - third, level(series, index), x1, level(series, index))
            }
            val area = line.copy().lineTo(1f, 1f).lineTo(0f, 1f).close()
            chart.path(Paint.Role(ColorRole.PrimaryContainer), area, strokeWidth = 0f)
            chart.path(Paint.Role(ColorRole.Primary), line, strokeWidth = 1.5f, style = style(NON_ZERO, ROUND, ROUND))
        }
        for (label in 0 until 12) {
            chart.text(Paint.Role(ColorRole.OnSurfaceVariant), "${label * 10}", 0.1f, label / 11f, TypeRole.Caption, CENTER_END)
        }
        val density = Density(1f)
        val theme = resolveTheme(theme = null, platform = HostPlatform.Unknown, systemDark = false)
        val measurer = TextMeasurer(createFontFamilyResolver(), density, LayoutDirection.Ltr)
        val program = prepareCanvas(chart.build(), theme, measurer, density)
        assertEquals(emptyList(), program.problems)
        val size = Size(320f, 200f)
        val canvas = Canvas(ImageBitmap(320, 200))
        val scope = CanvasDrawScope()
        // Made once, so the measurement does not count a lambda per frame of its own.
        val block: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = { program.draw(this, 1f, 1f) }
        fun frame() = scope.draw(density, LayoutDirection.Ltr, canvas, size, block = block)

        repeat(40) { frame() }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        // Bytes for each run of 120 frames, not an average of them all: what a frame allocates
        // is in every run, and what the JVM allocates once on this thread is in one of them.
        val runs = LongArray(5)
        for (run in runs.indices) {
            val before = threads.currentThreadAllocatedBytes
            repeat(120) { frame() }
            runs[run] = threads.currentThreadAllocatedBytes - before
        }

        println("fr17 redrawn chart: ${runs.joinToString()} bytes in 120 frames each, in the renderer")
        assertEquals(0L, runs.min(), "redrawing an unchanged chart allocated in every run of 120 frames: ${runs.joinToString()} bytes")
    }

    private fun level(series: Int, index: Int) = 0.1f + 0.8f * (sin(index * 0.07f + series) + 1f) / 2f

    // What follows writes command lists the way compose-rust's DrawListBuilder does, so a
    // test can also write the ones it would refuse to.

    /** A path's verbs and points, built the way the Host's `Path` is. */
    private class Shape(
        verbs: IntArray = IntArray(0),
        points: FloatArray = FloatArray(0),
    ) {
        val verbs = verbs.toMutableList()
        val points = points.toMutableList()

        fun moveTo(x: Float, y: Float) = apply { verbs += MOVE_TO; points += listOf(x, y) }
        fun lineTo(x: Float, y: Float) = apply { verbs += LINE_TO; points += listOf(x, y) }
        fun quadraticTo(x1: Float, y1: Float, x2: Float, y2: Float) =
            apply { verbs += QUADRATIC_TO; points += listOf(x1, y1, x2, y2) }
        fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
            apply { verbs += CUBIC_TO; points += listOf(x1, y1, x2, y2, x3, y3) }
        fun close() = apply { verbs += CLOSE }
        fun copy() = Shape(verbs.toIntArray(), points.toFloatArray())
    }

    private class CanvasList {
        private class Record(val tag: Int, val paint: Long, val words: IntArray, val shift: Shift)
        private enum class Shift { None, Path, Text }

        private val records = ArrayList<Record>()
        private val paths = ByteArrayOutputStream()
        private val texts = ByteArrayOutputStream()

        fun raw(tag: Int, paint: Paint, vararg words: Int) =
            apply { records += Record(tag, bits(paint), words.copyOf(6), Shift.None) }

        fun line(paint: Paint, x1: Float, y1: Float, x2: Float, y2: Float, strokeWidth: Float) =
            raw(1, paint, x1.toRawBits(), y1.toRawBits(), x2.toRawBits(), y2.toRawBits(), strokeWidth.toRawBits())

        fun path(
            paint: Paint,
            shape: Shape,
            strokeWidth: Float,
            style: Int = 0,
            pointCount: Int = shape.points.size / 2,
            verbCount: Int = shape.verbs.size,
            extraPoints: FloatArray = FloatArray(0),
        ) = apply {
            val offset = paths.size()
            val data = ByteBuffer.allocate((shape.points.size + extraPoints.size) * 4 + shape.verbs.size)
                .order(ByteOrder.LITTLE_ENDIAN)
            (shape.points + extraPoints.toList()).forEach { data.putFloat(it) }
            shape.verbs.forEach { data.put(it.toByte()) }
            paths.write(data.array())
            records += Record(
                8,
                bits(paint),
                intArrayOf(offset, verbCount, pointCount, strokeWidth.toRawBits(), style, 0),
                Shift.Path,
            )
        }

        fun text(paint: Paint, text: String, x: Float, y: Float, role: TypeRole, alignment: Int) = apply {
            val utf8 = text.toByteArray(Charsets.UTF_8)
            val offset = texts.size()
            texts.write(utf8)
            records += Record(
                7,
                bits(paint),
                intArrayOf(offset, utf8.size, x.toRawBits(), y.toRawBits(), role.ordinal + 1, alignment),
                Shift.Text,
            )
        }

        fun build(): ByteArray {
            val recordsLength = records.size * DrawCommands.COMMAND_LENGTH
            val out = ByteBuffer.allocate(recordsLength + paths.size() + texts.size()).order(ByteOrder.LITTLE_ENDIAN)
            for (record in records) {
                out.putShort(record.tag.toShort())
                out.putShort(DrawCommands.COMMAND_LENGTH.toShort())
                out.putLong(record.paint)
                record.words.forEachIndexed { index, word ->
                    out.putInt(
                        when {
                            index != 0 -> word
                            record.shift == Shift.Path -> word + recordsLength
                            record.shift == Shift.Text -> word + recordsLength + paths.size()
                            else -> word
                        },
                    )
                }
            }
            out.put(paths.toByteArray())
            out.put(texts.toByteArray())
            return out.array()
        }

        private fun bits(paint: Paint): Long = when (paint) {
            is Paint.Role -> (1L shl 32) or (paint.role.ordinal + 1L)
            is Paint.Literal -> (2L shl 32) or (paint.argb.toLong() and 0xffffffffL)
            is Paint.Asset -> (3L shl 32) or (paint.assetId.toLong() and 0xffffffffL)
        }
    }

    private fun curve() = Shape().moveTo(0f, 100f).cubicTo(0f, 0f, 100f, 0f, 100f, 100f)

    private fun canvasScreen(
        list: ByteArray,
        node: Int,
        size: Float,
        viewBox: List<Pair<PropertyKind, Float>> = emptyList(),
    ): List<Mutation> = listOf(
        Mutation.Create(node, WidgetKind.Canvas),
        Mutation.SetModifier(node, 0, ProtocolModifier.Size(size, size)),
        Mutation.SetProp(node, PropertyKind.Commands, PropertyValue.Bytes(list)),
    ) + viewBox.map { (kind, value) -> Mutation.SetProp(node, kind, PropertyValue.Float(value)) }

    /** One canvas of [size] dp square drawing [list], captured. */
    private fun ComposeUiTest.canvasPixels(
        list: ByteArray,
        node: Int = 1,
        size: Float = 100f,
        viewBox: List<Pair<PropertyKind, Float>> = emptyList(),
        before: List<Mutation> = emptyList(),
    ): PixelMap {
        if (!started) {
            started = true
            connection = FakeHostConnection(
                before + listOf(Mutation.Create(COLUMN, WidgetKind.Column)),
            )
            host = startHost(connection!!, Density(1f))
        }
        connection!!.scheduleFrame(canvasScreen(list, node, size, viewBox) + Mutation.Insert(COLUMN, node, node - 1))
        host!!.renderFrame(0L)
        waitForIdle()
        return onNodeWithTag(nodeTestTag(node)).captureToImage().toPixelMap()
    }

    private var started = false
    private var connection: FakeHostConnection? = null
    private var host: dev.darkpyonix.composerust.runtime.ComposeRustHost? = null

    private fun PixelMap.isRed(x: Int, y: Int): Boolean = this[x, y].let { it.red > 0.6f && it.green < 0.35f && it.blue < 0.35f }

    private data class Ink(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** The box around every pixel that differs from the bottom-right corner, the background. */
    private fun PixelMap.ink(): Ink {
        val background = this[width - 1, height - 1]
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (x in 0 until width) for (y in 0 until height) {
            val pixel = this[x, y]
            val differs = abs(pixel.red - background.red) + abs(pixel.green - background.green) +
                abs(pixel.blue - background.blue) + abs(pixel.alpha - background.alpha) > 0.3f
            if (differs) {
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
            }
        }
        return Ink(left, top, right, bottom)
    }

    private fun verticalGradient(): ByteArray {
        val buffer = ByteBuffer.allocate(24 + 2 * 8).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(1) // linear
        buffer.putShort(2) // two stops
        buffer.putShort(1) // clamp
        buffer.putShort(0)
        for (coordinate in floatArrayOf(0.5f, 0f, 0.5f, 1f)) buffer.putFloat(coordinate)
        buffer.putFloat(0f).putInt(0xFFFF0000.toInt())
        buffer.putFloat(1f).putInt(0xFF0000FF.toInt())
        return buffer.array()
    }

    /** A stack asset's bytes, as compose-rust's `FontStack::to_bytes` writes them. */
    private fun fontStack(vararg families: List<Int>): ByteArray {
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

    private fun vectorFile(name: String): File {
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            val candidate = File(directory, "compose-rust/tests/vectors/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        error("protocol vector $name not found above ${System.getProperty("user.dir")}")
    }

    private companion object {
        val RED = Paint.Literal(0xFFFF0000.toInt())
        val BLUE = Paint.Literal(0xFF0000FF.toInt())
        fun assetPaint(id: Int) = Paint.Asset(id)

        const val MOVE_TO = 1
        const val LINE_TO = 2
        const val QUADRATIC_TO = 3
        const val CUBIC_TO = 4
        const val CLOSE = 5

        const val NON_ZERO = 1
        const val EVEN_ODD = 2
        const val BUTT = 1
        const val ROUND = 2
        const val MITER = 1

        const val TOP_START = 1
        const val CENTER_END = 6

        fun style(fill: Int, cap: Int, join: Int) = fill or (cap shl 8) or (join shl 16)

        const val COLUMN = 100
        const val GRADIENT = 77
        const val BRUSH_KIND = 6
        const val LATIN = 41
        const val HANGUL = 42
        const val STACK = 43
    }
}
