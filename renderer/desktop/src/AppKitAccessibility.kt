@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import dev.darkpyonix.composerust.protocol.SemanticsRole
import dev.darkpyonix.composerust.ui.DeclaredActiveOption
import dev.darkpyonix.composerust.ui.DeclaredActiveOptionNode
import dev.darkpyonix.composerust.ui.DeclaredExpanded
import dev.darkpyonix.composerust.ui.DeclaredHasPopup
import dev.darkpyonix.composerust.ui.DeclaredOptionNode
import dev.darkpyonix.composerust.ui.DeclaredRole
import dev.darkpyonix.composerust.ui.MultiLineText
import dev.darkpyonix.composerust.ui.declaredStateDescription
import org.thisisthepy.compose.window.AccessibleAction
import org.thisisthepy.compose.window.AccessibleElement
import org.thisisthepy.compose.window.AccessibleState
import org.thisisthepy.compose.window.ElementRole
import org.thisisthepy.compose.window.WindowEvent

// What the window tells a reader who cannot see it.
//
// The scene already knows: every control Compose draws carries semantics, and a tree of
// them is what a screen reader wants. What is missing is a way for that tree to reach the
// platform, and the platform asks for it on its own thread at moments nobody chose. So
// the tree is flattened and pushed whenever it changes, and the shell answers from what
// it was last given.
//
// Flattened rather than kept as a tree. A first tree that says what is there and where is
// worth more than a perfect shape nobody has tested, and the nesting can follow once a
// reader has been heard using this.

/**
 * Everything in this tree worth announcing, in the order it is laid out, in window points
 * ([density] pixels to a point).
 *
 * A node with nothing to say is left out, and its children are attached to the nearest
 * ancestor that was kept. The fork's windows keep the tree and answer a reader from it, so
 * every element carries its id, its parent, its states, the actions it answers and the value
 * it is told as.
 */
internal fun SemanticsOwner.describe(density: Float): List<AccessibleElement> = rootSemanticsNode.describeSubtree(density)

/** What [describe] hands the platform for this node and everything below it. */
internal fun SemanticsNode.describeSubtree(density: Float): List<AccessibleElement> {
    val found = ArrayList<AccessibleElement>()
    val pointing = PointedOptions()
    describeTree(this, null, density, found, pointing)
    pointing.fillIn(found)
    return found
}

/**
 * Which element each option is and which option each combobox points at, collected while the
 * tree is described: a combobox usually comes before its options, so what it points at is known
 * only at the end.
 */
private class PointedOptions {
    /** The element id of each option, by its Host node. */
    private val options = HashMap<Int, Int>()
    /** The place in the list of each combobox that points at something, and the Host node it names. */
    private val comboboxes = ArrayList<Pair<Int, Int>>()

    fun note(node: SemanticsNode, element: AccessibleElement, at: Int) {
        node.config.getOrNull(DeclaredOptionNode)?.let { options[it] = element.id }
        node.config.getOrNull(DeclaredActiveOptionNode)?.let { comboboxes += at to it }
    }

    /** A combobox that names a node which is no option in the window points at none. */
    fun fillIn(elements: MutableList<AccessibleElement>) {
        for ((at, node) in comboboxes) {
            options[node]?.let { elements[at] = elements[at].copy(activeOptionId = it) }
        }
    }
}

/**
 * The platform's role for a role the Host declared that Compose has no name for, or null for
 * one Compose names itself (a button, a tab) and for no role at all.
 *
 * Each of these reaches a reader as the platform's own kind of control: a tab list is a tab
 * group, a tree an outline and its items rows of it, a menu and its items the platform's.
 */
internal fun SemanticsRole.elementRole(): Int? = when (this) {
    SemanticsRole.TabList -> ElementRole.TAB_GROUP
    SemanticsRole.Tree -> ElementRole.OUTLINE
    SemanticsRole.TreeItem -> ElementRole.OUTLINE_ROW
    SemanticsRole.Menu -> ElementRole.MENU
    SemanticsRole.MenuItem -> ElementRole.MENU_ITEM
    SemanticsRole.TextBox -> ElementRole.FIELD
    SemanticsRole.Heading -> ElementRole.HEADING
    SemanticsRole.Navigation -> ElementRole.NAVIGATION
    SemanticsRole.List -> ElementRole.LIST
    SemanticsRole.ListItem -> ElementRole.LIST_ITEM
    SemanticsRole.Group -> ElementRole.GROUP
    SemanticsRole.ComboBox -> ElementRole.COMBO_BOX
    SemanticsRole.ListBox -> ElementRole.LIST
    SemanticsRole.Option -> ElementRole.LIST_ITEM
    else -> null
}

