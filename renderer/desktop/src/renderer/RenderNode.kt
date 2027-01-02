package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.layout.LayoutCoordinates
import dev.darkpyonix.composerust.foundation.wheelGate
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import dev.darkpyonix.composerust.ui.HitArea
import dev.darkpyonix.composerust.ui.minimumHitArea
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.protocol.Snap
import kotlin.math.abs
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import dev.darkpyonix.composerust.foundation.HostScroll
import dev.darkpyonix.composerust.foundation.LocalAppBackdrop
import dev.darkpyonix.composerust.foundation.LocalFloatingBarReserve
import dev.darkpyonix.composerust.foundation.LocalInWeightedRow
import androidx.compose.foundation.layout.padding
import dev.darkpyonix.composerust.foundation.BackdropSource
import dev.darkpyonix.composerust.foundation.recordsBackdrop
import dev.darkpyonix.composerust.foundation.rememberBackdropSource
import dev.darkpyonix.composerust.foundation.hostCursor
import dev.darkpyonix.composerust.foundation.BoxTextInput
import dev.darkpyonix.composerust.foundation.boxTextInputHook
import dev.darkpyonix.composerust.foundation.platformBoxTextInput
import dev.darkpyonix.composerust.foundation.textInputCaret
import dev.darkpyonix.composerust.foundation.OffsetScrollSurface
import dev.darkpyonix.composerust.foundation.axis
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutIdParentData
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.runtime.LocalWindowNodeId
import dev.darkpyonix.composerust.runtime.LocalWindowSizeClass
import dev.darkpyonix.composerust.runtime.WindowDropTargets
import dev.darkpyonix.composerust.runtime.tearOff
import dev.darkpyonix.composerust.runtime.LocalZoom
import dev.darkpyonix.composerust.runtime.islandDensity
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.design.ContainerRole
import dev.darkpyonix.composerust.foundation.buttonLook
import dev.darkpyonix.composerust.foundation.containerShape
import dev.darkpyonix.composerust.foundation.openingRole
import dev.darkpyonix.composerust.protocol.SemanticsRole
import dev.darkpyonix.composerust.ui.accessibility
import dev.darkpyonix.composerust.ui.activeOptionName
import dev.darkpyonix.composerust.ui.declaredSemanticsRole
import dev.darkpyonix.composerust.foundation.behindModal
import dev.darkpyonix.composerust.ui.offersFocusAction
import dev.darkpyonix.composerust.ui.NodePress
import dev.darkpyonix.composerust.ui.NodeSurface
import dev.darkpyonix.composerust.design.ToggleRole
import dev.darkpyonix.composerust.design.LocalDesignTheme
import dev.darkpyonix.composerust.design.LocalGlassDepth
import dev.darkpyonix.composerust.design.SurfaceMaterial
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.foundation.FloatingActionArea
import dev.darkpyonix.composerust.foundation.HostBadge
import dev.darkpyonix.composerust.foundation.HostButton
import dev.darkpyonix.composerust.foundation.HostChip
import dev.darkpyonix.composerust.foundation.RadioGroupOrLayout
import dev.darkpyonix.composerust.foundation.HostCodeEditor
import dev.darkpyonix.composerust.foundation.HostFloatingAction
import dev.darkpyonix.composerust.foundation.HostLazyGrid
import dev.darkpyonix.composerust.foundation.HostRichText
import dev.darkpyonix.composerust.foundation.HostScaffold
import dev.darkpyonix.composerust.foundation.HostContainerColumn
import dev.darkpyonix.composerust.foundation.HostDialog
import dev.darkpyonix.composerust.foundation.HostDivider
import dev.darkpyonix.composerust.foundation.HostProgressIndicator
import dev.darkpyonix.composerust.foundation.HostSlider
import dev.darkpyonix.composerust.foundation.HostMediaPlayer
import dev.darkpyonix.composerust.foundation.HostSplitPane
import dev.darkpyonix.composerust.foundation.HostToggle
import dev.darkpyonix.composerust.foundation.HostCanvas
import dev.darkpyonix.composerust.foundation.HostDatePicker
import dev.darkpyonix.composerust.foundation.HostDropdown
import dev.darkpyonix.composerust.foundation.HostIcon
import dev.darkpyonix.composerust.foundation.HostImage
import dev.darkpyonix.composerust.foundation.HostTimePicker
import dev.darkpyonix.composerust.foundation.HostLazyColumn
import dev.darkpyonix.composerust.foundation.HostLazyRow
import dev.darkpyonix.composerust.foundation.NO_FOCUSED_ITEM
import dev.darkpyonix.composerust.foundation.HostMenu
import dev.darkpyonix.composerust.foundation.HostPopover
import dev.darkpyonix.composerust.foundation.HostNativeView
import dev.darkpyonix.composerust.foundation.LocalMenuKeyboard
import dev.darkpyonix.composerust.foundation.HostNavigation
import dev.darkpyonix.composerust.foundation.HostNavigationItem
import dev.darkpyonix.composerust.foundation.HostSheet
import dev.darkpyonix.composerust.foundation.HostTabs
import dev.darkpyonix.composerust.foundation.HostTooltip
import dev.darkpyonix.composerust.foundation.HostTopAppBar
import dev.darkpyonix.composerust.foundation.HostTextField
import dev.darkpyonix.composerust.foundation.SelectableRegion
import dev.darkpyonix.composerust.foundation.Unselectable
import dev.darkpyonix.composerust.foundation.UserSelectArea
import dev.darkpyonix.composerust.foundation.hostKeyEvents
import dev.darkpyonix.composerust.foundation.edgeWheel
import dev.darkpyonix.composerust.foundation.hostNestedScroll
import dev.darkpyonix.composerust.foundation.hostPointerEvents
import dev.darkpyonix.composerust.foundation.subscribesToNestedScroll
import dev.darkpyonix.composerust.foundation.subscribesToPointer
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.floatProp
import dev.darkpyonix.composerust.ui.flowHorizontalArrangement
import dev.darkpyonix.composerust.ui.flowItemVerticalAlignment
import dev.darkpyonix.composerust.ui.flowMaxItemsInEachRow
import dev.darkpyonix.composerust.ui.flowVerticalArrangement
import dev.darkpyonix.composerust.ui.boxAlignment
import dev.darkpyonix.composerust.ui.role
import dev.darkpyonix.composerust.ui.horizontalAlignment
import dev.darkpyonix.composerust.ui.horizontalArrangement
import dev.darkpyonix.composerust.ui.maxLines
import dev.darkpyonix.composerust.ui.overflow
import dev.darkpyonix.composerust.ui.paintColor
import dev.darkpyonix.composerust.ui.paintProp
import dev.darkpyonix.composerust.ui.textStyle
import dev.darkpyonix.composerust.ui.motionFinishedListener
import dev.darkpyonix.composerust.ui.placed
import dev.darkpyonix.composerust.ui.placementCount
import dev.darkpyonix.composerust.ui.toComposeModifier
import dev.darkpyonix.composerust.ui.verticalAlignment
import dev.darkpyonix.composerust.ui.verticalArrangement
import dev.darkpyonix.composerust.ui.weightOf
import java.lang.System

/**
 * Counts recompositions of interpreted nodes, so a test can assert that changing one node
 * does not recompose its siblings. Set only by tests.
 */
internal object RenderNodeObserver {
    var onCompose: ((Int) -> Unit)? = null

    /**
     * Told a node's id the first time something reads one of its properties or modifier
     * slots after that property or slot was given a new value: once per write that a reader
     * picked up. A value that is drawn, placed or measured is read in the scope that uses it
     * (the text inside the node, the placement of an offset), not by [RenderNode], so this
     * counts the node being updated where [onCompose] would not. Set only by tests; while
     * it is null a write records nothing.
     */
    var onUpdate: ((Int) -> Unit)? = null

    /**
     * Counts measurements of a box that places its children where the Host put them, so a
     * test can assert that redrawing a node, moving it through a layer or animating it does
     * not measure it again. Set only by tests.
     */
    var onMeasure: ((Int) -> Unit)? = null

    /**
     * Told the node and the chain each time a node's modifier chain is built, so a test can
     * assert that a value changing every frame does not build the chain again, and can look
     * at what the chain holds (whether a node that draws nothing was given a layer). Set
     * only by tests; null adds nothing to any chain.
     */
    var onModifierChain: ((Int, Modifier) -> Unit)? = null

    /**
     * Told the node each time its drawing code runs: once per run of the outermost drawing
     * place of the node's chain, including a run caused by a parent layer being recorded
     * again while the node's own cache is still good. Set only by tests; null adds nothing
     * to any chain, so a production chain carries no counter.
     */
    var onDraw: ((Int) -> Unit)? = null

    /**
     * Told the node each time one of the `drawWithCache` blocks in its chain builds its
     * cache again, which is how a cache thrown away every frame shows up. Set only by tests.
     */
    var onBuildDrawCache: ((Int) -> Unit)? = null

    /**
     * Told the node and its coordinates when the node is placed, so a test can find where a
     * node is drawn without a test tag, which a shipped renderer does not carry. The
     * coordinates stay valid while the node lives and answer for its current place and
     * layers when asked. Set only by tests; null adds nothing to any chain.
     */
    var onPlaced: ((Int, LayoutCoordinates) -> Unit)? = null
}

/** The containers whose `OnClick` makes them buttons. */
internal val CLICKABLE_CONTAINERS = setOf(
    WidgetKind.Column,
    WidgetKind.Row,
    WidgetKind.Box,
    WidgetKind.Card,
    WidgetKind.Surface,
    WidgetKind.ScrollColumn,
    WidgetKind.ScrollRow,
)

/**
 * The surface this node's widget is drawn on, or null for one whose modifiers draw all of it.
 * The node's chain keeps to it, so what the application draws and what a press lays over it
 * have the outline the widget has.
 */
@Composable
private fun Node.widgetSurface(theme: ResolvedTheme): NodeSurface? = when (widget) {
    WidgetKind.Card -> NodeSurface(containerShape(theme.rules.container(ContainerRole.Card, theme).shape, theme))
    WidgetKind.Surface -> NodeSurface(containerShape(theme.rules.container(ContainerRole.Surface, theme).shape, theme))
    WidgetKind.Button -> {
        val look = buttonLook(theme)
        NodeSurface(containerShape(look.shape, theme), ink = look.content)
    }
    // A bare field is drawn by the box it is in, and a wheel by its rows.
    WidgetKind.Dropdown -> openingRole(theme)?.takeIf { !flag(PropertyKind.Bare, default = false) }
        ?.let { NodeSurface(containerShape(theme.rules.container(it, theme).shape, theme)) }
    WidgetKind.NavigationItem -> {
        val style = theme.rules.navigation(LocalWindowSizeClass.current, theme)
        NodeSurface(containerShape(style.indicatorShape, theme), ink = style.content)
    }
    WidgetKind.Chip -> NodeSurface(containerShape(theme.rules.chip(theme).shape, theme), drawsPress = false)
    WidgetKind.FloatingAction -> NodeSurface(
        containerShape(theme.rules.floatingAction(LocalWindowSizeClass.current, theme).shape, theme),
        drawsPress = false,
    )
    else -> null
}

/** Every slot's value, read so that a change of any of them is observed. */
private fun Node.liveModifiers(): List<dev.darkpyonix.composerust.protocol.Modifier> =
    List(modifiers.size) { modifiers.live(it) }

/** The widgets that draw something of their own, whatever their modifiers. */
private val DRAWING_WIDGETS = setOf(WidgetKind.Text, WidgetKind.Image, WidgetKind.Icon, WidgetKind.Canvas)

/**
 * Whether the node draws anything of its own: text, a picture, or a background, border,
 * shadow, overlay or lift of its modifiers. Only such a node is given a layer, so that what
 * changes in it is recorded again alone; a node that only lays out has nothing to record.
 */
private fun Node.draws(): Boolean = widget in DRAWING_WIDGETS || modifiers.any {
    it is dev.darkpyonix.composerust.protocol.Modifier.Background ||
        it is dev.darkpyonix.composerust.protocol.Modifier.Border ||
        it is dev.darkpyonix.composerust.protocol.Modifier.BorderEach ||
        it is dev.darkpyonix.composerust.protocol.Modifier.Shadow ||
        it is dev.darkpyonix.composerust.protocol.Modifier.BackgroundBrush ||
        it is dev.darkpyonix.composerust.protocol.Modifier.Overlay ||
        it is dev.darkpyonix.composerust.protocol.Modifier.Elevation
}

/** What a layer of a node's own changes: nothing. One object, so every layer element is equal. */
private val OWN_LAYER: GraphicsLayerScope.() -> Unit = {}

/**
 * The layer a node that draws records its drawing in, and, when a test counts drawing,
 * the counter that runs each time the layer is recorded.
 */
private fun ownLayer(nodeId: Int): Modifier {
    val layer = Modifier.graphicsLayer(OWN_LAYER)
    if (RenderNodeObserver.onDraw == null) return layer
    return layer.then(DrawCounterElement(nodeId))
}

