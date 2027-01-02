package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.runComposeUiTest
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.ui.node.NodeTestTags
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val BOX = 2
private const val LABEL = 3

/**
 * A shipped renderer puts no test tag on a Host node, so a node with nothing for a reader is
 * not a semantics node. With the tags on, as a test run has them, the same box is one.
 */
@OptIn(ExperimentalTestApi::class)
class NodeTestTagsTest {
    private val observed = Observed()

    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun clear() {
        Observed.uninstall()
        ShippedTags.restore()
    }

    private fun scene() = buildList {
        sceneRoot(ROOT, 300f, 200f)
        sceneChild(
            BOX,
            ROOT,
            ProtocolModifier.RequiredSize(40f, 40f),
            ProtocolModifier.Offset(100f, 50f),
            ProtocolModifier.Background(Paint.Literal(SCENE_RED)),
        )
        sceneText(LABEL, ROOT, "label")
    }

    /** The semantics nodes, in the unmerged tree, that sit exactly where the box is drawn. */
    private fun ComposeUiTest.semanticsAtBox(): Int {
        val box = observed.boundsOf(BOX)
        return onAllNodes(SemanticsMatcher("any node") { true }, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .count { same(it.boundsInRoot, box) }
    }

    private fun same(a: Rect, b: Rect) =
        abs(a.left - b.left) < 0.5f && abs(a.top - b.top) < 0.5f &&
            abs(a.right - b.right) < 0.5f && abs(a.bottom - b.bottom) < 0.5f

    @Test
    fun nfr9_accessibility_shipped_renderer_gives_a_plain_box_no_semantics_node() {
        runComposeUiTest {
            observed.install()
            showScene(ScriptedConnection(scene(), emptyArray()))
            assertEquals(0, semanticsAtBox(), "a plain Box became a semantics node in a shipped renderer")
            assertEquals(
                0,
                onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true)
                    .fetchSemanticsNodes().size,
                "a shipped renderer put a test tag on a node",
            )
            assertTrue(
                onAllNodes(hasText("label"), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty(),
                "the text a reader can use is no longer in the tree",
            )
        }
        // The same box with tags on, which shows the check above can see such a node.
        NodeTestTags.enabled = true
        runComposeUiTest {
            observed.install()
            showScene(ScriptedConnection(scene(), emptyArray()))
            assertEquals(1, semanticsAtBox(), "with test tags on, the box is the one tagged semantics node there")
        }
    }
}