/**
 * The [AccessibleState] bits for a node the Host declared open or closed, or that opens a
 * popup. A node that said none of those is not expandable at all, which is different from
 * being closed.
 */
internal fun expandedStates(expanded: Boolean?, hasPopup: Boolean = false): Int = when (expanded) {
    null -> if (hasPopup) AccessibleState.EXPANDABLE else 0
    false -> AccessibleState.EXPANDABLE
    true -> AccessibleState.EXPANDABLE or AccessibleState.EXPANDED
}

/**
 * Describes [node] and everything below it into [into]. [parent] is the nearest ancestor that
 * was kept, or null at the top.
 *
 * Two corrections need the tree around a node, not the node alone. A node named only by its
 * own label is read as text, but one that holds controls is a region a reader walks into, so it
 * is a group. And a button whose content is a pressable piece with the same name is one button
 * to a reader: the inner one is folded into it, and its children become the outer one's.
 */
private fun describeTree(
    node: SemanticsNode,
    parent: AccessibleElement?,
    density: Float,
    into: MutableList<AccessibleElement>,
    pointing: PointedOptions,
) {
    val parentId = parent?.id ?: -1
    var element = node.describe(parentId, density)
    if (element != null && parent != null && element.isRepeatOf(parent)) element = null
    val at = into.size
    if (element != null) {
        pointing.note(node, element, at)
        into += element
    }
    for (child in node.children) describeTree(child, element ?: parent, density, into, pointing)
    if (element != null && element.role == ElementRole.TEXT && into.size > at + 1 &&
        node.config.getOrNull(SemanticsProperties.Text) == null
    ) {
        into[at] = element.copy(role = ElementRole.GROUP)
    }
}

/** Whether this button only repeats the button around it: the same name, pressed the same way. */
private fun AccessibleElement.isRepeatOf(parent: AccessibleElement): Boolean =
    role == ElementRole.BUTTON && parent.role == ElementRole.BUTTON &&
        label.isNotEmpty() && label == parent.label

/**
 * What one node tells a reader, or null for a node with nothing to say. [parentId] is the
 * nearest ancestor that was kept.
 */
