package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

private const val BOX = 1
private const val IMAGE = 2
private const val ASSET = 7
private val FILL = Color(0xFF336699)

/** A document of 160 by 90, all one colour, with the attributes [root] on its root. */
private fun svg(root: String): ByteArray =
    ("<svg xmlns=\"http://www.w3.org/2000/svg\" $root>" +
        "<rect width=\"160\" height=\"90\" fill=\"#336699\"/></svg>").toByteArray(Charsets.UTF_8)

private val OWN_SIZE = svg("width=\"160\" height=\"90\"")
private val VIEW_BOX = svg("viewBox=\"0 0 160 90\"")
private val BOTH = svg("width=\"160\" height=\"90\" viewBox=\"0 0 160 90\"")

private fun within(maxWidth: Float = Float.NaN, maxHeight: Float = Float.NaN) =
    ProtocolModifier.SizeIn(Float.NaN, maxWidth, Float.NaN, maxHeight)

/** The picture in a box of 400 by 400 dp, laid out by [modifiers] in their order. */
@OptIn(ExperimentalTestApi::class)
private fun laidOut(
    kind: AssetKind,
    bytes: ByteArray,
    vararg modifiers: ProtocolModifier,
    density: Float = 1f,
): PixelMap {
    var pixels: PixelMap? = null
    runComposeUiTest {
        val connection = FakeHostConnection(
            buildList {
                add(Mutation.RegisterAsset(ASSET, kind.ordinal + 1, bytes))
                add(Mutation.Create(BOX, WidgetKind.Box))
                add(Mutation.SetModifier(BOX, 0, ProtocolModifier.Size(400f, 400f)))
                add(Mutation.Create(IMAGE, WidgetKind.Image))
                modifiers.forEachIndexed { index, modifier -> add(Mutation.SetModifier(IMAGE, index, modifier)) }
                // Still, so that an animation is the same picture whenever it is looked at.
                add(Mutation.SetProp(IMAGE, PropertyKind.ImagePlayback, PropertyValue.Integer(1L)))
                add(Mutation.SetProp(IMAGE, PropertyKind.Asset, PropertyValue.Integer(ASSET.toLong())))
                add(Mutation.Insert(BOX, IMAGE, 0))
            },
        )
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(density)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
        pixels = onNodeWithTag(nodeTestTag(IMAGE)).captureToImage().toPixelMap()
    }
    return pixels!!
}

private val PixelMap.size get() = IntSize(width, height)

class ImageSizeTest {
    /** One side is settled and the other follows from the proportions, inside the limits. */
    @Test
    fun fr16_image_with_a_free_side_takes_it_from_the_proportions() {
        for ((name, bytes) in listOf("own size" to OWN_SIZE, "viewBox" to VIEW_BOX, "both" to BOTH)) {
            assertEquals(
                IntSize(400, 225),
                laidOut(AssetKind.Svg, bytes, ProtocolModifier.FillMaxWidth, within(maxHeight = 300f)).size,
                "$name: the height of a picture as wide as its box",
            )
            assertEquals(
                IntSize(400, 100),
                laidOut(AssetKind.Svg, bytes, ProtocolModifier.FillMaxWidth, within(maxHeight = 100f)).size,
                "$name: no higher than the limit",
            )
            assertEquals(
                IntSize(320, 180),
                laidOut(AssetKind.Svg, bytes, ProtocolModifier.Height(180f)).size,
                "$name: the width of a picture of a given height",
            )
        }
        for ((kind, bytes) in listOf(
            AssetKind.Png to ImageFixtures.PNG,
            AssetKind.Gif to ImageFixtures.ANIMATED_GIF,
        )) {
            assertEquals(
                IntSize(60, 60),
                laidOut(kind, bytes, ProtocolModifier.Width(60f)).size,
                "$kind: the height of a picture 60 wide",
            )
        }
    }

    /** With no side settled a picture is its own size in dp, smaller as a whole where that is too much. */
    @Test
    fun fr16_image_with_no_size_takes_its_own() {
        for (density in listOf(1f, 2f)) {
            val scale = density.toInt()
            assertEquals(
                IntSize(160 * scale, 90 * scale),
                laidOut(AssetKind.Svg, OWN_SIZE, density = density).size,
                "a document at density $density",
            )
            assertEquals(
                IntSize(16 * scale, 16 * scale),
                laidOut(AssetKind.Png, ImageFixtures.PNG, density = density).size,
                "a bitmap at density $density",
            )
        }
        assertEquals(
            IntSize(80, 45),
            laidOut(AssetKind.Svg, OWN_SIZE, within(maxWidth = 80f)).size,
            "a document wider than its limit",
        )
    }

    /** A document with a size of its own fits its box, larger or smaller than it, like a bitmap. */
    @Test
    fun fr16_svg_with_its_own_size_fits_its_box() {
        for ((name, bytes) in listOf("own size" to OWN_SIZE, "viewBox" to VIEW_BOX, "both" to BOTH)) {
            for (side in listOf(100, 320)) {
                val drawn = laidOut(AssetKind.Svg, bytes, ProtocolModifier.Size(side.toFloat(), side.toFloat()))
                val height = side * 90 / 160
                val top = (side - height) / 2
                val what = "$name in $side by $side"
                assertEquals(FILL, drawn[2, side / 2], "$what: its left edge")
                assertEquals(FILL, drawn[side - 3, side / 2], "$what: its right edge")
                assertEquals(FILL, drawn[side / 2, top + 2], "$what: its top edge")
                assertEquals(FILL, drawn[side / 2, top + height - 3], "$what: its bottom edge")
                assertNotEquals(FILL, drawn[side / 2, top - 3], "$what: above it")
                assertNotEquals(FILL, drawn[side / 2, top + height + 2], "$what: below it")
            }
        }
    }
}
