@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.hasInvalidations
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

    init {
        // Graphics and text reach Skia through a registry the host fills. Idempotent.
        registerSkikoComposeImplementation()
    }

    // Since Compose 1.13 the scene no longer owns its recomposer: this runs the frame clock and
    // recomposition, and the scene only lays out and draws.
    private val recomposer = FrameRecomposer(Dispatchers.Unconfined)
    private val scene = CanvasLayersComposeScene(
        frameRecomposer = recomposer,
        density = density,
        size = IntSize(width, height),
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

    // A property, not a local of the initializer: the Compose compiler cannot generate the
    // content lambda below when what it captures is declared in an init block.
    private val host = ComposeRustHost(connection)

    init {
        host.start()
        scene.setContent { ComposeRustContent(rememberStartedComposeRustHost(host)) }
        settle()
    }

    /** Whether the last frame left nothing that asks for another, as a renderer asks its window. */
    val atRest: Boolean get() = !scene.hasInvalidations() && !recomposer.hasPendingWork()

    /** Draws frames until nothing is left to compose, lay out or draw. */
    fun settle() {
        repeat(MAX_FRAMES) {
            surface.canvas.clear(WHITE)
            recomposer.performFrame(frameTime)
            scene.measureAndLayout()
            scene.draw(surface.canvas.asComposeCanvas())
            frameTime += FRAME_NANOS
            if (atRest) return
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
        recomposer.close()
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
