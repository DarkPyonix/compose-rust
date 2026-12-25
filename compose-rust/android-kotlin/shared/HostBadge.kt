package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import dev.darkpyonix.composerust.design.BadgePlacement
import dev.darkpyonix.composerust.design.BadgeStyle
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.RenderNode
import dev.darkpyonix.composerust.ui.node.hostTestTag
import dev.darkpyonix.composerust.ui.node.nodeTestTag
import dev.darkpyonix.composerust.ui.paintProp

/** Test tag of the mark itself, as distinct from the badge node and what it is attached to. */
fun badgeMarkTestTag(nodeId: Int): String = "${nodeTestTag(nodeId)}-mark"

/**
 * What a badge says, before any design system has shortened it.
 *
 * A count wins where both a count and a word arrived, because a count is the more specific
 * of the two. Null is a dot.
 */
internal sealed interface BadgeContent {
    data class Count(val value: Long) : BadgeContent

    data class Word(val text: String) : BadgeContent
}

internal fun Node.badgeContent(): BadgeContent? {
    // Read raw rather than through the helpers that treat zero as unset: a count of zero
    // is a count, and it is not the same thing as a dot.
    val count = (property(PropertyKind.Count) as? PropertyValue.Integer)?.value
    if (count != null) return BadgeContent.Count(count)
    val word = text(PropertyKind.Text)
    return if (word.isEmpty()) null else BadgeContent.Word(word)
}

/** What the mark shows: the count as this system writes it, the word, or nothing for a dot. */
internal fun BadgeContent?.label(style: BadgeStyle): String? = when (this) {
    is BadgeContent.Count -> style.label(value)
    is BadgeContent.Word -> text
    null -> null
}

/**
 * What a reader hears added to the thing the badge is attached to.
 *
 * The count in full, never the shortened label: `99+` is a way of fitting a number into a
 * small mark, and a screen reader has no small mark to fit it into. A dot says that there is
 * something new, which is the only thing a dot means.
 */
internal fun BadgeContent?.description(): String = when (this) {
    is BadgeContent.Count -> value.toString()
    is BadgeContent.Word -> text
    null -> "new"
}

/**
 * The role a badge is filled with. Only a role is read: a literal colour has no path here,
 * so one that arrived anyway is ignored and the badge is drawn in the error role every one
 * of these systems uses for an unread count.
 */
internal fun Node.badgeRole(): ColorRole =
    (paintProp(PropertyKind.Color) as? Paint.Role)?.role ?: ColorRole.Error

/** The colour that is legible on [role], from the same pairs the token table is built of. */
internal fun contentOn(role: ColorRole): ColorRole = when (role) {
    ColorRole.Primary -> ColorRole.OnPrimary
    ColorRole.OnPrimary -> ColorRole.Primary
    ColorRole.Secondary -> ColorRole.OnSecondary
    ColorRole.OnSecondary -> ColorRole.Secondary
    ColorRole.Tertiary -> ColorRole.OnTertiary
    ColorRole.OnTertiary -> ColorRole.Tertiary
    ColorRole.Error -> ColorRole.OnError
    ColorRole.OnError -> ColorRole.Error
    ColorRole.Surface -> ColorRole.OnSurface
    ColorRole.OnSurface -> ColorRole.Surface
    ColorRole.SurfaceVariant -> ColorRole.OnSurfaceVariant
    ColorRole.OnSurfaceVariant -> ColorRole.SurfaceVariant
    ColorRole.SurfaceContainer -> ColorRole.OnSurface
    ColorRole.Background -> ColorRole.OnBackground
    ColorRole.OnBackground -> ColorRole.Background
    ColorRole.Outline -> ColorRole.Surface
    ColorRole.OutlineVariant -> ColorRole.OnSurface
    ColorRole.PrimaryContainer -> ColorRole.OnPrimaryContainer
    ColorRole.OnPrimaryContainer -> ColorRole.PrimaryContainer
    ColorRole.SecondaryContainer -> ColorRole.OnSecondaryContainer
    ColorRole.OnSecondaryContainer -> ColorRole.SecondaryContainer
    ColorRole.TertiaryContainer -> ColorRole.OnTertiaryContainer
    ColorRole.OnTertiaryContainer -> ColorRole.TertiaryContainer
    // The code inks are drawn on the code panel, so that is what reads under them; the
    // diff backgrounds carry body text.
    ColorRole.SyntaxKeyword,
    ColorRole.SyntaxString,
    ColorRole.SyntaxComment,
    ColorRole.SyntaxNumber,
    ColorRole.SyntaxConstant,
    ColorRole.SyntaxType,
    ColorRole.SyntaxFunction,
    ColorRole.SyntaxVariable,
    ColorRole.SyntaxProperty,
    ColorRole.SyntaxOperator,
    ColorRole.SyntaxPunctuation,
    ColorRole.SyntaxTag,
    ColorRole.SyntaxAttribute,
    ColorRole.SyntaxEscape,
    ColorRole.SyntaxMacro,
    ColorRole.DiffAdded,
    ColorRole.DiffRemoved,
    ColorRole.DiffModified,
    -> ColorRole.SurfaceContainer
    ColorRole.DiffAddedContainer,
    ColorRole.DiffRemovedContainer,
    ColorRole.DiffAddedEmphasis,
    ColorRole.DiffRemovedEmphasis,
    -> ColorRole.OnSurface
    // Translucent over the code panel, so what reads on it is the panel's own ink.
    ColorRole.HoverHighlight,
    ColorRole.StackFrameHighlight,
    ColorRole.FocusedStackFrameHighlight,
    -> ColorRole.OnSurface
}

