package dev.darkpyonix.composerust.test

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import dev.darkpyonix.composerust.foundation.NO_FOCUSED_ITEM
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ScrollWire
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.tooling.HostResponse
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val COLUMN = 1
private const val LIST = 2
private const val OTHER_FIELD = 3
private const val RANGE_HANDLER = 91L
private const val TEXT_HANDLER = 92L
private const val VIEWPORT = 300

/** Taller and wider than the estimate a slot stands at before its item is known. */
private const val EXTENT = 60

/** The item whose content is a text field. */
private const val FIELD_KEY = 3

/** What is put before the others starts here, so no key is used twice. */
private const val NEW_KEYS = 5_000

/**
 * A lazy list's Host: it sends the window it is asked for and the focused item, keeps the node
 * of an item that stays, and moves the window with the first visible item when items come or
 * go before it.
 */
private class PlaceHost(val widget: WidgetKind, count: Int) {
    var keys: List<Int> = (0 until count).toList()
        private set
    private var asked = HostEvent.RangeRequested(LIST, RANGE_HANDLER, 0, 0, 0, NO_FOCUSED_ITEM)
    private val boxes = LinkedHashMap<Int, Int>()
    private var nextNode = 100

    val requests = mutableListOf<HostEvent.RangeRequested>()
    val texts = mutableListOf<String>()

    val connection = FakeHostConnection(
        buildList {
            add(Mutation.Create(COLUMN, WidgetKind.Column))
            add(Mutation.Create(LIST, widget))
            add(Mutation.SetModifier(LIST, 0, ProtocolModifier.Size(VIEWPORT.toFloat(), VIEWPORT.toFloat())))
            add(Mutation.SetProp(LIST, PropertyKind.ItemCount, PropertyValue.Integer(count.toLong())))
            add(Mutation.SetProp(LIST, PropertyKind.OnRangeRequested, PropertyValue.Integer(RANGE_HANDLER)))
            if (widget == WidgetKind.LazyGrid) {
                add(Mutation.SetProp(LIST, PropertyKind.Columns, PropertyValue.Integer(4)))
            }
            add(Mutation.Insert(COLUMN, LIST, 0))
            add(Mutation.Create(OTHER_FIELD, WidgetKind.TextField))
            add(Mutation.Insert(COLUMN, OTHER_FIELD, 1))
            add(Mutation.Insert(0, COLUMN, 0))
        },
    )

    init {
        connection.respondWith { event ->
            when (event) {
                is HostEvent.RangeRequested -> {
                    requests += event
                    asked = event
                    HostResponse(compose())
                }
                is HostEvent.TextChanged -> {
                    texts += event.text
                    HostResponse()
                }
                else -> HostResponse()
            }
        }
    }

    /** The tag of the item with [key], while the Host keeps it. */
    fun tag(key: Int): String = nodeTestTag(assertNotNull(boxes[key], "item $key is not composed"))

    fun fieldTag(): String = nodeTestTag(assertNotNull(boxes[FIELD_KEY]) + 1)

    val composed: Set<Int> get() = boxes.keys

    /** The batch that makes the items [now]. */
    fun become(now: List<Int>): List<Mutation> {
        val first = asked.firstVisible
        val by = if (first == 0) 0 else now.indexOf(keys[first]) - first
        val focused = if (asked.focused == NO_FOCUSED_ITEM) NO_FOCUSED_ITEM else now.indexOf(keys[asked.focused])
        keys = now
        asked = asked.copy(start = asked.start + by, firstVisible = first + by, focused = focused)
        return listOf(
            Mutation.SetProp(LIST, PropertyKind.ItemCount, PropertyValue.Integer(now.size.toLong())),
        ) + compose()
    }

    private fun compose(): List<Mutation> = buildList {
        val run = asked.start until minOf(asked.start + asked.count, keys.size)
        val wanted = (run + listOf(asked.focused).filter { it >= 0 }).distinct().sorted()
        val stay = wanted.map { keys[it] }.toSet()
        boxes.entries.filter { it.key !in stay }.forEach { (key, box) ->
            add(Mutation.Remove(box))
            boxes.remove(key)
        }
        wanted.forEachIndexed { position, index ->
            val key = keys[index]
            val known = boxes[key]
            val box = known ?: nextNode.also { nextNode += 2 }
            if (known == null) {
                boxes[key] = box
                add(Mutation.Create(box, WidgetKind.Box))
                add(Mutation.SetProp(box, PropertyKind.ItemKey, PropertyValue.Text("key-$key")))
                add(Mutation.SetModifier(box, 0, ProtocolModifier.Size(50f, EXTENT.toFloat())))
                if (widget == WidgetKind.LazyRow) {
                    add(Mutation.SetModifier(box, 0, ProtocolModifier.Size(EXTENT.toFloat(), 50f)))
                }
                if (key == FIELD_KEY) {
                    add(Mutation.Create(box + 1, WidgetKind.TextField))
                    add(Mutation.SetProp(box + 1, PropertyKind.OnValueChange, PropertyValue.Integer(TEXT_HANDLER)))
                } else {
                    add(Mutation.Create(box + 1, WidgetKind.Text))
                    add(Mutation.SetProp(box + 1, PropertyKind.Text, PropertyValue.Text("item $key")))
                }
                add(Mutation.Insert(box, box + 1, 0))
            }
            add(Mutation.SetProp(box, PropertyKind.ItemIndex, PropertyValue.Integer(index.toLong())))
            if (known == null) add(Mutation.Insert(LIST, box, position))
        }
    }
}

/**
 * Where a lazy list stands when items come or go before the ones in view, and what happens to
 * the item with the keyboard focus when it is scrolled away.
 */
