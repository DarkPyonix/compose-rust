package dev.darkpyonix.composerust.test

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.ui.node.TableError
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel

// The wire tags of the kinds, written out: the generated enum's positions are not the tags.
private const val WEBP_KIND = 8
private const val GIF_KIND = 9

private const val PICTURE = 7
private const val PAGE = 1
private const val HOLDER = 2
private const val FIRST_NODE = 3
private const val SECOND_NODE = 4

private const val WIDTH = 480
private const val HEIGHT = 320
private const val FRAME_NANOS = 16_666_667L

/** 60,000 letters with nowhere to break: wider in any face than a layout can hold. */
private val LONG_WORD = "aGVsbG8w".repeat(7_500)

/**
 * What a Host passes on from somebody else, a message or a file, does not end the application.
 *
 * This file is common Kotlin, as [RegisteredFontTest] is: the desktop renderer runs it on the JVM
 * and the Windows renderer runs the same file in an executable linked as an application is, where
 * an exception nothing catches ends the process and Skia is the one an application carries. The
 * cases in depth are the desktop's own (`LongWordTest`, `ImageDecodeFailureTest`).
 */
class UntrustedContentTest {
    @Test
    fun nfr7_a_word_too_wide_to_lay_out_is_drawn_in_a_column() =
        drawsTheWord(WidgetKind.Column, ProtocolModifier.Width(400f), wraps = true)

    @Test
    fun nfr7_a_word_too_wide_to_lay_out_is_drawn_in_a_weighted_row() =
        drawsTheWord(WidgetKind.Row, ProtocolModifier.Weight(1f), wraps = true)

    @Test
    fun nfr7_a_word_too_wide_to_lay_out_is_drawn_in_a_strip() =
        drawsTheWord(WidgetKind.ScrollRow, null, wraps = false)

    @Test
    fun nfr7_a_box_taller_than_a_layout_can_hold_is_drawn_with_what_is_in_it() {
        val stage = Stage(
            listOf(
                Mutation.Create(PAGE, WidgetKind.ScrollColumn),
                Mutation.Create(HOLDER, WidgetKind.Column),
                Mutation.SetModifier(HOLDER, 0, ProtocolModifier.Size(400f, 400_000f)),
                Mutation.Insert(PAGE, HOLDER, 0),
            ) + text(FIRST_NODE, "inside") + Mutation.Insert(HOLDER, FIRST_NODE, 0),
        )
        stage.use { assertTrue(it.draw().ink().isNotEmpty(), "the text in the box is drawn") }
    }

    @Test
    fun fr16_8_1_a_cut_gif_in_two_places_stays_on_a_frame_and_is_reported_once() =
        staysOn(Color(0xFF00FF00), GIF_KIND, ImageFixtures.ANIMATED_GIF.copyOf(930))

    @Test
    fun fr16_8_1_a_damaged_webp_in_two_places_stays_on_a_frame_and_is_reported_once() =
        staysOn(Color(0xFF00FF00), WEBP_KIND, ImageFixtures.ANIMATED_WEBP.copyOf().also { it[178] = 255.toByte() })

