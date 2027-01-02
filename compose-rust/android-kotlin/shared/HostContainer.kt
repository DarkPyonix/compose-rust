package dev.darkpyonix.composerust.foundation

import dev.darkpyonix.composerust.design.OverlayKind
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import dev.darkpyonix.composerust.design.CaptionTitleAlignment
import dev.darkpyonix.composerust.design.platformCaption
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.TypeRole
import dev.darkpyonix.composerust.ui.textStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.design.ContainerRole
import dev.darkpyonix.composerust.design.ContainerStyle
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.SurfaceMaterial
import dev.darkpyonix.composerust.design.glassLift
import dev.darkpyonix.composerust.design.glassSurface
import dev.darkpyonix.composerust.protocol.ButtonVariant
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.ui.node.OnGlass
import dev.darkpyonix.composerust.ui.variant
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.SpaceRole
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.runtime.LocalWindowCaption
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.Children
import dev.darkpyonix.composerust.ui.node.RenderNode
import dev.darkpyonix.composerust.ui.NodePress
import dev.darkpyonix.composerust.ui.NodeSurface
import dev.darkpyonix.composerust.ui.resolvedShape
import dev.darkpyonix.composerust.ui.toComposeModifier
import dev.darkpyonix.composerust.ui.cornerCurve
import dev.darkpyonix.composerust.ui.withCornerCurve
import dev.darkpyonix.composerust.ui.weightOf
import dev.darkpyonix.composerust.design.liftsOffThePage
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import dev.darkpyonix.composerust.design.LocalGlassBackdrop
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.ui.node.hostTestTag
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.node.TableError

/** True when the Host set a shape modifier of its own, which replaces the default shape. */
internal fun Node.setsOwnShape(): Boolean =
    modifiers.any {
        it is ProtocolModifier.Shape ||
            it is ProtocolModifier.ShapeRole ||
            it is ProtocolModifier.CornerEach
    }

/**
 * The corner this widget is drawn with: the one the Host asked for if it asked, and
 * [systemShape], the design system's corner for this kind of widget, otherwise.
 */
internal fun Node.containerShape(systemShape: Shape, theme: ResolvedTheme): Shape =
    if (setsOwnShape()) {
        modifiers.resolvedShape(theme)
    } else {
        systemShape.withCornerCurve(modifiers.cornerCurve())
    }

/** True when the Host set a resting height of its own, which then replaces the default. */
internal fun Node.setsOwnElevation(): Boolean =
    modifiers.any { it is ProtocolModifier.Elevation }

/**
 * True when the Host filled this container itself, which then replaces the design
 * system's fill rather than sitting behind it.
 *
 * A background in the Modifier chain is drawn before the container style's fill, so the
 * style's fill covers it and the only part that survives is whatever falls outside the
 * style's shape. An application that asked for a panel in the reading ink got a ring of
 * that ink around a panel in the usual colour, with its text set in the surface colour
 * and therefore invisible.
 */
internal fun Node.setsOwnBackground(): Boolean =
    modifiers.any { it is ProtocolModifier.Background }

internal fun Node.setsOwnBorder(): Boolean =
    modifiers.any { it is ProtocolModifier.Border || it is ProtocolModifier.BorderEach }

internal fun Node.setsOwnPadding(): Boolean =
    modifiers.any {
        it is ProtocolModifier.Padding ||
            it is ProtocolModifier.PaddingEach ||
            it is ProtocolModifier.PaddingRole
    }

/** The paddings the Host set itself, for a widget that puts them round a part of what it draws. */
internal fun Node.ownPadding(theme: ResolvedTheme): Modifier =
    modifiers.fold<ProtocolModifier, Modifier>(Modifier) { chain, value ->
        when (value) {
            is ProtocolModifier.Padding -> chain.padding(value.value.dp)
            is ProtocolModifier.PaddingEach ->
                chain.padding(value.start.dp, value.top.dp, value.end.dp, value.bottom.dp)
            is ProtocolModifier.PaddingRole -> chain.padding(theme.space(value.role))
            else -> chain
        }
    }

/**
 * Background, corner, stroke, resting height and inner padding for a container role.
 *
 * The node's own modifiers have already been applied to [modifier], so anything the Host
 * set wins: its `Background` replaces this one and its `Elevation` replaces the resting
 * height instead of adding to it. Everything it did not set still comes from the design
 * system, so a recoloured panel keeps that system's corner, stroke and inner padding.
 */
