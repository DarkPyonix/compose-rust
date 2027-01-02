package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.textInput
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SpanMetric
import dev.darkpyonix.composerust.protocol.SpanMetricRecords
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WHITE = 0xFFFFFFFF.toInt()
private const val RED = 0xFFFF0000.toInt()
private const val BLUE = 0xFF0000FF.toInt()
private const val OPAQUE_BLACK = 0xFF000000.toInt()
private const val TRANSPARENT = 0x00000000
private const val PNG_KIND = 1
private const val BRUSH_KIND = 6
private const val MASK_ASSET = 88
private const val MASK_PNG_ASSET = 89
private const val MASK_IMG_BRUSH_ASSET = 90

private const val REPEAT = 0
private const val NO_REPEAT = 3
private const val SIZE_AUTO = 0
private const val SIZE_COVER = 1
private const val SIZE_CONTAIN = 2
private const val SIZE_EXPLICIT = 3

private fun maskFlags(repeat: Int, sizeMode: Int): Int = (repeat and 0xff) or ((sizeMode and 0xff) shl 8)

/**
 * The `Mask` modifier, CSS `mask-image`, and the `SpanMetrics` table, the size and letter
 * spacing runs of a text with no role set for themselves.
 */
@OptIn(ExperimentalTestApi::class)
class MaskAndSpanMetricsTest {
    /** A horizontal linear gradient, opaque at the left edge and clear at the right. */
    private fun fadeGradient(): ByteArray {
        val buffer = ByteBuffer.allocate(24 + 2 * 8).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(1) // linear
        buffer.putShort(2) // two stops
        buffer.putShort(1) // clamp
        buffer.putShort(0)
        for (c in floatArrayOf(0f, 0.5f, 1f, 0.5f)) buffer.putFloat(c)
        buffer.putFloat(0f).putInt(OPAQUE_BLACK)
        buffer.putFloat(1f).putInt(TRANSPARENT)
        return buffer.array()
    }

