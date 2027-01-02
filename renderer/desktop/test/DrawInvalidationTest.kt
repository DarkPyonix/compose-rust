package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.protocol.AnimatedProperty
import dev.darkpyonix.composerust.protocol.Animation
import dev.darkpyonix.composerust.protocol.ColorInterpolation
import dev.darkpyonix.composerust.protocol.FillMode
import dev.darkpyonix.composerust.protocol.Keyframe
import dev.darkpyonix.composerust.protocol.KeyframeValue
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PlayState
import dev.darkpyonix.composerust.protocol.PlaybackDirection
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Timing
import dev.darkpyonix.composerust.protocol.WidgetKind
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val LIST = 2
private const val FIRST_ROW = 1000
private const val FIRST_BAR = 3000
private const val FIRST_TEXT = 5000

/** Frames judged, after [SETTLE_FRAMES] that are not. */
private const val JUDGED_FRAMES = 60
private const val SETTLE_FRAMES = 2

private const val ROW_HEIGHT = 2f

private fun row(index: Int) = FIRST_ROW + index
private fun bar(index: Int) = FIRST_BAR + index
private fun text(index: Int) = FIRST_TEXT + index

/**
 * A list of [rows] plain rows, each a bar with a background and a border beside a text, in
 * a `Column` or a `LazyColumn`. The list holds all of them, so a lazy list composes the
 * ones it shows without asking the Host for any.
 */
private fun listScene(rows: Int, lazy: Boolean) = buildList {
    sceneRoot(ROOT, 400f, 700f)
    if (lazy) {
        add(Mutation.Create(LIST, WidgetKind.LazyColumn))
        add(Mutation.SetModifier(LIST, 0, ProtocolModifier.Size(400f, rows * ROW_HEIGHT)))
        add(Mutation.SetProp(LIST, PropertyKind.ItemCount, PropertyValue.Integer(rows.toLong())))
        add(Mutation.Insert(ROOT, LIST, -1))
    } else {
        sceneChild(LIST, ROOT, widget = WidgetKind.Column)
    }
    for (index in 0 until rows) {
        sceneChild(row(index), LIST, ProtocolModifier.Height(ROW_HEIGHT), widget = WidgetKind.Row)
        if (lazy) add(Mutation.SetProp(row(index), PropertyKind.ItemKey, PropertyValue.Text("row-$index")))
        sceneChild(
            bar(index),
            row(index),
            ProtocolModifier.Height(ROW_HEIGHT),
            ProtocolModifier.Width(20f + index % 50),
            ProtocolModifier.Background(Paint.Literal(SCENE_RED)),
            ProtocolModifier.Border(0.5f, Paint.Literal(SCENE_BLUE)),
        )
        sceneText(text(index), row(index), "row $index")
    }
}

/** The bar of row [changed] growing every frame. */
private fun barWidthFrames(changed: Int) =
    scripted(SETTLE_FRAMES + JUDGED_FRAMES + 2) { listOf(Mutation.SetModifier(bar(changed), 1, ProtocolModifier.Width(30f + it))) }

/**
 * Draw invalidation: one row's change records that row's drawing again and nothing else,
 * however long the list, whether the change is a width, a height or a colour.
 */
@OptIn(ExperimentalTestApi::class)
class DrawInvalidationTest {
    private val observed = Observed()

    @AfterTest
    fun clear() = Observed.uninstall()

    /**
     * Runs [frames] frames of [scene] after it settles, calling [judge] with the draws of each
     * one. Returns how many times [watched] was drawn over all of them, so a test can tell a
     * counter that counts nothing from a renderer that draws nothing again.
     */
    private fun judgeFrames(
        scene: ShownScene,
        watched: Int,
        hostDriven: Boolean = true,
        frames: Int = JUDGED_FRAMES,
        judge: (frame: Int) -> Unit,
    ): Int {
        val step = if (hostDriven) scene::hostFrame else scene::rendererFrame
        repeat(SETTLE_FRAMES) { step() }
        var watchedDraws = 0
        repeat(frames) { frame ->
            observed.draws.clear()
            step()
            watchedDraws += observed.draws[watched]
            judge(frame)
        }
        return watchedDraws
    }

    /** Fails with how many unchanged nodes were drawn again: a list of hundreds of ids says less. */
    private fun assertNone(redrawn: List<Int>, where: String) = assertEquals(
        0, redrawn.size, "$where: unchanged nodes were drawn again, the first of them ${redrawn.take(6)}",
    )

    /** Asserts that of all nodes, only those in [allowed] were drawn on [frame], each at most once. */
    private fun assertOnlyDrawn(frame: Int, allowed: Set<Int>, what: String) {
        val drawn = observed.draws.nonZero()
        val others = drawn.filter { it !in allowed }
        assertNone(others, "$what, frame $frame")
        for (id in allowed) {
            assertTrue(observed.draws[id] <= 1, "$what, frame $frame: node $id was drawn ${observed.draws[id]} times")
        }
    }

    /**
     * Asserts that on [frame] no row other than [changed] drew anything of its own, and that the
     * changed row's nodes drew at most once. An ancestor may be drawn again when a child's
     * size changes, so its drawing is not judged here.
     */
    private fun assertOnlyRowDrawn(frame: Int, changed: Int, rows: Int, what: String) {
        val rowNodes = { id: Int -> id in row(0) until row(rows) || id in bar(0) until bar(rows) || id in text(0) until text(rows) }
        val allowed = setOf(bar(changed), row(changed), text(changed))
        val others = observed.draws.nonZero().filter { rowNodes(it) && it !in allowed }
        assertNone(others, "$what, frame $frame")
        for (id in allowed) {
            assertTrue(observed.draws[id] <= 1, "$what, frame $frame: node $id was drawn ${observed.draws[id]} times")
        }
    }

