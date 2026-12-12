package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.WindowCaption
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ROOT = 1
private const val TOP = 2
private const val LABEL = 3

/**
 * A window with a unified toolbar: the strip the buttons sit in is 52 tall, and the same
 * window without a toolbar would have a 28 tall title bar.
 */
private val TOOLBAR_CAPTION = WindowCaption(height = 52.dp, buttonsWidth = 78.dp, plainHeight = 28.dp)

private fun label(id: Int, parent: Int, index: Int, value: String) = listOf(
    Mutation.Create(id, WidgetKind.Text),
    Mutation.SetProp(id, PropertyKind.Text, PropertyValue.Text(value)),
    Mutation.Insert(parent, id, index),
)

/** A page whose content is an HTML island: `Column { AbsoluteBox { Text } }`. */
private val ISLAND_PAGE =
    listOf(Mutation.Create(ROOT, WidgetKind.Column), Mutation.Create(TOP, WidgetKind.AbsoluteBox)) +
        label(LABEL, TOP, 0, "Hello") +
        listOf(Mutation.Insert(ROOT, TOP, 0))

/** A page that opens with a bar: `Column { TopAppBar { Text } }`. */
private val BAR_PAGE =
    listOf(Mutation.Create(ROOT, WidgetKind.Column), Mutation.Create(TOP, WidgetKind.TopAppBar)) +
        label(LABEL, TOP, 0, "Title") +
        listOf(Mutation.Insert(ROOT, TOP, 0))

/** A page that opens with a picture: `Column { Image }`. */
private val IMAGE_PAGE = listOf(
    Mutation.Create(ROOT, WidgetKind.Column),
    Mutation.Create(TOP, WidgetKind.Image),
    Mutation.Insert(ROOT, TOP, 0),
)

/**
 * Where a page whose content is an HTML island starts.
 *
 * A browser puts a page's content right under a plain title bar. A unified toolbar's
 * caption is roughly twice that, and starting the island below it left a blank band
 * between the window buttons and the page that the same HTML in a browser does not have.
 */
@OptIn(ExperimentalTestApi::class)
class IslandPageInsetTest {
    private val frames = FrameRequestSource()

    private fun topOf(batch: List<Mutation>, caption: WindowCaption, tag: Int) = run {
        var top = 0f
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalFrameRequests provides frames) {
                    ComposeRustContent(rememberComposeRustHost(FakeHostConnection(batch)), caption = caption)
                }
            }
            waitForIdle()
            top = onNodeWithTag(nodeTestTag(tag)).getBoundsInRoot().top.value
        }
        top
    }

    @Test
    fun fr19_10_an_island_page_is_inset_by_the_plain_title_bar() {
        val top = topOf(ISLAND_PAGE, TOOLBAR_CAPTION, TOP)
        assertEquals(
            28f,
            top,
            0.5f,
            "the island starts at $top rather than under the 28 tall plain title bar; " +
                "below the 52 tall toolbar caption it leaves a band a browser does not have",
        )
    }

    @Test
    fun fr19_10_an_island_page_under_full_size_starts_at_the_top() {
        val top = topOf(ISLAND_PAGE, TOOLBAR_CAPTION.copy(fullSize = true), TOP)
        assertEquals(0f, top, 0.5f, "a full size window asked for the content at the top, and the island starts at $top")
    }

    @Test
    fun fr19_10_a_bar_or_an_image_still_takes_the_caption() {
        val bar = topOf(BAR_PAGE, TOOLBAR_CAPTION, TOP)
        assertTrue(bar <= 0.5f, "the bar starts at $bar instead of covering the caption from the top")
        val image = topOf(IMAGE_PAGE, TOOLBAR_CAPTION, TOP)
        assertTrue(image <= 0.5f, "the picture starts at $image instead of running under the caption")
    }
}