/**
 * A badge: a count, a word or a dot, attached to its child or standing on its own.
 *
 * Attached, the badge is placed by the design system, over the corner or at the end of the
 * line, and what it says is added to the child's own accessibility description. The mark
 * itself is hidden from the accessibility tree, so it is never read as a separate thing.
 *
 * Only the mark reads the count. The child is drawn through a modifier that is created once
 * for this node and never replaced, so a new count redraws the mark and refreshes the
 * description without composing the child again.
 */
@Composable
internal fun HostBadge(
    node: Node,
    modifier: Modifier,
    table: NodeTable,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
) {
    val style = theme.rules.badge(theme)
    val children = node.children
    if (children.isEmpty()) {
        // On its own there is nothing to add the description to, so the mark carries it,
        // in full rather than in the shortened form the mark may show.
        // The node's own modifier carries the node's test tag; the mark is a layout node of
        // its own inside it, so the two tags do not compete for one node.
        Box(modifier) { BadgeMark(node, style, theme, Modifier, standalone = true) }
        return
    }
    val description = remember(node) { derivedStateOf { node.badgeContent().description() } }
    val describe = remember(description) { Modifier.then(BadgeDescriptionElement(description)) }
    // The first child is what the badge is attached to. A badge is declared with one; any
    // more are drawn with it, stacked as a Box stacks them, rather than lost.
    val attached: @Composable () -> Unit = {
        Box {
            children.forEachIndexed { index, childId ->
                key(childId) {
                    RenderNode(
                        childId,
                        table,
                        dispatcher,
                        if (index == 0) describe else Modifier,
                    )
                }
            }
        }
    }
    BadgedLayout(style, modifier, attached) {
        BadgeMark(node, style, theme, Modifier, standalone = false)
    }
}

/**
 * Something with a badge on it, placed where this design system places one: centred on
 * its top trailing corner, or at the end of its line.
 *
 * Shared by the `Badge` widget and by anything else that carries a count as a badge, so a
 * count on a destination's icon sits exactly where the same count on a `Badge` would.
 * [attached] has to be one layout node, because the corner is that node's corner.
 */
@Composable
internal fun BadgedLayout(
    style: BadgeStyle,
    modifier: Modifier,
    attached: @Composable () -> Unit,
    mark: @Composable () -> Unit,
) {
    when (style.placement) {
        BadgePlacement.Overlap -> Layout(
            content = {
                attached()
                mark()
            },
            modifier = modifier,
        ) { measurables, constraints ->
            val child = measurables[0].measure(constraints)
            val badge = measurables[1].measure(Constraints())
            // Centred on the child's top trailing corner, then moved by the system's
            // offset. It is allowed to hang outside the child's bounds, which is what an
            // overlapping badge does, and it does not grow the space the child takes.
            val x = child.width - badge.width / 2 + style.offsetX.roundToPx()
            val y = -badge.height / 2 + style.offsetY.roundToPx()
            layout(child.width, child.height) {
                child.place(0, 0)
                badge.place(x, y, zIndex = 1f)
            }
        }

        BadgePlacement.Trailing -> Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(style.gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            attached()
            mark()
        }
    }
}

/**
 * The mark itself. Its own composable, so that a new count recomposes this and nothing
 * around it.
 */