@Composable
internal fun Modifier.containerDecoration(
    node: Node,
    style: ContainerStyle,
    theme: ResolvedTheme,
    /** True for a menu, a dialog or a tooltip: a sheet over the page rather than in it. */
    overlay: Boolean = false,
    role: ContainerRole? = null,
): Modifier {
    val shape = (if (node.setsOwnShape()) {
        node.containerShape(style.shape, theme)
    } else if (overlay) {
        when (role) {
            ContainerRole.Dialog -> theme.overlay?.dialogCornerRadius?.takeIf { it > 0 }?.let { RoundedCornerShape(it.dp) }
            ContainerRole.Menu -> theme.overlay?.popupCornerRadius?.takeIf { it > 0 }?.let { RoundedCornerShape(it.dp) }
            else -> null
        } ?: style.shape
    } else {
        style.shape
    }).withCornerCurve(node.modifiers.cornerCurve())
    val effectiveElevation = if (node.setsOwnElevation()) {
        0.dp
    } else if (overlay) {
        when (role) {
            ContainerRole.Dialog -> theme.overlay?.dialogElevation?.takeIf { it > 0 }?.let { it.dp }
            ContainerRole.Menu -> theme.overlay?.popupElevation?.takeIf { it > 0 }?.let { it.dp }
            else -> null
        } ?: style.elevation
    } else {
        style.elevation
    }
    // A sheet over the page is cut out of any platform view under it, with its shadow, so
    // it shows on top of the view.
    val above = if (overlay) {
        this.nativeViewOverlay(shape, shadowReach(if (node.setsOwnElevation()) 0.dp else effectiveElevation))
    } else {
        this
    }
    val raised = if (node.setsOwnElevation() || effectiveElevation.value <= 0f) {
        above
    } else {
        theme.rules.elevation(above, effectiveElevation, shape, theme, tinted = !node.setsOwnBackground())
    }
    val material = style.material
    // A Host that named its own Background has already had it applied, so painting the
    // design system's fill here would cover it. Clipping, stroke and inner padding still
    // come from the system unless the Host named its own: only the colour is the application's.
    val filled = when {
        node.setsOwnBackground() -> raised.clip(shape)
        material == null -> raised.clip(shape).background(style.container, shape)
        else -> {
            // A glass surface paints its own fill and its own lit edge, because the two are
            // one effect: the tint is what lets the backdrop through and the edge is what
            // gives the sheet thickness. Clipping still happens first so a child cannot spill
            // past the corner.
            //
            // The lift goes before the clip, because it is drawn outside the outline and a
            // clip earlier in the chain cuts it off. Only an overlay gets one: a menu is a
            // sheet held clear of what it covers and the shadow is what says so, and a shadow
            // under every glass surface in a tree turns a page into a pile of cards.
            raised
                .then(if (liftsOffThePage(material, overlay)) Modifier.glassLift(material, shape) else Modifier)
                .clip(shape)
                .glassSurface(material, shape)
        }
    }
    return filled
        .then(
            if (!node.setsOwnBorder() && style.borderWidth.value > 0f) {
                Modifier.border(style.borderWidth, style.borderColor, shape)
            } else {
                Modifier
            },
        )
        .then(
            if (node.setsOwnPadding()) {
                Modifier
            } else if (overlay) {
                val customPadding = when (role) {
                    ContainerRole.Dialog -> theme.overlay?.dialogPadding?.takeIf { it > 0 }?.let { it.dp }
                    ContainerRole.Menu -> theme.overlay?.popupPadding?.takeIf { it > 0 }?.let { it.dp }
                    else -> null
                }
                if (customPadding != null) {
                    Modifier.padding(customPadding)
                } else {
                    Modifier.padding(horizontal = style.horizontalPadding, vertical = style.verticalPadding)
                }
            } else {
                Modifier.padding(horizontal = style.horizontalPadding, vertical = style.verticalPadding)
            },
        )
}

/**
 * A grouped container. Its children are its content, stacked top to bottom.
 *
 * Nothing about how it looks is decided here: [ContainerRole.Card] and
 * [ContainerRole.Surface] differ only in what the design system says each one means.
 */
@Composable
internal fun HostContainerColumn(
    role: ContainerRole,
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
) {
    val style = theme.rules.container(role, theme)
    Column(modifier.containerDecoration(node, style, theme)) {
        Children(node, table, dispatcher)
    }
}

/**
 * The bar across the top of a screen: its children laid out left to right, vertically
 * centred, with whatever rule the design system draws under it.
 *
 * A child with a `Weight` modifier takes its share of the bar, which is how a title pushes
 * the actions to the far end.
 */