internal fun SemanticsNode.describe(parentId: Int, density: Float): AccessibleElement? {
    val config = config
    if (config.getOrNull(SemanticsProperties.HideFromAccessibility) != null) return null
    val editable = config.getOrNull(SemanticsProperties.EditableText)
    val label = config.getOrNull(SemanticsProperties.ContentDescription)
        ?.filter { it.isNotEmpty() }
        ?.joinToString(" ")
        ?.takeIf { it.isNotEmpty() }
        ?: config.getOrNull(SemanticsProperties.Text)
            ?.map { it.text }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" ")
            ?.takeIf { it.isNotEmpty() }
    // A field is named by its label, never by what is typed in it: a code editor read out by
    // its whole document is a reader's worst case. What it holds is its value.
    val composeRole = config.getOrNull(SemanticsProperties.Role)
    val toggle = config.getOrNull(SemanticsProperties.ToggleableState)
    val range = config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
    val canClick = config.getOrNull(SemanticsActions.OnClick) != null
    val canSetText = config.getOrNull(SemanticsActions.SetText) != null
    val canSetProgress = config.getOrNull(SemanticsActions.SetProgress) != null
    val declaredRole = config.getOrNull(DeclaredRole)
    val declaredExpanded = config.getOrNull(DeclaredExpanded)
    val declaredHasPopup = config.getOrNull(DeclaredHasPopup) == true
    val declaredActiveOption = config.getOrNull(DeclaredActiveOption)
    // A role the Host declared is what the node is, even with nothing to read out: an empty
    // menu is still a menu, and a reader moving through the window has to be told so.
    val platformRole = declaredRole?.elementRole()
    // What the Host declared comes before what a widget implies: a pressable container is a
    // button to Compose, but a tree row or a tab the Host made pressable is still that.
    val role = when {
        platformRole != null -> platformRole
        declaredRole == SemanticsRole.Tab -> ElementRole.TAB
        composeRole == Role.Button -> ElementRole.BUTTON
        composeRole == Role.Checkbox -> ElementRole.CHECKBOX
        composeRole == Role.Switch -> ElementRole.SWITCH
        composeRole == Role.RadioButton -> ElementRole.RADIO_BUTTON
        composeRole == Role.Tab -> ElementRole.TAB
        composeRole == Role.Image -> ElementRole.IMAGE
        composeRole == Role.DropdownList -> ElementRole.COMBO_BOX
        editable != null -> ElementRole.FIELD
        range != null -> if (canSetProgress) ElementRole.SLIDER else ElementRole.PROGRESS
        toggle != null -> ElementRole.CHECKBOX
        canClick -> ElementRole.BUTTON
        config.getOrNull(SemanticsProperties.Heading) != null && label != null -> ElementRole.HEADING
        label != null -> ElementRole.TEXT
        // Something that opens and closes is worth announcing without a name or a role.
        declaredExpanded != null || declaredHasPopup -> ElementRole.GROUP
        else -> return null
    }

    var states = 0
    if (config.getOrNull(SemanticsProperties.Disabled) == null) states = states or AccessibleState.ENABLED
    val focused = config.getOrNull(SemanticsProperties.Focused)
    if (focused == true) states = states or AccessibleState.FOCUSED
    if (focused != null || config.getOrNull(SemanticsActions.RequestFocus) != null) {
        states = states or AccessibleState.FOCUSABLE
    }
    if (toggle != null) {
        states = states or AccessibleState.CHECKABLE
        when (toggle) {
            ToggleableState.On -> states = states or AccessibleState.CHECKED
            ToggleableState.Indeterminate -> states = states or AccessibleState.MIXED
            ToggleableState.Off -> {}
        }
    }
    if (config.getOrNull(SemanticsProperties.Selected) == true) states = states or AccessibleState.SELECTED
    states = states or expandedStates(declaredExpanded, declaredHasPopup)
    val password = config.getOrNull(SemanticsProperties.Password) != null
    if (editable != null) {
        states = states or if (canSetText) AccessibleState.EDITABLE else AccessibleState.READ_ONLY
        if (password) states = states or AccessibleState.PASSWORD
        if (config.getOrNull(MultiLineText) == true) states = states or AccessibleState.MULTI_LINE
    }

    var actions = 0
    if (canClick) actions = actions or AccessibleAction.PRESS
    if (config.getOrNull(SemanticsActions.RequestFocus) != null) actions = actions or AccessibleAction.FOCUS
    if (canSetText) actions = actions or AccessibleAction.SET_VALUE
    if (canSetProgress) {
        actions = actions or AccessibleAction.SET_VALUE or AccessibleAction.INCREMENT or AccessibleAction.DECREMENT
    }
    if (config.getOrNull(SemanticsActions.ScrollBy) != null) {
        actions = actions or AccessibleAction.SCROLL_FORWARD or AccessibleAction.SCROLL_BACKWARD
    }
    if (config.getOrNull(SemanticsActions.OnLongClick) != null) actions = actions or AccessibleAction.SHOW_MENU

    // The state description of a declared node says its role and whether it is open, for
    // readers that have no other way to hear them. This window says both in the platform's
    // own words, so the text is left out rather than heard twice. What is left of it for a
    // combobox is the option it points at, which becomes its value.
    val stateDescription = config.getOrNull(SemanticsProperties.StateDescription)
        ?.takeUnless {
            it == declaredStateDescription(declaredRole, declaredExpanded, declaredHasPopup, declaredActiveOption)
        }
    val value = when {
        // A password is announced by its length, never its letters.
        editable != null && password -> "\u2022".repeat(editable.text.length)
        editable != null -> editable.text
        range != null -> stateDescription ?: range.current.toString()
        else -> stateDescription ?: declaredActiveOption
    }
    val bounds = boundsInRoot
    return AccessibleElement(
        role = role,
        x = bounds.left / density,
        y = bounds.top / density,
        width = bounds.width / density,
        height = bounds.height / density,
        label = label ?: "",
        id = id,
        parentId = parentId,
        value = value,
        hint = config.getOrNull(SemanticsActions.OnClick)?.label,
        states = states,
        actions = actions,
        rangeMin = range?.range?.start,
        rangeMax = range?.range?.endInclusive,
        rangeValue = range?.current,
    )
}