/** Tells the observer each time the node's drawing runs. Only in a chain built while a test counts. */
private data class DrawCounterElement(val nodeId: Int) : ModifierNodeElement<DrawCounterNode>() {
    override fun create() = DrawCounterNode(nodeId)

    override fun update(node: DrawCounterNode) {
        node.nodeId = nodeId
    }
}

private class DrawCounterNode(var nodeId: Int) : Modifier.Node(), DrawModifierNode {
    override fun ContentDrawScope.draw() {
        RenderNodeObserver.onDraw?.invoke(nodeId)
        drawContent()
    }
}

/**
 * The test tag an interpreted node carries while [NodeTestTags] is on, so tests can address
 * nodes by Host node id.
 */
fun nodeTestTag(nodeId: Int): String = "compose-node-$nodeId"

/**
 * Whether every Host node carries [nodeTestTag], and the parts of a widget their own tags.
 *
 * Off in a shipped renderer. A test tag makes the node it is on a semantics node, so tagging
 * every node made the accessibility tree, and the work of describing it, grow with every
 * node on the screen rather than with what a reader can use. A test run turns it on, and so
 * can an iOS application whose UI tests find elements by `accessibilityIdentifier`, which is
 * where Compose puts a test tag there: `DXC_NODE_TEST_TAGS=1` in the environment, or the
 * system property of the same name set to `1`. Read once, when the renderer first needs it.
 */
object NodeTestTags {
    private const val SETTING = "DXC_NODE_TEST_TAGS"

    var enabled: Boolean = System.getenv(SETTING) == "1" || System.getProperty(SETTING) == "1"
        internal set
}

/** [tag] as a test tag while [NodeTestTags] is on; nothing otherwise. */
fun Modifier.hostTestTag(tag: String): Modifier = if (NodeTestTags.enabled) testTag(tag) else this

/** Where a test is told a node's coordinates, while it asks; nothing otherwise. */
private fun Modifier.placedObserver(nodeId: Int): Modifier {
    val observer = RenderNodeObserver.onPlaced ?: return this
    return onPlaced { coordinates -> observer(nodeId, coordinates) }
}

/**
 * The widgets whose content is drawn in a window of its own over the page. One that carries
 * the modal bit is modal through that window and the overlay stack, never as a node of the
 * page.
 */
private val OVERLAY_KINDS = setOf(WidgetKind.Dialog, WidgetKind.Sheet, WidgetKind.Popover, WidgetKind.Menu)

/**
 * Interprets one node of the table into real Compose widgets.
 *
 * Only the node's own state is read here, so a `SetProp` on a sibling cannot invalidate this
 * composable.
 *
 * `parentModifier` carries what only the parent layout can express, which today is the
 * `Weight` modifier: weight is parent data of a `Column` or `Row` scope and cannot be
 * produced by a modifier chain built outside that scope.
 */
