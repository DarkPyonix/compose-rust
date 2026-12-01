package dev.darkpyonix.composerust.test

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val FIRST = 2
private const val SECOND = 3

/** The first of the hundred moving nodes; they take ids from here up. */
private const val MOVING = 100
private const val MOVING_COUNT = 100

/**
 * What a Host value invalidates: one `SetProp` or `SetModifier` invalidates the places that
 * read that key of that node and nothing else, an equal value writes nothing, and a value
 * that only decides how a node is drawn, placed or measured changes every frame without the
 * node being composed again or its modifier chain being built again.
 */
@OptIn(ExperimentalTestApi::class)
class HostObservationTest {
    private val observed = Observed()

    @AfterTest
    fun clear() = Observed.uninstall()

    private fun twoTexts() = buildList {
        sceneRoot(ROOT, 300f, 200f, widget = WidgetKind.Column)
        sceneText(FIRST, ROOT, "first")
        sceneText(SECOND, ROOT, "second")
    }

    /** Changing the first node's text recomposes no other node, and the first at most once. */
    @Test
    fun nfr9_host_observation_set_prop_invalidates_only_that_key() = runComposeUiTest {
        observed.install()
        val connection = ScriptedConnection(
            twoTexts(),
            scripted(1) { listOf(Mutation.SetProp(FIRST, PropertyKind.Text, PropertyValue.Text("changed"))) },
        )
        val scene = showScene(connection)
        observed.clear()

        scene.hostFrame()
        scene.rendererFrame()

        onNodeWithTag(nodeTestTag(FIRST)).assertTextEquals("changed")
        assertEquals(0, observed.compositions[SECOND], "the other node was recomposed by a text it does not read")
        assertEquals(0, observed.compositions[ROOT], "the parent was recomposed by a child's text")
        assertTrue(observed.compositions[FIRST] <= 1, "the changed node was recomposed ${observed.compositions[FIRST]} times")
        assertEquals(0, observed.chains[FIRST], "a text change built the node's modifier chain again")
    }

    /** A key of the node that the text's reader does not read leaves that reader alone. */
    @Test
    fun nfr9_host_observation_other_keys_of_the_node_are_not_invalidated() = runComposeUiTest {
        observed.install()
        val connection = ScriptedConnection(
            twoTexts(),
            scripted(2) { frame ->
                listOf(Mutation.SetProp(FIRST, PropertyKind.Enabled, PropertyValue.Bool(frame % 2 == 1)))
            },
        )
        val scene = showScene(connection)
        observed.clear()

        scene.hostFrame()
        scene.hostFrame()
        scene.rendererFrame()

        onNodeWithTag(nodeTestTag(FIRST)).assertTextEquals("first")
        assertEquals(
            0,
            observed.compositions[FIRST],
            "the text's reader was recomposed by a change of Enabled, a key it does not read",
        )
        assertEquals(0, observed.compositions[SECOND], "the other node was recomposed")
    }

    /**
     * A record carrying the value the node already has writes nothing: no recomposition, and
     * no byte allocated beyond the record itself, which is made before the measurement.
     */
    @Test
    fun nfr9_host_observation_equal_value_writes_nothing() = runComposeUiTest {
        observed.install()
        val setup = buildList {
            addAll(twoTexts())
            add(Mutation.SetModifier(FIRST, 0, ProtocolModifier.Alpha(0.5f)))
        }
        val scene = showScene(ScriptedConnection(setup, emptyArray()))
        // New objects with the values the node already has: the decoder makes a new one for
        // every record, so the comparison has to be by value.
        val sameText = Mutation.SetProp(FIRST, PropertyKind.Text, PropertyValue.Text(String("first".toCharArray())))
        val sameModifier = Mutation.SetModifier(FIRST, 0, ProtocolModifier.Alpha(0.5f))
        val table = scene.host.table
        observed.clear()

        var allocated = 0L
        runOnUiThread {
            val thread = Thread.currentThread()
            repeat(WARM_UP_FRAMES) {
                table.apply(sameText)
                table.apply(sameModifier)
            }
            val before = allocatedBytes(thread)
            repeat(MEASURED_FRAMES) {
                table.apply(sameText)
                table.apply(sameModifier)
            }
            allocated = allocatedBytes(thread) - before
        }
        Snapshot.sendApplyNotifications()
        scene.rendererFrame()
        scene.rendererFrame()

        assertEquals(0L, allocated, "applying records equal to what the node holds allocated $allocated bytes")
        assertEquals(emptyList(), observed.compositions.nonZero(), "an equal value recomposed these nodes")
        assertEquals(emptyList(), observed.chains.nonZero(), "an equal value built these chains again")
    }