@OptIn(ExperimentalTestApi::class)
class LazyPlaceTest {
    private lateinit var shown: ComposeRustHost

    private fun ComposeUiTest.show(host: PlaceHost) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                shown = rememberComposeRustHost(host.connection)
                ComposeRustContent(shown)
            }
        }
        waitForIdle()
    }

    private fun send(host: PlaceHost, batch: List<Mutation>) {
        host.connection.scheduleFrame(batch)
        shown.renderFrame(0L)
    }

    private fun ComposeUiTest.scrollTo(host: PlaceHost, item: Int, offset: Double) {
        val row = host.widget == WidgetKind.LazyRow
        val flags = if (row) ScrollWire.TO_X else ScrollWire.TO_Y
        runOnIdle {
            send(host, listOf(Mutation.ScrollTo(LIST, item, flags, if (row) offset else 0.0, if (row) 0.0 else offset)))
        }
        waitForIdle()
    }

    /** Where each of [keys] starts along the scroll. */
    private fun ComposeUiTest.places(host: PlaceHost, keys: List<Int>): List<Float> = keys.map { key ->
        val bounds = onNodeWithTag(host.tag(key)).getUnclippedBoundsInRoot()
        (if (host.widget == WidgetKind.LazyRow) bounds.left else bounds.top).value
    }

    @Test
    fun fr8_items_put_before_the_window_keep_the_place() {
        for (widget in listOf(WidgetKind.LazyColumn, WidgetKind.LazyRow, WidgetKind.LazyGrid)) {
            runComposeUiTest {
                val host = PlaceHost(widget, 1_000)
                show(host)
                scrollTo(host, 500, 30.0)
                // The items that fill the viewport, from the one cut off at its start.
                val lines = VIEWPORT / EXTENT + 1
                val inView = (500 until 500 + lines * if (widget == WidgetKind.LazyGrid) 4 else 1).toList()
                val before = places(host, inView)
                assertEquals(-30f, before.first(), "$widget")
                val original = host.keys

                mainClock.autoAdvance = false
                for (items in listOf((NEW_KEYS until NEW_KEYS + 200).toList() + original, original)) {
                    runOnUiThread { send(host, host.become(items)) }
                    // Every item in view is where it was in each frame, so none showed a gap.
                    repeat(6) { frame ->
                        mainClock.advanceTimeByFrame()
                        assertEquals(before, places(host, inView), "$widget, ${items.size} items, frame $frame")
                    }
                    val asked = host.requests.last()
                    assertEquals(items.indexOf(500), asked.firstVisible, "$widget, ${items.size} items")
                    assertTrue(asked.start < asked.firstVisible, "$widget reads ahead of $asked")
                }
            }
        }
    }

    /** A few items are found again by Compose itself, and the window follows them. */
    @Test
    fun fr8_a_few_items_put_before_the_window_keep_the_place() = runComposeUiTest {
        val host = PlaceHost(WidgetKind.LazyColumn, 1_000)
        show(host)
        scrollTo(host, 500, 30.0)
        val inView = (500..503).toList()
        val before = places(host, inView)
        runOnIdle { send(host, host.become((NEW_KEYS until NEW_KEYS + 3).toList() + host.keys)) }
        waitForIdle()
        assertEquals(before, places(host, inView))
        assertEquals(503, host.requests.last().firstVisible)
    }

    @Test
    fun fr8_a_list_at_its_first_item_follows_compose() = runComposeUiTest {
        val host = PlaceHost(WidgetKind.LazyColumn, 1_000)
        show(host)
        runOnIdle { send(host, host.become((NEW_KEYS until NEW_KEYS + 200).toList() + host.keys)) }
        waitForIdle()
        assertEquals(listOf(0f, EXTENT.toFloat()), places(host, listOf(NEW_KEYS, NEW_KEYS + 1)))
        assertEquals(0, host.requests.last().firstVisible)
    }

    @Test
    fun fr8_a_focused_item_stays_while_out_of_sight() = runComposeUiTest {
        val host = PlaceHost(WidgetKind.LazyColumn, 1_000)
        show(host)
        val field = host.fieldTag()
        onNodeWithTag(field).performClick()
        waitForIdle()
        assertEquals(FIELD_KEY, host.requests.last().focused)

        scrollTo(host, 999, 0.0)
        val away = host.requests.last()
        assertTrue(away.start > 900, "scrolled to the end: $away")
        assertEquals(FIELD_KEY, away.focused)
        assertEquals(away.count + 1, host.composed.size, "the window and the focused item")
        assertEquals(field, host.fieldTag(), "the same node")
        onNodeWithTag(field).assertIsFocused()

        onNodeWithTag(field).performTextInput("hello")
        waitForIdle()
        val text = onNodeWithTag(field).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)
        assertEquals("hello", text?.text)
        assertEquals("hello", host.texts.last(), "the Host hears it")

        // Typing scrolled the list back to the caret, where the item is in the window anyway.
        scrollTo(host, 999, 0.0)
        assertTrue(FIELD_KEY in host.composed, "the item stays when it is scrolled away again")
        onNodeWithTag(nodeTestTag(OTHER_FIELD)).performClick()
        waitForIdle()
        val left = host.requests.last()
        assertTrue(left.start > 900, "the list stands at its end: $left")
        assertEquals(NO_FOCUSED_ITEM, left.focused)
        assertTrue(FIELD_KEY !in host.composed, "the item is let go")
        assertEquals(left.count, host.composed.size)
        assertNull(shown.table.node(LIST)!!.children.firstOrNull { nodeTestTag(it + 1) == field })
    }
}
