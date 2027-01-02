package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.design.rulesFor
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.MotionRole
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import dev.darkpyonix.composerust.ui.sizeMotionProblem
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ROOT = 1
private const val PANEL = 2
private const val ICON = 3
private const val HANDLER = 77L

private const val WHITE = 0xFFFFFFFF.toInt()
private const val BLUE = 0xFF0000FF.toInt()
private const val RED = 0xFFFF0000.toInt()

/** The length of one frame of the test clock. */
private const val FRAME_MILLIS = 16L

/** Where the icon sits inside the panel, from its start edge. */
private const val ICON_X = 16f

/** No curve of its own, so the role's. */
private const val ROLE_CURVE = 0

/** `TimingKind::Linear`. */
private const val LINEAR = 1

/** `TimingKind::CubicBezier`. */
private const val CUBIC_BEZIER = 2

private const val WIDTH_ONLY = 1

/**
 * A width-only size motion of [role], with [durationMs] and the curve [timing] when given.
 */
private fun widthMotion(
    role: MotionRole = MotionRole.Standard,
    durationMs: Float = Float.NaN,
    timing: Int = ROLE_CURVE,
): ProtocolModifier.SizeMotion = ProtocolModifier.SizeMotion(role, durationMs, timing, WIDTH_ONLY, 0f, 0f, 0f, 0f)

/**
 * A white 300 by 60 dp box holding a blue panel 240 dp wide and 40 dp tall, which holds a
 * red 24 dp icon 16 dp in from its start edge and 8 dp down. The panel's size moves under
 * [motion].
 */
private fun sidebar(
    motion: ProtocolModifier.SizeMotion = widthMotion(),
    handler: Boolean = false,
    system: DesignSystem = DesignSystem.Material3,
): List<Mutation> = buildList {
    add(Mutation.SetTheme(Theme(system, system, ColorScheme.Light, adaptive = false)))
    add(Mutation.Create(ROOT, WidgetKind.Box))
    add(Mutation.SetModifier(ROOT, 0, ProtocolModifier.Size(300f, 60f)))
    add(Mutation.SetModifier(ROOT, 1, ProtocolModifier.Background(Paint.Literal(WHITE))))
    add(Mutation.Create(PANEL, WidgetKind.Column))
    add(Mutation.SetModifier(PANEL, 0, motion))
    add(Mutation.SetModifier(PANEL, 1, ProtocolModifier.Width(240f)))
    add(Mutation.SetModifier(PANEL, 2, ProtocolModifier.Height(40f)))
    add(Mutation.SetModifier(PANEL, 3, ProtocolModifier.Background(Paint.Literal(BLUE))))
    add(Mutation.SetModifier(PANEL, 4, ProtocolModifier.PaddingEach(ICON_X, 8f, 0f, 0f)))
    if (handler) add(Mutation.SetProp(PANEL, PropertyKind.OnMotionFinished, PropertyValue.Integer(HANDLER)))
    add(Mutation.Create(ICON, WidgetKind.Box))
    add(Mutation.SetModifier(ICON, 0, ProtocolModifier.Size(24f, 24f)))
    add(Mutation.SetModifier(ICON, 1, ProtocolModifier.Background(Paint.Literal(RED))))
    add(Mutation.Insert(PANEL, ICON, 0))
    add(Mutation.Insert(ROOT, PANEL, 0))
}

private fun width(dp: Float) = Mutation.SetModifier(PANEL, 1, ProtocolModifier.Width(dp))

private class Sidebar(val connection: FakeHostConnection, val host: ComposeRustHost) {
    val finished: List<HostEvent.MotionFinished>
        get() = connection.events.filterIsInstance<HostEvent.MotionFinished>()

    val errors: List<HostEvent.ProtocolError>
        get() = connection.events.filterIsInstance<HostEvent.ProtocolError>()
}