@Composable
private fun BadgeMark(
    node: Node,
    style: BadgeStyle,
    theme: ResolvedTheme,
    modifier: Modifier,
    standalone: Boolean,
) {
    val content = node.badgeContent()
    MarkOf(
        content = content,
        role = node.badgeRole(),
        // On its own the mark is the only thing to read; attached, the child reads it.
        spoken = if (standalone) content.description() else null,
        style = style,
        theme = theme,
        modifier = modifier.hostTestTag(badgeMarkTestTag(node.id)),
    )
}

/**
 * A count drawn as this design system's badge, on something that is not a `Badge` node.
 *
 * The same mark a `Badge` with this count draws: its shape, its fill, and the count cut at
 * the same ceiling. The mark reads out the count in full, since nothing else carries it.
 */
@Composable
internal fun CountMark(count: Long, style: BadgeStyle, theme: ResolvedTheme, modifier: Modifier) {
    val content = BadgeContent.Count(count)
    MarkOf(
        content = content,
        role = ColorRole.Error,
        spoken = content.description(),
        style = style,
        theme = theme,
        modifier = modifier,
    )
}

/**
 * What a badge's mark shows, written where a test can read it and no accessibility
 * service does. The mark's own text is hidden, because a reader hears the count in full
 * rather than the shortened label.
 */
internal val BadgeLabel = SemanticsPropertyKey<String>("BadgeLabel")

/**
 * The mark: a dot, or a pill carrying a label.
 *
 * [spoken] is what the mark is read as, or null where something else reads it. [modifier]
 * carries the test tag, which has to stay outside the cleared semantics: clearAndSetSemantics
 * drops every semantics modifier after it on the chain, a test tag included.
 */
@Composable
private fun MarkOf(
    content: BadgeContent?,
    role: ColorRole,
    spoken: String?,
    style: BadgeStyle,
    theme: ResolvedTheme,
    modifier: Modifier,
) {
    val label = content.label(style)
    val fill = theme.color(role)
    val ink = theme.color(contentOn(role))
    val tagged = modifier.clearAndSetSemantics {
        if (spoken != null) contentDescription = spoken
        if (label != null) this[BadgeLabel] = label
    }
    val ringed = if (style.ringWidth > 0.dp) {
        tagged.border(style.ringWidth, style.ring, style.shape)
    } else {
        tagged
    }
    if (label == null) {
        Box(ringed.size(style.dotSize).background(fill, style.shape))
        return
    }
    Box(
        ringed
            .height(style.height)
            .defaultMinSize(minWidth = style.height)
            .background(fill, style.shape)
            .padding(horizontal = style.horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        ThemedText(
            text = label,
            style = TextStyle(
                color = ink,
                fontSize = style.labelSize,
                fontWeight = style.labelWeight,
                // The badge's own size and weight, in the application's typeface like
                // every other label.
                fontFamily = dev.darkpyonix.composerust.design.LocalDesignTheme.current
                    .family(dev.darkpyonix.composerust.protocol.TypeRole.Label),
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Adds what a badge says to the description of the thing it is attached to.
 *
 * A modifier node rather than `Modifier.semantics { }`, because the badge's content changes
 * while the child stays as it is. A semantics block captured in composition would have to
 * be rebuilt for every new count, and a new modifier on the child composes the child again.
 * This one is created once per badge and asks for its semantics to be read again when the
 * description changes.
 *
 * It is a state description rather than a content description. A content description
 * replaces the child's own text on some platforms, so "Inbox" would be read as "3"; a state
 * description is read after it, which is "Inbox, 3".
 */
private class BadgeDescriptionElement(
    private val description: State<String>,
) : ModifierNodeElement<BadgeDescriptionNode>() {
    override fun create(): BadgeDescriptionNode = BadgeDescriptionNode(description)

    override fun update(node: BadgeDescriptionNode) {
        node.description = description
        node.invalidateSemantics()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "badgeDescription"
    }

    override fun equals(other: Any?): Boolean =
        other is BadgeDescriptionElement && other.description === description

    override fun hashCode(): Int = description.hashCode()
}

private class BadgeDescriptionNode(
    var description: State<String>,
) : Modifier.Node(), SemanticsModifierNode {
    override fun onAttach() {
        coroutineScope.launch {
            snapshotFlow { description.value }.collect { invalidateSemantics() }
        }
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        stateDescription = description.value
    }
}