/** Runs the semantics action an [AccessibleAction] stands for on this node, with [argument] for a new value. */
internal fun SemanticsNode.performAccessibleAction(action: Int, argument: String?): Boolean =
    config.perform(action, argument, size.height.toFloat(), size.width.toFloat())

/** What a reader asked of the control with [id]: one [AccessibleAction], and the new value of a set-value request. */
internal data class AccessibilityRequest(val id: Int, val action: Int, val argument: String?)

/**
 * The request a window wrote to its event queue as [WindowEvent.ACCESSIBILITY_ACTION] (the
 * Windows window does, for UI Automation), or null for any other event. The element is in
 * `keyCode`, the action in `codePoint`, and a new value in `text`, which means nothing for
 * the other actions.
 */
internal fun accessibilityRequest(event: WindowEvent): AccessibilityRequest? {
    if (event.kind != WindowEvent.ACCESSIBILITY_ACTION) return null
    val argument = if (event.codePoint == AccessibleAction.SET_VALUE) event.text else null
    return AccessibilityRequest(event.keyCode, event.codePoint, argument)
}

/**
 * Runs the semantics action an [AccessibleAction] stands for. [height] and [width] are the
 * node's size in pixels, the distance one page of scrolling moves.
 */
private fun SemanticsConfiguration.perform(action: Int, argument: String?, height: Float, width: Float): Boolean {
    fun stepped(sign: Int): Boolean {
        val range = getOrNull(SemanticsProperties.ProgressBarRangeInfo) ?: return false
        val set = getOrNull(SemanticsActions.SetProgress)?.action ?: return false
        val span = range.range.endInclusive - range.range.start
        val step = if (range.steps > 0) span / (range.steps + 1) else span / 20f
        val next = (range.current + sign * step).coerceIn(range.range.start, range.range.endInclusive)
        return set(next)
    }
    fun scrolled(sign: Int): Boolean {
        val scroll = getOrNull(SemanticsActions.ScrollBy)?.action ?: return false
        val vertical = getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null ||
            getOrNull(SemanticsProperties.HorizontalScrollAxisRange) == null
        return if (vertical) scroll(0f, sign * height) else scroll(sign * width, 0f)
    }
    return when (action) {
        AccessibleAction.PRESS -> getOrNull(SemanticsActions.OnClick)?.action?.invoke() ?: false
        AccessibleAction.FOCUS -> getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() ?: false
        AccessibleAction.SET_VALUE -> {
            val text = argument ?: return false
            getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(text))
                ?: text.toFloatOrNull()?.let { getOrNull(SemanticsActions.SetProgress)?.action?.invoke(it) }
                ?: false
        }
        AccessibleAction.INCREMENT -> stepped(+1)
        AccessibleAction.DECREMENT -> stepped(-1)
        AccessibleAction.SCROLL_FORWARD -> scrolled(+1)
        AccessibleAction.SCROLL_BACKWARD -> scrolled(-1)
        AccessibleAction.SHOW_MENU -> getOrNull(SemanticsActions.OnLongClick)?.action?.invoke() ?: false
        else -> false
    }
}

/**
 * Keeps the platform's copy of the tree in step with the scene's.
 *
 * Pushed on change rather than asked for. What changes a tree is the screen changing, not
 * a frame being drawn, so this runs rarely even while something is animating.
 */