/** Draws [batch] at one pixel to the dp, with the clock moved only by the test. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.screen(batch: List<Mutation>): Sidebar {
    mainClock.autoAdvance = false
    val connection = FakeHostConnection(batch)
    lateinit var host: ComposeRustHost
    setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            host = rememberComposeRustHost(connection)
            ComposeRustContent(host)
        }
    }
    // The clock stands still, so the frames that compose the Host's first batch are drawn here.
    frames(2)
    waitForIdle()
    return Sidebar(connection, host)
}

/** Sends one more batch the way a frame does. The clock does not move. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.send(screen: Sidebar, vararg mutations: Mutation) {
    runOnIdle {
        screen.connection.scheduleFrame(mutations.toList())
        screen.host.renderFrame(0L)
    }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.frames(count: Int) = repeat(count) { mainClock.advanceTimeByFrame() }

/**
 * How wide the panel is drawn: the run of blue pixels from the left edge of the root along
 * a row below the icon. Past it the root's white must show, which is what says the panel's
 * content is cut at its moving bounds and not drawn at the size it was laid out at.
 */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.drawnWidth(): Int {
    val pixels = onNodeWithTag(nodeTestTag(ROOT)).captureToImage().toPixelMap()
    val row = 36
    var x = 0
    while (x < pixels.width && pixels[x, row].blue > 0.8f && pixels[x, row].red < 0.2f) x++
    if (x + 1 < pixels.width) {
        val past = pixels[x + 1, row]
        assertTrue(
            past.red > 0.9f && past.green > 0.9f && past.blue > 0.9f,
            "past the panel's $x dp the root must show white, got $past",
        )
    }
    return x
}

/** The icon's left edge in the root, in dp, which is pixels at this density. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.iconX(): Float = onNodeWithTag(nodeTestTag(ICON)).getBoundsInRoot().left.value

/**
 * A size motion moves a container's bounds while its children keep the size they measure
 * at and stay where they were laid out, cut or revealed by the moving bounds.
 */
@OptIn(ExperimentalTestApi::class)
class SizeMotionTest {

    @AfterTest
    fun putTheSettingBack() {
        platformReducedMotion = { false }
    }

    /**
     * 240 dp to 72 and back under `Standard`: the drawn width passes through the values in
     * between, one way and then the other, and the icon's x is 16 dp on every frame of both
     * runs. Nothing is drawn past the moving edge.
     */
    @Test
    fun fr24_2_size_motion_keeps_children_in_place() = runComposeUiTest {
        val screen = screen(sidebar())
        frames(5)
        assertEquals(240, drawnWidth(), "the first layout is the size it was given, with no run")
        assertEquals(ICON_X, iconX())

        send(screen, width(72f))
        val shrinking = mutableListOf<Int>()
        repeat(60) {
            mainClock.advanceTimeByFrame()
            shrinking += drawnWidth()
            assertEquals(ICON_X, iconX(), "the icon moved while the panel narrowed: ${shrinking.last()} dp")
        }
        assertTrue(shrinking.any { it in 73..239 }, "the width jumped rather than moved: $shrinking")
        assertTrue(shrinking.zipWithNext().all { (a, b) -> b <= a }, "the width went back up while narrowing: $shrinking")
        assertEquals(72, shrinking.last())
        // The icon is still all there: 16 + 24 is inside 72.
        assertEquals(24f, onNodeWithTag(nodeTestTag(ICON)).getBoundsInRoot().let { it.right - it.left }.value)

        send(screen, width(240f))
        val growing = mutableListOf<Int>()
        repeat(60) {
            mainClock.advanceTimeByFrame()
            growing += drawnWidth()
            assertEquals(ICON_X, iconX(), "the icon moved while the panel widened: ${growing.last()} dp")
        }
        assertTrue(growing.any { it in 73..239 }, "the width jumped rather than moved: $growing")
        assertTrue(growing.zipWithNext().all { (a, b) -> b >= a }, "the width went back down while widening: $growing")
        assertEquals(240, growing.last())
        assertEquals(emptyList<HostEvent>(), screen.errors)
    }

    /**
     * 400 ms on a straight line, on two systems whose own `Standard` lengths differ: both
     * settle at 400 ms, give or take one frame, and half way through the width is half way
     * between its ends, give or take one frame's worth.
     */
    @Test
    fun fr24_2_size_motion_takes_an_explicit_duration() {
        val settled = mutableMapOf<DesignSystem, Long>()
        val systems = listOf(DesignSystem.Material3, DesignSystem.Cupertino)
        assertTrue(
            systems.map { rulesFor(it).motion.millis(MotionRole.Standard) }.toSet().size > 1,
            "the two systems must answer Standard differently for this to show anything",
        )
        for (system in systems) {
            runComposeUiTest {
                val screen = screen(sidebar(widthMotion(durationMs = 400f, timing = LINEAR), system = system))
                frames(5)
                send(screen, width(72f))
                val widths = List(60) {
                    mainClock.advanceTimeByFrame()
                    drawnWidth()
                }
                // The run starts on the last frame still drawn at the old width.
                val start = widths.indexOfLast { it == 240 }
                val end = widths.indexOf(72)
                assertTrue(start >= 0 && end > start, "$system: $widths")
                val elapsed = (end - start) * FRAME_MILLIS
                assertTrue(
                    elapsed in 400L - FRAME_MILLIS..400L + FRAME_MILLIS,
                    "$system: settled after $elapsed ms: $widths",
                )
                // Frames are 16 ms apart, so the one looked at is at 192 ms: 168 dp over 400 ms
                // is about 7 dp a frame, and 159 dp there. One frame of slack.
                val middle = widths[start + 12]
                assertTrue(abs(middle - 159) <= 7, "$system: $middle dp at 192 ms, not about 159: $widths")
                settled[system] = elapsed
            }
        }
        assertEquals(1, settled.values.toSet().size, "the systems settled apart: $settled")
    }

