package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlin.math.abs
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.itemPlace
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.RenderNode
import dev.darkpyonix.composerust.ui.node.StackingAxis
import dev.darkpyonix.composerust.ui.node.stackingAxis
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

/**
 * How many items are asked for beyond the visible range on each side.
 *
 * The buffer lives here because the scroll position does: the Renderer is the side that
 * knows what is on screen and therefore how far ahead to read. The Host adds no buffer of
 * its own.
 */
const val LAZY_COLUMN_BUFFER: Int = 4

/** Height a not-yet-materialised slot stands at until a real item has been measured. */
private val ESTIMATED_ITEM_HEIGHT: Dp = 24.dp

/**
 * How many items this node holds: a lazy list's whole count, which its children are only a
 * window of, and the children of any other node.
 */
internal fun Node.itemCount(): Int =
    (property(PropertyKind.ItemCount) as? PropertyValue.Integer)?.value?.toInt() ?: children.size

/** The window of items to ask the Host for, given what is on screen. */
internal fun requestedRange(
    firstVisible: Int,
    visibleCount: Int,
    itemCount: Int,
    buffer: Int = LAZY_COLUMN_BUFFER,
): Pair<Int, Int> {
    if (itemCount <= 0 || visibleCount <= 0) return 0 to 0
    val start = (firstVisible - buffer).coerceIn(0, itemCount)
    val end = (firstVisible + visibleCount + buffer).coerceIn(start, itemCount)
    return start to (end - start)
}

/**
 * A windowed list.
 *
 * This is a real Compose `LazyColumn` over all `item_count` items, so the scrollbar and the
 * scroll distance match the whole list even though only a window of it exists as nodes.
 * Each child is drawn at the index the Host gave it with `item_index`; a slot with no child is
 * an empty `Spacer`, which is what fills the instant before the Host answers a scroll.
 *
 * Item identity comes from `item_key`, the string the Host puts on each `Box` wrapper, so an
 * item keeps its Compose state when the same range is materialised again.
 */
@Composable
internal fun HostLazyColumn(
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    state: LazyListState = rememberLazyListState(),
) {
    val itemCount = node.itemCount()
    val handlerId = node.handler(PropertyKind.OnRangeRequested)
    val sent = LazyItems(node, table)
    val focus = rememberLazyFocus(node.id, sent)
    // A slot outside the window has to stand as tall as a real item. A zero-height gap would
    // never fill the viewport, so Compose would measure all `item_count` slots and the list
    // would stop being windowed at all.
    var gapHeight by remember(node.id) { mutableStateOf(ESTIMATED_ITEM_HEIGHT) }

    // A scrolling list is a viewport, not a stack of items: told nothing about its height
    // it fills the height it is offered instead of shrinking to the window of items that
    // happens to be materialised. Without this a list beside a detail pane is as tall as
    // the few rows the Host has sent so far, and it can never grow, because the number of
    // rows it asks for is decided by how tall it already is.
    val sized =
        if (node.declaresOwnHeight(table)) modifier else Modifier.fillMaxHeight().then(modifier)

    HostScroll(node, table, remember(state) { state.scrollSurface(vertical = true) })

    // Under a bar that floats over the page the list ends lower by what the bar covers.
    val barReserve = LocalFloatingBarReserve.current
    // Each item carries the wheel gate, the one place inside the list's own scroll.
    val gate = Modifier.wheelGate(node, table)
    LazyColumn(
        modifier = sized.edgeWheel(node, table, state, vertical = true),
        state = state,
        contentPadding = PaddingValues(bottom = barReserve),
    ) {
        items(
            count = itemCount,
            key = sent::key,
        ) { index ->
            val childId = sent.child(index)
            if (childId == null) {
                Spacer(gate.fillMaxWidth().height(gapHeight))
            } else {
                RenderNode(childId, table, dispatcher, gate.reportsFocus(focus, sent.key(index)).itemPlace(node, index))
            }
        }
    }
    KeepLazyPlace(node.id, sent, { state.seenFirst() }, state::requestScrollToItem)

    val density = LocalDensity.current
    LaunchedEffect(state, density) {
        // Once a real item has been measured, the gaps match it and scrolling stays honest.
        snapshotFlow {
            state.layoutInfo.visibleItemsInfo.firstOrNull { item -> item.size > 0 }?.size ?: 0
        }
            .distinctUntilChanged()
            .collect { size -> if (size > 0) gapHeight = with(density) { size.toDp() } }
    }

    if (handlerId != null) {
        val shown by rememberUpdatedState(sent)
        LaunchedEffect(state, handlerId, itemCount, dispatcher) {
            snapshotFlow {
                val visible = state.layoutInfo.visibleItemsInfo
                // A window on screen whose items all measure nothing is kept as it is.
                // Such items take up none of the viewport, so the slots around them are
                // estimated ones again and the viewport lands somewhere else entirely;
                // answering that with another window moves it again, and the two windows
                // replace each other for as long as the list is on screen while nothing
                // is ever drawn. An item that measures nothing costs nothing, including
                // the request that would have followed it.
                if (
                    !shown.laidOut(visible, { it.index }, { it.key }) ||
                    windowDrawsNothing(visible, shown, { it.index }, { it.size })
                ) {
                    null
                } else {
                    val firstVisible = state.firstVisibleItemIndex
                    val (start, count) = requestedRange(
                        firstVisible = firstVisible,
                        // Only the slots that take up room are counted, for the same
                        // reason: a viewport full of items that measure nothing reports
                        // every one of them as visible and would ask for a window the
                        // size of the whole collection.
                        visibleCount = visible.count { it.size > 0 },
                        itemCount = itemCount,
                    )
                    LazyRequest(start, count, firstVisible, focus.index(shown))
                }
            }
                // Dropped before the comparison, so a frame that asks for nothing does not
                // make the next frame's identical range look like a change.
                .filterNotNull()
                // A scroll that stays inside the window costs no boundary call (section 5.1).
                .distinctUntilChanged()
                .collect { dispatcher.dispatchRange(node.id, handlerId, it) }
        }
    }
}

