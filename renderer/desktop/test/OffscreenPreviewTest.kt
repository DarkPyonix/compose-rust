package dev.darkpyonix.composerust.test

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.platform.OFFSCREEN_LIMIT_MILLIS
import dev.darkpyonix.composerust.ui.platform.OffscreenPreview
import dev.darkpyonix.composerust.ui.platform.drawOffscreen
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OffscreenPreviewTest {
    private fun sampleScreen(system: DesignSystem, scheme: ColorScheme): List<Mutation> = listOf(
        Mutation.SetTheme(Theme(system, system, scheme, adaptive = false)),
        Mutation.Create(1, WidgetKind.Column),
        Mutation.Create(2, WidgetKind.TopAppBar),
        Mutation.SetProp(2, PropertyKind.Text, PropertyValue.Text("Preview Screen")),
        Mutation.Create(3, WidgetKind.Text),
        Mutation.SetProp(3, PropertyKind.Text, PropertyValue.Text("Real widgets rendered offscreen")),
        Mutation.Create(4, WidgetKind.Button),
        Mutation.SetProp(4, PropertyKind.Text, PropertyValue.Text("Primary Action")),
        Mutation.Insert(1, 2, 0),
        Mutation.Insert(1, 3, 1),
        Mutation.Insert(1, 4, 2),
    )

    @Test
    fun offscreen_preview_renders_real_widget_tree_at_1x_and_2x_deterministically() {
        val mutations = sampleScreen(DesignSystem.Material3, ColorScheme.Light)
        val f1a = OffscreenPreview.render(mutations, 390, 844, scale = 1f)
        val f1b = OffscreenPreview.render(mutations, 390, 844, scale = 1f)
        assertEquals(390, f1a.width)
        assertEquals(844, f1a.height)
        assertEquals(390 * 844 * 4, f1a.pixels.size)
        assertContentEquals(f1a.pixels, f1b.pixels, "repeated offscreen renders must be byte-identical")

        // Verify real widgets were drawn (not a uniform single-colour fill).
        val bgR = f1a.pixels[f1a.pixels.size - 4]
        val bgG = f1a.pixels[f1a.pixels.size - 3]
        val bgB = f1a.pixels[f1a.pixels.size - 2]
        var nonBg = 0
        for (i in 0 until f1a.pixels.size step 4) {
            if (f1a.pixels[i] != bgR || f1a.pixels[i + 1] != bgG || f1a.pixels[i + 2] != bgB) {
                nonBg++
            }
        }
        assertTrue(nonBg > 200, "expected real widget pixels drawn, got only $nonBg non-background pixels")

        val f2 = OffscreenPreview.render(mutations, 390, 844, scale = 2f)
        assertEquals(780, f2.width)
        assertEquals(1688, f2.height)
    }

    @Test
    fun offscreen_preview_switches_scheme_and_design_system() {
        val light = OffscreenPreview.render(
            sampleScreen(DesignSystem.Material3, ColorScheme.Light),
            390,
            844,
            scale = 1f,
        )
        val dark = OffscreenPreview.render(
            sampleScreen(DesignSystem.Material3, ColorScheme.Dark),
            390,
            844,
            scale = 1f,
        )
        val cupertinoDark = OffscreenPreview.render(
            sampleScreen(DesignSystem.Cupertino, ColorScheme.Dark),
            390,
            844,
            scale = 1f,
        )
        assertFalse(light.pixels.contentEquals(dark.pixels), "light and dark renders must differ")
        assertFalse(dark.pixels.contentEquals(cupertinoDark.pixels), "Material3 and Cupertino renders must differ")
    }

    /** A red bar that grows over a white 100 pixel wide picture in 500 ms, once or for ever. */
    @Composable
    private fun GrowingBar(forEver: Boolean) {
        val grown = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            val once = tween<Float>(500, easing = LinearEasing)
            grown.animateTo(1f, if (forEver) infiniteRepeatable(once, RepeatMode.Restart) else once)
        }
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Color.White)
            drawRect(Color.Red, size = Size(size.width * grown.value, size.height))
        }
    }

    private fun bar(atMillis: Long?, forEver: Boolean = false) =
        drawOffscreen(100, 10, 1f, atMillis) { GrowingBar(forEver) }

    /** How many pixels of the first row are red. */
    private fun redIn(pixels: ByteArray): Int = (0 until 100).count { pixels[it * 4 + 1].toInt() == 0 }

    @Test
    fun fr54_the_clock_runs_until_the_animation_ends() {
        val frame = bar(atMillis = null)
        assertTrue(frame.settled, "the bar stops growing")
        assertTrue(frame.atMillis in 500L..600L, "drawn at ${frame.atMillis} ms, when the bar is done")
        assertEquals(100, redIn(frame.pixels), "the bar is whole")
    }

    @Test
    fun fr54_a_named_moment_is_drawn_as_it_is_then() {
        val early = bar(atMillis = 125)
        val late = bar(atMillis = 375)
        assertEquals(125L to 375L, early.atMillis to late.atMillis)
        assertTrue(redIn(early.pixels) in 15..30, "${redIn(early.pixels)} of 100 at a quarter of the way")
        assertTrue(redIn(late.pixels) in 65..80, "${redIn(late.pixels)} of 100 at three quarters")
        assertContentEquals(early.pixels, bar(atMillis = 125).pixels, "the same moment gives the same bytes")
    }

    @Test
    fun fr54_an_endless_animation_is_drawn_at_the_limit() {
        val frame = bar(atMillis = null, forEver = true)
        assertFalse(frame.settled)
        assertEquals(OFFSCREEN_LIMIT_MILLIS, frame.atMillis)
        assertContentEquals(frame.pixels, bar(atMillis = null, forEver = true).pixels, "and the same on every run")
    }
}
