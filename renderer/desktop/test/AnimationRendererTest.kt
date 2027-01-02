package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.AnimatedProperty
import dev.darkpyonix.composerust.protocol.Animation
import dev.darkpyonix.composerust.protocol.AnimationEventKind
import dev.darkpyonix.composerust.protocol.ColorInterpolation
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.FillMode
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Keyframe
import dev.darkpyonix.composerust.protocol.KeyframeValue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PlayState
import dev.darkpyonix.composerust.protocol.PlaybackDirection
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ReducedMotion
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.Timing
import dev.darkpyonix.composerust.protocol.TransformFunction
import dev.darkpyonix.composerust.protocol.TransformFunctionKind
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.RenderNodeObserver
import dev.darkpyonix.composerust.ui.node.SpringTiming
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val WHITE = 0xFFFFFFFF.toInt()
private const val RED = 0xFFFF0000.toInt()
private const val CLICK = 55L

/** Counts the Host's frames, which an animation playing on its own must never ask for. */
private class CountingConnection(val inner: FakeHostConnection) : HostConnection by inner {
    var frames = 0

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
        frames += 1
        inner.renderFrame(frameTimeNanos, onMutation)
    }
}

private fun rotation(degrees: Float) =
    KeyframeValue.Transform(listOf(TransformFunction(TransformFunctionKind.Rotate, degrees, 0f, 0f, 0f, 0f, 0f)))

private fun played(
    node: Int,
    id: Int,
    property: AnimatedProperty,
    from: KeyframeValue,
    to: KeyframeValue,
    events: Int = 0,
    delayMs: Float = 0f,
    durationMs: Float = 1000f,
    playState: PlayState = PlayState.Running,
    iterations: Float = 1f,
    fill: FillMode = FillMode.None,
) = Mutation.StartAnimation(
    Animation(
        nodeId = node,
        animationId = id,
        property = property,
        slot = 0,
        direction = PlaybackDirection.Normal,
        fill = fill,
        playState = playState,
        interpolation = if (property == AnimatedProperty.Color || property == AnimatedProperty.Background ||
            property == AnimatedProperty.BorderColor
        ) {
            ColorInterpolation.SrgbPremultiplied
        } else {
            null
        },
        startTimeNanos = 0L,
        delayMs = delayMs,
        durationMs = durationMs,
        iterations = iterations,
        originX = 0.5f,
        originY = 0.5f,
        events = events,
        keyframes = listOf(Keyframe(0f, Timing.Linear, false, from), Keyframe(1f, Timing.Linear, false, to)),
    ),
)

/**
 * Animations played by the Renderer, drawn: what reaches the screen, what is recomposed
 * and measured while they play, what is hit, and what the Host is asked.
 */
@OptIn(ExperimentalTestApi::class)
class AnimationRendererTest {

    @AfterTest
    fun clear() {
        RenderNodeObserver.onCompose = null
        RenderNodeObserver.onMeasure = null
        platformReducedMotionSetting = { ReducedMotion.Unknown }
    }

