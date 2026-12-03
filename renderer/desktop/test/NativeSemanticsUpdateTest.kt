@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.ui.platform.NativePlatformContext
import dev.darkpyonix.composerust.ui.platform.NativeSemantics
import dev.darkpyonix.composerust.ui.platform.NativeTextInput
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import org.thisisthepy.compose.window.AccessibleElement
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the GraalVM windows' accessibility hands the platform after a change: the nodes that
 * changed, not the whole tree again.
 */
class NativeSemanticsUpdateTest {
    @BeforeTest
    fun shipped() = ShippedTags.off()

    @AfterTest
    fun restoreTags() = ShippedTags.restore()

    private val size = IntSize(400, 800)

    /** A scene on [content] whose accessibility pushes into [pushes]; [body] drives it. */
    private fun scene(
        content: @Composable () -> Unit,
        body: (frame: () -> Unit, pushes: MutableList<List<AccessibleElement>>) -> Unit,
    ) {
        val pushes = ArrayList<List<AccessibleElement>>()
        val semantics = NativeSemantics { pushes += it }
        val scene = CanvasLayersComposeScene(
            density = Density(1f),
            size = size,
            coroutineContext = Dispatchers.Unconfined,
            platformContext = NativePlatformContext({ size }, NativeTextInput(), semantics, {}),
        )
        val canvas = Surface.makeRasterN32Premul(size.width, size.height).canvas.asComposeCanvas()
        var time = 0L
        try {
            scene.setContent(content)
            body({
                time += 16_666_667L
                scene.render(canvas, time)
                semantics.pushIfChanged(1f, afterDrawing = true)
            }, pushes)
        } finally {
            scene.close()
        }
    }

    /**
     * One line is added to a column of three, beside another column that does not change.
     * What is handed over is that line, under its column, and nothing else.
     */
    @Test
    fun nfr9_accessibility_added_node_notifies_its_parent_only() {
        val lines = mutableStateOf(3)
        scene({
            Column {
                Column(Modifier.semantics { contentDescription = "growing column" }) {
                    for (i in 0 until lines.value) BasicText("item $i")
                }
                Column(Modifier.semantics { contentDescription = "still column" }) {
                    for (i in 0 until 3) BasicText("other $i")
                }
            }
        }) { frame, pushes ->
            frame()
            frame()
            val whole = assertNotNull(pushes.lastOrNull(), "the first frame hands over the tree")
            val parent = assertNotNull(whole.firstOrNull { it.label == "growing column" }, "the column is described")
            pushes.clear()
            lines.value = 4
            frame()
            val sent = pushes.flatten()
            assertEquals(
                listOf("item 3"),
                sent.map { it.label },
                "only the added line is handed over, under its parent; got ${sent.map { it.label }}",
            )
            assertEquals(parent.id, sent.single().parentId, "the added line is under the column it was added to")
        }
    }

    /**
     * Ten boxes, one of which moves. Where a platform's reader cannot read bounds when it asks,
     * the moved box's new bounds are handed over, and nothing about the other nine.
     */
    @Test
    fun nfr9_accessibility_fallback_pushes_bounds_of_changed_nodes_only() {
        val shift = mutableStateOf(0)
        scene({
            Column {
                for (i in 0 until 10) {
                    val moved = if (i == 4) shift.value else 0
                    Box(
                        Modifier.offset(x = moved.dp).width(60.dp).height(20.dp)
                            .semantics { contentDescription = "box $i" },
                    )
                }
            }
        }) { frame, pushes ->
            frame()
            frame()
            val before = assertNotNull(pushes.lastOrNull(), "the first frame hands over the tree")
            val box = assertNotNull(before.firstOrNull { it.label == "box 4" })
            pushes.clear()
            shift.value = 50
            frame()
            frame()
            val sent = pushes.flatten()
            assertTrue(sent.isNotEmpty(), "the moved box's bounds are handed over")
            assertEquals(listOf("box 4"), sent.map { it.label }.distinct(), "only the moved box is handed over")
            assertEquals(box.x + 50f, sent.last().x, "with where it is now")
        }
    }
}