@Composable
internal fun HostTopAppBar(
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
) {
    val style = theme.rules.container(ContainerRole.TopAppBar, theme)
    val caption = LocalWindowCaption.current
    // The bar says how tall it is, so a message placed along the top of the window can
    // start below it. Only the height: whether this bar is the one across the top of the
    // window is the page's question, answered where the message is drawn.
    val insets = table.insets
    val density = LocalDensity.current
    DisposableEffect(insets, node.id) { onDispose { insets.topBar(node.id, null) } }
    val measured = modifier.onSizeChanged { size ->
        insets.topBar(node.id, with(density) { size.height.toDp() })
    }
    if (style.floats) {
        FloatingTopAppBar(node, measured, table, dispatcher, theme, style)
        return
    }
    Column(measured) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // The bar is the window's caption where the tree opens with one: at
                // least as tall as the strip the window buttons sit in, and starting
                // clear of them. Its content shares that row rather than stacking under
                // it, because a desktop toolbar sits on the same line as the window
                // buttons and a bar that began below them would be twice as tall for
                // nothing.
                .heightIn(min = caption.height)
                .containerDecoration(node, style, theme)
                .padding(
                    start = if (caption.buttonsAtStart) caption.buttonsWidth else 0.dp,
                    end = if (caption.buttonsAtStart) 0.dp else caption.buttonsWidth,
                    // A phone's status bar. The decoration above paints through it, so
                    // the bar's own colour runs to the top edge of the screen and only
                    // its content starts below the clock. Padding outside the decoration
                    // instead would leave the page showing above the bar.
                    top = caption.insetTop,
                ),
            horizontalArrangement = Arrangement.spacedBy(theme.space(SpaceRole.Sm)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val title = node.text(PropertyKind.Text)
            val centred = caption.height > 0.dp &&
                platformCaption(theme).titleAlignment == CaptionTitleAlignment.Center
            if (title.isNotEmpty() && centred) {
                // Centred in the window rather than between the bar's other children.
                // GNOME, Breeze and Deepin all put the window title in the middle of the
                // caption and everything else at the leading edge, and a title that
                // drifted as buttons were added beside it would not be that. A Box over
                // the row is the only way to centre against the window while the rest of
                // the row lays out normally.
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    // As wide as the bar, so a weighted child has a width to take its share of
                    // and pushes the actions to the far end as it does beside a leading title.
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val children = node.children.toList()
                        val split = table.trailingActionsStart(children)
                        children.subList(0, split).forEach { childId ->
                            key(childId) { BarChild(childId, table, dispatcher) }
                        }
                        if (split < children.size) {
                            BarActions(node, children.subList(split, children.size), table, dispatcher, theme, gap = 0.dp, capsule = null)
                        }
                    }
                    BarTitle(node, title, theme)
                }
            } else {
                val room = rememberBarOverflowState(node.id)
                if (title.isNotEmpty()) {
                    BarTitle(node, title, theme, room)
                } else {
                    room.titleWidth = 0
                }
                val children = node.children.toList()
                val split = table.trailingActionsStart(children)
                children.subList(0, split).forEach { childId ->
                    key(childId) { BarChild(childId, table, dispatcher) }
                }
                if (split < children.size) {
                    BarActions(
                        node,
                        children.subList(split, children.size),
                        table,
                        dispatcher,
                        theme,
                        gap = theme.space(SpaceRole.Sm),
                        capsule = null,
                        state = room,
                    )
                }
            }
        }
        val separator = topAppBarSeparator(node, style, theme)
        if (separator != null) {
            Box(Modifier.fillMaxWidth().height(HAIRLINE).background(separator))
        }
    }
}

/**
 * Decides whether the top app bar draws a hairline separator underneath.
 *
 * An explicit separator property on the node takes precedence. When unset,
 * setting a custom border on the bar suppresses the hairline; otherwise the
 * active design system's default separator is used.
 */
internal fun topAppBarSeparator(
    node: Node,
    style: ContainerStyle,
    theme: ResolvedTheme,
): Color? = when {
    node.property(PropertyKind.Separator) != null ->
        if (node.flag(PropertyKind.Separator, default = true)) {
            style.separator ?: theme.color(ColorRole.OutlineVariant)
        } else {
            null
        }
    node.setsOwnBorder() -> null
    else -> style.separator
}

@Composable
private fun RowScope.BarChild(childId: Int, table: NodeTable, dispatcher: EventDispatcher) {
    val weight = table.node(childId)?.modifiers?.weightOf()
    RenderNode(
        childId,
        table,
        dispatcher,
        if (weight == null) Modifier else Modifier.weight(weight.value, fill = weight.fill),
    )
}