/**
 * True when the items the Host has materialised are on screen and none of them takes up
 * any room.
 *
 * A window that has scrolled off the screen is not a window of empty items, and the list
 * still has to ask for the one it has scrolled to.
 *
 * Lists and grids describe a visible slot with types that share nothing, so the caller says
 * how to read its [index] and its [extent] along the scroll.
 */
internal fun <T> windowDrawsNothing(
    visible: List<T>,
    items: LazyItems,
    index: (T) -> Int,
    extent: (T) -> Int,
): Boolean {
    val onScreen = visible.filter { item -> items.child(index(item)) != null }
    return onScreen.isNotEmpty() && onScreen.none { item -> extent(item) > 0 }
}

/**
 * True when the Host gave this node a height of its own, which then decides the viewport.
 *
 * A `Weight` counts only under a parent that stacks its children vertically, where the
 * weight is a share of the height and the parent has therefore already fixed it. Under a
 * Row the same weight is a share of the width and says nothing about the height, so a list
 * pane beside a detail pane still has to fill the height the Row offers it.
 */
internal fun Node.declaresOwnHeight(table: NodeTable): Boolean = modifiers.any { value ->
    value is ProtocolModifier.Height ||
        value is ProtocolModifier.Size ||
        value is ProtocolModifier.FillMaxHeight ||
        ((value is ProtocolModifier.Weight || value is ProtocolModifier.WeightUnfilled) && table.stacksVertically(parentId))
}

/** True when the node hosting a child stacks its children top to bottom. */
private fun NodeTable.stacksVertically(nodeId: Int): Boolean =
    stackingAxis(nodeId) == StackingAxis.Vertical

/**
 * The items of a lazy list the Host has sent, by their index in the whole list.
 *
 * They are a run of items and, while the keyboard focus is outside that run, the one item it
 * is in. Read in composition, so a batch that moves an item composes the list again.
 */
internal class LazyItems(node: Node, table: NodeTable) {
    private val children = HashMap<Int, Int>()
    private val keys = HashMap<Int, String>()
    private val places = HashMap<Any, Int>()

    init {
        // A list that declares no count is whole: its children are its items, in order.
        val whole = node.property(PropertyKind.ItemCount) == null
        node.children.forEachIndexed { position, childId ->
            val item = table.node(childId)
            val index =
                if (whole) position
                else (item?.property(PropertyKind.ItemIndex) as? PropertyValue.Integer)?.value?.toInt()
            if (index != null) {
                val key = item?.text(PropertyKind.ItemKey).orEmpty().ifEmpty { "compose-item-$index" }
                children[index] = childId
                keys[index] = key
                places[key] = index
            }
        }
    }

    /** The node of the item at [index], or null for a slot the Host has not sent. */
    fun child(index: Int): Int? = children[index]

    /** The Compose key of the slot at [index]: the Host's `item_key` when it has one. */
    fun key(index: Int): Any = keys[index] ?: "compose-gap-$index"

    /** Where the item with [key] is, or null when it is not here. */
    fun indexOf(key: Any): Int? = places[key]

    /** The indices of the items here nearest to [index]: those after it first, then those before. */
    fun around(index: Int): List<Int> {
        val (after, before) = keys.keys.filter { it != index }.partition { it > index }
        return after.sorted() + before.sortedDescending()
    }