    /** A [width] by [height] picture, opaque in its first [opaqueWidth] columns and clear after. */
    private fun solidPng(width: Int, height: Int, opaqueWidth: Int = width): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                img.setRGB(x, y, if (x < opaqueWidth) WHITE else TRANSPARENT)
            }
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    /** A brush that fills with the registered picture [imageAssetId]. */
    private fun imageBrush(imageAssetId: Int): ByteArray {
        val buffer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(3) // picture
        buffer.putShort(0) // no stops
        buffer.putShort(1) // clamp
        buffer.putShort(0)
        buffer.putInt(imageAssetId)
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.putInt(0)
        return buffer.array()
    }

    private fun spanBytes(vararg ranges: Pair<Int, Int>): ByteArray {
        val buf = ByteBuffer.allocate(36 * ranges.size).order(ByteOrder.LITTLE_ENDIAN)
        for ((index, range) in ranges.withIndex()) {
            buf.putInt(index * 36, range.first)
            buf.putInt(index * 36 + 4, range.second)
        }
        return buf.array()
    }

    /** The 16-byte entries alone, as a measure request carries them. */
    private fun spanMetricsEntries(vararg entries: Triple<Int, Float, Float>): ByteArray {
        val buf = ByteBuffer.allocate(16 * entries.size).order(ByteOrder.LITTLE_ENDIAN)
        for ((span, fontSize, letterSpacing) in entries) {
            buf.putInt(span)
            buf.putFloat(fontSize)
            buf.putFloat(letterSpacing)
            buf.putInt(0)
        }
        return buf.array()
    }

    /** The `SpanMetrics` property's blob: the count, then the entries. */
    private fun spanMetricsBlob(vararg entries: Triple<Int, Float, Float>): ByteArray {
        val body = spanMetricsEntries(*entries)
        val buf = ByteBuffer.allocate(4 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(entries.size)
        buf.put(body)
        return buf.array()
    }

    /** A white backdrop with a red box on it, [mask] on the red box, both [width] by [height]. */
    private fun maskedRedBox(width: Float, height: Float, mask: ProtocolModifier.Mask, vararg assets: Mutation) =
        assets.toList() + listOf(
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(width, height)),
            Mutation.SetModifier(1, 1, ProtocolModifier.Background(Paint.Literal(WHITE))),
            Mutation.Create(2, WidgetKind.Box),
            Mutation.SetModifier(2, 0, ProtocolModifier.Size(width, height)),
            Mutation.SetModifier(2, 1, mask),
            Mutation.SetModifier(2, 2, ProtocolModifier.Background(Paint.Literal(RED))),
            Mutation.Insert(1, 2, 0),
        )

    private fun pictureAssets(png: ByteArray) = arrayOf(
        Mutation.RegisterAsset(MASK_PNG_ASSET, PNG_KIND, png),
        Mutation.RegisterAsset(MASK_IMG_BRUSH_ASSET, BRUSH_KIND, imageBrush(MASK_PNG_ASSET)),
    )

    @Test
    fun fr49_gradient_mask_fades_node_and_children() = runComposeUiTest {
        val batch = listOf(
            Mutation.RegisterAsset(MASK_ASSET, BRUSH_KIND, fadeGradient()),
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(100f, 40f)),
            Mutation.SetModifier(1, 1, ProtocolModifier.Background(Paint.Literal(WHITE))),
            Mutation.Create(2, WidgetKind.Box),
            Mutation.SetModifier(2, 0, ProtocolModifier.Size(100f, 40f)),
            Mutation.SetModifier(2, 1, ProtocolModifier.Mask(MASK_ASSET, 0, 0f, 0f, 0f, 0f)),
            Mutation.SetModifier(2, 2, ProtocolModifier.Background(Paint.Literal(RED))),
            // A child across the whole width, so its drawing is shown to be masked too.
            Mutation.Create(3, WidgetKind.Box),
            Mutation.SetModifier(3, 0, ProtocolModifier.Size(100f, 20f)),
            Mutation.SetModifier(3, 1, ProtocolModifier.Background(Paint.Literal(BLUE))),
            Mutation.Insert(2, 3, 0),
            Mutation.Insert(1, 2, 0),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()

        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        // The top half shows the blue child, the bottom half the red box.
        val childLeft = pixels[4, 8]
        val childRight = pixels[pixels.width - 5, 8]
        val parentLeft = pixels[4, pixels.height - 8]
        val parentRight = pixels[pixels.width - 5, pixels.height - 8]
        assertTrue(childLeft.blue > 0.7f && childLeft.red < 0.3f, "child left should stay blue, got $childLeft")
        assertTrue(childRight.red > 0.7f && childRight.green > 0.7f, "child right should fade to white, got $childRight")
        assertTrue(parentLeft.red > 0.7f && parentLeft.green < 0.3f, "parent left should stay red, got $parentLeft")
        assertTrue(parentRight.green > 0.7f && parentRight.blue > 0.7f, "parent right should fade to white, got $parentRight")
    }

    @Test
    fun fr49_image_mask_respects_repeat() = runComposeUiTest {
        // 16 by 16: the left 8 columns opaque, the right 8 clear.
        val png = solidPng(16, 16, opaqueWidth = 8)
        val mask = ProtocolModifier.Mask(MASK_IMG_BRUSH_ASSET, maskFlags(NO_REPEAT, SIZE_AUTO), 0f, 0f, 0f, 0f)
        setContent {
            ComposeRustContent(rememberComposeRustHost(FakeHostConnection(maskedRedBox(64f, 32f, mask, *pictureAssets(png)))))
        }
        waitForIdle()
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        val inside = pixels[4, 8]
        val clearHalf = pixels[12, 8]
        val outside = pixels[20, 8]
        val below = pixels[4, 24]
        assertTrue(inside.red > 0.8f && inside.green < 0.2f, "inside the opaque half must be red, got $inside")
        assertTrue(clearHalf.green > 0.8f && clearHalf.blue > 0.8f, "the clear half must be white, got $clearHalf")
        assertTrue(outside.green > 0.8f && outside.blue > 0.8f, "right of the one copy must be white, got $outside")
        assertTrue(below.green > 0.8f && below.blue > 0.8f, "below the one copy must be white, got $below")
    }

    @Test
    fun fr49_image_mask_tiles_when_repeat_is_enabled() = runComposeUiTest {
        val png = solidPng(16, 16, opaqueWidth = 8)
        val mask = ProtocolModifier.Mask(MASK_IMG_BRUSH_ASSET, maskFlags(REPEAT, SIZE_AUTO), 0f, 0f, 0f, 0f)
        setContent {
            ComposeRustContent(rememberComposeRustHost(FakeHostConnection(maskedRedBox(64f, 32f, mask, *pictureAssets(png)))))
        }
        waitForIdle()
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        val firstTile = pixels[4, 8]
        val secondTile = pixels[20, 8]
        val secondClear = pixels[28, 8]
        val secondRow = pixels[20, 24]
        assertTrue(firstTile.red > 0.8f && firstTile.green < 0.2f, "the first copy must be red, got $firstTile")
        assertTrue(secondTile.red > 0.8f && secondTile.green < 0.2f, "the second copy must be red, got $secondTile")
        assertTrue(secondClear.green > 0.8f && secondClear.blue > 0.8f, "the second copy's clear half must be white, got $secondClear")
        assertTrue(secondRow.red > 0.8f && secondRow.green < 0.2f, "the second row must be red, got $secondRow")
    }

    @Test
    fun fr49_mask_size_and_position() = runComposeUiTest {
        // A 10 by 10 opaque picture drawn 20 by 20 at (30, 10), once.
        val explicit = ProtocolModifier.Mask(MASK_IMG_BRUSH_ASSET, maskFlags(NO_REPEAT, SIZE_EXPLICIT), 20f, 20f, 30f, 10f)
        setContent {
            ComposeRustContent(rememberComposeRustHost(FakeHostConnection(maskedRedBox(80f, 40f, explicit, *pictureAssets(solidPng(10, 10))))))
        }
        waitForIdle()
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        val before = pixels[10, 20]
        val inside = pixels[40, 20]
        val after = pixels[65, 20]
        assertTrue(before.green > 0.8f && before.blue > 0.8f, "left of the placed mask must be white, got $before")
        assertTrue(inside.red > 0.8f && inside.green < 0.2f, "inside the 20 by 20 mask must be red, got $inside")
        assertTrue(after.green > 0.8f && after.blue > 0.8f, "right of the placed mask must be white, got $after")
    }

    @Test
    fun fr49_mask_cover_and_contain_size_the_picture_as_css_does() = runComposeUiTest {
        // A 10 by 20 opaque picture on an 80 by 40 box, once, from the corner. Covered, it is
        // 80 by 160 and fills the box; contained, it is 20 by 40 and fills a quarter.
        val png = solidPng(10, 20)
        val cover = ProtocolModifier.Mask(MASK_IMG_BRUSH_ASSET, maskFlags(NO_REPEAT, SIZE_COVER), -1f, -1f, 0f, 0f)
        val contain = ProtocolModifier.Mask(MASK_IMG_BRUSH_ASSET, maskFlags(NO_REPEAT, SIZE_CONTAIN), -1f, -1f, 0f, 0f)
        // A column with two white boxes in it, 2 and 4, each with a red box under a mask.
        val batch = pictureAssets(png).toList() + listOf(
            Mutation.Create(1, WidgetKind.Column),
        ) + listOf(cover to 2, contain to 4).flatMapIndexed { position, (mask, id) ->
            listOf(
                Mutation.Create(id, WidgetKind.Box),
                Mutation.SetModifier(id, 0, ProtocolModifier.Size(80f, 40f)),
                Mutation.SetModifier(id, 1, ProtocolModifier.Background(Paint.Literal(WHITE))),
                Mutation.Create(id + 1, WidgetKind.Box),
                Mutation.SetModifier(id + 1, 0, ProtocolModifier.Size(80f, 40f)),
                Mutation.SetModifier(id + 1, 1, mask),
                Mutation.SetModifier(id + 1, 2, ProtocolModifier.Background(Paint.Literal(RED))),
                Mutation.Insert(id, id + 1, 0),
                Mutation.Insert(1, id, position),
            )
        }
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()
        val covered = onNodeWithTag(nodeTestTag(2)).captureToImage().toPixelMap()
        val coveredFar = covered[70, 30]
        assertTrue(coveredFar.red > 0.8f && coveredFar.green < 0.2f, "a covering mask reaches the far corner, got $coveredFar")
        val contained = onNodeWithTag(nodeTestTag(4)).captureToImage().toPixelMap()
        val containedIn = contained[10, 30]
        val containedOut = contained[40, 20]
        assertTrue(containedIn.red > 0.8f && containedIn.green < 0.2f, "inside the contained picture must be red, got $containedIn")
        assertTrue(containedOut.green > 0.8f && containedOut.blue > 0.8f, "beside the contained picture must be white, got $containedOut")
    }

    @Test
    fun fr49_mask_composes_with_alpha_and_clip() = runComposeUiTest {
        val batch = listOf(
            Mutation.RegisterAsset(MASK_ASSET, BRUSH_KIND, fadeGradient()),
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(80f, 80f)),
            Mutation.SetModifier(1, 1, ProtocolModifier.Background(Paint.Literal(WHITE))),
            Mutation.Create(2, WidgetKind.Box),
            Mutation.SetModifier(2, 0, ProtocolModifier.Size(80f, 80f)),
            Mutation.SetModifier(2, 1, ProtocolModifier.Shape(40f, 40f, 40f, 40f)),
            Mutation.SetModifier(2, 2, ProtocolModifier.Clip(true)),
            Mutation.SetModifier(2, 3, ProtocolModifier.Alpha(0.5f)),
            Mutation.SetModifier(2, 4, ProtocolModifier.Mask(MASK_ASSET, 0, 0f, 0f, 0f, 0f)),
            Mutation.SetModifier(2, 5, ProtocolModifier.Background(Paint.Literal(RED))),
            Mutation.Insert(1, 2, 0),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        // Outside the circle the clip makes.
        val corner = pixels[2, 2]
        // Inside it, where the mask is nearly opaque, at half opacity.
        val leftMid = pixels[8, 40]
        // Inside it, where the mask has faded out.
        val rightMid = pixels[74, 40]
        assertTrue(corner.green > 0.9f && corner.blue > 0.9f, "the clipped corner must be white, got $corner")
        assertTrue(leftMid.red > 0.8f && leftMid.green in 0.3f..0.75f, "the left must be red at half opacity, got $leftMid")
        assertTrue(rightMid.green > 0.85f && rightMid.blue > 0.85f, "the right must fade to white, got $rightMid")
    }

    @Test
    fun nfr7_unregistered_mask_brush_is_a_protocol_error() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(80f, 40f)),
            Mutation.SetModifier(1, 1, ProtocolModifier.Mask(9999, 0, 0f, 0f, 0f, 0f)),
            Mutation.SetModifier(1, 2, ProtocolModifier.Background(Paint.Literal(RED))),
        )
        val host = FakeHostConnection(batch)
        setContent { ComposeRustContent(rememberComposeRustHost(host)) }
        waitForIdle()

        assertTrue(
            host.events.any { it is HostEvent.ProtocolError && it.code == TableError.UNKNOWN_ASSET },
            "an unregistered mask brush is reported, got ${host.events}",
        )
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        val right = pixels[pixels.width - 5, pixels.height / 2]
        assertTrue(right.red > 0.8f && right.green < 0.2f, "the node is drawn without a mask, got $right")
    }

    @Test
    fun fr49_mask_flags_this_renderer_cannot_draw_are_a_protocol_error() = runComposeUiTest {
        val batch = listOf(
            Mutation.RegisterAsset(MASK_ASSET, BRUSH_KIND, fadeGradient()),
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(80f, 40f)),
            // A seventh way to repeat, which CSS does not have.
            Mutation.SetModifier(1, 1, ProtocolModifier.Mask(MASK_ASSET, maskFlags(6, SIZE_AUTO), 0f, 0f, 0f, 0f)),
            Mutation.SetModifier(1, 2, ProtocolModifier.Background(Paint.Literal(RED))),
        )
        val host = FakeHostConnection(batch)
        setContent { ComposeRustContent(rememberComposeRustHost(host)) }
        waitForIdle()

        assertTrue(
            host.events.any { it is HostEvent.ProtocolError && it.code == TableError.INVALID_MODIFIER },
            "a mask with unknown flags is refused, got ${host.events}",
        )
        val pixels = onNodeWithTag(nodeTestTag(1)).captureToImage().toPixelMap()
        val right = pixels[pixels.width - 5, pixels.height / 2]
        assertTrue(right.red > 0.8f && right.green < 0.2f, "the node is drawn without a mask, got $right")
    }

    @Test
    fun fr49_mask_does_not_affect_hit_testing() = runComposeUiTest {
        val batch = listOf(
            Mutation.RegisterAsset(MASK_ASSET, BRUSH_KIND, fadeGradient()),
            Mutation.Create(1, WidgetKind.Box),
            Mutation.SetModifier(1, 0, ProtocolModifier.Size(100f, 40f)),
            Mutation.SetModifier(1, 1, ProtocolModifier.Mask(MASK_ASSET, 0, 0f, 0f, 0f, 0f)),
            Mutation.SetModifier(1, 2, ProtocolModifier.Background(Paint.Literal(RED))),
            Mutation.SetModifier(1, 3, ProtocolModifier.Clickable(77)),
        )
        val host = FakeHostConnection(batch)
        setContent { ComposeRustContent(rememberComposeRustHost(host)) }
        waitForIdle()

        // Where the mask is clear, at the far right of the box.
        onNodeWithTag(nodeTestTag(1)).performTouchInput {
            click(Offset(width - 2f, height / 2f))
        }
        waitForIdle()
        assertTrue(
            host.events.any { it is HostEvent.Clicked && it.nodeId == 1 && it.handlerId == 77L },
            "the clear part of a masked node still takes a press, got ${host.events}",
        )
    }

    @Test
    fun fr10_mask_modifier_round_trips() {
        val mask = decodeVector().filterIsInstance<Mutation.SetModifier>().single { it.nodeId == 4 && it.modifier is ProtocolModifier.Mask }
        assertEquals(0, mask.index)
        assertEquals(
            ProtocolModifier.Mask(9, maskFlags(repeat = NO_REPEAT, sizeMode = SIZE_CONTAIN), 64f, 32f, 4f, 2f),
            mask.modifier,
        )
    }

    @Test
    fun fr40_span_metrics_round_trip() {
        val metrics = decodeVector().filterIsInstance<Mutation.SetProp>()
            .single { it.nodeId == 24 && it.property == PropertyKind.SpanMetrics }
        val decoded = SpanMetricRecords.decodeBlob((metrics.value as PropertyValue.Bytes).value) { error ->
            throw AssertionError("the vector's table is refused: $error")
        }
        assertEquals(mapOf(1 to SpanMetric(28f, Float.NaN), 4 to SpanMetric(Float.NaN, 2f)), decoded)

        // A run named twice, a reserved word that is not zero, and a count the bytes do not
        // hold are each refused, with the reason.
        val refusals = mutableListOf<String>()
        val twice = spanMetricsBlob(Triple(0, 20f, Float.NaN), Triple(0, 24f, Float.NaN))
        assertEquals(null, SpanMetricRecords.decodeBlob(twice) { refusals += it })
        val reserved = spanMetricsBlob(Triple(0, 20f, Float.NaN)).also { it[4 + 12] = 1 }
        assertEquals(null, SpanMetricRecords.decodeBlob(reserved) { refusals += it })
        val short = spanMetricsBlob(Triple(0, 20f, Float.NaN)).copyOf(12)
        assertEquals(null, SpanMetricRecords.decodeBlob(short) { refusals += it })
        assertEquals(3, refusals.size, "$refusals")
    }

    @Test
    fun fr40_span_metrics_out_of_range_is_protocol_error() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Text),
            Mutation.SetProp(1, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(1, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(1, PropertyKind.Text, PropertyValue.Text("Hello")),
            Mutation.SetProp(1, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 5))),
            // Run 3 where the text has one run.
            Mutation.SetProp(1, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(3, 28f, Float.NaN)))),
        )
        val host = FakeHostConnection(batch)
        startHost(host)
        assertTrue(
            host.events.any { it is HostEvent.ProtocolError && it.code == TableError.INVALID_SPAN_METRICS },
            "a table naming a run the text does not have is reported, got ${host.events}",
        )

        // Measured, the same table makes the request one that cannot be answered.
        val (status, results) = measure(
            MeasureRequests().text(
                "Hello",
                role = 0,
                width = 200f,
                fontSize = 14f,
                spans = spanBytes(0 to 5),
                spanMetrics = spanMetricsEntries(Triple(3, 28f, Float.NaN)),
            ),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        assertEquals(MeasureRecords.STATUS_MALFORMED, results.single().status)
    }

    @Test
    fun fr40_span_font_size_draws_larger() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Column),
            Mutation.Create(2, WidgetKind.Text),
            Mutation.SetProp(2, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(2, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("Hello")),
            Mutation.Create(3, WidgetKind.Text),
            Mutation.SetProp(3, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(3, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(3, PropertyKind.Text, PropertyValue.Text("Hello")),
            Mutation.SetProp(3, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 5))),
            Mutation.SetProp(3, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(0, 28f, Float.NaN)))),
            Mutation.Insert(1, 2, 0),
            Mutation.Insert(1, 3, 1),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()

        val plainH = onNodeWithTag(nodeTestTag(2)).getBoundsInRoot().let { it.bottom - it.top }
        val bigH = onNodeWithTag(nodeTestTag(3)).getBoundsInRoot().let { it.bottom - it.top }
        assertTrue(bigH > plainH, "a run at 28 ($bigH) must be taller than the text at 14 ($plainH)")
    }

    /**
     * A text keeps what it was last read as until something it is set from changes, and the
     * run metrics are one of those things: a table that arrives, changes or is taken away
     * after the text was first read is a new input.
     */
    @Test
    fun fr40_span_metrics_changed_after_the_first_read_are_read_again() {
        val nodes = dev.darkpyonix.composerust.ui.node.NodeTable()
        nodes.apply(Mutation.Create(2, WidgetKind.Text))
        nodes.apply(Mutation.SetProp(2, PropertyKind.TypeRole, PropertyValue.Integer(0L)))
        nodes.apply(Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("Hello")))
        nodes.apply(Mutation.SetProp(2, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 5))))
        val node = nodes.node(2)!!
        val plain = node.textInput()
        assertEquals(emptyMap(), plain.runMetrics)
        assertTrue(plain === node.textInput(), "a text nothing changed on was read as a new input")

        nodes.apply(Mutation.SetProp(2, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(0, 28f, Float.NaN)))))
        val sized = node.textInput()
        assertEquals(28f, sized.runMetrics[0]?.fontSize, "the text kept its old input after a run metrics table arrived")
        assertTrue(sized === node.textInput(), "a text nothing changed on was read as a new input")

        nodes.apply(Mutation.SetProp(2, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(0, 20f, Float.NaN)))))
        assertEquals(20f, node.textInput().runMetrics[0]?.fontSize, "the text kept its old input after its run metrics changed")

        nodes.apply(Mutation.SetProp(2, PropertyKind.SpanMetrics, PropertyValue.None))
        assertEquals(emptyMap(), node.textInput().runMetrics, "the text kept its run metrics after the table was taken away")
        assertEquals(emptyList(), nodes.drainErrors())
    }

    @Test
    fun fr40_span_letter_spacing_widens_the_run() = runComposeUiTest {
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Column),
            Mutation.Create(2, WidgetKind.Text),
            Mutation.SetProp(2, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(2, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("ABCDEFGH")),
            Mutation.Create(3, WidgetKind.Text),
            Mutation.SetProp(3, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(3, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(3, PropertyKind.Text, PropertyValue.Text("ABCDEFGH")),
            Mutation.SetProp(3, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 8))),
            Mutation.SetProp(3, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(0, Float.NaN, 4f)))),
            Mutation.Insert(1, 2, 0),
            Mutation.Insert(1, 3, 1),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()

        val plainW = onNodeWithTag(nodeTestTag(2)).getBoundsInRoot().let { it.right - it.left }
        val wideW = onNodeWithTag(nodeTestTag(3)).getBoundsInRoot().let { it.right - it.left }
        assertTrue(wideW > plainW, "a run spaced by 4 ($wideW) must be wider than the plain text ($plainW)")
    }

    @Test
    fun fr40_span_metrics_ignored_when_text_has_a_role() = runComposeUiTest {
        val body = PropertyValue.Integer(TypeRole.Body.ordinal.toLong() + 1L)
        val batch = listOf(
            Mutation.Create(1, WidgetKind.Column),
            Mutation.Create(2, WidgetKind.Text),
            Mutation.SetProp(2, PropertyKind.TypeRole, body),
            Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("Hello")),
            Mutation.SetProp(2, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 5))),
            Mutation.Create(3, WidgetKind.Text),
            Mutation.SetProp(3, PropertyKind.TypeRole, body),
            Mutation.SetProp(3, PropertyKind.Text, PropertyValue.Text("Hello")),
            Mutation.SetProp(3, PropertyKind.Spans, PropertyValue.Bytes(spanBytes(0 to 5))),
            Mutation.SetProp(3, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(Triple(0, 28f, 4f)))),
            Mutation.Insert(1, 2, 0),
            Mutation.Insert(1, 3, 1),
        )
        setContent { ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch))) }
        waitForIdle()

        val plain = onNodeWithTag(nodeTestTag(2)).getBoundsInRoot()
        val withMetrics = onNodeWithTag(nodeTestTag(3)).getBoundsInRoot()
        assertEquals(plain.right - plain.left, withMetrics.right - withMetrics.left, "text with a role ignores the runs' width")
        assertEquals(plain.bottom - plain.top, withMetrics.bottom - withMetrics.top, "text with a role ignores the runs' size")
    }

    @Test
    fun pr2_measured_text_matches_the_drawn_text_with_span_metrics() = runComposeUiTest {
        val text = "본문 14와 큰 글자 그리고 자간이 들어간 한국어 문단"
        val bigStart = "본문 14와 ".encodeToByteArray().size
        val bigLen = "큰 글자".encodeToByteArray().size
        val spacedStart = "본문 14와 큰 글자 ".encodeToByteArray().size
        val spacedLen = "그리고 자간이".encodeToByteArray().size
        val spans = spanBytes(bigStart to bigLen, spacedStart to spacedLen)
        val metrics = arrayOf(Triple(0, 28f, Float.NaN), Triple(1, Float.NaN, 2f))
        val widthDp = 180f
        val zoom = 1.5f
        val batch = listOf(
            Mutation.Create(1, WidgetKind.AbsoluteBox),
            Mutation.SetProp(1, PropertyKind.IslandZoom, PropertyValue.Float(zoom)),
            Mutation.Create(2, WidgetKind.Column),
            Mutation.SetModifier(2, 0, ProtocolModifier.Width(widthDp)),
            Mutation.Create(3, WidgetKind.Text),
            Mutation.SetProp(3, PropertyKind.TypeRole, PropertyValue.Integer(0L)),
            Mutation.SetProp(3, PropertyKind.FontSize, PropertyValue.Float(14f)),
            Mutation.SetProp(3, PropertyKind.AbsoluteSize, PropertyValue.Bool(true)),
            Mutation.SetProp(3, PropertyKind.Text, PropertyValue.Text(text)),
            Mutation.SetProp(3, PropertyKind.Spans, PropertyValue.Bytes(spans)),
            Mutation.SetProp(3, PropertyKind.SpanMetrics, PropertyValue.Bytes(spanMetricsBlob(*metrics))),
            Mutation.Insert(2, 3, 0),
            Mutation.Insert(1, 2, 0),
        )
        startHost(FakeHostConnection(batch), density = Density(density = 1f, fontScale = 1.5f))
        val (status, results) = measure(
            MeasureRequests().text(
                text = text,
                role = 0,
                width = widthDp,
                fontSize = 14f,
                absoluteSize = true,
                spans = spans,
                spanMetrics = spanMetricsEntries(*metrics),
                zoom = zoom,
            ),
        )
        assertEquals(MeasureRecords.CALL_OK, status)
        assertSameAsDrawn(results.single(), drawnLayout(3), zoom, "span metrics, Korean, absolute_size and zoom 1.5")
    }

    @Test
    fun pr2_measure_record_carries_span_metrics() {
        assertEquals(100, MeasureRecords.RECORD_LENGTH)
        assertEquals(88, MeasureRecords.TEXT_SPAN_METRICS_OFFSET_AT)
        assertEquals(92, MeasureRecords.TEXT_SPAN_METRICS_COUNT_AT)
        assertEquals(16, SpanMetricRecords.ENTRY_LENGTH)
    }

    private fun decodeVector(): List<Mutation> {
        val bytes = vectorFile("mutations.bin").readBytes()
        val mutations = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), mutations::add)
        return mutations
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
}