    private fun movingNodes(modifier: (Int) -> ProtocolModifier) = buildList {
        sceneRoot(ROOT, 400f, 400f)
        for (index in 0 until MOVING_COUNT) {
            sceneChild(
                MOVING + index,
                ROOT,
                ProtocolModifier.RequiredSize(10f, 10f),
                ProtocolModifier.Background(Paint.Literal(SCENE_RED)),
                modifier(-1),
            )
        }
    }

    /**
     * A hundred nodes moved every frame for 600 frames: no node is recomposed, no chain is
     * built again, and every frame draws the new positions.
     */
    @Test
    fun nfr9_host_observation_draw_modifiers_do_not_recompose() {
        fun offset(frame: Int) = ProtocolModifier.Offset((frame % 300).toFloat(), (frame % 200).toFloat())
        fun transform(frame: Int) =
            ProtocolModifier.Transform(1f, 0f, 0f, 1f, (frame % 300).toFloat(), (frame % 200).toFloat(), 0.5f, 0.5f)
        for ((name, value) in listOf<Pair<String, (Int) -> ProtocolModifier>>("Offset" to ::offset, "Transform" to ::transform)) {
            runComposeUiTest {
                observed.install()
                val frames = MEASURED_FRAMES
                val connection = ScriptedConnection(
                    movingNodes { value(0) },
                    scripted(frames) { frame ->
                        (0 until MOVING_COUNT).map { Mutation.SetModifier(MOVING + it, 2, value(frame + 1)) }
                    },
                )
                val scene = showScene(connection)
                observed.clear()

                repeat(frames) { frame ->
                    scene.hostFrame()
                    if (frame % 150 == 149) {
                        val bounds = onNodeWithTag(nodeTestTag(MOVING)).getUnclippedBoundsInRoot()
                        val x = ((frame + 1) % 300).toFloat()
                        val y = ((frame + 1) % 200).toFloat()
                        assertTrue(
                            abs(bounds.left.value - x) < 0.5f && abs(bounds.top.value - y) < 0.5f,
                            "$name: frame ${frame + 1} drew the node at ${bounds.left}, ${bounds.top}, not $x, $y",
                        )
                    }
                }

                assertEquals(emptyList(), observed.compositions.nonZero(), "$name: nodes recomposed while moved")
                assertEquals(emptyList(), observed.chains.nonZero(), "$name: chains built again while moved")
            }
        }
    }

    /** The same for the values that only decide colour and opacity. */
    @Test
    fun nfr9_host_observation_paint_modifiers_do_not_recompose() {
        val colours = intArrayOf(SCENE_RED, SCENE_BLUE)
        val cases = listOf<Triple<String, ProtocolModifier?, (Int) -> Mutation>>(
            Triple("Alpha", ProtocolModifier.Alpha(1f), { frame ->
                Mutation.SetModifier(MOVING, 2, ProtocolModifier.Alpha(if (frame % 2 == 0) 0.25f else 0.75f))
            }),
            Triple("Background", ProtocolModifier.Background(Paint.Literal(SCENE_RED)), { frame ->
                Mutation.SetModifier(MOVING, 2, ProtocolModifier.Background(Paint.Literal(colours[frame % 2])))
            }),
            Triple("Border", ProtocolModifier.Border(2f, Paint.Literal(SCENE_RED)), { frame ->
                Mutation.SetModifier(MOVING, 2, ProtocolModifier.Border(2f, Paint.Literal(colours[frame % 2])))
            }),
            Triple("Color", null, { frame -> Mutation.SetProp(SECOND, PropertyKind.Color, sceneColor(colours[frame % 2])) }),
        )
        for ((name, initial, change) in cases) {
            runComposeUiTest {
                observed.install()
                val setup = buildList {
                    sceneRoot(ROOT, 300f, 200f)
                    if (initial != null) {
                        sceneChild(MOVING, ROOT, ProtocolModifier.RequiredSize(40f, 40f),
                            ProtocolModifier.Background(Paint.Literal(SCENE_WHITE)), initial)
                    }
                    sceneText(SECOND, ROOT, "colour")
                }
                val scene = showScene(ScriptedConnection(setup, scripted(MEASURED_FRAMES) { listOf(change(it)) }))
                observed.clear()

                repeat(MEASURED_FRAMES) { scene.hostFrame() }
                scene.rendererFrame()

                assertEquals(emptyList(), observed.compositions.nonZero(), "$name: nodes recomposed")
                assertEquals(emptyList(), observed.chains.nonZero(), "$name: chains built again")
                if (name == "Background") {
                    // The last frame sent blue: the change reached the screen.
                    val pixel = onNodeWithTag(nodeTestTag(MOVING)).captureToImage().toPixelMap()[20, 20]
                    assertTrue(
                        pixel.blue > 0.9f && pixel.red < 0.1f,
                        "Background: the last colour sent is not the one drawn, found $pixel",
                    )
                }
            }
        }
    }

