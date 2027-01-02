package dev.darkpyonix.composerust.test

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.PressLook
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.resolveTheme
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import dev.darkpyonix.composerust.ui.pressSurface
import dev.darkpyonix.composerust.ui.rippleAt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val ROOT = 1
private const val SURFACE = 2
private const val HANDLER = 77L
private const val WIDTH = 200f
private const val HEIGHT = 40f
private const val SURFACE_TAG = "press-surface"

/** A fill no design system's surface or ink comes near, so a shrunk surface shows it. */
private const val GROUND = 0xFFFF00FF.toInt()
private const val FILL = 0xFFE0E0E0.toInt()

private fun themed(system: DesignSystem): ResolvedTheme = resolveTheme(
    Theme(system, system, ColorScheme.Light, adaptive = false),
    HostPlatform.Unknown,
    systemDark = false,
    highContrast = { false },
)

/** A wide clickable box on a ground of its own colour, under [system]. */
private fun tree(system: DesignSystem, feedback: ProtocolModifier.PressFeedback? = null) = buildList {
    add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)))
    add(Mutation.Create(ROOT, WidgetKind.Box))
    add(Mutation.SetModifier(ROOT, 0, ProtocolModifier.Background(Paint.Literal(GROUND))))
    add(Mutation.Create(SURFACE, WidgetKind.Box))
    add(Mutation.SetProp(SURFACE, PropertyKind.OnClick, PropertyValue.Integer(HANDLER)))
    add(Mutation.SetModifier(SURFACE, 0, ProtocolModifier.Size(WIDTH, HEIGHT)))
    add(Mutation.SetModifier(SURFACE, 1, ProtocolModifier.Background(Paint.Literal(FILL))))
    if (feedback != null) add(Mutation.SetModifier(SURFACE, 2, feedback))
    add(Mutation.Insert(ROOT, SURFACE, 0))
}

/**
 * What a press looks like on the surfaces the renderer draws: inside the surface's shape
 * under every design system, a ripple from the pressed point under Material 3, and what
 * the Host asked for where it asked.
 *
 * The clock is stepped by hand, because the difference between a ripple and a tint is
 * where the colour is 40 ms after the press.
 */
@OptIn(ExperimentalTestApi::class)
class PressSurfaceTest {

    @AfterTest
    fun motionIsNotReduced() {
        platformReducedMotion = { false }
    }

    private fun ComposeUiTest.show(system: DesignSystem, feedback: ProtocolModifier.PressFeedback? = null): FakeHostConnection {
        val connection = FakeHostConnection(tree(system, feedback))
        setContent { ComposeRustContent(rememberComposeRustHost(connection)) }
        waitForIdle()
        return connection
    }

    /**
     * Read off the ground the surface lies on, which it fills until it is pressed. The
     * surface's own picture is cut to its bounds, and those shrink with it.
     */
    private fun ComposeUiTest.pixel(x: Int, y: Int = (HEIGHT / 2).toInt()): Int =
        onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()[x, y].toArgb()

    /** Hovers the left end, so that what a press adds is not mixed with what hover adds. */
    private fun ComposeUiTest.hoverLeftEnd() {
        onNodeWithTag(nodeTestTag(SURFACE)).performMouseInput { moveTo(Offset(5f, HEIGHT / 2)) }
        waitForIdle()
    }

    private fun ComposeUiTest.pressFor(millis: Long) {
        mainClock.autoAdvance = false
        onNodeWithTag(nodeTestTag(SURFACE)).performMouseInput { press() }
        mainClock.advanceTimeBy(millis)
    }

    @Test
    fun fr51_ripple_starts_small_at_the_pressed_point_and_ends_covering_the_surface() {
        val size = Size(200f, 40f)
        val (startCentre, startRadius) = rippleAt(size, Offset(5f, 20f), 0f)
        assertEquals(Offset(5f, 20f), startCentre)
        assertEquals(60f, startRadius, 0.001f)
        val (endCentre, endRadius) = rippleAt(size, Offset(5f, 20f), 1f)
        assertEquals(Offset(100f, 20f), endCentre)
        // Half the diagonal: the circle reaches all four corners from the centre.
        assertEquals(kotlin.math.hypot(200f, 40f) / 2f, endRadius, 0.001f)
        val (_, beyond) = rippleAt(size, Offset(5f, 20f), 4f)
        assertEquals(endRadius, beyond, 0.001f, "a progress past the end is the end")
    }

