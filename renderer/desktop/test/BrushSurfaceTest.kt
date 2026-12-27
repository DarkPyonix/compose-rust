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
import dev.darkpyonix.composerust.protocol.AssetKind
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val SURFACE = 2
private const val GRADIENT = 5
private const val MISSING = 6
private const val HEIGHT = 200

private const val RED = 0xFFFF0000.toInt()
private const val GREEN = 0xFF00FF00.toInt()
private const val BLUE = 0xFF0000FF.toInt()

/** Red at the top, green half way down and blue at the bottom, in this project's brush layout. */
private fun threeStops(): ByteArray {
    val buffer = ByteBuffer.allocate(24 + 3 * 8).order(ByteOrder.LITTLE_ENDIAN)
    buffer.putShort(1) // linear
    buffer.putShort(3) // three stops
    buffer.putShort(1) // clamp
    buffer.putShort(0)
    for (coordinate in floatArrayOf(0.5f, 0f, 0.5f, 1f)) buffer.putFloat(coordinate)
    buffer.putFloat(0f).putInt(RED)
    buffer.putFloat(0.5f).putInt(GREEN)
    buffer.putFloat(1f).putInt(BLUE)
    return buffer.array()
}

private fun Color.isNear(red: Float, green: Float, blue: Float) =
    abs(this.red - red) < 0.08f && abs(this.green - green) < 0.08f && abs(this.blue - blue) < 0.08f

/** A brush as the background of a `Surface`, which every design system draws with its own container. */
@OptIn(ExperimentalTestApi::class)
class BrushSurfaceTest {
    private fun drawn(system: DesignSystem, brush: Int): Pair<PixelMap, List<HostEvent.ProtocolError>> {
        lateinit var result: Pair<PixelMap, List<HostEvent.ProtocolError>>
        runComposeUiTest {
            val connection = FakeHostConnection(
                listOf(
                    Mutation.SetTheme(Theme(system, system, ColorScheme.Light, adaptive = false)),
                    Mutation.RegisterAsset(GRADIENT, AssetKind.Brush.ordinal + 1, threeStops()),
                    Mutation.Create(ROOT, WidgetKind.Box),
                    Mutation.Create(SURFACE, WidgetKind.Surface),
                    Mutation.SetModifier(SURFACE, 0, ProtocolModifier.Size(100f, HEIGHT.toFloat())),
                    Mutation.SetModifier(SURFACE, 1, ProtocolModifier.Background(Paint.Asset(brush))),
                    Mutation.Insert(ROOT, SURFACE, 0),
                ),
            )
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    ComposeRustContent(rememberComposeRustHost(connection))
                }
            }
            waitForIdle()
            result = onNodeWithTag(nodeTestTag(SURFACE)).captureToImage().toPixelMap() to
                connection.events.filterIsInstance<HostEvent.ProtocolError>()
        }
        return result
    }

    /**
     * The three stops where they were put and the mixes half way between them, down the middle
     * of the surface, which no system's corners reach.
     */
    @Test
    fun fr23_a_three_stop_gradient_fills_a_surface_in_every_design_system() {
        for (system in DesignSystem.entries) {
            val (pixels, errors) = drawn(system, GRADIENT)
            assertEquals(emptyList(), errors, "$system")
            val expected = listOf(
                4 to Triple(1f, 0f, 0f),
                HEIGHT / 4 to Triple(0.5f, 0.5f, 0f),
                HEIGHT / 2 to Triple(0f, 1f, 0f),
                HEIGHT * 3 / 4 to Triple(0f, 0.5f, 0.5f),
                HEIGHT - 5 to Triple(0f, 0f, 1f),
            )
            for ((y, colour) in expected) {
                val (red, green, blue) = colour
                val pixel = pixels[pixels.width / 2, y]
                assertTrue(pixel.isNear(red, green, blue), "$system: $pixel at $y, expected $colour")
            }
        }
    }

    /** A brush nobody registered is reported once, by its id, and the surface keeps its place. */
    @Test
    fun fr23_a_background_naming_an_unregistered_brush_is_a_protocol_error() {
        val (pixels, errors) = drawn(DesignSystem.Material3, MISSING)
        assertEquals(listOf(TableError.UNKNOWN_ASSET), errors.map { it.code }, "$errors")
        assertEquals(SURFACE, errors.single().nodeId)
        assertTrue("brush $MISSING " in errors.single().message, errors.single().message)
        assertEquals(100 to HEIGHT, pixels.width to pixels.height)
    }
}