@Composable
fun RenderNode(
    nodeId: Int,
    table: NodeTable,
    dispatcher: EventDispatcher,
    parentModifier: Modifier = Modifier,
) {
    val node = table.node(nodeId) ?: return
    // Observation point for the recomposition test; null in production.
    RenderNodeObserver.onCompose?.let { observer -> SideEffect { observer(nodeId) } }
    val theme = LocalDesignTheme.current
    val measured = if (LayoutProfile.enabled) parentModifier.then(LayoutProfile.modifier(node.widget.name)) else parentModifier
    // Outermost of all: a node beside the path down to the modal on top leaves the
    // accessibility tree with everything under it. A node with the modal bit holds Tab and
    // Shift+Tab inside itself. An overlay with the bit is modal through its own window
    // instead, so it is not recorded here.
    val modalStack = dev.darkpyonix.composerust.foundation.LocalOverlayFocusStack.current
    val behind = modalStack.isBesideInTreeModal(nodeId, node.parentId)
    val holdsFocus = if (node.widget in OVERLAY_KINDS) {
        Modifier
    } else {
        dev.darkpyonix.composerust.foundation.inTreeModal(node, table)
    }
    // A popover's material is what its floating box is made of, and the popover draws it
    // in that box's own corner. Left in the chain it would be drawn a second time, square.
    //
    // A button's four-sided padding is the room between its edge and its label, which the
    // button lays out itself. Left in the chain it would be added round the button as well.
    //
    // A list made here no longer lines up with the node's slots, so it is made of the slots'
    // values, read so that any change builds the chain again.
    val ownModifiers: List<dev.darkpyonix.composerust.protocol.Modifier> =
        if (node.widget == WidgetKind.Popover) {
            node.liveModifiers().filterNot { it is dev.darkpyonix.composerust.protocol.Modifier.Material }
        } else if (node.widget == WidgetKind.Button) {
            node.liveModifiers().filterNot { it is dev.darkpyonix.composerust.protocol.Modifier.PaddingEach }
        } else {
            node.modifiers
        }
    val ownSlots = if (ownModifiers === node.modifiers) node.modifiers else null
    val madeHere: Any? = if (ownSlots == null) ownModifiers else null
    // The chain is built again only when a slot's shape changes or something it was built
    // with does. A value that is drawn, placed or measured is read there, so a new one
    // reuses the chain: its elements stay the same objects and nothing is invalidated.
    val revision = node.modifiers.revision
    // An animation that starts playing on a border or a transform changes how the chain
    // draws it, so the chain is built again then too.
    val animationLayers = if (ownModifiers.any {
            it is dev.darkpyonix.composerust.protocol.Modifier.Border ||
                it is dev.darkpyonix.composerust.protocol.Modifier.Transform ||
                it is dev.darkpyonix.composerust.protocol.Modifier.Transform3D
        }
    ) {
        // The revision read above is what composes this again when a holder is made.
        val holder = table.animations.holder(nodeId)
        if (holder == null) {
            0
        } else {
            (if (holder.borderAnimated.value) 1 else 0) or
                (if (holder.twoLayers.value) 2 else 0) or
                (if (holder.transform3DAnimated.value) 4 else 0)
        }
    } else {
        0
    }
    // Outside everything else the node has, so the larger area is centred on the box the
    // node is drawn in and its neighbours are laid out against that box as before.
    //
    // What the node's modifiers start with that says where it is goes outside all of it: its
    // offset, and the transform of a node that is turned or scaled. What the node listens
    // with, where it takes focus, what it draws round itself and where assistive technology
    // finds it are then the box it is drawn in, wherever each of them goes in the chain.
    val placement = ownModifiers.placementCount()
    val roundWidthUp = node.widget == WidgetKind.Text
    val placing = if (placement == 0) {
        Modifier
    } else {
        remember(revision, theme, dispatcher, madeHere, placement, animationLayers, roundWidthUp) {
            Modifier.placed(ownModifiers, placement, nodeId, dispatcher, theme, roundWidthUp, ownSlots) {
                table.animations.holder(nodeId)
            }
        }
    }
    val profiled = measured.behindModal(behind).then(holdsFocus).sticky(node)
        .then(placing)
        .minTouchTarget(node, dispatcher)
    // A container that was given an `OnClick` is a button. One that was not is left
    // exactly as it was: no focus stop, no semantics, no pointer handling. A `Button` is
    // heard in the same place as they are, where its surface is.
    // A node that also carries the `Clickable` modifier is already pressable there, once.
    val clickHandler = if ((node.widget in CLICKABLE_CONTAINERS || node.widget == WidgetKind.Button) &&
        node.modifiers.none { it is dev.darkpyonix.composerust.protocol.Modifier.Clickable }
    ) {
        node.handler(PropertyKind.OnClick)
    } else {
        null
    }
    // The key handlers go ahead of the node's own modifiers. A modifier that makes the node
    // focusable (a click, say) is a focus target, and a key event reaches only the handlers
    // outside it on the way down. Placed after it, a handler would see keys from focused
    // descendants only and never the keys pressed while the node itself has focus.
    // The TextField wires its own key handling, because it has an editor to intercept and a
    // composition to protect; everything else routes keys here.
    val keyDownHandler = node.handler(PropertyKind.OnKeyDown)
    val keyUpHandler = node.handler(PropertyKind.OnKeyUp)
    val listensForKeys = (keyDownHandler != null || keyUpHandler != null) &&
        node.widget != WidgetKind.TextField
    // A container that draws its own text and asked for what the input method
    // gives it. It hears typed characters with its keys, and the platform's input session
    // is opened on its focus target below.
    val textInput = if (node.widget in NodeTable.BOX_TEXT_INPUT_WIDGETS &&
        node.handler(PropertyKind.OnTextInput) != null
    ) {
        val input = remember(nodeId, table, dispatcher) {
            BoxTextInput(
                nodeId,
                { table.node(nodeId)?.handler(PropertyKind.OnTextInput) },
                dispatcher,
                { textInputCaret(table.node(nodeId)?.bytes(PropertyKind.TextInputCaret)) },
                { table.node(nodeId)?.handler(PropertyKind.OnKeyDown) },
                { table.node(nodeId)?.handler(PropertyKind.OnKeyUp) },
            )
        }
        // Taking `OnTextInput` away, or the node, ends a composition that is still open.
        DisposableEffect(input) { onDispose { input.removed() } }
        // A caret the Host moved is reported again by the platforms that report it.
        val caret = textInputCaret(node.bytes(PropertyKind.TextInputCaret))
        SideEffect { input.caretSeen(caret) }
        boxTextInputHook?.invoke(input)
        input
    } else {
        null
    }
    val keyed = if (listensForKeys || textInput != null) {
        profiled.hostKeyEvents(nodeId, keyDownHandler, keyUpHandler, dispatcher, textInput)
    } else {
        profiled
    }
    // Plain containers and text are not focus targets on their own, so a node that
    // listens for keys is made one, ahead of its modifiers like the handlers. Without it
    // Tab never reaches the node and a DOM element with tabindex and onkeydown is dead.
    // Widgets that are controls bring their own focus handling and are left alone. A node
    // that takes text input needs focus for the same reason.
    val keyFocusTarget = (listensForKeys || textInput != null) && node.widget in KeyFocusTargets
    // A node that subscribed to pointer events listens for them. One that did not carries
    // nothing for them at all.
    val pointerEvents = if (node.subscribesToPointer()) {
        hostPointerEvents(node, table.pointers, dispatcher)
    } else {
        null
    }
    // The requester a focus request for this node is made through. It exists from the first
    // request on, and from the start for a node that offers a focus action to assistive
    // technology, so such a node can already take focus when a reader asks. TextField and
    // CodeEditor own their requesters and read the request themselves.
    val focusRequest = node.focusRequestRevision
    val focusRequester = if ((focusRequest > 0L || node.offersFocusAction()) &&
        node.widget != WidgetKind.TextField &&
        node.widget != WidgetKind.CodeEditor
    ) {
        remember(nodeId) { FocusRequester() }
    } else {
        null
    }
    if (focusRequester != null) {
        LaunchedEffect(focusRequest) {
            if (focusRequest > 0L) focusRequester.requestFocus()
        }
    }
    // Ahead of the node's own modifiers. A requester moves focus to the first focus target
    // after it, and a node that can be pressed has that target among its modifiers: placed
    // after them, the requester missed the node and reached for its children instead.
    // It is also ahead of the focus target a key listener is given, and behind the key
    // handlers. That target is then the one a request focuses, so the node keeps a single
    // focus target that reports it is focused and whose keys pass the node's handlers.
    val menuKeyboard = LocalMenuKeyboard.current
    val isMenuEntry = menuKeyboard != null && nodeId in menuKeyboard.entries
    val menuEntry = if (menuKeyboard != null && isMenuEntry) keyed.then(menuKeyboard.entry(nodeId)) else keyed
    // The input session goes between the requester and the focus target, so it follows
    // the focus of the one target the node has.
    val withTextInput = (if (focusRequester == null) menuEntry else menuEntry.focusRequester(focusRequester))
        .let { if (textInput != null) platformBoxTextInput(it, textInput) else it }
    // Focus-gained and focus-lost for non-TextField nodes: `hasFocus` covers both the node
    // itself and any focusable descendant inside it. An observer hears the focus targets
    // after it, so it goes ahead of the one a pressable node has among its modifiers.
    val focusGainedHandler = node.handler(PropertyKind.OnFocusGained)
    val focusLostHandler = node.handler(PropertyKind.OnFocusLost)
    var hasFocusWithin by remember(nodeId) { mutableStateOf(false) }
    val withFocusEvents = if ((focusGainedHandler == null && focusLostHandler == null) ||
        node.widget == WidgetKind.TextField
    ) {
        withTextInput
    } else {
        withTextInput.onFocusChanged { state ->
            val nowFocused = state.hasFocus
            if (!hasFocusWithin && nowFocused && focusGainedHandler != null) {
                dispatcher.dispatch(HostEvent.FocusGained(nodeId, focusGainedHandler))
            }
            if (hasFocusWithin && !nowFocused && focusLostHandler != null) {
                dispatcher.dispatch(HostEvent.FocusLost(nodeId, focusLostHandler))
            }
            hasFocusWithin = nowFocused
        }
    }
    val requested = if (keyFocusTarget) withFocusEvents.focusable() else withFocusEvents
    // Only a node that was given a motion handler hears its size motion settle. The
    // listener is made once per handler, so the chain stays equal across compositions.
    val motionFinishedHandler = node.handler(PropertyKind.OnMotionFinished)
    val motionDensity = LocalDensity.current
    val motionFinished = if (motionFinishedHandler == null) {
        null
    } else {
        remember(nodeId, motionFinishedHandler, motionDensity, dispatcher) {
            motionFinishedListener(nodeId, motionFinishedHandler, motionDensity, dispatcher)
        }
    }
    // One press for the node, whether its chain hears it or its widget does.
    val widgetSurface = node.widgetSurface(theme)
    val pressable = node.widget != WidgetKind.TextField && (
        clickHandler != null || widgetSurface?.drawsPress == true && node.widget !in CLICKABLE_CONTAINERS ||
            ownModifiers.any { it is dev.darkpyonix.composerust.protocol.Modifier.Clickable }
        )
    val press = if (pressable) remember(nodeId) { NodePress() } else null
    // Enabled and the colour are read only where the chain uses them, so a node that is
    // not pressed is not composed again when either changes.
    val readsPress = pressable || ownModifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.HoverStyle ||
            it is dev.darkpyonix.composerust.protocol.Modifier.Border
    }
    val enabled = if (readsPress) node.flag(PropertyKind.Enabled, default = true) else true
    val pressColor = (if (readsPress) node.paintProp(PropertyKind.Color)?.let { theme.color(it) } else null)
        ?: widgetSurface?.ink ?: theme.color(ColorRole.OnSurface)
    val keyboardEntry = isMenuEntry && menuKeyboard?.isKeyboardFocused(nodeId) == true
    val own = remember(
        revision, theme, dispatcher, clickHandler, enabled, widgetSurface, pressColor,
        pointerEvents, motionFinished, madeHere, placement, animationLayers, press, keyboardEntry,
    ) {
        val built = (if (placement == 0) ownModifiers else ownModifiers.drop(placement)).toComposeModifier(
            nodeId,
            dispatcher,
            theme,
            animated = { table.animations.holder(nodeId) },
            clickHandler = clickHandler,
            enabled = enabled,
            widgetSurface = widgetSurface,
            pressColor = pressColor,
            // A sheet puts its padding round its content, below its handle.
            allowPadding = node.widget != WidgetKind.TextField && node.widget != WidgetKind.Sheet,
            pointerEvents = pointerEvents,
            motionFinished = motionFinished,
            roundWidthUp = roundWidthUp,
            press = press,
            keyboardEntry = keyboardEntry,
            slots = ownSlots,
            firstSlot = placement,
        )
        val chain = if (node.draws()) ownLayer(nodeId).then(built) else built
        RenderNodeObserver.onModifierChain?.invoke(nodeId, chain)
        chain
    }
    val chain = requested
        .then(own)
        .hostTestTag(nodeTestTag(nodeId))
        .placedObserver(nodeId)
        .hostCursor(node)
        .accessibility(
            node,
            dispatcher,
            clickHandler
                ?: (node.modifiers.lastOrNull { it is dev.darkpyonix.composerust.protocol.Modifier.Clickable }
                    as? dev.darkpyonix.composerust.protocol.Modifier.Clickable)?.handlerId
                ?: node.handler(PropertyKind.OnClick),
            onFocusAction = { table.requestNodeFocus(nodeId) },
            activeOption = if (node.declaredSemanticsRole() == SemanticsRole.ComboBox) {
                table.activeOptionName(node)
            } else {
                null
            },
            platform = theme.platform,
        )
    // A container nothing else made a focus target becomes one here, so the requester above
    // has somewhere to send focus.
    val focusableModifier = if (focusRequester != null &&
        !keyFocusTarget &&
        clickHandler == null &&
        node.widget in CLICKABLE_CONTAINERS &&
        node.modifiers.none { it is dev.darkpyonix.composerust.protocol.Modifier.Clickable }
    ) {
        chain.focusable()
    } else {
        chain
    }
    val windowId = LocalWindowNodeId.current
    val subscribed = windowId != 0 && node.handler(PropertyKind.OnWindowDragOver) != null
    val density = LocalDensity.current.density
    if (subscribed) {
        DisposableEffect(windowId, nodeId) {
            onDispose { WindowDropTargets.remove(windowId, nodeId) }
        }
    }
    var depth = 0
    var ancestor = node.parentId
    while (ancestor != NodeTable.ROOT_ID && depth <= 1024) {
        depth++
        ancestor = table.node(ancestor)?.parentId ?: NodeTable.ROOT_ID
    }
    val dropModifier = if (subscribed) focusableModifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        WindowDropTargets.update(windowId, nodeId, bounds.left, bounds.top, bounds.right, bounds.bottom, density, depth)
    } else focusableModifier
    // A node with a `TearOffKey` can be pulled out into a window of its own, where the
    // platform window can do that.
    val dropTarget = platformFileDrop(dropModifier.tearOff(node, table, windowId, depth), node, dispatcher)
    // Where the node is drawn, recorded only while something needs to know: a scroll
    // request, or an open popover placed beside this node. The bounds are a snapshot value
    // so the popover is placed again when only this node moved.
    val nodeModifier = if (node.placementWanted) {
        DisposableEffect(node) {
            // A node that leaves the screen is no longer anywhere to be placed beside.
            onDispose { node.placedBounds = null }
        }
        dropTarget.onPlaced { coordinates ->
            node.placement = coordinates
            node.placedBounds = coordinates.boundsInWindow().roundToIntRect()
        }
    } else {
        dropTarget
    }
    // A layout made of glass tells what is inside it so. A field in a glass bar is part of
    // the bar in the systems that draw glass, and it can only take that shape if it knows
    // what it is sitting on.
    val glass = node.isMadeOfGlass(theme)
    // What the node's `UserSelect` asks of the text below it. Where that opens a selection
    // region, the region takes the node's modifier and the node is drawn inside it with none.
    // A node that subscribed to nested scroll hears every scroll inside it, its own included:
    // the connection goes on the node's own chain, which is outside the scroll modifier a
    // scroll container adds. A node that did not subscribe carries nothing for it.
    val nestedScroll = if (node.subscribesToNestedScroll()) {
        nodeModifier.then(hostNestedScroll(node, table, dispatcher))
    } else {
        nodeModifier
    }
    UserSelectArea(node, table, nestedScroll) { modifier ->
    ProvideInheritedColor(node, table, theme) {
        when (node.widget) {
            WidgetKind.Column, WidgetKind.Row -> RadioGroupOrLayout(node, table, dispatcher, modifier) { laidOut ->
                val horizontal = node.widget == WidgetKind.Row
                val sizedModifier = if (node.usesIntrinsicCrossAxis(table)) {
                    if (horizontal) laidOut.height(IntrinsicSize.Min) else laidOut.width(IntrinsicSize.Min)
                } else laidOut
                // Whether any child is weighted is counted on this node by the table, so the
                // choice reads no child's state. Each child's weight, and whether asking it
                // its intrinsic size is safe, are read while measuring.
                if (node.childKinds.anyWeighted) {
                    WeightedStack(
                        node, table, dispatcher, sizedModifier, horizontal,
                        node.horizontalArrangement(theme), node.verticalArrangement(theme),
                        node.horizontalAlignment(), node.verticalAlignment(), glass,
                    )
                } else if (horizontal) {
                    Row(sizedModifier, node.horizontalArrangement(theme), node.verticalAlignment()) {
                        OnGlass(glass) { Children(node, table, dispatcher) }
                    }
                } else {
                    Column(sizedModifier, node.verticalArrangement(theme), node.horizontalAlignment()) {
                        OnGlass(glass) { Children(node, table, dispatcher) }
                    }
                }
            }

            // A place files may be dropped is laid out as a plain box. Being this widget is
            // the whole of the difference: the drop target is set up for it and for nothing
            // else in the tree.
            WidgetKind.Box, WidgetKind.FileDropTarget ->
                Box(modifier, contentAlignment = node.boxAlignment()) {
                OnGlass(glass) { Children(node, table, dispatcher) }
            }

            // One widget whether or not it carries runs. A paragraph with a bold phrase in
            // it is one piece of text, and three widgets would wrap at the seams.
            WidgetKind.Text -> {
                val inherited = LocalInheritedTextColor.current
                val holder = table.animations.holderIn(node)
                HostRichText(
                    node,
                    modifier,
                    dispatcher,
                    theme,
                    table.assets,
                    remember(holder, inherited, theme) { TextColor(node, holder, inherited, theme) },
                )
            }

            WidgetKind.Spacer -> Spacer(modifier)
            // The controls are drawn through `Unselectable`, which leaves them out of a
            // selectable region around them: a label is pressed, not copied. Outside a region
            // it adds nothing.
            WidgetKind.Button -> Unselectable { HostButton(node, modifier, table, dispatcher, theme, press) }
            WidgetKind.TextField -> Unselectable { HostTextField(node, modifier, dispatcher, table.assets) }
            WidgetKind.LazyColumn -> HostLazyColumn(node, modifier, table, dispatcher)

            // The same window as a list, rounded to whole rows because a row is what a grid
            // lays out. How many items a row holds is the grid's own answer where the screen
            // gave a minimum width instead of a count.
            WidgetKind.LazyGrid -> HostLazyGrid(node, modifier, table, dispatcher)
            // Drawing commands rather than children: the size comes from the modifier chain
            // and the commands are read from the node's one property.
            WidgetKind.Canvas -> HostCanvas(node, modifier, theme, dispatcher)
            // ScrollColumn is a column that scrolls without the Host windowing it, so every
            // child is materialised. Use LazyColumn when the list is long.
            //
            // LinearProgressIndicator is declared by an extension package rather than the core
            // schema, and is drawn like any built-in widget.
            WidgetKind.LinearProgressIndicator -> {
                val progress = node.number(PropertyKind.Progress)
                if (progress == null) {
                    LinearProgressIndicator(modifier = modifier)
                } else {
                    LinearProgressIndicator(progress = { progress }, modifier = modifier)
                }
            }
            WidgetKind.ScrollColumn -> {
                val scrollState = rememberHostScrollState(node, dispatcher)
                val snap = rememberItemStartSnap(node, scrollState, vertical = true)
                // Under a bar that floats over the page the content ends lower by what the
                // bar covers, so its last line can be scrolled clear of the bar. The room
                // is used up here: a scroll container inside this one gets none.
                val barReserve = LocalFloatingBarReserve.current
                Column(
                    modifier = modifier.hostScroll(node, table, scrollState, vertical = true)
                        .hostScrollbar(node, theme, scrollState, vertical = true)
                        .edgeWheel(node, table, scrollState, vertical = true)
                        .verticalScroll(scrollState, flingBehavior = snap?.fling)
                        .wheelGate(node, table)
                        .then(if (barReserve > 0.dp) Modifier.padding(bottom = barReserve) else Modifier),
                    verticalArrangement = node.verticalArrangement(theme),
                    horizontalAlignment = node.horizontalAlignment(),
                ) {
                    CompositionLocalProvider(
                        LocalScrollState provides scrollState,
                        LocalScrollIsHorizontal provides false,
                        LocalFloatingBarReserve provides 0.dp,
                    ) {
                        Children(node, table, dispatcher, snap)
                    }
                }
            }

            // The same thing on its side: a row that scrolls without the Host windowing it,
            // so every child is materialised. Use LazyRow when the strip is long. The scroll
            // state is remembered here, under the node's own key, so a recomposition of the
            // row or of any child leaves the position where the user put it.
            WidgetKind.ScrollRow -> {
                val scrollState = rememberHostScrollState(node, dispatcher)
                val snap = rememberItemStartSnap(node, scrollState, vertical = false)
                Row(
                    modifier = modifier.hostScroll(node, table, scrollState, vertical = false)
                        .hostScrollbar(node, theme, scrollState, vertical = false)
                        .edgeWheel(node, table, scrollState, vertical = false)
                        .horizontalScroll(scrollState, flingBehavior = snap?.fling)
                        .wheelGate(node, table),
                    horizontalArrangement = node.horizontalArrangement(theme),
                    verticalAlignment = node.verticalAlignment(),
                ) {
                    CompositionLocalProvider(
                        LocalScrollState provides scrollState,
                        LocalScrollIsHorizontal provides true,
                    ) {
                        Children(node, table, dispatcher, snap)
                    }
                }
            }

            // The containers, the overlays and the tab strip carry no appearance of their own:
            // each one names the kind of container it is and the design system decides what
            // that looks like.
            WidgetKind.Card ->
                HostContainerColumn(ContainerRole.Card, node, modifier, table, dispatcher, theme)

            WidgetKind.Surface ->
                HostContainerColumn(ContainerRole.Surface, node, modifier, table, dispatcher, theme)

            WidgetKind.TopAppBar -> HostTopAppBar(node, modifier, table, dispatcher, theme)
            WidgetKind.Dialog -> HostDialog(node, modifier, table, dispatcher, theme)
            WidgetKind.Menu -> HostMenu(node, modifier, table, dispatcher, theme)
            // The anchor stands where the node does and takes what the parent gave the
            // node; the node's own modifiers are the floating box's.
            WidgetKind.Popover ->
                HostPopover(node, parentModifier, modifier, table, dispatcher, theme)
            // A place for a platform view the Host made. The window puts the view over the
            // node; the node itself is only the box it is placed by.
            WidgetKind.NativeView -> HostNativeView(node, modifier)

            // The media players. The platform decodes and this draws; the children are what
            // is drawn instead where no player can be made.
            WidgetKind.VideoPlayer, WidgetKind.AudioPlayer -> HostMediaPlayer(
                node,
                modifier,
                table,
                dispatcher,
                theme,
                video = node.widget == WidgetKind.VideoPlayer,
            ) { node.children.forEach { childId -> key(childId) { RenderNode(childId, table, dispatcher) } } }
            // A place for a web page whose view the renderer makes. Its children are drawn in
            // its place until the page shows, and whenever it cannot.
            WidgetKind.WebView -> WebViewContent(node, modifier, table, dispatcher)
            WidgetKind.Tabs -> Unselectable { HostTabs(node, modifier, table, dispatcher, theme) }
            WidgetKind.Tooltip -> HostTooltip(node, modifier, table, dispatcher, theme)
            WidgetKind.LazyRow -> HostLazyRow(node, modifier, table, dispatcher)

            // The selection controls and the indicators. Each one is drawn from the state it
            // was sent: the tick, the track, the thumb, the sweep and the weight of a rule are
            // the design system's, so the same declaration is a Material control here and a
            // Cupertino one there.
            WidgetKind.Checkbox -> Unselectable {
                HostToggle(ToggleRole.Checkbox, node, modifier, dispatcher, theme)
            }

            WidgetKind.RadioButton -> Unselectable {
                HostToggle(ToggleRole.RadioButton, node, modifier, dispatcher, theme)
            }

            WidgetKind.Switch -> Unselectable {
                HostToggle(ToggleRole.Switch, node, modifier, dispatcher, theme)
            }

            WidgetKind.Slider -> Unselectable { HostSlider(node, modifier, dispatcher, theme) }
            WidgetKind.ProgressIndicator -> HostProgressIndicator(node, modifier, theme)
            WidgetKind.Divider -> HostDivider(node, modifier, theme)

            // A picture is one registered id. The bytes were read when the Host registered
            // them, so what a frame carries is the id and a lookup.
            WidgetKind.Image -> HostImage(node, modifier, table.assets, dispatcher)
            WidgetKind.Icon -> HostIcon(node, modifier, table.assets, dispatcher, theme)

            // The pickers carry a value, a range and a change handler. Which way of picking the
            // user gets, a calendar grid, a wheel, a dial or a flyout, is the design system's
            // decision, and there is no property that could ask for one of them.
            WidgetKind.DatePicker -> Unselectable { HostDatePicker(node, modifier, dispatcher, theme) }
            WidgetKind.TimePicker -> Unselectable { HostTimePicker(node, modifier, dispatcher, theme) }
            WidgetKind.Dropdown ->
                Unselectable { HostDropdown(node, modifier, table, dispatcher, theme, press) }

            // One declaration, three presentations. Which one this is comes from the design
            // system, asked about the size class this window is in, so the Host that declared
            // it never learned how wide the window was.
            WidgetKind.Navigation -> HostNavigation(node, modifier, table, dispatcher, theme)

            // Normally drawn by the Navigation it belongs to, which knows whether it is the
            // selected one. On its own it is a destination nobody has chosen.
            WidgetKind.NavigationItem -> Unselectable { HostNavigationItem(node, modifier, theme, press) }

            // A temporary surface from an edge of the window. Which edge is this side's
            // decision, and so is everything about the drag that closes it.
            WidgetKind.Sheet -> HostSheet(node, modifier, table, dispatcher, theme)

            // The screen's frame. The application filled slots; what each one becomes here
            // comes from the design system and the width this window was measured at.
            WidgetKind.Scaffold -> HostScaffold(node, modifier, table, dispatcher, theme)

            // Drawn by the frame it belongs to, which is the only thing that knows which slot
            // this is. On its own it is a tree with a label nobody read.
            WidgetKind.ScaffoldSlot -> Column(modifier = modifier) {
                Children(node, table, dispatcher)
            }

            // A label, perhaps a glyph, and the chosen state exactly as the Host sent it. The
            // shape of the token is the design system's.
            WidgetKind.Chip -> HostChip(node, modifier, dispatcher, theme)

            // The one action a screen is about, in the form its design system gives it. Where
            // it goes is decided by the frame it is in, which asks the same rule.
            WidgetKind.FloatingAction -> HostFloatingAction(node, modifier, dispatcher, theme)

            // A count, a word or a dot, on its child or on its own. Where it sits and how a
            // large count is written are the design system's.
            WidgetKind.Badge -> HostBadge(node, modifier, table, dispatcher, theme)

            // Every Text inside, however deep, is one selection. The modifier goes on the
            // region rather than the column inside it, so a weight the parent gave it still
            // reaches the parent's scope.
            WidgetKind.SelectionContainer -> SelectableRegion(modifier) {
                Column { Children(node, table, dispatcher) }
            }

            // A side pane and a body. Whether they are side by side, laid over one another or
            // shown one at a time is the design system's answer for the split pane's own width,
            // and the drag on the divider never leaves this side until it is let go.
            WidgetKind.SplitPane -> HostSplitPane(node, modifier, table, dispatcher, theme)

            // The document is the editor's own: its text, caret, selection and history live in
            // the node's model, and the Host hears each committed change. Drawn outside a
            // selectable region around it, because selecting inside an editor is the editor's.
            WidgetKind.CodeEditor -> Unselectable { HostCodeEditor(node, modifier, dispatcher, theme, table, table.assets) }

            // Children laid where the Host already put them, each at its own `Offset`. Nothing
            // here arranges, aligns or sizes one child by another: the Host's layout engine
            // has decided all of it, and a second layout pass could only disagree with it.
            // A platform window. Opening one is the platform layer's job, and until that
            // layer exists the interpreter draws a window's children where the node stands, so
            // the tree is whole and a protocol test can walk it.
            WidgetKind.Window -> Box(modifier) { Children(node, table, dispatcher) }

            // A row that wraps. Compose measures each child at its own width and starts a
            // new line where the next one does not fit, so the break is where the text
            // really ends. A child wider than the line is given the line's width.
            WidgetKind.FlowRow -> FlowRow(
                modifier = modifier,
                horizontalArrangement = node.flowHorizontalArrangement(),
                verticalArrangement = node.flowVerticalArrangement(),
                itemVerticalAlignment = node.flowItemVerticalAlignment(),
                maxItemsInEachRow = node.flowMaxItemsInEachRow(),
            ) {
                OnGlass(glass) { Children(node, table, dispatcher) }
            }

            WidgetKind.AbsoluteBox -> Layout(
                content = {
                    // The root of an HTML island names the factor it is drawn at. Only the
                    // children are given that Density: the box itself sits among native
                    // widgets and is sized in theirs.
                    val islandZoom = node.floatProp(PropertyKind.IslandZoom)
                    val outer = LocalDensity.current
                    val zoom = LocalZoom.current
                    val density = remember(islandZoom, outer, zoom?.level) {
                        islandZoom?.let { islandDensity(outer, zoom, it) } ?: outer
                    }
                    CompositionLocalProvider(LocalDensity provides density) {
                        // Each child names its node to the measure policy, which reads from it
                        // which sizes the child gives itself.
                        node.children.forEach { childId ->
                            key(childId) {
                                val child = table.node(childId)
                                val named = remember(child) { child?.let { Modifier.layoutId(it) } ?: Modifier }
                                RenderNode(childId, table, dispatcher, parentModifier = named)
                            }
                        }
                    }
                },
                modifier = modifier,
                measurePolicy = LocalWindowInfo.current.let { window ->
                    remember(nodeId, window) { AbsoluteBoxMeasurePolicy(nodeId, window) }
                },
            )
        }
    }
    }
}