    @Test
    fun fr51_material_press_is_a_ripple_from_the_touch_point() = runComposeUiTest {
        val connection = show(DesignSystem.Material3)
        hoverLeftEnd()
        val nearBefore = pixel(10)
        val farBefore = pixel(190)
        val edgeBefore = pixel(1)
        pressFor(40)
        assertNotEquals(nearBefore, pixel(10), "the pressed end is covered 40 ms in")
        assertEquals(farBefore, pixel(190), "the far end is not reached 40 ms in")
        mainClock.advanceTimeBy(260)
        assertNotEquals(farBefore, pixel(190), "the whole surface is covered once the ripple has spread")
        assertNotEquals(GROUND, pixel(1), "a ripple leaves the surface its size")
        assertNotEquals(edgeBefore, pixel(1), "the ripple reaches the pressed edge")
        assertEquals(0, connection.events.filterIsInstance<HostEvent.Clicked>().size, "a press alone is not a click")
    }

    @Test
    fun fr51_other_systems_keep_scale_and_tint() {
        DesignSystem.entries.filter { it != DesignSystem.Material3 }.forEach { system ->
            assertEquals(PressLook.ScaleAndTint, themed(system).let { it.rules.press(it) }, "$system")
            runComposeUiTest {
                show(system)
                hoverLeftEnd()
                val farBefore = pixel(190)
                pressFor(40)
                assertNotEquals(farBefore, pixel(190), "$system: a tint covers the whole surface at once")
                mainClock.advanceTimeBy(260)
                assertEquals(GROUND, pixel(1), "$system: the surface has shrunk away from its edge")
            }
        }
        assertEquals(PressLook.Ripple(0.10f), themed(DesignSystem.Material3).let { it.rules.press(it) })
    }

    @Test
    fun fr51_press_feedback_overrides_the_ripple() = runComposeUiTest {
        show(DesignSystem.Material3, ProtocolModifier.PressFeedback(0.9f, 0f))
        hoverLeftEnd()
        val centreBefore = pixel(100)
        pressFor(300)
        assertEquals(GROUND, pixel(3), "the surface shrinks to what the Host asked for")
        assertEquals(centreBefore, pixel(100), "no ripple and no tint is drawn over it")
    }

    @Test
    fun fr51_ripple_does_not_spread_under_reduced_motion() = runComposeUiTest {
        platformReducedMotion = { true }
        show(DesignSystem.Material3)
        hoverLeftEnd()
        val farBefore = pixel(190)
        pressFor(40)
        assertNotEquals(farBefore, pixel(190), "the far end is covered from the first frames")
        mainClock.advanceTimeBy(260)
        assertNotEquals(GROUND, pixel(1), "the surface keeps its size")
    }

    /**
     * The surfaces the toolkit draws for itself (a tab, a row of a menu, a cell of a
     * picker) all press through `pressSurface`. A round one keeps its press inside the
     * circle under every design system: the corner of its box is the ground before the
     * press and during it.
     */
    @Test
    fun fr51_press_feedback_stays_inside_the_shape() {
        DesignSystem.entries.forEach { system ->
            runComposeUiTest {
                val theme = themed(system)
                var clicks = 0
                setContent {
                    Box(Modifier.background(Color(GROUND)).padding(8.dp)) {
                        Box(
                            Modifier
                                .testTag(SURFACE_TAG)
                                .size(80.dp)
                                .pressSurface(theme, CircleShape) { clicks++ }
                                .background(Color(FILL), CircleShape),
                        )
                    }
                }
                waitForIdle()
                fun at(x: Int, y: Int) = onNodeWithTag(SURFACE_TAG).captureToImage().toPixelMap()[x, y].toArgb()
                onNodeWithTag(SURFACE_TAG).performMouseInput { moveTo(center) }
                waitForIdle()
                val centreBefore = at(40, 40)
                assertEquals(GROUND, at(2, 2), "$system: hover stays inside the circle")
                mainClock.autoAdvance = false
                onNodeWithTag(SURFACE_TAG).performMouseInput { press() }
                mainClock.advanceTimeBy(300)
                assertEquals(GROUND, at(2, 2), "$system: the press stays inside the circle")
                assertEquals(GROUND, at(77, 2), "$system: the press stays inside the circle")
                assertNotEquals(centreBefore, at(40, 40), "$system: the press is drawn")
                onNodeWithTag(SURFACE_TAG).performMouseInput { release() }
                mainClock.autoAdvance = true
                waitForIdle()
                assertEquals(1, clicks, "$system: the press still clicks")
            }
        }
    }

    /** One of a group says which of them is chosen, as `selectable` does. */
    @Test
    fun fr51_a_press_surface_in_a_group_says_it_is_selected() = runComposeUiTest {
        val theme = themed(DesignSystem.Cupertino)
        setContent {
            Box(
                Modifier
                    .testTag(SURFACE_TAG)
                    .size(80.dp)
                    .pressSurface(theme, RectangleShape, selected = true) {},
            )
        }
        val selected = onNodeWithTag(SURFACE_TAG).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.Selected)
        assertTrue(selected == true, "a surface given a selection says so to assistive technology")
    }
}