    /**
     * The value in the checked-in vector decodes to the fields the Host wrote, and every
     * value either side refuses is refused here, as a protocol error that leaves the node
     * as it was.
     */
    @Test
    fun fr24_2_size_motion_round_trips() {
        val bytes = vectorFile("mutations.bin").readBytes()
        val mutations = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), mutations::add)
        val expected = ProtocolModifier.SizeMotion(MotionRole.Emphasized, 240f, CUBIC_BEZIER, WIDTH_ONLY, 0.2f, 0.1f, 0.4f, 1.5f)
        assertTrue(Mutation.SetModifier(4, 1, expected) in mutations, "the vector's size motion: $mutations")
        assertNull(sizeMotionProblem(expected))

        val refused = listOf(
            "no axis" to widthMotion().copy(flags = 0),
            "an unknown axis bit" to widthMotion().copy(flags = 5),
            "a negative length" to widthMotion(durationMs = -1f),
            "an infinite length" to widthMotion(durationMs = Float.POSITIVE_INFINITY),
            "an unknown curve" to widthMotion(timing = 9),
            "a reserved curve byte" to widthMotion(timing = LINEAR or (1 shl 16)),
            "a step position on a line" to widthMotion(timing = LINEAR or (1 shl 8)),
            "a bezier x above 1" to widthMotion(timing = CUBIC_BEZIER).copy(curveA = 1.5f),
            "a step count that is not whole" to widthMotion(timing = 3 or (2 shl 8)).copy(curveA = 2.5f),
            "a spring of no stiffness" to widthMotion(timing = 4).copy(curveB = 0.8f),
            "a line with numbers" to widthMotion(timing = LINEAR).copy(curveA = 1f),
        )
        for ((name, value) in refused) {
            assertNotNull(sizeMotionProblem(value), "$name was taken as playable")
        }
        for ((name, value) in refused.take(2)) {
            runComposeUiTest {
                val screen = screen(sidebar(value))
                assertTrue(
                    screen.errors.any { it.code == TableError.INVALID_MODIFIER },
                    "$name was not reported: ${screen.connection.events}",
                )
                assertEquals(240, drawnWidth(), "$name: the node keeps the size it was given")
            }
        }
    }

    /**
     * Asked to hold still, the platform runs the change in no time at all, a length of its
     * own included: the width goes from the old one to the new in one frame, with nothing in
     * between, by the second frame after the change.
     */
    @Test
    fun fr24_2_reduced_motion_makes_it_instant() = runComposeUiTest {
        platformReducedMotion = { true }
        val screen = screen(sidebar(widthMotion(durationMs = 400f, timing = LINEAR)))
        frames(5)
        send(screen, width(72f))
        val widths = List(6) {
            mainClock.advanceTimeByFrame()
            drawnWidth()
        }
        assertTrue(widths.all { it == 240 || it == 72 }, "a width in between was drawn: $widths")
        assertTrue(widths.drop(1).all { it == 72 }, "the new width was late or did not stay: $widths")
        assertEquals(ICON_X, iconX())
    }

    /**
     * A size motion with a handler reports once, when the run settles, with the width it
     * settled at and the height that did not move; never for the first layout, never while
     * it runs.
     */
    @Test
    fun fr24_2_size_motion_reports_finished() = runComposeUiTest {
        val screen = screen(sidebar(handler = true))
        frames(30)
        assertEquals(emptyList<HostEvent>(), screen.finished, "the first layout reported")

        send(screen, width(72f))
        frames(3)
        assertEquals(emptyList<HostEvent>(), screen.finished, "reported while it ran")
        frames(60)
        assertEquals(listOf(HostEvent.MotionFinished(PANEL, HANDLER, 72f, 40f)), screen.finished)
        frames(30)
        assertEquals(1, screen.finished.size, "${screen.finished}")
        assertEquals(emptyList<HostEvent>(), screen.errors)
    }

    private fun vectorFile(name: String): File {
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            val candidate = File(directory, "compose-rust/tests/vectors/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        error("no protocol vector named $name above ${System.getProperty("user.dir")}")
    }
}