/**
 * The colour text inside a container inherits, the way CSS `color` reaches every piece of
 * text below the element that set it. Null outside any container that names one, where a
 * Text draws in its own style's colour.
 *
 * A colour producer rather than a colour, read in the draw phase: an animation the Renderer
 * plays on the container's colour repaints every Text that inherits it, and none of them is
 * recomposed or sent a record of its own.
 */
val LocalInheritedTextColor = compositionLocalOf<ColorProducer?> { null }

/** Type role and font weight inherited from an enclosing Button when a child Text sets neither. */
internal data class InheritedTextStyle(
    val typeRole: dev.darkpyonix.composerust.protocol.TypeRole? = null,
    val fontWeight: Int? = null,
)

internal val LocalInheritedTextStyle = compositionLocalOf<InheritedTextStyle?> { null }

val LocalScrollState = compositionLocalOf<ScrollState?> { null }
val LocalScrollIsHorizontal = compositionLocalOf { true }

/** The layout containers whose `color` is what the text inside them inherits. */
internal val INHERITS_TEXT_COLOR: Set<WidgetKind> = setOf(
    WidgetKind.Column,
    WidgetKind.Row,
    WidgetKind.FlowRow,
    WidgetKind.Box,
    WidgetKind.FileDropTarget,
    WidgetKind.AbsoluteBox,
    WidgetKind.ScrollColumn,
    WidgetKind.ScrollRow,
    WidgetKind.LazyColumn,
    WidgetKind.LazyRow,
    WidgetKind.LazyGrid,
)

/**
 * Hands a container's colour down to the text inside it. Every container provides one,
 * whether or not it names a colour now, so a `color` that arrives later, or an animation's
 * next value, reaches its text in the draw phase without the container being composed
 * again. The first animation started on the container composes it once more, which is when
 * it is given the values an animation shows.
 */
@Composable
private fun ProvideInheritedColor(
    node: Node,
    table: NodeTable,
    theme: ResolvedTheme,
    content: @Composable () -> Unit,
) {
    if (node.widget !in INHERITS_TEXT_COLOR) {
        content()
        return
    }
    val parent = LocalInheritedTextColor.current
    val holder = table.animations.holderIn(node)
    val inherited = remember(holder, theme, parent) { InheritedColor(node, holder, theme, parent) }
    CompositionLocalProvider(LocalInheritedTextColor provides inherited, content = content)
}

/** What a container shows its text: an animation's colour, its own `color`, or its parent's. */
private class InheritedColor(
    private val node: Node,
    private val holder: AnimatedNode?,
    private val theme: ResolvedTheme,
    private val parent: ColorProducer?,
) : ColorProducer {
    override fun invoke(): Color {
        // A node no animation has started on has no holder and reads no animation state.
        if (holder != null) {
            val bits = holder.textColor.longValue
            if (bits != AnimatedNode.NO_COLOR) return Color(bits.toULong())
        }
        val own = node.paintColor(PropertyKind.Color, theme)
        if (own.isSpecified) return own
        return parent?.invoke() ?: Color.Unspecified
    }
}

/**
 * The colour a Text draws with: its own animation's while one plays, its own style where it
 * names a `color`, and otherwise the colour of the container it is in.
 */
private class TextColor(
    private val node: Node,
    private val holder: AnimatedNode?,
    private val inherited: ColorProducer?,
    private val theme: ResolvedTheme,
) : ColorProducer {
    override fun invoke(): Color {
        // A node no animation has started on has no holder and reads no animation state.
        if (holder != null) {
            val bits = holder.textColor.longValue
            if (bits != AnimatedNode.NO_COLOR) return Color(bits.toULong())
        }
        // The node's own colour is read here, while drawing, so a new one redraws the text
        // and composes nothing.
        val own = node.paintColor(PropertyKind.Color, theme)
        if (own.isSpecified) return own
        return inherited?.invoke() ?: Color.Unspecified
    }
}