    private fun text(id: Int, value: String): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.Text),
        Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)),
    )

    private fun drawsTheWord(holder: WidgetKind, modifier: ProtocolModifier?, wraps: Boolean) {
        val stage = Stage(
            listOf(
                Mutation.Create(HOLDER, holder),
                Mutation.SetModifier(HOLDER, 0, ProtocolModifier.Width(400f)),
            ) + text(FIRST_NODE, LONG_WORD) +
                listOfNotNull(modifier?.let { Mutation.SetModifier(FIRST_NODE, 0, it) }) +
                Mutation.Insert(HOLDER, FIRST_NODE, 0),
        )
        stage.use {
            val ink = it.draw().ink()
            assertTrue(ink.isNotEmpty(), "the word is drawn")
            assertTrue(ink.none { (x, _) -> x >= 400 }, "and keeps to the 400 pixels of its holder")
            if (wraps) assertTrue(ink.any { (_, y) -> y > HEIGHT / 2 }, "in lines, down the page")
        }
    }

    private fun staysOn(colour: Color, kind: Int, bytes: ByteArray) {
        val nodes = listOf(FIRST_NODE, SECOND_NODE)
        val stage = Stage(
            listOf(
                Mutation.RegisterAsset(PICTURE, kind, bytes),
                Mutation.Create(PAGE, WidgetKind.Column),
            ) + nodes.flatMapIndexed { index, id ->
                listOf(
                    Mutation.Create(id, WidgetKind.Image),
                    Mutation.SetModifier(id, 0, ProtocolModifier.Size(16f, 16f)),
                    Mutation.SetProp(id, PropertyKind.Asset, PropertyValue.Integer(PICTURE.toLong())),
                    Mutation.Insert(PAGE, id, index),
                )
            },
        )
        stage.use {
            // The frames are decoded on other threads, in real time; the clock of the scene is not it.
            var turns = 0
            while (it.errors().isEmpty() && turns++ < 600) it.draw(pause = 5)
            // Well past the end of the animation: nothing goes on from the broken frame.
            repeat(60) { _ -> it.draw(pause = 5) }
            val pixels = it.draw()
            for (index in nodes.indices) {
                assertEquals(colour, pixels[8, 8 + 16 * index], "place $index stays on the last frame that could be decoded")
            }
            val errors = it.errors()
            assertEquals(listOf(TableError.UNREADABLE_ASSET), errors.map { error -> error.code }, "reported once: $errors")
        }
    }

    /** Every pixel darker than the page, as x and y. */
    private fun PixelMap.ink(): List<Pair<Int, Int>> = (0 until height).flatMap { y ->
        (0 until width).mapNotNull { x -> (x to y).takeIf { this[x, y].alpha > 0.5f && this[x, y].luminance() < 0.3f } }
    }

    /** Runs what it is given when it is told to, on the thread that draws, as a window's loop does. */
    private class Turns : CoroutineDispatcher() {
        private val waiting = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            waiting.trySend(block)
        }

        fun run() {
            while (true) (waiting.tryReceive().getOrNull() ?: return).run()
        }
    }

    private class Connection(private val initial: List<Mutation>) : HostConnection {
        val events = mutableListOf<HostEvent>()

        override fun init(onMutation: (Mutation) -> Unit) = initial.forEach(onMutation)

        override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
            events += event
            return 0
        }

        override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {}

        override fun shutdown() {}
    }

    /** The content drawn offscreen with one thread for its work, and a Host that only listens. */
    private class Stage(batch: List<Mutation>) {
        private val connection = Connection(
            listOf(
                Mutation.SetTheme(
                    Theme(
                        DesignSystem.Material3,
                        DesignSystem.Material3,
                        ColorScheme.Light,
                        adaptive = false,
                        fonts = TypeRole.entries.map { 0 },
                    ),
                ),
            ) + batch,
        )
        private val host = ComposeRustHost(connection)
        private val turns = Turns()
        private val scene: ImageComposeScene
        private var frame = 0L

        init {
            host.start()
            scene = ImageComposeScene(WIDTH, HEIGHT, Density(1f), coroutineContext = turns) { ComposeRustContent(host) }
        }

        /** Two frames, one to compose and one to draw it laid out, after [pause] ms of real time. */
        fun draw(pause: Int = 0): PixelMap {
            val until = TimeSource.Monotonic.markNow() + pause.milliseconds
            do turns.run() while (until.hasNotPassedNow())
            scene.render(frame)
            frame += FRAME_NANOS
            turns.run()
            val pixels = scene.render(frame).toComposeImageBitmap().toPixelMap()
            frame += FRAME_NANOS
            // What the renderer reported goes out with the next frame's batch.
            host.renderFrame(frame)
            return pixels
        }

        /** What the renderer reported about assets, leaving out what a platform says about itself. */
        fun errors(): List<HostEvent.ProtocolError> =
            connection.events.filterIsInstance<HostEvent.ProtocolError>().filter { "asset" in it.message }

        fun use(check: (Stage) -> Unit) = try {
            check(this)
        } finally {
            scene.close()
            host.shutdown()
        }
    }
}
