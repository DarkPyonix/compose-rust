@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.RendererMeasure
import dev.darkpyonix.composerust.runtime.rememberStartedComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import kotlin.test.assertNotNull

/**
 * A Host's tree drawn off the screen in a scene of its own, for tests that have to run where
 * Compose's test rule does not.
 *
 * The rule is the desktop's, and the Kotlin/Native renderers have no build of it. This is
 * what the rule does underneath, and what the renderers do in a window: one scene, drawn on
 * this thread with Skia's raster backend, its composition run inline on each frame. So the
 * same test source measures and draws text on the desktop and in the macOS renderer, and
 * what one says about the platform's text the other can be held to.
 *
 * The Host is the fake, started before the scene as a renderer starts it before its window.
 * Measuring goes through [RendererMeasure], the call the Host makes, on the thread the scene
 * composes on.
 */
internal class TextScene(
    connection: FakeHostConnection,
    private val density: Density = Density(1f),
    widthDp: Int = 600,
    heightDp: Int = 400,
) {
    private val owners = mutableListOf<SemanticsOwner>()
    private val width = (widthDp * density.density).toInt()
    private val height = (heightDp * density.density).toInt()
    private val surface = Surface.makeRasterN32Premul(width, height)
    private val scene = CanvasLayersComposeScene(
        density = density,
        size = IntSize(width, height),
        coroutineContext = Dispatchers.Unconfined,
        platformContext = object : PlatformContext.Empty() {
            override val semanticsOwnerListener: PlatformContext.SemanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
                    owners += semanticsOwner
                }

                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
                    owners -= semanticsOwner
                }

                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}

                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        },
    )
    private var frameTime = 0L

    init {
        val host = ComposeRustHost(connection)
        host.start()
        scene.setContent { ComposeRustContent(rememberStartedComposeRustHost(host)) }
        settle()
    }

    /** Draws frames until nothing is left to compose, lay out or draw. */
    fun settle() {
        repeat(MAX_FRAMES) {
            surface.canvas.clear(WHITE)
            scene.render(surface.canvas.asComposeCanvas(), frameTime)
            frameTime += FRAME_NANOS
            if (!scene.hasInvalidations()) return
        }
    }

    /** Asks the Renderer, on the thread the scene composes on, as the Host does. */
    fun measure(requests: MeasureRequests): Pair<Int, List<MeasuredResult>> {
        settle()
        val results = resultBuffer(requests.count)
        val status = RendererMeasure.measure(requests.encode(), requests.count, results)
        return status to results.results(requests.count)
    }

    /** How the Text node [nodeId] was really laid out in the last frame. */
    fun drawnLayout(nodeId: Int): TextLayoutResult {
        val tag = nodeTestTag(nodeId)
        val node = assertNotNull(
            owners.firstNotNullOfOrNull { tagged(it.unmergedRootSemanticsNode, tag) },
            "node $nodeId is not in the scene",
        )
        return assertNotNull(layoutUnder(node), "node $nodeId has no text layout to compare with")
    }

    /** The last frame, encoded as a PNG. */
    fun png(): ByteArray {
        settle()
        val image = surface.makeImageSnapshot()
        try {
            return assertNotNull(image.encodeToData(EncodedImageFormat.PNG), "the frame could not be encoded").bytes
        } finally {
            image.close()
        }
    }

    /** Closes the scene, which ends the Host with its composition. */
    fun close() {
        scene.close()
        surface.close()
    }

    private fun tagged(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { tagged(it, tag) }
    }

    private fun layoutUnder(node: SemanticsNode): TextLayoutResult? {
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.let { action ->
            val layouts = mutableListOf<TextLayoutResult>()
            action(layouts)
            layouts.firstOrNull()?.let { return it }
        }
        return node.children.firstNotNullOfOrNull(::layoutUnder)
    }

    private companion object {
        const val MAX_FRAMES = 20
        const val FRAME_NANOS = 16_666_667L
        const val WHITE = -0x1
    }
}

/** Runs [body] with a scene of [connection], and closes it whatever happens. */
internal fun <T> withTextScene(
    connection: FakeHostConnection,
    density: Density = Density(1f),
    widthDp: Int = 600,
    heightDp: Int = 400,
    body: (TextScene) -> T,
): T {
    val scene = TextScene(connection, density, widthDp, heightDp)
    try {
        return body(scene)
    } finally {
        scene.close()
    }
}
