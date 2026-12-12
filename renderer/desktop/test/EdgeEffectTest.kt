package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.rubberBandOffset
import dev.darkpyonix.composerust.foundation.stretchScale
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.LocalZoom
import dev.darkpyonix.composerust.runtime.Zoom
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

private const val LIST = 1
private const val ROWS = 2
private const val REPORT = 91L
private const val NESTED = 92L

/** Two pixels to the dp, so a length that was sent in dp and drawn in pixels would show. */
private const val SCALE = 2f

/** The list is 100 dp long and its content 400 dp, in pixels. */
private const val VIEWPORT = 100f * SCALE
private const val CONTENT = 400f * SCALE
private const val RANGE = CONTENT - VIEWPORT

/**
 * A list of 100 by 100 dp over 400 dp of content, under `system`. `more` adds to the list
 * node, and `content` is how long the content is.
 */
private fun list(
    system: DesignSystem,
    widget: WidgetKind = WidgetKind.ScrollColumn,
    content: Float = 400f,
    more: MutableList<Mutation>.() -> Unit = {},
) = buildList {
    add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, false)))
    add(Mutation.Create(LIST, widget))
    add(Mutation.SetModifier(LIST, 0, ProtocolModifier.RequiredSize(100f, 100f)))
    add(Mutation.SetProp(LIST, PropertyKind.OnScrollChanged, PropertyValue.Integer(REPORT)))
    more()
    add(Mutation.Create(ROWS, WidgetKind.Box))
    val vertical = widget != WidgetKind.ScrollRow
    add(Mutation.SetModifier(ROWS, 0, if (vertical) ProtocolModifier.RequiredSize(100f, content) else ProtocolModifier.RequiredSize(content, 100f)))
    add(Mutation.Insert(LIST, ROWS, 0))
}

private fun assertNear(expected: Float, actual: Float, what: String, within: Float = 1.5f) {
    assertTrue(abs(expected - actual) <= within, "$what: expected about $expected, got $actual")
}

/** What a scroll container shows while it is pulled past its end, per design system. */
@OptIn(ExperimentalTestApi::class)
class EdgeEffectTest {
    /** The touch slop of the scene, in pixels, read from inside it. */
    private var slop = 0f

    @AfterTest
    fun putTheSettingBack() {
        platformReducedMotion = { false }
    }