internal class NativeSemantics(
    private val report: AccessibilityReport? = null,
    private val push: (List<AccessibleElement>) -> Unit,
) : PlatformContext.SemanticsOwnerListener {

    private var owner: SemanticsOwner? = null
    private var changed = false

    // Noted here and read after the next frame. What these say is that the tree is
    // different, not that it has been placed: asked for its bounds at this moment every
    // control answers with an empty rectangle, and a reader given those finds the whole
    // window stacked in its top left corner. Measured after the frame, they are real.
    override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
        owner = semanticsOwner
        changed = true
    }

    override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
        if (owner === semanticsOwner) {
            owner = null
            changed = true
        }
    }

    // Every one of these remembers which tree it was about, not only the one whose name
    // says a tree arrived. That one is not always called: a scene can report its first
    // change without ever having reported an appearance, and a listener that waits for
    // the appearance waits for good. This window described nothing at all until the
    // other callbacks were allowed to say which tree they meant.
    override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {
        owner = semanticsOwner
        changed = true
    }

    // A control that moved says the same things from a different place.
    override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {
        owner = semanticsOwner
        changed = true
    }

    /**
     * Hands over the tree if it has changed since the last time.
     *
     * Called after a frame, which is when everything in it has been placed. Doing nothing
     * is the ordinary case: a screen that is not changing has nothing new to say.
     */
    fun pushIfChanged(density: Float, afterDrawing: Boolean = false) {
        // Read again after a frame that painted, whether or not anything said so. What
        // the listener reports is that a tree changed, and a tree that was placed
        // differently without changing says nothing: a control that moved is at a new
        // place and a reader pointed at the old one finds nothing there.
        if (afterDrawing) report?.frame()
        if (!changed && !afterDrawing) return
        changed = false
        val owner = owner ?: return
        val described = owner.describe(density)
        report?.described(described.size)
        if (described == last) return
        last = described
        report?.sent(described.size)
        push(described)
    }

    /**
     * Does what a reader asked of the control with [id]: [action] is an [AccessibleAction]
     * value and [argument] the new value of a set-value request. Returns whether the
     * control offered it. Called from the window's listener, on the thread that pumps.
     */
    fun perform(id: Int, action: Int, argument: String?): Boolean {
        report?.query()
        val node = owner?.getAllSemanticsNodes(mergingEnabled = true)?.firstOrNull { it.id == id } ?: return false
        return node.performAccessibleAction(action, argument)
    }

    /**
     * Hands a reader's request that arrived as a window event to the control it names.
     * True when [event] was such a request, whether or not the control did it: either way it
     * is not input, and the caller does not give it to the scene.
     */
    fun receive(event: WindowEvent): Boolean {
        val request = accessibilityRequest(event) ?: return false
        perform(request.id, request.action, request.argument)
        return true
    }

    // What was last handed over, so that reading again costs a comparison rather than a
    // crossing. A screen that is animating is placed anew on every frame and says the
    // same thing about itself throughout.
    private var last: List<AccessibleElement> = emptyList()
}

/**
 * Counts what one window's accessibility does and says it on standard error once a second, so
 * a check can tell an animation that sends a reader nothing from one that sends everything.
 *
 * Each line reads `compose-rust: accessibility window=<n> millis=<t> frames=<F>
 * described=<D> sent=<S> reader_queries=<Q> off_thread=<O>`, every count from when the window
 * opened: F frames drawn, D semantics nodes described, S elements handed to the platform,
 * Q requests a reader made, and O of those that arrived on a thread other than the scene's.
 * Only counting happens here: nothing is described or sent because of it, and a frame costs
 * a few increments and a clock read, with the line built once a second.
 *
 * Off unless `DXC_REPORT_ACCESSIBILITY` is set; [forWindow] answers null then.
 */
internal class AccessibilityReport(
    private val window: Int,
    private val onSceneThread: () -> Boolean,
    private val emit: (String) -> Unit = { java.lang.System.err.println(it) },
) {
    private val started = kotlin.time.TimeSource.Monotonic.markNow()
    private var lastLine = 0L
    private var frames = 0L
    private var described = 0L
    private var sent = 0L
    private var queries = 0L
    private var offThread = 0L

    /** A frame was drawn; says the counts when a second has passed since they were last said. */
    fun frame() {
        frames++
        val millis = started.elapsedNow().inWholeMilliseconds
        if (millis - lastLine < 1000L) return
        lastLine = millis
        emit(
            "compose-rust: accessibility window=$window millis=$millis frames=$frames" +
                " described=$described sent=$sent reader_queries=$queries off_thread=$offThread",
        )
    }

    fun described(nodes: Int) {
        described += nodes
    }

    fun sent(elements: Int) {
        sent += elements
    }

    /** A reader asked the window something; counted against the thread it arrived on. */
    fun query() {
        queries++
        if (!onSceneThread()) offThread++
    }

    companion object {
        private val enabled: Boolean = java.lang.System.getenv("DXC_REPORT_ACCESSIBILITY") != null

        private var opened = 0

        /**
         * A report for the next window to open, when accessibility is being reported; null
         * otherwise. [onSceneThread] answers whether the calling thread is that window's
         * scene thread.
         */
        fun forWindow(onSceneThread: () -> Boolean): AccessibilityReport? {
            if (!enabled) return null
            opened += 1
            return AccessibilityReport(opened, onSceneThread)
        }
    }
}