    /** A width changing every frame measures the node again and never composes it again. */
    @Test
    fun nfr9_host_observation_width_animation_remeasures_without_recomposing() = runComposeUiTest {
        observed.install()
        val setup = buildList {
            sceneRoot(ROOT, 400f, 200f)
            sceneChild(FIRST, ROOT, ProtocolModifier.Height(20f), ProtocolModifier.Width(10f),
                ProtocolModifier.Background(Paint.Literal(SCENE_RED)))
            sceneChild(SECOND, ROOT, ProtocolModifier.RequiredSize(40f, 40f), ProtocolModifier.Offset(0f, 100f),
                widget = WidgetKind.AbsoluteBox)
        }
        fun width(frame: Int) = 10f + (frame % 300)
        val scene = showScene(
            ScriptedConnection(setup, scripted(MEASURED_FRAMES) { listOf(Mutation.SetModifier(FIRST, 1, ProtocolModifier.Width(width(it + 1)))) }),
        )
        observed.clear()

        repeat(MEASURED_FRAMES) { frame ->
            scene.hostFrame()
            if (frame % 100 == 99) {
                val drawn = onNodeWithTag(nodeTestTag(FIRST)).getUnclippedBoundsInRoot().width
                assertTrue(abs(drawn.value - width(frame + 1)) < 0.5f, "frame ${frame + 1} drew a width of $drawn")
            }
        }

        assertEquals(emptyList(), observed.compositions.nonZero(), "nodes recomposed while a width changed")
        assertEquals(emptyList(), observed.chains.nonZero(), "chains built again while a width changed")
        assertEquals(0, observed.measures[SECOND], "a sibling whose constraints did not change was measured again")
    }

    /** A slot whose modifier changes kind builds the chain again and draws the new kind. */
    @Test
    fun nfr9_host_observation_changed_modifier_kind_rebuilds_the_chain() = runComposeUiTest {
        observed.install()
        val setup = buildList {
            sceneRoot(ROOT, 300f, 200f)
            sceneChild(FIRST, ROOT, ProtocolModifier.RequiredSize(40f, 40f),
                ProtocolModifier.Background(Paint.Literal(SCENE_RED)), ProtocolModifier.Alpha(1f))
        }
        val scene = showScene(
            ScriptedConnection(setup, scripted(1) { listOf(Mutation.SetModifier(FIRST, 2, ProtocolModifier.Offset(60f, 30f))) }),
        )
        observed.clear()

        scene.hostFrame()
        scene.rendererFrame()

        assertTrue(observed.chains[FIRST] >= 1, "a slot that changed from Alpha to Offset did not build the chain again")
        val bounds = onNodeWithTag(nodeTestTag(FIRST)).getUnclippedBoundsInRoot()
        assertEquals(60.dp, bounds.left, "the Offset that took the slot is not drawn")
        assertEquals(30.dp, bounds.top, "the Offset that took the slot is not drawn")
    }
}