    private fun page(build: MutableList<Mutation>.() -> Unit): List<Mutation> = buildList {
        add(Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false)))
        add(Mutation.Create(ROOT, WidgetKind.AbsoluteBox))
        add(Mutation.SetModifier(ROOT, 0, ProtocolModifier.RequiredSize(300f, 200f)))
        add(Mutation.SetModifier(ROOT, 1, ProtocolModifier.Background(Paint.Literal(WHITE))))
        build()
    }

    private fun MutableList<Mutation>.node(
        id: Int,
        vararg modifiers: ProtocolModifier,
        widget: WidgetKind = WidgetKind.AbsoluteBox,
        parent: Int = ROOT,
    ) {
        add(Mutation.Create(id, widget))
        modifiers.forEachIndexed { index, modifier -> add(Mutation.SetModifier(id, index, modifier)) }
        add(Mutation.Insert(parent, id, -1))
    }

    private fun ComposeUiTest.show(connection: HostConnection) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                ComposeRustContent(rememberComposeRustHost(connection))
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.frames(count: Int) = repeat(count) { mainClock.advanceTimeByFrame() }

    private fun FakeHostConnection.animationEvents() = events.filterIsInstance<HostEvent.AnimationEvent>()

    /**
     * A second of opacity and a second of rotation over sixty frames: with no events asked
     * for, the Host is neither asked for a frame nor told anything; with the start and the
     * end asked for on one of them, it is told exactly twice.
     */
    @Test
    fun fr41_playing_calls_the_host_only_for_what_was_asked() {
        for (events in listOf(0, 2 or 8)) {
            runComposeUiTest {
                mainClock.autoAdvance = false
                val fake = FakeHostConnection(
                    page {
                        node(2, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Alpha(1f),
                            ProtocolModifier.Transform(1f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0.5f))
                        add(played(2, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f), events = events))
                        add(played(2, 2, AnimatedProperty.Transform, rotation(0f), rotation(90f)))
                    },
                )
                val connection = CountingConnection(fake)
                show(connection)
                val framesBefore = connection.frames
                frames(70)
                assertEquals(framesBefore, connection.frames, "events $events: the Host was asked for frames")
                assertEquals(
                    if (events == 0) 0 else 2,
                    fake.animationEvents().size,
                    "events $events: ${fake.animationEvents()}",
                )
                if (events != 0) {
                    assertEquals(
                        listOf(AnimationEventKind.Active, AnimationEventKind.End),
                        fake.animationEvents().map { it.kind },
                    )
                }
            }
        }
    }

    /** What is drawn: a red box at half its opacity over white is pink. */
    @Test
    fun fr41_an_animated_opacity_is_what_is_drawn() = runComposeUiTest {
        mainClock.autoAdvance = false
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Alpha(0.2f),
                        ProtocolModifier.Background(Paint.Literal(RED)))
                    // Paused half way through, so the value is exact whatever the clock does.
                    add(played(2, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f),
                        delayMs = -500f, playState = PlayState.Paused))
                },
            ),
        )
        frames(3)
        val pixel = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()[20, 20]
        assertTrue(abs(pixel.green - 0.5f) < 0.02f, "red at half opacity over white, found $pixel")
    }

    /**
     * An entrance as the Host writes it for a value with an initial one: the node is created
     * with its target, opacity 1, and in the same batch an animation from 0 that starts on
     * the first frame that draws it and is held backwards. The first frame shows 0, half way
     * shows the curve's value, the end shows 1, and no frame shows 1 before its time. A
     * second node with a delay shows 0 for the whole delay.
     */
    @Test
    fun fr41_initial_value_plays_from_the_first_frame() = runComposeUiTest {
        mainClock.autoAdvance = false
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.Offset(0f, 0f), ProtocolModifier.RequiredSize(40f, 40f),
                        ProtocolModifier.Alpha(1f), ProtocolModifier.Background(Paint.Literal(RED)))
                    node(3, ProtocolModifier.Offset(100f, 0f), ProtocolModifier.RequiredSize(40f, 40f),
                        ProtocolModifier.Alpha(1f), ProtocolModifier.Background(Paint.Literal(RED)))
                    add(played(2, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f),
                        fill = FillMode.Backwards))
                    add(played(3, 2, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f),
                        delayMs = 300f, fill = FillMode.Backwards))
                },
            ),
        )
        // The tree arrives once the Host starts and is composed on the next frame, which a
        // frozen test clock only runs when asked: this is the first frame that draws it.
        mainClock.advanceTimeByFrame()
        // Red at opacity a over white has green 1 - a, so green reads the opacity back.
        fun opacities(): Pair<Float, Float> {
            val pixels = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()
            return (1f - pixels[20, 20].green) to (1f - pixels[120, 20].green)
        }
        val (first, delayedFirst) = opacities()
        assertTrue(first < 0.02f, "the first frame shows the initial value, found $first")
        assertTrue(delayedFirst < 0.02f, "a delayed entrance shows the initial value, found $delayedFirst")
        val seen = mutableListOf(first)
        val delayed = mutableListOf(delayedFirst)
        repeat(80) {
            mainClock.advanceTimeByFrame()
            val (now, delayedNow) = opacities()
            seen += now
            delayed += delayedNow
        }
        for (index in 1 until seen.size) {
            assertTrue(seen[index] >= seen[index - 1] - 0.02f, "opacity went back at frame $index: $seen")
        }
        val frameMs = 1000f / 60f
        val half = (500f / frameMs).toInt()
        assertTrue(abs(seen[half] - 0.5f) < 0.06f, "half way is the curve's value, found ${seen[half]} in $seen")
        assertTrue(seen.take(half).all { it < 0.6f }, "1 showed before its time: $seen")
        assertTrue(seen.last() > 0.98f, "the end shows the target, found ${seen.last()}")
        val inDelay = (250f / frameMs).toInt()
        assertTrue(delayed.take(inDelay).all { it < 0.02f }, "the delay holds the initial value: $delayed")
        assertTrue(delayed.last() > 0.98f, "the delayed entrance ends at the target: $delayed")
    }

    /**
     * Nothing animated is recomposed or measured while it plays: not an opacity, not a
     * background, not a transform and not a text colour.
     */
    @Test
    fun fr41_playing_recomposes_and_measures_nothing() = runComposeUiTest {
        mainClock.autoAdvance = false
        val compositions = mutableMapOf<Int, Int>()
        val measures = mutableMapOf<Int, Int>()
        RenderNodeObserver.onCompose = { id -> compositions[id] = (compositions[id] ?: 0) + 1 }
        RenderNodeObserver.onMeasure = { id -> measures[id] = (measures[id] ?: 0) + 1 }
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Alpha(1f))
                    node(3, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Background(Paint.Literal(RED)))
                    node(4, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Transform(1f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0.5f))
                    node(5, widget = WidgetKind.Text)
                    add(Mutation.SetProp(5, PropertyKind.Text, PropertyValue.Text("colour")))
                    add(played(2, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f)))
                    add(played(3, 2, AnimatedProperty.Background, KeyframeValue.PaintValue(Paint.Literal(RED)),
                        KeyframeValue.PaintValue(Paint.Literal(WHITE))))
                    add(played(4, 3, AnimatedProperty.Transform, rotation(0f), rotation(180f)))
                    add(played(5, 4, AnimatedProperty.Color, KeyframeValue.PaintValue(Paint.Literal(RED)),
                        KeyframeValue.PaintValue(Paint.Literal(0xFF0000FF.toInt()))))
                },
            ),
        )
        frames(2)
        val composed = compositions.toMap()
        val measured = measures.toMap()
        frames(30)
        for (id in 2..5) {
            assertEquals(composed[id], compositions[id], "node $id was recomposed while it played")
        }
        for (id in 2..4) {
            assertEquals(measured[id], measures[id], "node $id was measured while it played")
        }
    }

    /**
     * A pointer is tested against the shape a transform animation shows at that moment: a
     * box held at 45 degrees part way through a turn is hit where the turned box is.
     */
    @Test
    fun fr41_hit_testing_follows_an_animated_transform() = runComposeUiTest {
        mainClock.autoAdvance = false
        val connection = FakeHostConnection(
            page {
                node(
                    2,
                    ProtocolModifier.Offset(50f, 50f),
                    ProtocolModifier.RequiredSize(100f, 40f),
                    ProtocolModifier.Transform(1f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0.5f),
                    ProtocolModifier.Clickable(CLICK),
                )
                add(played(2, 1, AnimatedProperty.Transform, rotation(0f), rotation(90f),
                    delayMs = -500f, playState = PlayState.Paused))
            },
        )
        show(connection)
        frames(3)
        fun clickAt(x: Float, y: Float) {
            onNodeWithTag(nodeTestTag(ROOT)).performMouseInput {
                moveTo(Offset(x, y))
                press()
                release()
            }
            frames(1)
        }
        fun clicks() = connection.events.filterIsInstance<HostEvent.Clicked>().count { it.handlerId == CLICK }
        clickAt(53f, 53f)
        assertEquals(0, clicks(), "near the corner the turned box has left")
        clickAt(100f, 70f)
        assertEquals(1, clicks(), "the centre")
        clickAt(134f, 104f)
        assertEquals(2, clicks(), "outside the original rectangle, inside the turned one")
    }

    /**
     * The motion setting is told once after start, and an animation is still played as it
     * was described when it asks for less motion: what to reduce is the Host's decision.
     */
    @Test
    fun fr41_reduced_motion_is_reported_and_animations_still_play() = runComposeUiTest {
        mainClock.autoAdvance = false
        platformReducedMotionSetting = { ReducedMotion.On }
        val connection = FakeHostConnection(
            page {
                node(2, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Alpha(0.2f),
                    ProtocolModifier.Background(Paint.Literal(RED)))
                add(played(2, 1, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f),
                    delayMs = -500f, playState = PlayState.Paused))
            },
        )
        show(connection)
        frames(5)
        assertEquals(
            listOf(ReducedMotion.On),
            connection.events.filterIsInstance<HostEvent.ReducedMotionChanged>().map { it.state },
        )
        val pixel = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()[20, 20]
        assertTrue(abs(pixel.green - 0.5f) < 0.02f, "still played, half way, found $pixel")
    }

    /** A literal colour as the `color` property carries it: the literal tag over the ARGB bits. */
    private fun literalColor(argb: Int) = PropertyValue.Integer((2L shl 32) or (argb.toLong() and 0xFFFFFFFFL))

    private fun MutableList<Mutation>.text(id: Int, parent: Int, value: String, color: Int? = null) {
        add(Mutation.Create(id, WidgetKind.Text))
        add(Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)))
        add(Mutation.SetProp(id, PropertyKind.FontSize, PropertyValue.Float(48f)))
        if (color != null) add(Mutation.SetProp(id, PropertyKind.Color, literalColor(color)))
        add(Mutation.Insert(parent, id, -1))
    }

    /**
     * The inkiest pixel of a node: the one furthest from the white page, which is where a
     * glyph is solid and its colour is not mixed with the page by antialiasing.
     */
    private fun ComposeUiTest.ink(node: Int): androidx.compose.ui.graphics.Color {
        val pixels = onNodeWithTag(nodeTestTag(node)).captureToImage().toPixelMap()
        var best = androidx.compose.ui.graphics.Color.White
        var bestWhite = Float.MAX_VALUE
        for (x in 0 until pixels.width) {
            for (y in 0 until pixels.height) {
                val pixel = pixels[x, y]
                val white = pixel.red + pixel.green + pixel.blue
                if (white < bestWhite) {
                    bestWhite = white
                    best = pixel
                }
            }
        }
        return best
    }

    private fun near(expected: Float, found: Float) = abs(expected - found) < 0.08f

    /**
     * A container's colour is what the text in it inherits: a Text without a colour of its
     * own, however deep, draws in it, and a Text with its own keeps it.
     */
    @Test
    fun fr41_text_inherits_its_containers_colour() = runComposeUiTest {
        mainClock.autoAdvance = false
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.RequiredSize(300f, 200f))
                    add(Mutation.SetProp(2, PropertyKind.Color, literalColor(0xFF0000FF.toInt())))
                    node(3, widget = WidgetKind.Column, parent = 2)
                    text(4, 3, "HH")
                    text(5, 3, "HH", color = RED)
                },
            ),
        )
        frames(3)
        val inherited = ink(4)
        assertTrue(near(0f, inherited.red) && near(1f, inherited.blue), "the container's blue, found $inherited")
        val own = ink(5)
        assertTrue(near(1f, own.red) && near(0f, own.blue), "its own red, found $own")
    }

    /**
     * One animation on a container's colour recolours every Text that inherits it: no
     * record names any of them, none of them is composed again while it plays, and a Text
     * with a colour of its own is left as it is.
     */
    @Test
    fun fr41_one_animation_on_a_container_recolours_every_text_inside_it() = runComposeUiTest {
        mainClock.autoAdvance = false
        val compositions = mutableMapOf<Int, Int>()
        RenderNodeObserver.onCompose = { id -> compositions[id] = (compositions[id] ?: 0) + 1 }
        val records = page {
            node(2, ProtocolModifier.RequiredSize(300f, 200f))
            add(Mutation.SetProp(2, PropertyKind.Color, literalColor(RED)))
            node(3, widget = WidgetKind.Column, parent = 2)
            text(4, 3, "HH")
            node(6, widget = WidgetKind.Box, parent = 3)
            text(5, 6, "HH")
            text(7, 3, "HH", color = 0xFF00FF00.toInt())
            // Paused half way from red to blue, so the colour is exact whatever the clock does.
            add(
                played(
                    2, 1, AnimatedProperty.Color,
                    KeyframeValue.PaintValue(Paint.Literal(RED)),
                    KeyframeValue.PaintValue(Paint.Literal(0xFF0000FF.toInt())),
                    delayMs = -500f, playState = PlayState.Paused,
                ),
            )
        }
        assertEquals(1, records.count { it is Mutation.StartAnimation }, "one record for the whole container")
        assertTrue(
            records.none { it is Mutation.StartAnimation && it.animation.nodeId != 2 },
            "no record names a Text",
        )
        show(FakeHostConnection(records))
        frames(3)
        val composed = compositions.toMap()
        frames(20)
        for (id in listOf(4, 5)) {
            val ink = ink(id)
            assertTrue(
                near(0.5f, ink.red) && near(0.5f, ink.blue) && ink.green < 0.1f,
                "text $id half way from red to blue, found $ink",
            )
            assertEquals(composed[id], compositions[id], "text $id was composed again while it played")
        }
        val own = ink(7)
        assertTrue(near(1f, own.green) && near(0f, own.red), "a Text with its own colour keeps it, found $own")
    }

    /**
     * A border's colour is one animation for every side, of a border with a width and
     * paint for each side and of a uniform one alike.
     */
    @Test
    fun fr41_an_animated_border_colour_is_what_is_drawn() = runComposeUiTest {
        mainClock.autoAdvance = false
        val red = Paint.Literal(RED)
        show(
            FakeHostConnection(
                page {
                    node(
                        2,
                        ProtocolModifier.Offset(10f, 10f),
                        ProtocolModifier.RequiredSize(60f, 60f),
                        ProtocolModifier.BorderEach(8f, 8f, 8f, 8f, red, red, red, red),
                    )
                    node(
                        3,
                        ProtocolModifier.Offset(100f, 10f),
                        ProtocolModifier.RequiredSize(60f, 60f),
                        ProtocolModifier.Border(8f, red),
                    )
                    for (id in listOf(2, 3)) {
                        add(
                            played(
                                id, id, AnimatedProperty.BorderColor,
                                KeyframeValue.PaintValue(red),
                                KeyframeValue.PaintValue(Paint.Literal(0xFF0000FF.toInt())),
                                delayMs = -500f, playState = PlayState.Paused,
                            ),
                        )
                    }
                },
            ),
        )
        frames(3)
        val pixels = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()
        for ((name, x) in listOf("each side" to 10, "uniform" to 100)) {
            for ((px, py) in listOf(x + 4 to 40, x + 30 to 14, x + 56 to 40, x + 30 to 66)) {
                val pixel = pixels[px, py]
                assertTrue(
                    near(0.5f, pixel.red) && near(0.5f, pixel.blue) && pixel.green < 0.1f,
                    "$name border at ($px, $py) half way from red to blue, found $pixel",
                )
            }
            val inside = pixels[x + 30, 40]
            assertTrue(near(1f, inside.green), "$name: the inside is not painted, found $inside")
        }
    }

    /**
     * An opacity carried past 1 by a spring is clamped: red at an opacity of 1 over white is
     * pure red, at the moment the spring overshoots and after it has ended.
     */
    @Test
    fun fr41_spring_alpha_is_clamped_while_it_overshoots() = runComposeUiTest {
        mainClock.autoAdvance = false
        // A quarter of the way, a spring of stiffness 1500 and damping ratio 0.5 is past 1.
        assertTrue(SpringTiming.ease(1500f, 0.5f, 0.25f, SpringTiming.settleMs(1500f, 0.5f)) > 1.1f)
        fun sprung(node: Int, id: Int, playState: PlayState, delayMs: Float, fill: FillMode) =
            Mutation.StartAnimation(
                (played(node, id, AnimatedProperty.Alpha, KeyframeValue.Alpha(0f), KeyframeValue.Alpha(1f),
                    delayMs = delayMs, playState = playState).animation).let { animation ->
                    animation.copy(
                        fill = fill,
                        originX = 0f,
                        originY = 0f,
                        keyframes = listOf(
                            Keyframe(0f, Timing.Spring(1500f, 0.5f), false, KeyframeValue.Alpha(0f)),
                            Keyframe(1f, Timing.Linear, false, KeyframeValue.Alpha(1f)),
                        ),
                    )
                },
            )
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.Offset(0f, 0f), ProtocolModifier.RequiredSize(40f, 40f),
                        ProtocolModifier.Alpha(0.2f), ProtocolModifier.Background(Paint.Literal(RED)))
                    node(3, ProtocolModifier.Offset(100f, 0f), ProtocolModifier.RequiredSize(40f, 40f),
                        ProtocolModifier.Alpha(0.2f), ProtocolModifier.Background(Paint.Literal(RED)))
                    // Held a quarter of the way, where the spring overshoots.
                    add(sprung(2, 1, PlayState.Paused, -250f, FillMode.None))
                    // Played to its end and held there.
                    add(sprung(3, 2, PlayState.Running, 0f, FillMode.Forwards))
                },
            ),
        )
        frames(90)
        val pixels = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()
        val overshooting = pixels[20, 20]
        assertTrue(
            overshooting.red > 0.98f && overshooting.green < 0.02f,
            "an opacity past 1 is drawn as 1, found $overshooting",
        )
        val ended = pixels[120, 20]
        assertTrue(ended.red > 0.98f && ended.green < 0.02f, "the end value is exactly 1, found $ended")
    }

    /**
     * A 3D matrix animation is drawn through the node's layers without composing or measuring
     * it again: a box held half way from rotateY(0) to rotateY(60deg) is drawn, and bounded,
     * as rotateY(30deg) about its centre, and a box playing the same turn is neither
     * recomposed nor measured while it plays.
     */
    @Test
    fun fr41_2_1_transform3d_animation_draws_without_recomposition() = runComposeUiTest {
        mainClock.autoAdvance = false
        val compositions = mutableMapOf<Int, Int>()
        val measures = mutableMapOf<Int, Int>()
        RenderNodeObserver.onCompose = { id -> compositions[id] = (compositions[id] ?: 0) + 1 }
        RenderNodeObserver.onMeasure = { id -> measures[id] = (measures[id] ?: 0) + 1 }
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        fun rotateY(degrees: Double): FloatArray {
            val radians = degrees * Math.PI / 180.0
            val c = kotlin.math.cos(radians).toFloat()
            val s = kotlin.math.sin(radians).toFloat()
            return floatArrayOf(c, 0f, -s, 0f, 0f, 1f, 0f, 0f, s, 0f, c, 0f, 0f, 0f, 0f, 1f)
        }
        val base = ProtocolModifier.Transform3D(
            1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0.5f, 0.5f, false,
        )
        fun turning(node: Int, id: Int, playState: PlayState, delayMs: Float) = Mutation.StartAnimation(
            played(node, id, AnimatedProperty.Transform3D, KeyframeValue.Matrix3D(identity),
                KeyframeValue.Matrix3D(rotateY(60.0)), delayMs = delayMs, playState = playState)
                .animation.copy(originX = 0f, originY = 0f),
        )
        show(
            FakeHostConnection(
                page {
                    node(2, ProtocolModifier.Offset(50f, 50f), ProtocolModifier.RequiredSize(100f, 40f), base,
                        ProtocolModifier.Background(Paint.Literal(RED)))
                    node(3, ProtocolModifier.Offset(50f, 120f), ProtocolModifier.RequiredSize(100f, 40f), base,
                        ProtocolModifier.Background(Paint.Literal(RED)))
                    add(turning(2, 1, PlayState.Paused, -500f))
                    add(turning(3, 2, PlayState.Running, 0f))
                },
            ),
        )
        frames(2)
        val composed = compositions.toMap()
        val measured = measures.toMap()
        frames(30)
        assertEquals(composed[3], compositions[3], "the turning box was recomposed while it played")
        assertEquals(measured[3], measures[3], "the turning box was measured while it played")

        // rotateY(30deg) about the centre narrows the 100 dp box to 100 cos 30 = 86.6 dp.
        val half = 50f * kotlin.math.cos(Math.PI / 6).toFloat()
        val bounds = onNodeWithTag(nodeTestTag(2)).getBoundsInRoot()
        assertTrue(abs(bounds.left.value - (100f - half)) < 0.5f, "left edge at ${100f - half}, found $bounds")
        assertTrue(abs(bounds.right.value - (100f + half)) < 0.5f, "right edge at ${100f + half}, found $bounds")
        assertTrue(abs(bounds.top.value - 50f) < 0.5f && abs(bounds.bottom.value - 90f) < 0.5f, "height unchanged, found $bounds")
        val pixels = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()
        assertTrue(pixels[100, 70].green < 0.02f, "the centre is drawn, found ${pixels[100, 70]}")
        assertTrue(pixels[53, 70].green > 0.98f, "the edge the turned box has left is not, found ${pixels[53, 70]}")
    }
}