/**
 * A top bar that paints nothing across the window.
 *
 * The title sits on the page as it is. Each run of plain actions is gathered into one
 * capsule of the bar's material floating over the page, the way a toolbar groups its
 * buttons in the systems that draw glass: the two trailing actions of a chat window share
 * one capsule, and a back button standing on its own is a capsule of its own.
 *
 * An action that fills itself, a filled button above all, is a capsule already and stands
 * alone rather than inside another. Anything that is not an action is laid out as it is,
 * so a weighted spacer still pushes the actions to the far end.
 *
 * The caption is honoured exactly as the strip does: the row is at least as tall as the
 * strip the window buttons sit in, shares their line, and keeps clear of them.
 */
@Composable
private fun FloatingTopAppBar(
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    style: ContainerStyle,
) {
    val caption = LocalWindowCaption.current
    val material = style.material ?: SurfaceMaterial.Opaque(style.container)
    val capsule = style.shape
    val edge = style.floatingInset ?: theme.space(SpaceRole.Sm)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = caption.height)
            .padding(
                start = (if (caption.buttonsAtStart) caption.buttonsWidth else 0.dp) + edge,
                end = (if (caption.buttonsAtStart) 0.dp else caption.buttonsWidth) + edge,
                top = caption.insetTop + (style.floatingInset ?: theme.space(SpaceRole.Xs)),
                bottom = style.floatingInset ?: theme.space(SpaceRole.Xs),
            ),
        horizontalArrangement = Arrangement.spacedBy(theme.space(SpaceRole.Sm)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val title = node.text(PropertyKind.Text)
        val room = rememberBarOverflowState(node.id)
        if (title.isNotEmpty()) {
            BarTitle(node, title, theme, room)
        } else {
            room.titleWidth = 0
        }
        val children = node.children.toList()
        val split = table.trailingActionsStart(children)
        for (group in floatingGroups(children.subList(0, split), table)) {
            if (group.size == 1 && !table.gathersIntoCapsule(group[0])) {
                key(group[0]) { BarChild(group[0], table, dispatcher) }
                continue
            }
            key(group[0]) {
                FloatingCapsule(BarCapsule(material, capsule, theme.space(SpaceRole.Xs))) {
                    group.forEach { childId ->
                        key(childId) { RenderNode(childId, table, dispatcher) }
                    }
                }
            }
        }
        if (split < children.size) {
            BarActions(
                node,
                children.subList(split, children.size),
                table,
                dispatcher,
                theme,
                gap = theme.space(SpaceRole.Sm),
                capsule = BarCapsule(material, capsule, theme.space(SpaceRole.Xs)),
                state = room,
            )
        }
    }
}

/** How a floating bar draws a run of plain actions: one capsule of its material around them. */
private class BarCapsule(val material: SurfaceMaterial, val shape: Shape, val padding: Dp)