/**
 * How an `AbsoluteBox` lays out: every child at the box's own origin, moved from there by
 * its `Offset`, with later children drawn over earlier ones.
 *
 * A size the child gives itself (`RequiredSize`, `Size`, `Width`, `Height`) is measured
 * with no limit on that axis, so the child is exactly that size. Under a limit, a child
 * bigger than the box would be squeezed, or, with a required size, centred on the room it
 * was given, and either would move it away from where the Host put it. CSS lets a box
 * overflow its parent, and so does this.
 *
 * An axis the child does not size is measured within the box's own limit, so a child that
 * sizes itself by the room it has (a scroller, a list, a text field, a code editor) stops
 * at the box's edges. With no limit, such a child has nowhere to stop, and Compose throws
 * rather than lay out a vertical scroller of infinite height, which takes the Renderer
 * down with it. A child sized by its content is still the size of its content while that
 * fits. Where the box has no limit itself, as one with no size inside a scroller has none,
 * the window is the limit, the way a CSS page's outermost box is the viewport.
 *
 * The box itself is as big as its largest child, within what its parent allows, the way a
 * `Box` is. An HTML screen gives every box a `RequiredSize`, so this is rarely what decides.
 */
private class AbsoluteBoxMeasurePolicy(
    private val nodeId: Int,
    private val window: WindowInfo,
) : MeasurePolicy {
    override fun MeasureScope.measure(
        measurables: List<Measurable>,
        constraints: Constraints,
    ): MeasureResult {
        RenderNodeObserver.onMeasure?.invoke(nodeId)
        val windowSize = window.containerSize
        val maxWidth = finiteLimit(constraints.maxWidth, windowSize.width)
        val maxHeight = finiteLimit(constraints.maxHeight, windowSize.height)
        val placeables = measurables.map { measurable ->
            // Read in the measure pass, so a size the child gains or loses later measures
            // it again under the right limit without the box being composed again.
            val modifiers = (measurable.layoutId as? Node)?.modifiers.orEmpty()
            val sizesWidth = modifiers.any {
                it is ProtocolModifier.RequiredSize || it is ProtocolModifier.Size || it is ProtocolModifier.Width
            }
            val sizesHeight = modifiers.any {
                it is ProtocolModifier.RequiredSize || it is ProtocolModifier.Size || it is ProtocolModifier.Height
            }
            measurable.measure(
                Constraints(
                    maxWidth = if (sizesWidth) Constraints.Infinity else maxWidth,
                    maxHeight = if (sizesHeight) Constraints.Infinity else maxHeight,
                ),
            )
        }
        var width = constraints.minWidth
        var height = constraints.minHeight
        for (placeable in placeables) {
            width = maxOf(width, placeable.width)
            height = maxOf(height, placeable.height)
        }
        width = width.coerceAtMost(constraints.maxWidth)
        height = height.coerceAtMost(constraints.maxHeight)
        // `place` rather than `placeRelative`: the Host's coordinates are the screen's, so a
        // right-to-left layout direction must not mirror them a second time.
        return layout(width, height) {
            for (placeable in placeables) placeable.place(0, 0)
        }
    }

    /**
     * The box's own limit on one axis, or the window's where the box has none. A window
     * that has not been given a size yet falls back to a large finite one, so a child that
     * sizes itself by its room is still never measured without an end.
     */
    private fun finiteLimit(max: Int, window: Int): Int = when {
        max != Constraints.Infinity -> max
        window > 0 -> window
        else -> UNSIZED_WINDOW_LIMIT
    }
}

/** The limit a box with none of its own uses before the window has a size, in pixels. */
private const val UNSIZED_WINDOW_LIMIT = 4096

/**
 * How a node that takes files gets its drop target, filled in by the platform that has
 * one.
 *
 * A hook rather than a call, because setting up a drop target means reading the toolkit's
 * clipboard flavours and only the desktop has them. A phone has no notion of letting a
 * file go over a window, so it leaves this alone and the modifier chain is unchanged,
 * which is the same rule pointer hover follows.
 */
var platformFileDrop: @Composable (Modifier, Node, EventDispatcher) -> Modifier =
    { modifier, _, _ -> modifier }

/**
 * Whether the system has been asked to reduce motion, answered by the platform that can
 * be asked.
 *
 * A hook for the same reason as the one above: the setting lives in a different place on
 * each desktop and nowhere at all on a target that has no desktop. The Host is not
 * consulted and never learns the answer, because this is the user's setting about their
 * own machine rather than anything the application declared.
 *
 * Read only by a node that declared a motion role, so a screen that declares none never
 * asks the question.
 */
var platformReducedMotion: () -> Boolean = { false }

/**
 * What the platform says about reducing motion, including that it cannot say.
 *
 * The answer the Host is told, so a screen written with CSS can answer
 * `prefers-reduced-motion` the way a browser would. Asked when the Renderer starts and again
 * when its window comes back into use. A platform that installs nothing answers unknown.
 */
var platformReducedMotionSetting: () -> dev.darkpyonix.composerust.protocol.ReducedMotion =
    { dev.darkpyonix.composerust.protocol.ReducedMotion.Unknown }

/**
 * Whether the person at this machine has asked the platform for high contrast colours:
 * Windows' contrast themes, macOS's increased contrast, GNOME's high contrast setting.
 *
 * A hook for the same reason as the one above. When it says yes, an application's palette
 * is set aside and the design system's own colours are drawn: those colours were chosen
 * by the person so they could see the screen, and a brand must not paint over them.
 *
 * Read when the theme is resolved. The desktop answers once and keeps the answer; a
 * target that does not install anything answers no.
 */
var platformHighContrast: () -> Boolean = { false }

/**
 * Tells the platform whether this window wants a material behind it.
 *
 * A hook because only one build can answer: the effect view is put behind the window by
 * the shared library's own C entry, which exists in the native image and not in the
 * development shell, and not at all on a platform whose windows are not ours. Whoever
 * cannot do it leaves this alone, and the window comes up the way it always did.
 */
var platformWindowMaterial: (Boolean) -> Unit = { }

/**
 * The axis a widget stacks its children along, which is the axis a child's `Weight` is a
 * share of: a weight under a Column is a share of the height, a weight under a Row a share
 * of the width.
 */
internal enum class StackingAxis { Vertical, Horizontal, None }

/**
 * How the node that hosts a child lays its children out, so a child can tell whether a
 * `Weight` of its own has already decided one of its sizes.
 *
 * Only the layouts that really apply a weight are named here. Anything else, a Box or a
 * widget that draws its children without a weight scope, leaves a weighted child both of
 * its axes free.
 */
internal fun NodeTable.stackingAxis(nodeId: Int): StackingAxis = when (node(nodeId)?.widget) {
    WidgetKind.Column,
    WidgetKind.ScrollColumn,
    WidgetKind.Card,
    WidgetKind.Surface,
    WidgetKind.SelectionContainer,
    -> StackingAxis.Vertical

    WidgetKind.Row,
    WidgetKind.ScrollRow,
    WidgetKind.TopAppBar,
    -> StackingAxis.Horizontal

    else -> StackingAxis.None
}

/** Whether this node asked for a material that the running design system draws as glass. */
private fun Node.isMadeOfGlass(theme: ResolvedTheme): Boolean = modifiers.any { value ->
    value is ProtocolModifier.Material &&
        theme.rules.material(value.role, theme) is SurfaceMaterial.Glass
}

/**
 * Whether a Row or Column sizes its cross axis to its largest child, so siblings with
 * `FillMaxHeight` or `FillMaxWidth` match the tallest or widest sibling when the container
 * was not given a fixed cross-axis size of its own.
 */
private fun Node.usesIntrinsicCrossAxis(table: NodeTable): Boolean {
    if (flag(PropertyKind.Collapsible, default = false)) return true
    val weightedAxis = if (modifiers.weightOf() != null) table.stackingAxis(parentId) else StackingAxis.None
    return when (widget) {
        WidgetKind.Row -> {
            val boundedHeight = weightedAxis == StackingAxis.Vertical || modifiers.any {
                it is ProtocolModifier.Height ||
                    it is ProtocolModifier.Size ||
                    it is ProtocolModifier.RequiredSize ||
                    it is ProtocolModifier.FillMaxHeight
            }
            !boundedHeight && childKinds.anyFillHeight
        }
        WidgetKind.Column -> {
            val boundedWidth = weightedAxis == StackingAxis.Horizontal || modifiers.any {
                it is ProtocolModifier.Width ||
                    it is ProtocolModifier.Size ||
                    it is ProtocolModifier.RequiredSize ||
                    it is ProtocolModifier.FillMaxWidth
            }
            !boundedWidth && childKinds.anyFillWidth
        }
        else -> false
    }
}

/**
 * Remembers the Compose [ScrollState] of a [WidgetKind.ScrollColumn] or [WidgetKind.ScrollRow]
 * and wires the Host's optional scroll commands (`Value`, `Determinate`, `Count`) and scroll
 * position reporting (`OnRangeRequested`).
 */
@Composable
private fun rememberHostScrollState(node: Node, dispatcher: EventDispatcher): ScrollState {
    val state = rememberScrollState()
    val density = LocalDensity.current
    val revision = (node.property(PropertyKind.Count) as? PropertyValue.Integer)?.value ?: 0L
    if (revision > 0L) {
        LaunchedEffect(node.id, revision, density) {
            // A move that came in a batch with scroll requests has its place among them
            // and is applied there, once.
            if (node.scroll?.statedRevision == revision) return@LaunchedEffect
            node.statedScroll(state, density)
        }
    }
    val handlerId = node.handler(PropertyKind.OnRangeRequested)
    if (handlerId != null) {
        LaunchedEffect(node.id, state, handlerId, density, dispatcher) {
            snapshotFlow { state.value to state.maxValue }
                .distinctUntilChanged()
                .collect { (valuePx, maxPx) ->
                    val clampedMax = if (maxPx == Int.MAX_VALUE) 0 else maxPx.coerceAtLeast(0)
                    val offsetDp = with(density) { valuePx.coerceAtLeast(0).toDp().value }
                    val maxDp = with(density) { clampedMax.toDp().value }
                    dispatcher.dispatch(
                        HostEvent.RangeRequested(
                            node.id,
                            handlerId,
                            offsetDp.toBits(),
                            maxDp.toBits(),
                            firstVisible = 0,
                            focused = NO_FOCUSED_ITEM,
                        ),
                    )
                }
        }
    }
    return state
}

/**
 * Applies the move a scroll container's own properties ask for: to `Value` dp, animated
 * where `Determinate` says so. An animation counts as this side's own movement, so a
 * scroll request that arrives while it runs replaces it instead of being taken for the
 * user's hand.
 */
private suspend fun Node.statedScroll(state: ScrollState, density: androidx.compose.ui.unit.Density) {
    val targetDp = number(PropertyKind.Value) ?: 0f
    val targetPx = with(density) { targetDp.coerceAtLeast(0f).dp.toPx() }.roundToInt()
    if (flag(PropertyKind.Determinate, default = false)) {
        val port = scroll
        port?.let { it.ownMotion++ }
        try {
            state.animateScrollTo(targetPx)
        } finally {
            port?.let { it.ownMotion-- }
        }
    } else {
        state.scrollTo(targetPx)
    }
}

/**
 * Wires a `ScrollColumn` or `ScrollRow` to the Host's scroll requests and to its scroll
 * report. The size of the viewport across the scrolling axis is measured only for a node
 * that has a handler to report it to.
 */
@Composable
private fun Modifier.hostScroll(node: Node, table: NodeTable, state: ScrollState, vertical: Boolean): Modifier {
    val density by rememberUpdatedState(LocalDensity.current)
    val cross = remember(node.id) { mutableIntStateOf(0) }
    val surface = remember(node.id, state, vertical) {
        val axis = state.axis()
        OffsetScrollSurface(
            x = if (vertical) null else axis,
            y = if (vertical) axis else null,
            mainVertical = vertical,
            cross = { cross.intValue },
            statedMove = { node.statedScroll(state, density) },
        )
    }
    HostScroll(node, table, surface)
    if (node.handler(PropertyKind.OnScrollChanged) == null) return this
    return onSizeChanged { size -> cross.intValue = if (vertical) size.width else size.height }
}

/**
 * The snap a `ScrollRow` or `ScrollColumn` asked for with `Snap.ItemStart`: once a drag or a
 * fling ends, the content comes to rest with the start edge of the nearest direct child on
 * the start of the visible area.
 *
 * A plain scroll container has no list of items the way a lazy list does, so each direct
 * child reports where its start edge sits in the content through [child], and [fling] is
 * Compose's own snap fling over those edges. A child the Host has removed is left out by
 * id, so an edge that no longer exists is never a place to stop.
 */