    private fun ComposeUiTest.show(connection: FakeHostConnection) {
        setContent {
            CompositionLocalProvider(
                LocalZoom provides remember { Zoom() },
                LocalDensity provides Density(SCALE),
            ) {
                slop = LocalViewConfiguration.current.touchSlop
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
        // The Host's tree is composed on the frame after the first composition, and a
        // frozen test clock runs no frame by itself.
        if (!mainClock.autoAdvance) mainClock.advanceTimeByFrame()
    }

    /** Where the point `along` pixels down the content is drawn, from the top of the scene. */
    private fun ComposeUiTest.drawnAt(along: Float = 0f, vertical: Boolean = true): Float {
        val coordinates = onNodeWithTag(nodeTestTag(ROWS)).fetchSemanticsNode().layoutInfo.coordinates
        val listTop = onNodeWithTag(nodeTestTag(LIST)).fetchSemanticsNode().positionInRoot
        val point = coordinates.localToRoot(if (vertical) Offset(0f, along) else Offset(along, 0f)) - listTop
        return if (vertical) point.y else point.x
    }

    /** A finger put down at the middle of the list and moved `steps` times by `step` pixels. */
    private fun ComposeUiTest.drag(step: Offset, steps: Int, lift: Boolean = true) {
        onNodeWithTag(nodeTestTag(LIST)).performTouchInput {
            down(center)
            repeat(steps) { moveBy(step) }
            if (lift) up()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.lift() {
        onNodeWithTag(nodeTestTag(LIST)).performTouchInput { up() }
        waitForIdle()
    }

    /** A pull of `120 - slop` pixels past the start, with the finger still down. */
    private fun ComposeUiTest.pullDown() = drag(Offset(0f, 10f), 12, lift = false)

    @Test
    fun fr99_rubber_band_follows_the_pull_and_returns() {
        // The curve itself: less for each pixel the further it goes, and never the viewport.
        assertNear(70.97f, rubberBandOffset(200f, 200f), "a pull as long as the viewport", within = 0.01f)
        assertNear(-70.97f, rubberBandOffset(-200f, 200f), "the same pull past the other end", within = 0.01f)
        assertTrue(rubberBandOffset(1_000_000f, 200f) < 200f, "no pull moves the content a whole viewport")
        assertEquals(0f, rubberBandOffset(0f, 200f))

        for (system in listOf(DesignSystem.Cupertino, DesignSystem.LiquidGlass)) {
            for (widget in listOf(WidgetKind.ScrollColumn, WidgetKind.ScrollRow)) {
                runComposeUiTest {
                    val vertical = widget == WidgetKind.ScrollColumn
                    show(FakeHostConnection(list(system, widget)))
                    drag(if (vertical) Offset(0f, 10f) else Offset(10f, 0f), 12, lift = false)
                    val pulled = 120f - slop
                    assertTrue(pulled > 0f, "the drag is longer than the slop of $slop")
                    assertNear(rubberBandOffset(pulled, VIEWPORT), drawnAt(vertical = vertical), "$system $widget, held $pulled px past its start")
                    assertNear(
                        rubberBandOffset(pulled, VIEWPORT) + CONTENT,
                        drawnAt(CONTENT, vertical),
                        "$system $widget: the content moves whole, it is not stretched",
                    )
                    lift()
                    assertNear(0f, drawnAt(vertical = vertical), "$system $widget, let go", within = 0.01f)
                }
            }
        }
    }

    @Test
    fun fr99_rubber_band_follows_a_pull_past_the_far_end() = runComposeUiTest {
        show(FakeHostConnection(list(DesignSystem.Cupertino)))
        // 1000 px up: 600 of them scroll the content to its end, the rest is the pull.
        drag(Offset(0f, -50f), 20, lift = false)
        val pulled = -(1000f - slop - RANGE)
        assertNear(-RANGE + rubberBandOffset(pulled, VIEWPORT), drawnAt(), "held ${-pulled} px past its end")
        lift()
        assertNear(-RANGE, drawnAt(), "let go, the content rests at its end", within = 0.01f)
    }

    @Test
    fun fr99_stretch_scales_from_the_pulled_edge_and_returns() {
        assertNear(1.05f, stretchScale(100f, 200f), "half a viewport of pull", within = 0.0001f)
        assertNear(1.1f, stretchScale(5_000f, 200f), "the stretch stops at a tenth", within = 0.0001f)
        assertEquals(1f, stretchScale(0f, 200f))

        runComposeUiTest {
            show(FakeHostConnection(list(DesignSystem.Material3)))
            pullDown()
            val scale = stretchScale(120f - slop, VIEWPORT)
            assertTrue(scale > 1.01f, "the pull is long enough to see, scale $scale")
            assertNear(0f, drawnAt(), "pulled at its start, the start stays where it is", within = 0.01f)
            assertNear(100f * scale, drawnAt(100f), "and the content is drawn longer from there", within = 0.2f)
            lift()
            assertNear(100f, drawnAt(100f), "let go", within = 0.01f)
        }
        runComposeUiTest {
            show(FakeHostConnection(list(DesignSystem.Material3)))
            drag(Offset(0f, -50f), 20, lift = false)
            val scale = stretchScale(1000f - slop - RANGE, VIEWPORT)
            // The layer is as long as the viewport and is stretched from its far edge.
            assertNear(VIEWPORT, drawnAt(CONTENT), "pulled at its end, the end stays where it is", within = 0.01f)
            assertNear(VIEWPORT - 100f * scale, drawnAt(CONTENT - 100f), "and the content is drawn longer from there", within = 0.2f)
            lift()
            assertNear(VIEWPORT - 100f, drawnAt(CONTENT - 100f), "let go", within = 0.01f)
        }
    }

    @Test
    fun fr99_systems_without_an_edge_effect_draw_nothing() {
        for (system in listOf(DesignSystem.Fluent, DesignSystem.Gnome, DesignSystem.Breeze, DesignSystem.Deepin)) {
            runComposeUiTest {
                show(FakeHostConnection(list(system)))
                pullDown()
                assertEquals(0f, drawnAt(), "$system: the start")
                assertEquals(100f, drawnAt(100f), "$system: nothing is stretched")
            }
        }
    }

    @Test
    fun fr99_content_that_fits_has_no_edge_effect() = runComposeUiTest {
        show(FakeHostConnection(list(DesignSystem.Cupertino, content = 60f)))
        pullDown()
        assertEquals(0f, drawnAt(), "there is nothing to scroll, so there is no end to pull past")
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun fr99_a_wheel_does_not_move_the_edge_effect() {
        for (system in listOf(DesignSystem.Cupertino, DesignSystem.Material3)) {
            runComposeUiTest {
                show(FakeHostConnection(list(system)))
                // Up at the top: the list cannot go that way.
                repeat(3) {
                    onNodeWithTag(nodeTestTag(LIST)).performMouseInput {
                        moveTo(center)
                        scroll(-1f)
                    }
                    assertEquals(0f, drawnAt(), "$system: a wheel at the start")
                    assertEquals(100f, drawnAt(100f), "$system: a wheel stretches nothing")
                }
                waitForIdle()
                assertEquals(0f, drawnAt(), "$system: after the wheel")

                // A trackpad's two fingers are fingers: the same list answers them.
                val at = onNodeWithTag(nodeTestTag(LIST)).fetchSemanticsNode().boundsInRoot.center
                val scene = (this as SkikoComposeUiTest).scene
                // The toolkit waits on every frame for the next move until the fingers lift, so
                // a held pan is never idle with a clock that runs by itself.
                mainClock.autoAdvance = false
                runOnIdle {
                    scene.sendPointerEvent(PointerEventType.PanStart, at)
                    repeat(6) { scene.sendPointerEvent(PointerEventType.PanMove, at, panGestureOffset = Offset(0f, PAN_TOWARDS_START)) }
                }
                repeat(3) { mainClock.advanceTimeByFrame() }
                assertTrue(
                    if (system == DesignSystem.Cupertino) drawnAt() > 1f else drawnAt(100f) > 101f,
                    "$system: a trackpad pan past the start shows the effect, start ${drawnAt()}, 100 px in ${drawnAt(100f)}",
                )
                runOnIdle { scene.sendPointerEvent(PointerEventType.PanEnd, at) }
                mainClock.autoAdvance = true
                waitForIdle()
                assertNear(0f, drawnAt(), "$system: the fingers lifted", within = 0.01f)
                assertNear(100f, drawnAt(100f), "$system: the fingers lifted", within = 0.01f)
            }
        }
    }

    @Test
    fun fr99_edge_effect_none_turns_it_off() {
        for (system in listOf(DesignSystem.Cupertino, DesignSystem.Material3)) {
            for (widget in listOf(WidgetKind.ScrollColumn, WidgetKind.ScrollRow)) {
                runComposeUiTest {
                    val vertical = widget == WidgetKind.ScrollColumn
                    val off: MutableList<Mutation>.() -> Unit = {
                        add(Mutation.SetProp(LIST, PropertyKind.EdgeEffect, PropertyValue.Integer(1)))
                    }
                    show(FakeHostConnection(list(system, widget, more = off)))
                    drag(if (vertical) Offset(0f, 10f) else Offset(10f, 0f), 12, lift = false)
                    assertEquals(0f, drawnAt(vertical = vertical), "$system $widget: the start")
                    assertEquals(100f, drawnAt(100f, vertical), "$system $widget: nothing is stretched")
                }
            }
        }
    }

    @Test
    fun fr99_the_reported_offset_stays_in_range() {
        for (system in listOf(DesignSystem.Cupertino, DesignSystem.Material3)) {
            runComposeUiTest {
                val connection = FakeHostConnection(list(system))
                show(connection)
                pullDown()
                lift()
                drag(Offset(0f, -50f), 20, lift = false)
                lift()
                val reports = connection.events.filterIsInstance<HostEvent.ScrollChanged>()
                assertTrue(reports.isNotEmpty(), "$system: the list reports its scroll")
                assertTrue(
                    reports.all { it.yPx >= 0.0 && it.yPx <= it.maxYPx },
                    "$system: a pull past an end is never a position: ${reports.map { it.yPx }}",
                )
                assertEquals(RANGE.toDouble(), reports.last().yPx, "$system: pulled past its end, the list is at its end")
                assertEquals(RANGE.toDouble(), reports.last().maxYPx, "$system: and its range is what it was")
            }
        }
    }

    @Test
    fun fr99_consumed_post_scroll_leaves_the_edge_effect_still() {
        fun drawn(take: Boolean): Float {
            var at = 0f
            runComposeUiTest {
                val subscribed: MutableList<Mutation>.() -> Unit = {
                    subscribeNested(LIST, NESTED, nestedKinds(NestedScrollPhase.PostScroll))
                }
                val connection = FakeHostConnection(list(DesignSystem.Cupertino, more = subscribed))
                connection.respondWith { event ->
                    if (take && event is HostEvent.NestedScroll && event.phase == NestedScrollPhase.PostScroll) {
                        HostResponse(result = took(event.availableX, event.availableY))
                    } else {
                        HostResponse()
                    }
                }
                show(connection)
                pullDown()
                at = drawnAt()
            }
            return at
        }
        assertEquals(0f, drawn(take = true), "what the Host took never reaches the effect")
        assertTrue(drawn(take = false) > 1f, "what it left does")
    }

    @Test
    fun fr99_a_fling_into_the_edge_overshoots_and_returns() {
        for (system in listOf(DesignSystem.Cupertino, DesignSystem.Material3)) {
            runComposeUiTest {
                mainClock.autoAdvance = false
                show(FakeHostConnection(list(system)))
                // A fast flick up, far shorter than the content: the fling carries it to the end.
                onNodeWithTag(nodeTestTag(LIST)).performTouchInput {
                    down(center)
                    repeat(5) { moveBy(Offset(0f, -30f), delayMillis = 8) }
                    up()
                }
                // At rest at its end the content's last pixel is at the viewport's, and the
                // point 100 px before it is 100 px above that.
                var furthest = 0f
                var frames = 0
                var settled = 0
                while (frames < 600 && settled < 5) {
                    mainClock.advanceTimeByFrame()
                    frames++
                    val past = if (system == DesignSystem.Cupertino) {
                        VIEWPORT - drawnAt(CONTENT)
                    } else {
                        (VIEWPORT - 100f) - drawnAt(CONTENT - 100f)
                    }
                    val atEnd = abs(drawnAt(CONTENT) - VIEWPORT) < 0.01f && abs(past) < 0.01f
                    if (past > furthest) furthest = past
                    settled = if (atEnd && furthest > 0f) settled + 1 else 0
                }
                assertTrue(furthest > 1f, "$system: the fling goes past the end, furthest $furthest px")
                assertTrue(settled >= 5, "$system: and comes back to rest at the end within $frames frames")
            }
        }
    }

    @Test
    fun fr99_reduced_motion_returns_at_once() {
        fun afterOneFrame(reduced: Boolean): Pair<Float, Float> {
            platformReducedMotion = { reduced }
            var held = 0f
            var released = 0f
            runComposeUiTest {
                mainClock.autoAdvance = false
                show(FakeHostConnection(list(DesignSystem.Cupertino)))
                onNodeWithTag(nodeTestTag(LIST)).performTouchInput {
                    down(center)
                    repeat(12) { moveBy(Offset(0f, 10f)) }
                }
                mainClock.advanceTimeByFrame()
                held = drawnAt()
                // Still for a while before it lifts, so the lift carries no speed.
                mainClock.advanceTimeBy(200)
                onNodeWithTag(nodeTestTag(LIST)).performTouchInput { up() }
                mainClock.advanceTimeByFrame()
                released = drawnAt()
            }
            return held to released
        }
        val (heldReduced, releasedReduced) = afterOneFrame(reduced = true)
        val (held, released) = afterOneFrame(reduced = false)
        assertNear(held, heldReduced, "the pull itself is the same: it follows the finger", within = 0.01f)
        assertTrue(held > 1f, "and it shows, $held px")
        assertEquals(0f, releasedReduced, "with reduced motion the content is back on the frame it is let go")
        assertTrue(released > 1f, "without it the content is on its way back, $released px")
    }
}

/**
 * The pan step that pulls a list at its start further that way. Compose scrolls by the
 * opposite of the pan, so two fingers moving down are a negative step.
 */
private const val PAN_TOWARDS_START = -15f