@Composable
private fun FloatingCapsule(capsule: BarCapsule, content: @Composable () -> Unit) {
    Row(
        Modifier
            .glassLift(capsule.material, capsule.shape)
            .clip(capsule.shape)
            .glassSurface(capsule.material, capsule.shape)
            .padding(horizontal = capsule.padding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OnGlass(true) { content() }
    }
}

/**
 * The bar's children split into what floats together: each run of plain actions is one
 * group, and everything else is a group of its own.
 */
internal fun floatingGroups(children: List<Int>, table: NodeTable): List<List<Int>> =
    capsuleRuns(children) { table.gathersIntoCapsule(it) }

/**
 * [items] split into what floats together: each run of items that [gathers] says share a
 * capsule is one group, and every other item is a group of its own.
 */
internal fun <T> capsuleRuns(items: List<T>, gathers: (T) -> Boolean): List<List<T>> {
    val groups = mutableListOf<List<T>>()
    var run = mutableListOf<T>()
    for (item in items) {
        if (gathers(item)) {
            run.add(item)
            continue
        }
        if (run.isNotEmpty()) {
            groups.add(run)
            run = mutableListOf()
        }
        groups.add(listOf(item))
    }
    if (run.isNotEmpty()) groups.add(run)
    return groups
}

/**
 * Whether a bar child is a plain action, which floats in a capsule shared with its
 * neighbours.
 *
 * A button that paints no fill of its own, and a menu, whose anchor is one. A button that
 * fills itself is already a capsule, and one drawn inside another is a pill in a pill.
 */
internal fun NodeTable.gathersIntoCapsule(childId: Int): Boolean {
    val child = node(childId) ?: return false
    return when (child.widget) {
        WidgetKind.Button -> when (child.variant()) {
            ButtonVariant.Text, ButtonVariant.Tonal, ButtonVariant.Outlined -> true
            ButtonVariant.Filled, ButtonVariant.Operator,
            ButtonVariant.Neutral, ButtonVariant.NeutralSecondary -> false
        }
        WidgetKind.Menu -> true
        else -> false
    }
}

/** The thinnest line that still draws on every density. */
private val HAIRLINE = 1.dp

/**
 * The window's title, as its own bar draws it.
 *
 * Its rung is the design system's, not the application's: a window title is the one piece
 * of text in a bar whose size is decided by the platform rather than by what it says.
 */
@Composable
private fun BarTitle(node: Node, title: String, theme: ResolvedTheme, room: BarOverflowState? = null) {
    ThemedText(
        text = title,
        style = node.textStyle(theme, TypeRole.Subtitle),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .hostTestTag(barTitleTestTag(node.id))
            .let { if (room == null) it else it.givesWayToActions(room) },
    )
}

/** Test tag of the title a bar draws itself. */
fun barTitleTestTag(barId: Int): String = "${nodeTestTag(barId)}-title"


/**
 * Draws the title no wider than [BarOverflowState.titleCap], cut short with an ellipsis,
 * and notes how wide it was drawn so the actions measured after it can say how much room
 * they still need.
 */
private fun Modifier.givesWayToActions(room: BarOverflowState): Modifier = layout { measurable, constraints ->
    val cap = room.titleCap
    val maxWidth = if (cap == Int.MAX_VALUE || !constraints.hasBoundedWidth) {
        constraints.maxWidth
    } else {
        cap.coerceIn(0, constraints.maxWidth)
    }
    val placeable = measurable.measure(
        constraints.copy(minWidth = constraints.minWidth.coerceAtMost(maxWidth), maxWidth = maxWidth),
    )
    room.titleWidth = placeable.width
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}

/**
 * Where a bar's trailing actions begin: the run of `Button` and `Menu` children at its end.
 *
 * A weighted child ends the run, and so does anything that is not an action. What comes
 * before the run (a back button, a title, a spacer, a row the application built) is the
 * bar's leading content and keeps its place; only the actions in the run can move into the
 * overflow menu.
 */
internal fun NodeTable.trailingActionsStart(children: List<Int>): Int {
    var start = children.size
    while (start > 0 && isBarAction(children[start - 1])) start--
    return start
}

private fun NodeTable.isBarAction(childId: Int): Boolean {
    val child = node(childId) ?: return false
    if (child.modifiers.weightOf() != null) return false
    return child.widget == WidgetKind.Button || child.widget == WidgetKind.Menu
}

/**
 * How many actions, counted from the first declared, a bar can draw in [available] pixels.
 *
 * [rowWidth] answers how wide the bar's actions are with the first `count` of them drawn
 * and, when `withAnchor` is true, the overflow button after them. All of them fitting needs
 * no overflow button; otherwise the longest prefix that fits beside the button wins. The
 * order is the declaration order because the schema has no priority to say otherwise, and
 * an application that wants an action kept to the last declares it first.
 */
internal fun fittingActions(count: Int, available: Int, rowWidth: (count: Int, withAnchor: Boolean) -> Int): Int {
    if (rowWidth(count, false) <= available) return count
    for (shown in count - 1 downTo 0) {
        if (rowWidth(shown, true) <= available) return shown
    }
    return 0
}

/**
 * What a bar remembers about its actions between frames.
 *
 * The widths are each action's own, measured the last time it was drawn in the bar, so the
 * bar can tell when one that went into the menu would fit again without drawing it twice.
 * A node is only ever drawn in one place: in the bar or in the menu.
 */
private class BarOverflowState {
    var shown by mutableIntStateOf(Int.MAX_VALUE)
    var open by mutableStateOf(false)
    val widths = HashMap<Int, Int>()
    var anchorWidth = 0

    /**
     * The widest the title may be drawn, or [Int.MAX_VALUE] for as wide as it is. Set when
     * the actions that cannot move into the menu would not fit beside the title, so the
     * title gives way first.
     */
    var titleCap by mutableIntStateOf(Int.MAX_VALUE)

    /**
     * Whether the actions that stay did not fit on the last frame, so the next one measures
     * them in the room there is rather than at their own width.
     */
    var squeezed by mutableStateOf(false)

    /** How wide the title was drawn in the pass being measured. */
    var titleWidth = 0

    /** The nameless actions already reported while they stay in the menu. */
    val reportedUnnamed = HashSet<Int>()
}

/** What a bar remembers about its actions, shared by its title and its actions. */
@Composable
private fun rememberBarOverflowState(barId: Int): BarOverflowState = remember(barId) { BarOverflowState() }

/**
 * A bar's trailing actions: as many as fit drawn in the bar at their own width, the rest in
 * a menu behind an overflow button.
 *
 * Laid out as one child of the bar's row, after the leading content, so the row gives it
 * whatever the leading content left over. A Compose `Row` hands each child what the ones
 * before it did not take, and when the actions were the row's own children the last ones
 * were measured at nothing and drawn as empty pills or not at all.
 *
 * An action with a content slot is never an entry of a menu, which shows a label and an
 * icon and nothing else, so it stays in the bar in its declared place, and only the others
 * move into the menu, the last declared first. When even the ones that stay do not fit,
 * the title gives way before them ([BarOverflowState.titleCap]), and only when it has
 * nothing left do they shrink, as any other children of a row do.
 *
 * [capsule] is set on a floating bar, which gathers each run of plain actions, the overflow
 * button among them, into one capsule of its material.
 */
@Composable
private fun BarActions(
    bar: Node,
    actions: List<Int>,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    gap: Dp,
    capsule: BarCapsule?,
    state: BarOverflowState = rememberBarOverflowState(bar.id),
) {
    val stays = actions.map { table.node(it)?.hasContentSlot() == true }
    val movable = actions.filterIndexed { index, _ -> !stays[index] }
    val shown = state.shown.coerceIn(0, movable.size)
    val kept = movable.subList(0, shown).toHashSet()
    val inBar = actions.filterIndexed { index, id -> stays[index] || id in kept }
    val overflowed = movable.subList(shown, movable.size)
    val density = LocalDensity.current
    val gapPx = with(density) { gap.roundToPx() }
    val capsulePx = capsule?.let { with(density) { it.padding.roundToPx() } } ?: 0
    val gathers = actions.map { table.gathersIntoCapsule(it) }
    val presenter = LocalOsMenuPresenter.current
    if (presenter != null) ReportUnnamedActions(bar.id, overflowed, table, dispatcher, state)

    // A width is an action's own only when nothing squeezed it, so a squeezed frame does not
    // make the bar believe there is room it does not have.
    fun measured(childId: Int): Modifier = Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        if (constraints.maxWidth == Constraints.Infinity) state.widths[childId] = placeable.width
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val anchorMeasured = Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        if (constraints.maxWidth == Constraints.Infinity) state.anchorWidth = placeable.width
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    // How wide the actions are with the first `count` movable ones drawn, every one that
    // stays drawn, and the overflow button after them when `withAnchor` is true. One the
    // bar has not measured yet counts as nothing, so it is drawn on the next frame, measured
    // there, and the decision is made again with its real width.
    fun rowWidth(count: Int, withAnchor: Boolean): Int {
        val first = movable.subList(0, count.coerceIn(0, movable.size)).toHashSet()
        val items = actions.indices
            .filter { stays[it] || actions[it] in first }
            .map { (state.widths[actions[it]] ?: 0) to gathers[it] } +
            (if (withAnchor) listOf(state.anchorWidth to true) else emptyList())
        if (items.isEmpty()) return 0
        if (capsule == null) return items.sumOf { it.first } + gapPx * (items.size - 1)
        val groups = capsuleRuns(items) { it.second }
        return groups.sumOf { group ->
            group.sumOf { it.first } + if (group.size == 1 && !group[0].second) 0 else 2 * capsulePx
        } + gapPx * (groups.size - 1)
    }

    @Composable
    fun Overflow() {
        OverflowButton(bar, overflowed, state, table, dispatcher, theme, anchorMeasured)
    }

    Layout(
        content = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (capsule == null) {
                    inBar.forEach { childId ->
                        key(childId) { RenderNode(childId, table, dispatcher, measured(childId)) }
                    }
                    if (overflowed.isNotEmpty()) Overflow()
                } else {
                    // The overflow button is an action like the rest, so it shares the
                    // capsule of the plain actions just before it.
                    val items: List<Int?> = inBar + (if (overflowed.isNotEmpty()) listOf(null) else emptyList())
                    for (group in capsuleRuns(items) { it == null || table.gathersIntoCapsule(it) }) {
                        val only = group.singleOrNull()
                        if (only != null && !table.gathersIntoCapsule(only)) {
                            key(only) { RenderNode(only, table, dispatcher, measured(only)) }
                            continue
                        }
                        key(group.first() ?: OVERFLOW_KEY) {
                            FloatingCapsule(capsule) {
                                group.forEach { childId ->
                                    if (childId == null) {
                                        Overflow()
                                    } else {
                                        key(childId) { RenderNode(childId, table, dispatcher, measured(childId)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        // Each action at its own width: the row is measured unbounded first, which records
        // the widths the decision below reads, and only what fits the bar's leftover width
        // stays in it. When even the actions that stay did not fit on the frame before, they
        // are measured in what there is and shrink like any row's children.
        val row = measurables.single().measure(
            constraints.copy(minWidth = 0, maxWidth = if (state.squeezed) available else Constraints.Infinity),
        )
        val fits = fittingActions(movable.size, available, ::rowWidth)
        // The least the actions need: the ones that stay, and the overflow button when there
        // is anything that could go behind it.
        val floor = rowWidth(0, movable.isNotEmpty())
        state.titleCap = if (constraints.hasBoundedWidth) {
            (state.titleWidth.toLong() + available - floor).coerceIn(0L, Int.MAX_VALUE.toLong() - 1).toInt()
        } else {
            Int.MAX_VALUE
        }
        val squeezed = rowWidth(fits, fits < movable.size) > available
        val settled = fits == shown && squeezed == state.squeezed
        if (squeezed != state.squeezed) state.squeezed = squeezed
        if (!settled) state.shown = fits
        val width = row.width.coerceAtMost(available).coerceAtLeast(constraints.minWidth)
        layout(width, row.height) {
            // A frame whose actions are about to change is not drawn: what it holds is
            // wider than the bar, and drawing it would lay actions over the window's own
            // buttons for a frame.
            if (settled) row.placeRelative(0, 0)
        }
    }
}

/**
 * Says once for each action with neither text nor an accessible name that it went into the
 * overflow menu, where an operating system menu has nothing to call it, and again only if
 * it leaves the menu and comes back. An action that fits in the bar is never reported.
 */
@Composable
private fun ReportUnnamedActions(
    barId: Int,
    overflowed: List<Int>,
    table: NodeTable,
    dispatcher: EventDispatcher,
    state: BarOverflowState,
) {
    val unnamed = overflowed.filter { table.isUnnamedAction(it) }
    SideEffect {
        state.reportedUnnamed.retainAll(unnamed.toSet())
        for (id in unnamed) {
            if (!state.reportedUnnamed.add(id)) continue
            dispatcher.dispatch(
                HostEvent.ProtocolError(
                    nodeId = id,
                    handlerId = 0,
                    code = TableError.INVALID_CHILDREN,
                    message = "action $id of bar $barId moved into the overflow menu with no text " +
                        "and no accessible name, so the menu has nothing to call it and leaves " +
                        "it out; give it an accessible_name",
                ),
            )
        }
    }
}

/**
 * The button the overflow menu hangs from, and the menu.
 *
 * It is drawn as the design system draws a plain button with the overflow glyph and no word,
 * so it matches the icon actions beside it in every system. It is the bar's own button, not
 * a node the Host sent, so pressing it opens the menu here and nothing reaches the Host.
 * The actions in the menu are the same nodes the bar would have drawn, and choosing one is
 * that node's own click.
 */
@Composable
private fun OverflowButton(
    bar: Node,
    overflowed: List<Int>,
    state: BarOverflowState,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
    modifier: Modifier,
) {
    val button = remember(bar.id) { overflowButtonNode(bar.id) }
    val local = remember(dispatcher, button.id) {
        EventDispatcher { event ->
            if (event is HostEvent.Clicked && event.nodeId == button.id) {
                state.open = !state.open
                true
            } else {
                dispatcher.dispatch(event)
            }
        }
    }
    // A menu left open when everything fits again would come back open the next time
    // something overflowed.
    DisposableEffect(bar.id) { onDispose { state.open = false } }
    val buttonRequester = remember(bar.id) { FocusRequester() }
    // Where the window puts entry menus up as the operating system's, the overflow menu is
    // one: each overflowed action is an entry, and an overflowed menu a submenu.
    val presenter = LocalOsMenuPresenter.current
    val read = if (presenter != null) table.overflowEntries(overflowed) else null
    if (read != null) ReportNotAnEntry(bar.id, read, dispatcher)
    val anchor = rememberMenuAnchor(button.id)
    Box(modifier.then(anchor.modifier)) {
        val press = remember(button.id) { NodePress() }
        val look = button.buttonLook(theme)
        HostButton(
            button,
            Modifier
                .focusRequester(buttonRequester)
                .then(
                    button.modifiers.toComposeModifier(
                        button.id,
                        local,
                        theme,
                        clickHandler = button.handler(PropertyKind.OnClick),
                        widgetSurface = NodeSurface(button.containerShape(look.shape, theme), look.content),
                        pressColor = look.content,
                        press = press,
                    ),
                )
                .hostTestTag(barOverflowTestTag(bar.id))
                .semantics { contentDescription = OVERFLOW_NAME },
            table,
            local,
            theme,
            press,
        )
        if (state.open && presenter != null && read != null) {
            OsEntryMenu(
                presenter = presenter,
                entries = read.entries,
                anchor = anchor,
                onChosen = { item ->
                    state.open = false
                    table.clickEntry(item.id, dispatcher)
                },
                onDismissed = { state.open = false },
            )
        } else if (state.open) {
            OverflowMenu(bar, overflowed, state, buttonRequester, table, dispatcher, theme)
        }
    }
}

@Composable
private fun OverflowMenu(
    bar: Node,
    overflowed: List<Int>,
    state: BarOverflowState,
    opener: FocusRequester,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
) {
    val style = theme.rules.container(ContainerRole.Menu, theme)
    val surface = remember(bar.id) { Node(overflowButtonId(bar.id), WidgetKind.Menu) }
    val scope = rememberCoroutineScope()
    val close = remember(state) { { state.open = false } }
    val origin = remember(surface.id) { OverlayOrigin() }
    Popup(
        popupPositionProvider = rememberOriginReporting(BelowAnchorPositionProvider, origin),
        properties = PopupProperties(focusable = true),
        onDismissRequest = close,
    ) {
        // The same popup a `Menu` opens, for the same reasons: the recorded page does not
        // reach into another platform window, and its entries are a list, not a stack of
        // buttons. Its keyboard is a menu's too.
        ReturnsFocusOnClose(opener)
        val keys = rememberMenuKeyboard(overflowed, table, onEscape = close)
        CompositionLocalProvider(LocalGlassBackdrop provides null, LocalInAMenu provides true) {
            Column(
                Modifier
                    .hostTestTag(barOverflowMenuTestTag(bar.id))
                    .overlayMotion(surface.id, OverlayKind.Anchored, theme, origin)
                    .menuKeys(keys)
                    .containerDecoration(surface, style, theme, overlay = true, role = ContainerRole.Menu)
                    .menuWidth(),
            ) {
                overflowed.forEach { childId ->
                    key(childId) {
                        // A menu among the overflowed actions opens a popup of its own from
                        // its anchor, so pressing it must leave this one open.
                        val entry = table.node(childId)
                        val closes = entry != null && entry.widget != WidgetKind.Menu &&
                            entry.flag(PropertyKind.Enabled, default = true)
                        Box(keys.entry(childId).then(if (closes) Modifier.closesAfterChoice(scope, close) else Modifier)) {
                            RenderNode(childId, table, dispatcher)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Closes the menu once its entry has been chosen.
 *
 * The entry's own click goes first. A tap is seen on the final pass, after the entry has
 * handled it on the main one, and a key is let through to the entry before the menu is
 * closed on the next turn of the loop.
 */
private fun Modifier.closesAfterChoice(scope: CoroutineScope, close: () -> Unit): Modifier =
    pointerInput(close) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.changes.none { it.pressed }) break
            }
            close()
        }
    }.onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyUp &&
            (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
        ) {
            scope.launch { close() }
        }
        false
    }

/** The node the bar's overflow button is drawn from. It never reaches the Host. */
private fun overflowButtonNode(barId: Int): Node =
    Node(overflowButtonId(barId), WidgetKind.Button).apply {
        props[PropertyKind.Icon] = PropertyValue.Integer((IconRole.More.ordinal + 1).toLong())
        props[PropertyKind.Variant] = PropertyValue.Integer((ButtonVariant.Text.ordinal + 1).toLong())
        // Any handler: the bar answers the click itself.
        props[PropertyKind.OnClick] = PropertyValue.Integer(1L)
        // Named here rather than after the glyph, which would read "More".
        props[PropertyKind.AccessibleName] = PropertyValue.Text(OVERFLOW_NAME)
    }

/** Below every id the Host can send, which are positive, and different for each bar. */
private fun overflowButtonId(barId: Int): Int = -1 - barId

/** What assistive technology calls the bar's overflow button. */
internal const val OVERFLOW_NAME = "More actions"

private const val OVERFLOW_KEY = "overflow"

/** Test tag of a bar's overflow button. */
fun barOverflowTestTag(barId: Int): String = "${nodeTestTag(barId)}-overflow"

/** Test tag of the menu a bar's overflow button opens. */
fun barOverflowMenuTestTag(barId: Int): String = "${nodeTestTag(barId)}-overflow-menu"