internal class ItemStartSnap(
    private val node: Node,
    private val state: ScrollState,
    private val vertical: Boolean,
    private val density: () -> Density,
) : SnapLayoutInfoProvider {
    /** Each direct child's start edge, in pixels from the start of the content. */
    private val starts = HashMap<Int, Int>()

    /** A right to left row starts at its right edge, and so does each of its children. */
    internal var layoutDirection: LayoutDirection = LayoutDirection.Ltr

    /** Compose's snap fling over [starts], which the container scrolls with. */
    internal var fling: TargetedFlingBehavior? = null

    /** Records where [childId]'s start edge sits each time it is placed. */
    fun child(childId: Int): Modifier = Modifier.onPlaced { coordinates ->
        val position = coordinates.positionInParent()
        val content = coordinates.parentLayoutCoordinates?.size?.width
        starts[childId] = when {
            vertical -> position.y.roundToInt()
            layoutDirection == LayoutDirection.Rtl && content != null ->
                content - (position.x.roundToInt() + coordinates.size.width)
            else -> position.x.roundToInt()
        }
    }

    override fun calculateSnapOffset(velocity: Float): Float {
        val current = state.value
        val max = state.maxValue.takeIf { it != Int.MAX_VALUE } ?: current
        var before = Float.NEGATIVE_INFINITY
        var after = Float.POSITIVE_INFINITY
        fun consider(stop: Int) {
            val distance = (stop.coerceIn(0, max) - current).toFloat()
            if (distance <= 0f && distance > before) before = distance
            if (distance >= 0f && distance < after) after = distance
        }
        node.children.forEach { id -> starts[id]?.let(::consider) }
        // The end of the content is a place to rest too, or the last children of a strip
        // whose last child is narrower than the visible area could never be reached.
        consider(max)
        val minFling = with(density()) { MIN_SNAP_FLING_VELOCITY.toPx() }
        val chosen = when {
            // A drag let go: the nearer edge, so past half way goes on and less comes back.
            abs(velocity) < minFling -> if (abs(after) <= abs(before)) after else before
            velocity > 0f -> after
            else -> before
        }
        return if (chosen.isInfinite()) 0f else chosen
    }
}

/** Below this a release counts as a drag let go rather than a fling. Compose's own threshold. */
private val MIN_SNAP_FLING_VELOCITY = 400.dp

/**
 * The [ItemStartSnap] of a scroll container whose `Snap` property says `ItemStart`, or null
 * for free scrolling, which leaves the container's fling exactly as it was.
 */
@Composable
private fun rememberItemStartSnap(node: Node, state: ScrollState, vertical: Boolean): ItemStartSnap? {
    if (node.role(PropertyKind.Snap, Snap.entries.toTypedArray()) != Snap.ItemStart) return null
    val density by rememberUpdatedState(LocalDensity.current)
    val snap = remember(node.id, state, vertical) { ItemStartSnap(node, state, vertical) { density } }
    snap.layoutDirection = LocalLayoutDirection.current
    snap.fling = rememberSnapFlingBehavior(snap)
    return snap
}

/**
 * Runs [content] one glass layer deeper where [glass] is true, and unchanged otherwise.
 *
 * Unchanged is the ordinary case and costs nothing: no provider is composed for a node
 * that is not made of glass.
 */
@Composable
internal fun OnGlass(glass: Boolean, content: @Composable () -> Unit) {
    if (!glass) {
        content()
        return
    }
    CompositionLocalProvider(LocalGlassDepth provides LocalGlassDepth.current + 1, content = content)
}

/** Splits the main axis between weighted children without letting any of them run past the parent. */
@Composable
private fun WeightedStack(
    node: Node,
    table: NodeTable,
    dispatcher: EventDispatcher,
    modifier: Modifier,
    horizontal: Boolean,
    horizontalArrangement: Arrangement.Horizontal,
    verticalArrangement: Arrangement.Vertical,
    horizontalAlignment: Alignment.Horizontal,
    verticalAlignment: Alignment.Vertical,
    glass: Boolean,
) {
    val policy = remember(table, horizontal, horizontalArrangement, verticalArrangement, horizontalAlignment, verticalAlignment) {
        WeightedStackPolicy(table, horizontal, horizontalArrangement, verticalArrangement, horizontalAlignment, verticalAlignment)
    }
    Layout(
        content = {
            OnGlass(glass) {
                CompositionLocalProvider(LocalInWeightedRow provides (horizontal || LocalInWeightedRow.current)) {
                    node.children.forEach { childId -> key(childId) { StackChild(childId, table, dispatcher) } }
                }
            }
        },
        modifier = modifier,
        measurePolicy = policy,
    )
}

/** A child of a weighted stack, tagged with its node so the stack's measuring can read it. */
@Composable
private fun StackChild(childId: Int, table: NodeTable, dispatcher: EventDispatcher) {
    val child = table.node(childId)
    val tagged = remember(child) { child?.let { Modifier.layoutId(it) } ?: Modifier }
    RenderNode(childId, table, dispatcher, tagged)
}

/**
 * Lays out a weighted stack. Each child's weight, and whether it may be asked its intrinsic
 * size, are read from the child's node while measuring, so a change to either measures the
 * stack again and composes nothing.
 */