    private fun oneRowWidthChange(lazy: Boolean, what: String) = runComposeUiTest {
        observed.install()
        val changed = 150
        val scene = showScene(ScriptedConnection(listScene(300, lazy), barWidthFrames(changed)))
        val drawn = judgeFrames(scene, bar(changed)) { frame ->
            assertOnlyRowDrawn(frame, changed, 300, what)
        }
        assertTrue(drawn >= JUDGED_FRAMES / 2, "$what: the bar that grew was drawn $drawn times in $JUDGED_FRAMES frames")
    }

    @Test
    fun nfr9_draw_one_row_width_change_redraws_only_that_row_in_column() =
        oneRowWidthChange(lazy = false, what = "column")

    @Test
    fun nfr9_draw_one_row_width_change_redraws_only_that_row_in_lazy_column() =
        oneRowWidthChange(lazy = true, what = "lazy_column")

    /** A row growing taller moves the rows below it, and none of them is drawn again. */
    @Test
    fun nfr9_draw_siblings_moved_by_a_height_change_are_not_redrawn() = runComposeUiTest {
        observed.install()
        val changed = 150
        val heights = scripted(SETTLE_FRAMES + JUDGED_FRAMES + 2) {
            listOf(Mutation.SetModifier(row(changed), 0, ProtocolModifier.Height(if (it % 2 == 0) 4f else ROW_HEIGHT)))
        }
        val scene = showScene(ScriptedConnection(listScene(300, lazy = false), heights))
        assertTrue(observed.draws.nonZero().isNotEmpty(), "the first frame counted no drawing, so nothing is judged")
        judgeFrames(scene, row(changed)) { frame ->
            val moved = observed.draws.nonZero().filter { id ->
                (id in row(changed + 1) until row(300)) || (id in bar(changed + 1) until bar(300)) ||
                    (id in text(changed + 1) until text(300))
            }
            assertNone(moved, "rows below a row that grew, frame $frame")
        }
    }

    /** The nodes drawn again each frame do not depend on how long the list is. */
    @Test
    fun nfr9_draw_redraw_count_does_not_grow_with_row_count() {
        fun redrawnNodes(rows: Int): Int {
            var total = 0
            runComposeUiTest {
                observed.install()
                val changed = rows / 2
                val scene = showScene(ScriptedConnection(listScene(rows, lazy = false), barWidthFrames(changed)))
                judgeFrames(scene, bar(changed)) { total += observed.draws.nonZero().size }
            }
            Observed.uninstall()
            return total
        }
        val short = redrawnNodes(30)
        val long = redrawnNodes(300)
        assertTrue(short > 0, "no node was drawn again in the short list, so nothing was counted")
        assertEquals(short, long, "30 rows drew $short nodes again over the run and 300 rows drew $long")
    }

    /**
     * A colour that changes, played by the renderer or sent by the Host, draws only the node
     * it colours.
     */
    @Test
    fun nfr9_draw_colour_change_redraws_only_its_node() {
        val changed = 150
        runComposeUiTest {
            observed.install()
            val colours = intArrayOf(SCENE_RED, SCENE_BLUE)
            val frames = scripted(SETTLE_FRAMES + JUDGED_FRAMES + 2) {
                listOf(Mutation.SetModifier(bar(changed), 2, ProtocolModifier.Background(Paint.Literal(colours[it % 2]))))
            }
            val scene = showScene(ScriptedConnection(listScene(300, lazy = false), frames))
            val drawn = judgeFrames(scene, bar(changed)) { frame -> assertOnlyDrawn(frame, setOf(bar(changed)), "Host colour") }
            assertTrue(drawn >= JUDGED_FRAMES / 2, "Host colour: the bar was drawn $drawn times")
        }
        Observed.uninstall()
        runComposeUiTest {
            observed.install()
            val played = buildList {
                addAll(listScene(300, lazy = false))
                add(
                    Mutation.StartAnimation(
                        Animation(
                            nodeId = bar(changed), animationId = 1, property = AnimatedProperty.Background, slot = 0,
                            direction = PlaybackDirection.Alternate, fill = FillMode.None, playState = PlayState.Running,
                            interpolation = ColorInterpolation.SrgbPremultiplied, startTimeNanos = 0L, delayMs = 0f,
                            durationMs = 500f, iterations = Float.POSITIVE_INFINITY, originX = 0.5f, originY = 0.5f,
                            events = 0,
                            keyframes = listOf(
                                Keyframe(0f, Timing.Linear, false, KeyframeValue.PaintValue(Paint.Literal(SCENE_RED))),
                                Keyframe(1f, Timing.Linear, false, KeyframeValue.PaintValue(Paint.Literal(SCENE_BLUE))),
                            ),
                        ),
                    ),
                )
            }
            val scene = showScene(ScriptedConnection(played, emptyArray()))
            val drawn = judgeFrames(scene, bar(changed), hostDriven = false) { frame ->
                assertOnlyDrawn(frame, setOf(bar(changed)), "renderer colour")
            }
            assertTrue(drawn >= JUDGED_FRAMES / 2, "renderer colour: the bar was drawn $drawn times")
        }
    }
}