    /**
     * Whether what is [visible] was laid out from these items. After a batch that moved items
     * the last layout still counts in the old order, and a request made from it would name
     * other items than the ones in view.
     */
    fun <T> laidOut(visible: List<T>, index: (T) -> Int, key: (T) -> Any): Boolean =
        visible.all { slot -> key(index(slot)) == key(slot) }
}

/** What `RangeRequested` carries for the focus when no item of the list has it. */
internal const val NO_FOCUSED_ITEM: Int = -1

/** What a lazy list asks the Host for: a run of items, the first in view and the focused one. */
internal data class LazyRequest(val start: Int, val count: Int, val firstVisible: Int, val focused: Int)

internal fun EventDispatcher.dispatchRange(nodeId: Int, handlerId: Long, request: LazyRequest) {
    if (request.count <= 0) return
    dispatch(
        HostEvent.RangeRequested(
            nodeId,
            handlerId,
            request.start,
            request.count,
            request.firstVisible,
            request.focused,
        ),
    )
}

/** Which item of a lazy list the keyboard focus is in, by its key: its index can change. */
internal class LazyFocus {
    var key by mutableStateOf<Any?>(null)

    fun index(items: LazyItems): Int = key?.let(items::indexOf) ?: NO_FOCUSED_ITEM
}

@Composable
internal fun rememberLazyFocus(nodeId: Int, items: LazyItems): LazyFocus {
    val focus = remember(nodeId) { LazyFocus() }
    // An item that left the data took the focus with it, and does not have it when it returns.
    SideEffect { focus.key?.let { if (items.indexOf(it) == null) focus.key = null } }
    return focus
}

/**
 * Tells [focus] when the item with [key] gets the focus, or anything inside it does. Compose
 * keeps a focused item composed out of sight by itself, but only while the Host still sends it.
 */
internal fun Modifier.reportsFocus(focus: LazyFocus, key: Any): Modifier =
    this then ReportsFocusElement(focus, key)

/** Compared by value, so an item whose key stayed is not composed again when the list is. */
private data class ReportsFocusElement(
    val focus: LazyFocus,
    val key: Any,
) : ModifierNodeElement<ReportsFocusNode>() {
    override fun create() = ReportsFocusNode(focus, key)

    override fun update(node: ReportsFocusNode) {
        node.focus = focus
        node.key = key
    }
}

private class ReportsFocusNode(
    var focus: LazyFocus,
    var key: Any,
) : Modifier.Node(), FocusEventModifierNode {
    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.hasFocus) {
            focus.key = key
        } else if (focus.key == key) {
            focus.key = null
        }
    }
}

/** The first slot in view as it was last laid out, and how far it is scrolled past the edge. */
internal class SeenSlot(val index: Int, val key: Any, val offset: Int)

/** Null before the first layout, and while a move has been asked for that is not laid out yet. */
internal fun LazyListState.seenFirst(): SeenSlot? {
    val first = firstVisibleItemIndex
    val slot = layoutInfo.visibleItemsInfo.firstOrNull { it.index == first } ?: return null
    return SeenSlot(first, slot.key, firstVisibleItemScrollOffset)
}

/**
 * How far Compose itself finds the first visible item again after items were put before it or
 * taken away. Its lists look up at least this many indices on either side by key.
 */
private const val COMPOSE_KEY_REACH = 100

/**
 * Leaves the first item in view, and its offset, where they are when a batch gives it another
 * index.
 *
 * Compose does this by key for an item that moved a little, and leaving that to it lets a
 * running fling go on. Further than that it would stay at the old index, so it is moved here,
 * after the batch is composed and before it is laid out: no frame is drawn at the old place.
 * An item that is gone hands its place to the nearest one that was sent with it.
 */
@Composable
internal fun KeepLazyPlace(
    nodeId: Int,
    items: LazyItems,
    seenFirst: () -> SeenSlot?,
    scrollTo: (index: Int, offset: Int) -> Unit,
) {
    val last = remember(nodeId) { arrayOf(items) }
    SideEffect {
        val before = last[0]
        last[0] = items
        val seen = if (before === items) null else seenFirst()
        // At the first item a list shows what is put before it, as Compose has it.
        if (seen == null || seen.index == 0) return@SideEffect
        // The slot in view was still empty, so there is no item to keep.
        if (before.child(seen.index) == null || before.key(seen.index) != seen.key) return@SideEffect
        val now = items.indexOf(seen.key)
        if (now != null) {
            if (abs(now - seen.index) > COMPOSE_KEY_REACH) scrollTo(now, seen.offset)
            return@SideEffect
        }
        val nearest = before.around(seen.index).firstNotNullOfOrNull { items.indexOf(before.key(it)) }
        if (nearest != null && nearest != seen.index) scrollTo(nearest, 0)
    }
}