private class WeightedStackPolicy(
    private val table: NodeTable,
    private val horizontal: Boolean,
    private val horizontalArrangement: Arrangement.Horizontal,
    private val verticalArrangement: Arrangement.Vertical,
    private val horizontalAlignment: Alignment.Horizontal,
    private val verticalAlignment: Alignment.Vertical,
) : MeasurePolicy {
    /*
     * What each child asks of the stack, read again on every measure into arrays kept from
     * one measure to the next and made again only when the number of children changes, so a
     * stack measured every frame (a width animating in it) allocates nothing for them.
     */
    private var weightValues = FloatArray(0)
    private var weightFill = BooleanArray(0)
    /** The smallest main-axis size each child states, in dp, and `NaN` where it states none. Zero is a statement. */
    private var statedFloor = FloatArray(0)
    private var intrinsicSafe = BooleanArray(0)
    private var shares = IntArray(0)
    private var floors = IntArray(0)
    /** The weighted children that do not have their share yet. */
    private var open = BooleanArray(0)
    private var places = arrayOfNulls<androidx.compose.ui.layout.Placeable>(0)
    private var sizes = IntArray(0)
    private var positions = IntArray(0)

    private fun isWeighted(index: Int): Boolean = weightValues[index] > 0f

    private fun totalWeight(): Float {
        var total = 0f
        for (index in weightValues.indices) total += weightValues[index]
        return total
    }

    /** Reads what each of [children] asks of the stack, in their order. */
    private fun read(children: List<IntrinsicMeasurable>) {
        val count = children.size
        if (weightValues.size != count) {
            weightValues = FloatArray(count)
            weightFill = BooleanArray(count)
            statedFloor = FloatArray(count)
            intrinsicSafe = BooleanArray(count)
            shares = IntArray(count)
            floors = IntArray(count)
            open = BooleanArray(count)
            places = arrayOfNulls(count)
            sizes = IntArray(count)
            positions = IntArray(count)
        }
        for (index in 0 until count) {
            val node = (children[index].parentData as? LayoutIdParentData)?.layoutId as? Node
            var weight = 0f
            var fill = false
            var floor = Float.NaN
            if (node != null) {
                val slots = node.modifiers
                for (slot in 0 until slots.size) {
                    when (val value = slots[slot]) {
                        // The last one decides, and one that is not over zero asks for no weight.
                        is ProtocolModifier.Weight -> { weight = if (value.value > 0f) value.value else 0f; fill = true }
                        is ProtocolModifier.WeightUnfilled -> { weight = if (value.value > 0f) value.value else 0f; fill = false }
                        is ProtocolModifier.SizeIn -> {
                            val stated = if (horizontal) value.minWidth else value.minHeight
                            if (!stated.isNaN()) floor = stated
                        }
                        else -> Unit
                    }
                }
            }
            weightValues[index] = weight
            weightFill[index] = fill
            statedFloor[index] = floor
            intrinsicSafe[index] = node == null || !table.hasUnboundedScrollingDescendant(node.id, horizontal)
        }
    }

    private fun spacing(scope: androidx.compose.ui.unit.Density): Int = with(scope) {
        (if (horizontal) horizontalArrangement.spacing else verticalArrangement.spacing).roundToPx()
    }

    private fun childConstraints(min: Int, max: Int, crossMax: Int) = if (horizontal) {
        Constraints.fitPrioritizingWidth(min, max, 0, crossMax)
    } else {
        Constraints.fitPrioritizingHeight(0, crossMax, min, max)
    }

    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        read(measurables)
        val count = measurables.size
        val mainMax = if (horizontal) constraints.maxWidth else constraints.maxHeight
        val mainMin = if (horizontal) constraints.minWidth else constraints.minHeight
        val crossMax = if (horizontal) constraints.maxHeight else constraints.maxWidth
        val gap = spacing(this)
        var fixed = 0
        val gaps = gap * (count - 1).coerceAtLeast(0)
        for (index in 0 until count) {
            if (!isWeighted(index)) {
                val available = if (mainMax == Constraints.Infinity) mainMax else (mainMax - fixed - gaps).coerceAtLeast(0)
                val place = measurables[index].measure(childConstraints(0, available, crossMax))
                places[index] = place
                fixed += if (horizontal) place.width else place.height
            }
        }
        val target = if (mainMax == Constraints.Infinity) mainMin else mainMax
        val remaining = (target - fixed - gaps).coerceAtLeast(0)
        shareRemaining(measurables, remaining, crossMax, bounded = mainMax != Constraints.Infinity)
        for (index in 0 until count) {
            if (!isWeighted(index)) continue
            val measurable = measurables[index]
            val share = shares[index]
            places[index] = if (weightFill[index]) {
                val size = share.coerceAtMost(Constraints.Infinity - 1)
                measurable.measure(childConstraints(size, size, crossMax))
            } else {
                val max = if (mainMax == Constraints.Infinity && mainMin == 0) Constraints.Infinity else share.coerceAtMost(Constraints.Infinity - 1)
                measurable.measure(childConstraints(0, max, crossMax))
            }
        }
        var contentMainLong = gaps.toLong()
        var contentCross = 0
        for (index in 0 until count) {
            val place = places[index]!!
            sizes[index] = if (horizontal) place.width else place.height
            contentMainLong += sizes[index]
            contentCross = maxOf(contentCross, if (horizontal) place.height else place.width)
        }
        val contentMain = contentMainLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val main = if (horizontal) constraints.constrainWidth(contentMain) else constraints.constrainHeight(contentMain)
        val cross = if (horizontal) constraints.constrainHeight(contentCross) else constraints.constrainWidth(contentCross)
        if (horizontal) with(horizontalArrangement) { arrange(main, sizes, layoutDirection, positions) }
        else with(verticalArrangement) { arrange(main, sizes, positions) }
        return layout(if (horizontal) main else cross, if (horizontal) cross else main) {
            for (index in 0 until count) {
                val place = places[index]!!
                if (horizontal) place.place(positions[index], verticalAlignment.align(place.height, cross))
                else place.place(horizontalAlignment.align(place.width, cross, layoutDirection), positions[index])
            }
        }
    }

    private fun IntrinsicMeasureScope.mainIntrinsic(children: List<IntrinsicMeasurable>, cross: Int, min: Boolean): Int {
        read(children)
        val gap = spacing(this) * (children.size - 1).coerceAtLeast(0)
        val sizes = children.mapIndexed { index, child -> intrinsic(index) {
            if (horizontal) {
                if (min) child.minIntrinsicWidth(cross) else child.maxIntrinsicWidth(cross)
            } else {
                if (min) child.minIntrinsicHeight(cross) else child.maxIntrinsicHeight(cross)
            }
        } }
        val unit = sizes.indices.filter { isWeighted(it) }.maxOfOrNull { sizes[it] / weightValues[it] } ?: 0f
        val weighted = (unit * totalWeight()).roundToInt()
        return (sizes.indices.filter { !isWeighted(it) }.sumOf { sizes[it].toLong() } + weighted + gap)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun IntrinsicMeasureScope.crossIntrinsic(children: List<IntrinsicMeasurable>, main: Int, min: Boolean): Int {
        read(children)
        // The sizes measuring will give the weighted children, so the cross size is the one
        // their content has at the size it is drawn at.
        val shared = main != Constraints.Infinity && totalWeight() > 0f
        if (shared) {
        } else {
            val gap = spacing(this) * (children.size - 1).coerceAtLeast(0)
            val fixed = children.indices.filter { !isWeighted(it) }.map { index ->
                val child = children[index]
                intrinsic(index) { if (horizontal) child.maxIntrinsicWidth(Constraints.Infinity) else child.maxIntrinsicHeight(Constraints.Infinity) }
            }.fold(0L) { sum, value -> sum + value }
            val remaining = (main.toLong() - fixed - gap).coerceAtLeast(0).toInt()
            shareRemaining(children, remaining, Constraints.Infinity, bounded = true)
        }
        return children.indices.maxOfOrNull { index ->
            val child = children[index]
            val size = if (!shared || !isWeighted(index)) Constraints.Infinity else shares[index]
            intrinsic(index) { if (horizontal) {
                if (min) child.minIntrinsicHeight(size) else child.maxIntrinsicHeight(size)
            } else {
                if (min) child.minIntrinsicWidth(size) else child.maxIntrinsicWidth(size)
            } }
        } ?: 0
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        if (horizontal) mainIntrinsic(measurables, height, true) else crossIntrinsic(measurables, height, true)
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        if (horizontal) mainIntrinsic(measurables, height, false) else crossIntrinsic(measurables, height, false)
    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        if (horizontal) crossIntrinsic(measurables, width, true) else mainIntrinsic(measurables, width, true)
    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        if (horizontal) crossIntrinsic(measurables, width, false) else mainIntrinsic(measurables, width, false)

    /**
     * Splits [remaining] between the weighted children, into [shares]. A filled child is
     * never given less than its floor, and the room that floor takes comes out of the other
     * weighted children rather than past the parent's edge. The floor is the main-axis minimum
     * the child states. One that states none has its minimum intrinsic size, so text keeps its
     * longest word: the difference CSS makes between `min-width: 0` and `min-width: auto`.
     * When the parent is bounded and the floors alone do not fit, the parent's bound wins and the
     * floors shrink in proportion, so no child runs past the parent.
     */
    private fun Density.shareRemaining(measurables: List<IntrinsicMeasurable>, remaining: Int, crossMax: Int, bounded: Boolean) {
        val count = measurables.size
        var last = -1
        var floorSum = 0L
        for (index in 0 until count) {
            shares[index] = 0
            floors[index] = 0
            open[index] = isWeighted(index)
            if (!open[index]) continue
            last = index
            if (weightFill[index]) {
                val measurable = measurables[index]
                val floor = if (statedFloor[index].isNaN()) {
                    intrinsic(index) {
                        if (horizontal) measurable.minIntrinsicWidth(crossMax) else measurable.minIntrinsicHeight(crossMax)
                    }
                } else {
                    statedFloor[index].dp.roundToPx()
                }
                floors[index] = floor.coerceAtLeast(0)
            }
            floorSum += floors[index]
        }
        if (last < 0) return
        var room = remaining
        if (bounded && floorSum > room) {
            var given = 0
            for (index in 0..last) {
                if (!open[index]) continue
                val share = if (index == last) room - given else (floors[index].toLong() * room / floorSum).toInt()
                shares[index] = share
                given += share
            }
            return
        }
        // Children whose floor is over their part keep the floor, and the rest share what that
        // leaves, until every one that is left has at least its floor.
        var total = openWeight()
        while (total > 0.0) {
            val before = room
            var pinned = false
            for (index in 0 until count) {
                if (!open[index] || floors[index] <= before * weightValues[index] / total) continue
                shares[index] = floors[index]
                room -= floors[index]
                open[index] = false
                pinned = true
            }
            if (!pinned) break
            total = openWeight()
        }
        last = -1
        for (index in 0 until count) if (open[index]) last = index
        if (last < 0) return
        room = room.coerceAtLeast(0)
        var distributed = 0
        for (index in 0..last) {
            if (!open[index]) continue
            val share = if (index == last) {
                room - distributed
            } else {
                (room * weightValues[index] / total).roundToInt().coerceAtMost((room - distributed).coerceAtLeast(0))
            }
            shares[index] = share
            distributed += share
        }
    }

    /** The weights of the children still sharing the room. */
    private fun openWeight(): Double {
        var total = 0.0
        for (index in open.indices) if (open[index]) total += weightValues[index].toDouble()
        return total
    }

    private inline fun intrinsic(index: Int, query: () -> Int): Int {
        if (!intrinsicSafe[index]) return 0
        return try { query() } catch (_: IllegalStateException) { 0 }
    }
}

/** The widgets that scroll by themselves and take whatever length they are offered. */
private val SCROLLERS = setOf(WidgetKind.LazyColumn, WidgetKind.LazyRow, WidgetKind.LazyGrid, WidgetKind.ScrollColumn, WidgetKind.ScrollRow)

/** Read by index, so asking it while measuring every frame allocates nothing. */
private fun NodeModifiers.hasDefiniteCrossAxisSize(horizontal: Boolean): Boolean {
    for (index in 0 until size) {
        val it = this[index]
        val definite = if (horizontal) {
            (it is ProtocolModifier.Height && it.value >= 0f && it.value.isFinite()) ||
                (it is ProtocolModifier.Size && it.height >= 0f && it.height.isFinite()) ||
                (it is ProtocolModifier.RequiredSize && it.height >= 0f && it.height.isFinite())
        } else {
            (it is ProtocolModifier.Width && it.value >= 0f && it.value.isFinite()) ||
                (it is ProtocolModifier.Size && it.width >= 0f && it.width.isFinite()) ||
                (it is ProtocolModifier.RequiredSize && it.width >= 0f && it.width.isFinite())
        }
        if (definite) return true
    }
    return false
}

private fun NodeTable.hasUnboundedScrollingDescendant(id: Int, horizontal: Boolean): Boolean {
    val node = node(id) ?: return false
    if (node.modifiers.hasDefiniteCrossAxisSize(horizontal)) return false
    if (node.widget in SCROLLERS) return true
    val children = node.children
    for (index in 0 until children.size) {
        if (hasUnboundedScrollingDescendant(children[index], horizontal)) return true
    }
    return false
}

/**
 * Children of a Column: weight is applied here because `Modifier.weight` exists only inside
 * `ColumnScope`. Every layout that stacks its children vertically draws them through this,
 * so a weighted child is given its share wherever it is hosted and not only under a Column.
 */
@Composable
internal fun ColumnScope.Children(
    node: Node,
    table: NodeTable,
    dispatcher: EventDispatcher,
    snap: ItemStartSnap? = null,
) {
    // `key` keeps each child's state attached to its Host node id across Move mutations.
    node.children.forEach { childId -> key(childId) { WeightedChild(childId, table, dispatcher, snap) } }
}

@Composable
private fun ColumnScope.WeightedChild(
    childId: Int,
    table: NodeTable,
    dispatcher: EventDispatcher,
    snap: ItemStartSnap?,
) {
    // Its own composable, so reading the child's modifier list subscribes this scope alone
    // and a `SetModifier` on one child cannot invalidate its siblings.
    val weight = table.node(childId)?.modifiers?.weightOf()
    val weighted = if (weight == null) Modifier else Modifier.weight(weight.value, fill = weight.fill)
    RenderNode(childId, table, dispatcher, if (snap == null) weighted else weighted.then(snap.child(childId)))
}

@Composable
internal fun RowScope.Children(
    node: Node,
    table: NodeTable,
    dispatcher: EventDispatcher,
    snap: ItemStartSnap? = null,
) {
    node.children.forEach { childId -> key(childId) { WeightedChild(childId, table, dispatcher, snap) } }
}

@Composable
private fun RowScope.WeightedChild(
    childId: Int,
    table: NodeTable,
    dispatcher: EventDispatcher,
    snap: ItemStartSnap?,
) {
    val weight = table.node(childId)?.modifiers?.weightOf()
    val weighted = if (weight == null) Modifier else Modifier.weight(weight.value, fill = weight.fill)
    RenderNode(childId, table, dispatcher, if (snap == null) weighted else weighted.then(snap.child(childId)))
}

/**
 * A Box has no weight axis, so its children are drawn as they are.
 *
 * Except the one action a screen is about. A Box is how a screen holds its page, so an
 * action declared in one belongs to that page and is laid over it, at the corner the design
 * system names, without taking any of the room the page is laid out in.
 */
@Composable
private fun BoxScope.Children(node: Node, table: NodeTable, dispatcher: EventDispatcher) {
    // A child that asked for a `Backdrop` blurs the children drawn before it, so those are
    // recorded for it. A box without such a child, or with it first, records nothing.
    //
    // Whether any child has one is counted on this box by the table, so a box without one
    // reads no child's state to find out. Only a box with one looks for the last.
    val lastBackdrop = if (node.childKinds.anyBackdrop) {
        node.children.indexOfLast { childId ->
            table.node(childId)?.modifiers?.any { it is ProtocolModifier.Backdrop } == true
        }
    } else {
        -1
    }
    val behind = if (lastBackdrop > 0) rememberBackdropSource() else null
    node.children.forEachIndexed { index, childId ->
        key(childId) {
            if (table.node(childId)?.widget == WidgetKind.FloatingAction) {
                FloatingActionArea(LocalDesignTheme.current) { RenderNode(childId, table, dispatcher) }
            } else {
                BoxChild(childId, table, dispatcher, behind, index < lastBackdrop, index)
            }
        }
    }
}

/**
 * One child of a box. Its own composable, so what it reads of the child's modifiers
 * subscribes this scope alone and never the box.
 */
@Composable
private fun BoxScope.BoxChild(
    childId: Int,
    table: NodeTable,
    dispatcher: EventDispatcher,
    behind: BackdropSource?,
    beforeBackdrop: Boolean,
    index: Int,
) {
    val modifiers = table.node(childId)?.modifiers
    val matchesParent = modifiers?.any { it is ProtocolModifier.MatchParentSize } == true
    val placed = if (matchesParent) Modifier.matchParentSize() else Modifier
    when {
        behind == null -> RenderNode(childId, table, dispatcher, placed)
        modifiers?.any { it is ProtocolModifier.Backdrop } == true ->
            CompositionLocalProvider(LocalAppBackdrop provides behind) {
                RenderNode(childId, table, dispatcher, placed)
            }
        beforeBackdrop -> RenderNode(childId, table, dispatcher, placed.recordsBackdrop(behind, index))
        else -> RenderNode(childId, table, dispatcher, placed)
    }
}

/** The label of a Button follows the design system's button type role unless overridden. */
internal fun Node.buttonTextStyle(theme: ResolvedTheme, role: TypeRole) = textStyle(theme, role)

/**
 * Where a frame's measuring goes, by kind of node, for a profile of a resize. Off unless a
 * measurement switches it on before the content is composed; when off it adds nothing to any
 * node. Each node's time is its own: what its children took is taken out of it, so a kind's
 * total is what measuring nodes of that kind cost in themselves.
 */
object LayoutProfile {
    var enabled = false

    private class Entry(var nanos: Long = 0, var count: Int = 0)

    private val totals = HashMap<String, Entry>()
    private val childNanos = ArrayList<Long>()

    fun modifier(kind: String): Modifier = Modifier.layout { measurable, constraints ->
        childNanos.add(0L)
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        val placeable = measurable.measure(constraints)
        val inclusive = started.elapsedNow().inWholeNanoseconds
        val children = childNanos.removeAt(childNanos.size - 1)
        if (childNanos.isNotEmpty()) childNanos[childNanos.size - 1] = childNanos[childNanos.size - 1] + inclusive
        val entry = totals.getOrPut(kind) { Entry() }
        entry.nanos += inclusive - children
        entry.count++
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    /** Clears what was gathered. */
    fun reset() {
        totals.clear()
        childNanos.clear()
    }

    /** Kinds by their own measuring time, most first: kind, milliseconds, nodes measured. */
    fun snapshot(): List<Triple<String, Double, Int>> =
        totals.entries.map { Triple(it.key, it.value.nanos / 1e6, it.value.count) }.sortedByDescending { it.second }
}

/**
 * The containers that become focus targets when they listen for keys or take text input. An
 * element of an HTML page is drawn as an `AbsoluteBox`.
 */
private val KeyFocusTargets = setOf(
    WidgetKind.Box,
    WidgetKind.Column,
    WidgetKind.Row,
    WidgetKind.AbsoluteBox,
    WidgetKind.FileDropTarget,
)

/**
 * Holds a node with the `Sticky` modifier at the start edge of the scrolling container it is
 * in, however far that container has scrolled, and draws it over what scrolls under it.
 *
 * Outside every other modifier the node has, so its background, border and clip move with
 * it; applied inside them, the content stayed while its background scrolled away. The scroll
 * position is read at placement, so scrolling moves the node without recomposing it. A
 * node nested deeper in the container (a cell in one line of a table) is held the same way,
 * because its line starts where the container's content starts. Outside a scrolling
 * container the modifier does nothing.
 */
@Composable
private fun Modifier.sticky(node: Node): Modifier {
    if (node.modifiers.none { it is dev.darkpyonix.composerust.protocol.Modifier.Sticky }) return this
    val scroll = LocalScrollState.current ?: return this
    val horizontal = LocalScrollIsHorizontal.current
    return this
        .zIndex(1f)
        .offset { if (horizontal) IntOffset(scroll.value, 0) else IntOffset(0, scroll.value) }
}

/**
 * Grows the area that takes a node's presses to the size its `MinTouchTarget` asks for.
 *
 * Only the margin around the drawn box is handled here. A press on the box itself is the
 * node's own, through the press handling it always had; a press in the margin is turned
 * into the event a press on the box would have sent: a click for a node with a click
 * handler, and for a selection control the state a press would ask for. A node with no
 * such handler, or disabled, takes nothing in the margin. Nothing is attached to a node
 * without the modifier.
 */
@Composable
private fun Modifier.minTouchTarget(node: Node, dispatcher: EventDispatcher): Modifier {
    val target = node.modifiers.lastOrNull {
        it is dev.darkpyonix.composerust.protocol.Modifier.MinTouchTarget
    } as? dev.darkpyonix.composerust.protocol.Modifier.MinTouchTarget ?: return this
    val size = target.size.takeIf { it.isFinite() && it > 0f } ?: return this
    val area = remember(node.id) { HitArea() }
    val enabled = node.flag(PropertyKind.Enabled, default = true)
    val clickHandler = (node.modifiers.lastOrNull { it is dev.darkpyonix.composerust.protocol.Modifier.Clickable }
        as? dev.darkpyonix.composerust.protocol.Modifier.Clickable)?.handlerId
        ?: node.handler(PropertyKind.OnClick)
    val valueHandler = node.handler(PropertyKind.OnValueChange)
    val press: (() -> Unit)? = when {
        !enabled -> null
        node.widget == WidgetKind.Checkbox || node.widget == WidgetKind.Switch -> valueHandler?.let { id ->
            {
                // A press on a mixed box asks for checked, as the box itself does.
                val checked = node.flag(PropertyKind.Checked, default = false) &&
                    !node.flag(PropertyKind.Indeterminate, default = false)
                dispatcher.dispatch(HostEvent.ValueChanged(node.id, id, if (checked) 0.0 else 1.0))
            }
        }
        node.widget == WidgetKind.RadioButton -> valueHandler?.let { id ->
            { dispatcher.dispatch(HostEvent.ValueChanged(node.id, id, 1.0)) }
        }
        else -> clickHandler?.let { id -> { dispatcher.dispatch(HostEvent.Clicked(node.id, id)) } }
    }
    val latest = rememberUpdatedState(press)
    val margin = Modifier.pointerInput(area) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (area.isOnDrawnBox(down.position) || latest.value == null) return@awaitEachGesture
            down.consume()
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            up.consume()
            val position = up.position
            val inside = position.x >= 0f && position.y >= 0f &&
                position.x < this.size.width && position.y < this.size.height
            if (inside) latest.value?.invoke()
        }
    }
    return minimumHitArea(size.dp, area, margin)
}

/** A `WebView` node's settings, as its properties say now. */
internal fun Node.webViewSettings(): dev.darkpyonix.composerust.foundation.WebViewSettings {
    fun textOrNull(kind: PropertyKind): String? = (props[kind] as? PropertyValue.Text)?.value?.takeIf { it.isNotEmpty() }
    fun list(kind: PropertyKind): List<String> =
        bytes(kind)?.let { dev.darkpyonix.composerust.protocol.WebViewWire.decodeStringList(it) }.orEmpty()
    return dev.darkpyonix.composerust.foundation.WebViewSettings(
        url = textOrNull(PropertyKind.WebUrl),
        html = textOrNull(PropertyKind.WebHtml),
        baseUrl = textOrNull(PropertyKind.WebBaseUrl),
        devTools = flag(PropertyKind.WebDevTools, default = false),
        profile = textOrNull(PropertyKind.WebProfile),
        documentStartScripts = list(PropertyKind.WebDocumentStartScripts),
        userAgentSuffix = textOrNull(PropertyKind.WebUserAgentSuffix),
        schemes = list(PropertyKind.WebSchemes),
        allowedOrigins = list(PropertyKind.WebAllowedOrigins),
        fileRoot = textOrNull(PropertyKind.WebFileRoot),
    )
}

/** A `WebText` event before its text, and a `WebResourceRequest` event before its parts. */
private const val WEB_TEXT_HEAD = 32
private const val WEB_REQUEST_HEAD = 40

/**
 * What a `WebView` node's page does, as events for the Host, each to the handler the node
 * has for it now. A navigation is asked synchronously, because the Host's answer decides it.
 * The rest wait for the next frame: the page reports from inside a batch (a script that cannot
 * run fails at once) and from inside composition (a view that cannot be made), and neither
 * may enter the Host.
 */
internal class WebViewEventSink(
    private val node: Node,
    var dispatcher: EventDispatcher,
) : dev.darkpyonix.composerust.foundation.WebViewNodeEvents {
    private val outbox = ArrayList<HostEvent>()
    val generation = mutableIntStateOf(0)

    /**
     * The largest event the connection's dispatch buffer will build, record and the content
     * that follows it together. A page report larger than this is never sent: a request
     * ends as a network error, and any other report is dropped with one `ProtocolError`
     * that names its size. A test lowers it rather than building an event that large.
     */
    internal var maxEventBytes: Int = dev.darkpyonix.composerust.ui.platform.GrowingEventBuffer.MAX_BYTES

    /** Whether an event of [length] bytes fits the dispatch buffer. */
    private fun fits(length: Long): Boolean = length <= maxEventBytes

    /** Whether an event of [length] bytes fits, after reporting once that it does not. */
    private fun fitsOrReport(length: Long, what: String): Boolean {
        if (fits(length)) return true
        // Posted for the frame like the reports themselves: a page can report from inside
        // a batch, and nothing may enter the Host from there.
        outbox.add(
            HostEvent.ProtocolError(
                nodeId = node.id,
                handlerId = 0,
                code = TableError.INVALID_WEB_COMMAND,
                message = "web view ${node.id}: $what of $length bytes is larger than the " +
                    "$maxEventBytes bytes one event can carry to the Host, and was dropped",
            ),
        )
        generation.intValue++
        return false
    }

    val hasPending: Boolean get() = outbox.isNotEmpty()

    fun flush() {
        if (outbox.isEmpty()) return
        val drained = outbox.toList()
        outbox.clear()
        drained.forEach { dispatcher.dispatch(it) }
    }

    private fun post(kind: PropertyKind, make: (handler: Long) -> HostEvent) {
        val handler = node.handler(kind) ?: return
        outbox += make(handler)
        generation.intValue++
    }

    private fun text(kind: PropertyKind, flags: Int, text: String, requestId: Long = 0L) {
        if (node.handler(kind) == null) return
        if (!fitsOrReport(WEB_TEXT_HEAD.toLong() + text.encodeToByteArray().size, "a ${kind.name} report")) return
        val id = requestId.toInt()
        val nodeId = node.id
        post(kind) { handler ->
            when (kind) {
                PropertyKind.OnWebViewUnavailable -> HostEvent.WebViewUnavailable(nodeId, handler, id, flags, text)
                PropertyKind.OnWebNewWindowRequested -> HostEvent.WebNewWindowRequested(nodeId, handler, id, flags, text)
                PropertyKind.OnWebLoadFinished -> HostEvent.WebLoadFinished(nodeId, handler, id, flags, text)
                PropertyKind.OnWebTitleChanged -> HostEvent.WebTitleChanged(nodeId, handler, id, flags, text)
                PropertyKind.OnWebMessage -> HostEvent.WebMessage(nodeId, handler, id, flags, text)
                PropertyKind.OnWebResourceCancelled -> HostEvent.WebResourceCancelled(nodeId, handler, id, flags, text)
                PropertyKind.OnWebScriptResult -> HostEvent.WebScriptResult(nodeId, handler, id, flags, text)
                PropertyKind.OnWebFocusLeaving -> HostEvent.WebFocusLeaving(nodeId, handler, id, flags, text)
                PropertyKind.OnWebProcessGone -> HostEvent.WebProcessGone(nodeId, handler, id, flags, text)
                else -> error("$kind carries no page text")
            }
        }
    }

    override fun unavailable(reason: String) = text(PropertyKind.OnWebViewUnavailable, 0, reason)

    override fun navigationStarting(url: String, userInitiated: Boolean): dev.darkpyonix.composerust.foundation.WebNavigationVerdict {
        val handler = node.handler(PropertyKind.OnWebNavigationStarting)
            ?: return dev.darkpyonix.composerust.foundation.WebNavigationVerdict.NoHandler
        // What the page said before goes first, so the Host hears it in order.
        flush()
        // A URL too long to send is decided by the renderer's own policy, as with no handler.
        if (!fitsOrReport(WEB_TEXT_HEAD.toLong() + url.encodeToByteArray().size, "a navigation's URL")) {
            return dev.darkpyonix.composerust.foundation.WebNavigationVerdict.NoHandler
        }
        val flags = if (userInitiated) dev.darkpyonix.composerust.protocol.WebViewWire.FLAG_USER_INITIATED else 0
        val consumed = dispatcher.dispatch(HostEvent.WebNavigationStarting(node.id, handler, 0, flags, url))
        return if (consumed) {
            dev.darkpyonix.composerust.foundation.WebNavigationVerdict.Consumed
        } else {
            dev.darkpyonix.composerust.foundation.WebNavigationVerdict.Allowed
        }
    }

    override fun newWindowRequested(url: String, userInitiated: Boolean) = text(
        PropertyKind.OnWebNewWindowRequested,
        if (userInitiated) dev.darkpyonix.composerust.protocol.WebViewWire.FLAG_USER_INITIATED else 0,
        url,
    )

    override fun loadFinished(url: String, success: Boolean) =
        text(PropertyKind.OnWebLoadFinished, if (success) dev.darkpyonix.composerust.protocol.WebViewWire.FLAG_SUCCESS else 0, url)

    override fun titleChanged(title: String) = text(PropertyKind.OnWebTitleChanged, 0, title)

    override fun message(json: String) = text(PropertyKind.OnWebMessage, 0, json)

    override fun resourceRequested(requestId: Long, url: String, method: String, headers: Map<String, String>, body: ByteArray?) {
        val handler = node.handler(PropertyKind.OnWebResourceRequested)
        val pairs = buildString {
            for ((name, value) in headers) {
                append(name).append('\u0000').append(value).append('\u0000')
            }
        }
        val bytes = body ?: ByteArray(0)
        if (handler == null) {
            // Nobody would answer it: the page sees a network error now rather than after
            // the wait.
            node.webView?.fail(requestId)
            return
        }
        // Parts too long for the record follow it in the same buffer, so the only limit is
        // the buffer's own. A request past it ends as a network error, and the Host's
        // handler never sees a part of it.
        val length = WEB_REQUEST_HEAD.toLong() + method.encodeToByteArray().size +
            url.encodeToByteArray().size + pairs.encodeToByteArray().size + bytes.size
        if (!fits(length)) {
            node.webView?.fail(requestId)
            return
        }
        outbox += HostEvent.WebResourceRequested(node.id, handler, requestId.toInt(), method, url, pairs, bytes)
        generation.intValue++
    }

    override fun resourceCancelled(requestId: Long) = text(PropertyKind.OnWebResourceCancelled, 0, "", requestId)

    override fun scriptResult(requestId: Long, result: Result<String>) {
        val error = result.exceptionOrNull()
        if (error == null) {
            text(PropertyKind.OnWebScriptResult, 0, result.getOrThrow(), requestId)
        } else {
            text(
                PropertyKind.OnWebScriptResult,
                dev.darkpyonix.composerust.protocol.WebViewWire.FLAG_ERROR,
                error.message ?: error.toString(),
                requestId,
            )
        }
    }

    override fun focusLeaving(forward: Boolean) = text(
        PropertyKind.OnWebFocusLeaving,
        if (forward) dev.darkpyonix.composerust.protocol.WebViewWire.FOCUS_FORWARD else dev.darkpyonix.composerust.protocol.WebViewWire.FOCUS_BACKWARD,
        "",
    )

    override fun processGone(reason: String) = text(PropertyKind.OnWebProcessGone, 0, reason)
}

/** A `WebView` node: its view in the node's platform view slot, its children in its place until the page shows. */
@Composable
private fun WebViewContent(node: Node, modifier: Modifier, table: NodeTable, dispatcher: EventDispatcher) {
    val sink = remember(node) { WebViewEventSink(node, dispatcher) }
    sink.dispatcher = dispatcher
    LaunchedEffect(sink) {
        snapshotFlow { sink.generation.intValue }.collect {
            while (sink.hasPending) androidx.compose.runtime.withFrameNanos { sink.flush() }
        }
    }
    // Read here so a change to any of them recomposes this node, and only then is the
    // settings value made again.
    val keys = WEB_SETTING_PROPERTIES.map { node.props[it] }
    val settings = remember(keys) { node.webViewSettings() }
    val visible = node.flag(PropertyKind.NativeVisible, default = true)
    val focus = node.nativeFocusRequest
    dev.darkpyonix.composerust.foundation.HostWebView(
        nodeId = node.id,
        modifier = modifier,
        settings = settings,
        visible = visible,
        events = sink,
        onNode = { view -> node.webView = view },
        focus = focus?.focus,
        focusRevision = focus?.revision ?: 0L,
    ) {
        Children(node, table, dispatcher)
    }
}

/** The properties a `WebView`'s settings are made from. */
private val WEB_SETTING_PROPERTIES = listOf(
    PropertyKind.WebUrl,
    PropertyKind.WebHtml,
    PropertyKind.WebBaseUrl,
    PropertyKind.WebDevTools,
    PropertyKind.WebProfile,
    PropertyKind.WebDocumentStartScripts,
    PropertyKind.WebUserAgentSuffix,
    PropertyKind.WebSchemes,
    PropertyKind.WebAllowedOrigins,
    PropertyKind.WebFileRoot,
)
