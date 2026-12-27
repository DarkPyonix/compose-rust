package dev.darkpyonix.composerust.foundation.code

import dev.darkpyonix.composerust.foundation.editorEdgeWheel
import dev.darkpyonix.composerust.foundation.editorWheelGate
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.darkpyonix.composerust.foundation.CodePointerTarget
import dev.darkpyonix.composerust.protocol.DecorationKind
import dev.darkpyonix.composerust.protocol.MinimapSide
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.max
import kotlin.math.min

/**
 * Puts the drawn path behind [CodeEditorPath.Drawn]. Desktop only: its input goes through
 * the desktop's own text input session, which is a different type on every platform.
 * Installing it does not select it; [defaultCodeEditorPath] does.
 */
fun installDrawnCodeEditor() {
    drawnCodeEditorSurface = { model, look, callbacks, modifier, scrolling -> DrawnSurface(model, look, callbacks, modifier, scrolling) }
}

/** One line as it is drawn: the laid-out text and where each column of the source lands in it. */
private class LineView(
    val layout: TextLayoutResult,
    /** Where a caret before source column `c` goes. */
    val caretAt: IntArray,
    /** Where source character `c` itself starts, after anything shown in front of it. */
    val charAt: IntArray,
    /** The columns the rows after the first start at, where the line breaks onto more than one. */
    val breaks: IntArray = IntArray(0),
) {
    /** How many rows the line is drawn on. */
    val rows: Int get() = breaks.size + 1

    /** The column row [row] starts at. */
    fun rowStart(row: Int): Int = if (row <= 0) 0 else breaks[row - 1]

    /** The column row [row] ends at: where the next row starts, or the end of the line. */
    fun rowEnd(row: Int): Int = if (row < breaks.size) breaks[row] else caretAt.size - 1

    /** How far into the laid-out line row [row] starts: drawing it shifts the line left by this. */
    fun rowX(row: Int): Float = if (row <= 0) 0f else caretX(breaks[row - 1])

    /**
     * The row a caret at [column] is on: the row that starts there, or, with [atRowEnd], the
     * row that ends there.
     */
    fun rowOf(column: Int, atRowEnd: Boolean = false): Int {
        var row = 0
        while (row < breaks.size && (breaks[row] < column || (breaks[row] == column && !atRowEnd))) row += 1
        return row
    }

    /** The column on row [row] nearest to [x], measured from the row's own left edge. */
    fun columnOnRow(row: Int, x: Float): Int = column(x + rowX(row)).coerceIn(rowStart(row), rowEnd(row))

    fun caretX(column: Int): Float =
        layout.getHorizontalPosition(caretAt[column.coerceIn(0, caretAt.size - 1)], true)

    fun charX(column: Int): Float =
        layout.getHorizontalPosition(charAt[column.coerceIn(0, charAt.size - 1)], true)

    /** The source column nearest to a point. */
    fun column(x: Float): Int {
        val shown = layout.getOffsetForPosition(Offset(x, layout.size.height / 2f))
        var low = 0
        var high = charAt.size - 1
        while (low < high) {
            val middle = (low + high) ushr 1
            if (charAt[middle] < shown) low = middle + 1 else high = middle
        }
        return low
    }
}

/** The editor's text menu over the drawn path, whose state edits the model directly. */
private class DrawnMenuTarget(
    private val state: DrawnState,
    private val requester: FocusRequester,
) : EditorMenuTarget {
    override val model: CodeEditorModel get() = state.model
    override val clipboard: ClipboardManager get() = state.clipboard
    override val composing: Boolean get() = state.composing.isNotEmpty()

    override fun positionAt(point: Offset): CodePosition = state.positionAt(point).first

    override fun toWindow(point: Offset): Offset =
        state.coordinates?.takeIf { it.isAttached }?.localToWindow(point) ?: point

    override fun caretInWindow(): Rect {
        val view = state.coordinates?.takeIf { it.isAttached } ?: return Rect.Zero
        // The caret is given in the pixels of the box that holds the minimap as well.
        val caret = state.caretInEditor()?.translate(Offset(-state.originX, 0f))
            ?.takeIf { it.top >= 0f && it.bottom <= state.viewportHeight }
            ?: Rect(Offset(state.textLeft, 0f), Size.Zero)
        return caret.translate(view.localToWindow(Offset.Zero))
    }

    override fun focus() {
        requester.requestFocus()
    }

    override fun placeCaret(position: CodePosition) {
        state.composing = ""
        model.selection = CodeSelection.at(position)
        model.dropSecondary()
        model.dismissGhostText()
        state.moved()
    }

    override fun commit() = Unit

    override fun replaceSelection(text: String) {
        state.replaceSelection(text, EditOrigin.Reader)
        state.followCaretMove()
    }

    override fun selectAll() {
        model.selection = CodeSelection(CodePosition.Zero, model.document.end)
        model.dropSecondary()
        state.moved()
    }
}

/**
 * The state of a drawn editor: the composition in progress, which lives only here, the
 * lines it has laid out, and where it is on screen for the input method's candidate window.
 */
private class DrawnState(
    val model: CodeEditorModel,
    var look: CodeEditorLook,
    var callbacks: CodeEditorCallbacks,
) : DrawnInputTarget, CodePointerTarget {
    /** The platform clipboard, set on every composition. */
    lateinit var clipboard: ClipboardManager

    /** Text an input method is still composing at the caret. Never sent to the Host. */
    var composing by mutableStateOf("")

    /** Changes when the caret or the selection moves, for what draws them. */
    var moves by mutableIntStateOf(0)

    /**
     * Whether the caret, where it stands on a column a long line breaks at, is drawn at the
     * end of the row before rather than at the start of the next: where End put it.
     */
    var caretAtRowEnd = false

    var measurer: TextMeasurer? = null
    var style: TextStyle = TextStyle.Default
    var rowPx = 1
    var textLeft = 0f
    var coordinates: LayoutCoordinates? = null
    var rows: RowMap = RowMap.of(model)
    var scroll: EditorScroll? = null

    /** The room above the first line, in pixels, which scrolls away with it. */
    var padTopPx = 0

    /** The room below the last line, and the view's height, both in pixels. */
    var padBottomPx = 0
    var viewportHeight = 0

    /** How far down the document the top of the view is: the offset less the room above the first line. */
    val docOffset: Int get() = (scroll?.offset ?: 0) - padTopPx

    /** How far right of the editor's own left edge this part of it starts: a minimap on the left. */
    var originX = 0f

    /** Where the text area starts, after the gutter, and how many pixels make a dp. */
    var gutterWidth = 0f
    var density = 1f
    var caretWidthPx = 1.5f
    private val views = HashMap<Int, LineView>()
    private var viewsRevision = -1

    /** Drops every line laid out so far, for a look that changed under them. */
    fun forgetLines() {
        views.clear()
        viewsRevision = -1
    }

    fun view(line: Int): LineView {
        // The caret changes a line's layout only through what is composed at it.
        val revision = model.contentRevision * 31 + model.overlayRevision * 7 +
            (if (composing.isEmpty()) 0 else composing.hashCode() + model.selection.caret.hashCode())
        if (revision != viewsRevision || views.size > VIEW_CACHE) {
            views.clear()
            viewsRevision = revision
        }
        return views.getOrPut(line) { layoutLine(line) }
    }

    private fun layoutLine(line: Int): LineView {
        val source = model.document.line(line)
        val builder = AnnotatedString.Builder()
        val caretAt = IntArray(source.length + 1)
        val charAt = IntArray(source.length + 1)
        val caret = model.selection.caret
        val ghost = model.ghostText?.takeIf { it.start.line == line }
        var displayColumn = 0
        for (column in 0..source.length) {
            caretAt[column] = builder.length
            if (caret.line == line && caret.column == column && composing.isNotEmpty()) {
                builder.pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
                builder.append(composing)
                builder.pop()
            }
            if (ghost != null && ghost.start.column == column && ghost.text.isNotEmpty()) {
                val ink = look.textStyle.color
                builder.pushStyle(SpanStyle(color = ink.copy(alpha = ink.alpha * look.ghostTextAlpha)))
                builder.append(ghost.text.substringBefore('\n'))
                builder.pop()
            }
            charAt[column] = builder.length
            if (column == source.length) break
            val character = source[column]
            if (character == '\t') {
                val width = look.tabWidth - displayColumn % look.tabWidth
                repeat(width) { builder.append(' ') }
                displayColumn += width
            } else {
                builder.append(character)
                displayColumn += 1
            }
        }
        // Muted text after the end of the line, past every caret place the line has, so the
        // caret and End stay in front of it and no column is under it.
        for (decoration in model.afterLineDecorations(line)) {
            builder.pushStyle(SpanStyle(color = look.afterLineInk(decoration.color)))
            builder.append(AFTER_LINE_GAP)
            builder.append(decoration.text.substringBefore('\n'))
            builder.pop()
        }
        for (span in model.spansInLines(line, line + 1)) {
            val from = if (span.start.line < line) 0 else span.start.column.coerceAtMost(source.length)
            val to = if (span.end.line > line) source.length else span.end.column.coerceAtMost(source.length)
            if (to > from) builder.addStyle(syntaxSpanStyle(span, look), charAt[from], caretAt[to])
        }
        look.fontFallback?.let { fallback ->
            for (piece in fallback(builder.toAnnotatedString().text)) builder.addStyle(piece.item, piece.start, piece.end)
        }
        val layout = measurer!!.measure(builder.toAnnotatedString(), style, softWrap = false)
        return LineView(layout, caretAt, charAt, model.wrapBreaksOf(line))
    }

    /**
     * Scrolls the least that shows the whole row the caret is on, after a key or an input
     * method moved it. The rows are read again, since the key may have added a line.
     */
    fun followCaretMove() {
        val vertical = scroll ?: return
        if (viewportHeight <= 0) return
        val now = RowMap.of(model)
        vertical.max = now.totalPx(rowPx) + padTopPx + padBottomPx - viewportHeight
        val caret = model.selection.caret
        val row = view(caret.line).rowOf(caret.column, caretAtRowEnd)
        val top = now.textTopPx(caret.line, rowPx) + row * rowPx + padTopPx
        followCaret(vertical, top, top + rowPx, viewportHeight)
    }

    fun moved() {
        caretAtRowEnd = false
        moves += 1
        // The selection moved, which the Host listens to.
        callbacks.onOutput()
    }

    /** Tells the model whether an input method is composing, after anything it committed. */
    fun composingChanged() {
        model.compositionChanged(composing.isNotEmpty())
        callbacks.onOutput()
    }

    // The input session's half.

    override fun text(): String {
        val caret = model.selection.caret
        val line = model.document.line(caret.line)
        return line.substring(0, caret.column) + composing + line.substring(caret.column)
    }

    override fun caret(): Int = model.selection.caret.column + composing.length

    override fun composition(): TextRange? {
        if (composing.isEmpty()) return null
        val column = model.selection.caret.column
        return TextRange(column, column + composing.length)
    }

    override fun commit(text: String) {
        composing = ""
        if (text.isNotEmpty()) replaceSelection(text, EditOrigin.Typing)
        composingChanged()
        followCaretMove()
    }

    override fun compose(text: String) {
        if (!model.selection.collapsed) replaceSelection("", EditOrigin.Reader)
        composing = text
        composingChanged()
    }

    override fun finishComposing() {
        val text = composing
        composing = ""
        if (text.isNotEmpty()) replaceSelection(text, EditOrigin.Typing)
        composingChanged()
    }

    override fun deleteAround(before: Int, after: Int) {
        val caret = model.selection.caret
        val line = model.document.line(caret.line)
        val start = CodePosition(caret.line, max(0, caret.column - before))
        val end = CodePosition(caret.line, min(line.length, caret.column + after))
        if (start == end) return
        model.edit(start, end, "")
        model.selection = CodeSelection.at(start)
        moved()
        callbacks.onOutput()
    }

    override fun select(start: Int, end: Int) {
        // What is still being composed is kept first, so the offsets name the line as it is.
        finishComposing()
        val caret = model.selection.caret
        val length = model.document.line(caret.line).length
        model.selection = CodeSelection(
            CodePosition(caret.line, start.coerceIn(0, length)),
            CodePosition(caret.line, end.coerceIn(0, length)),
        )
        moved()
        followCaretMove()
    }

    override fun composeRegion(start: Int, end: Int) {
        finishComposing()
        val caret = model.selection.caret
        val line = model.document.line(caret.line)
        val from = min(start, end).coerceIn(0, line.length)
        val to = max(start, end).coerceIn(0, line.length)
        if (from == to) return
        // The text leaves the document and comes back as the composition at the same place,
        // so the line reads the same and the input method can go on composing it.
        val text = line.substring(from, to)
        val at = CodePosition(caret.line, from)
        model.edit(at, CodePosition(caret.line, to), "")
        model.selection = CodeSelection.at(at)
        composing = text
        moved()
        composingChanged()
    }

    override fun layout(): TextLayoutResult? = view(model.selection.caret.line).layout

    override fun caretRectInRoot(): Rect {
        val caret = model.selection.caret
        val view = view(caret.line)
        val row = view.rowOf(caret.column, caretAtRowEnd)
        val x = textLeft + view.caretX(caret.column) - view.rowX(row)
        val y = rows.textTopPx(caret.line, rowPx).toFloat() + row * rowPx - docOffset
        val origin = coordinates?.localToRoot(Offset(x, y)) ?: Offset(x, y)
        return Rect(origin, Size(1f, rowPx.toFloat()))
    }

    override fun fieldRectInRoot(): Rect {
        val coordinates = coordinates ?: return Rect.Zero
        return Rect(coordinates.localToRoot(Offset.Zero), coordinates.size.let { Size(it.width.toFloat(), it.height.toFloat()) })
    }

    fun replaceSelection(text: String, origin: EditOrigin) {
        if (model.secondary.isNotEmpty()) {
            // Every selection takes what was typed, as one step.
            if (model.editAtSelections(text, origin = origin)) {
                moved()
                callbacks.onOutput()
            }
            return
        }
        val selection = model.selection
        val change = model.edit(selection.start, selection.end, text, origin) ?: return
        model.selection = CodeSelection.at(change.newEnd)
        moved()
        callbacks.onOutput()
    }

    /**
     * Where a caret at [position] is drawn, in this editor's own pixels. [composed] puts it
     * after what an input method is composing there, which is where the caret is drawn.
     */
    /** Where the primary caret is drawn, in the pixels of the box that holds the minimap too. */
    fun caretInEditor(): Rect? {
        val caret = model.selection.caret
        if (!model.document.isValid(caret) || model.isHidden(caret.line)) return null
        return caretLocal(caret, composed = true).translate(Offset(originX, 0f))
    }

    private fun caretLocal(position: CodePosition, composed: Boolean): Rect {
        val view = view(position.line)
        val column = position.column.coerceIn(0, view.caretAt.size - 1)
        val shown = view.caretAt[column] + if (composed) composing.length else 0
        val row = view.rowOf(column, composed && caretAtRowEnd && position == model.selection.caret)
        val x = textLeft + view.layout.getHorizontalPosition(shown, true) - view.rowX(row)
        val y = rows.textTopPx(position.line, rowPx).toFloat() + row * rowPx - docOffset
        return Rect(Offset(x, y), Size(caretWidthPx, rowPx.toFloat()))
    }

    private fun Rect.inRoot(): Rect {
        val coordinates = coordinates?.takeIf { it.isAttached } ?: return this
        return Rect(coordinates.localToRoot(topLeft), size)
    }

    /** The function the model finds positions with, the same one for as long as this lives. */
    val locate: (CodePosition) -> CodeRectDp? = { position ->
        if (!model.document.isValid(position) || model.isHidden(position.line)) {
            null
        } else {
            val local = caretLocal(position, composed = false)
            val size = coordinates?.size
            val onScreen = size != null &&
                local.bottom > 0f && local.top < size.height &&
                local.left >= gutterWidth - 0.5f && local.left <= size.width + 0.5f
            if (onScreen) local.inRoot().toDp(density) else null
        }
    }

    /**
     * Tells the model how to find positions and where the caret is, and answers the queries
     * that waited for the editor to be drawn. Answers whether the Host has something to hear.
     */
    fun report(): Boolean {
        if (coordinates?.isAttached != true || measurer == null) return false
        model.locator = locate
        val caret = model.selection.caret
        if (model.document.isValid(caret)) {
            model.reportCaretRect(CaretReport(caret, caretLocal(caret, composed = true).inRoot().toDp(density)))
        }
        val answered = model.hasWaitingQueries
        if (answered) model.answerWaitingQueries()
        return answered || model.caretUntold
    }

    override fun gutterLineAt(x: Float, y: Float): Int? {
        // The gutter is the editor's first columns, after a minimap on the left.
        val inside = x - originX
        if (inside < 0f || inside >= gutterWidth) return null
        return gutterLineAtPx(rows, y + docOffset, rowPx)
    }

    override fun positionAt(x: Float, y: Float): CodePosition? {
        // Asked in the editor's own coordinates, which a minimap on the left moves this part of.
        val inside = x - originX
        if (inside < textLeft) return null
        val at = (y + docOffset).toInt()
        if (y + docOffset < 0f || at >= rows.totalPx(rowPx)) return null
        val line = rows.lineAtPx(at, rowPx)
        // A lens above the line, the rows a suggestion of several lines adds below it and a
        // view zone after it are not the document's text.
        val row = rows.textRowAtPx(line, at, rowPx)
        if (row < 0) return null
        val view = view(line)
        val local = inside - textLeft
        // Past the end of the row, the pointer is over no character, and text after the end
        // of the line is past it.
        val rowRight = if (row < view.rows - 1) view.caretX(view.rowEnd(row)) else view.charX(view.charAt.size - 1)
        if (local > rowRight - view.rowX(row)) return null
        return CodePosition(line, view.columnOnRow(row, local))
    }

    fun positionAt(point: Offset): Pair<CodePosition, Boolean> {
        // Above the text is its start, and below it is the end of its last line.
        if (point.y + docOffset < 0f) return CodePosition.Zero to false
        val at = (point.y + docOffset).toInt()
        if (at >= rows.totalPx(rowPx)) {
            val last = rows.lineAtPx(rows.totalPx(rowPx) - 1, rowPx).coerceIn(0, model.document.lineCount - 1)
            return CodePosition(last, model.document.line(last).length) to false
        }
        val line = rows.lineAtPx(at, rowPx).coerceIn(0, model.document.lineCount - 1)
        val onLens = rows.hasLens(line) && at < rows.textTopPx(line, rowPx)
        val view = view(line)
        val row = ((at - rows.textTopPx(line, rowPx)) / rowPx).coerceIn(0, view.rows - 1)
        return CodePosition(line, view.columnOnRow(row, point.x - textLeft)) to onLens
    }

    companion object {
        const val VIEW_CACHE = 400
    }
}

@Composable
private fun DrawnSurface(
    model: CodeEditorModel,
    look: CodeEditorLook,
    callbacks: CodeEditorCallbacks,
    modifier: Modifier,
    scrolling: @Composable (EditorScrolling) -> Unit = {},
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val state = remember(model) { DrawnState(model, look, callbacks) }
    // A line laid out in the old face or the old colours is not the line to draw now.
    if (state.look !== look) state.forgetLines()
    state.look = look
    state.callbacks = callbacks
    state.clipboard = LocalClipboardManager.current
    state.measurer = measurer
    val rowPx = remember(look.textStyle, density) { rowHeightPx(look.textStyle, density) }
    state.rowPx = rowPx
    state.style = look.textStyle
    val vertical = remember { EditorScroll() }
    state.scroll = vertical
    var viewportHeight by remember { mutableIntStateOf(0) }
    var viewportWidth by remember { mutableIntStateOf(0) }
    // This path does not scroll along its lines, so there is one axis to hand over.
    scrolling(remember(vertical) { EditorScrolling(vertical, null) { viewportHeight } })
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val hover = remember { HoverTracker() }
    HoverReport(hover, look.hoverDelayMillis, callbacks)

    model.contentRevision
    model.overlayRevision
    val rows = RowMap.of(model)
    state.rows = rows
    // The room above the first line and below the last, inside what scrolls.
    val (padTopPx, padBottomPx) = density.contentPaddingPx(look)
    state.padTopPx = padTopPx
    state.padBottomPx = padBottomPx
    val extent = rows.totalPx(rowPx) + padTopPx + padBottomPx - viewportHeight
    SideEffect { vertical.max = extent }
    val digitWidth = remember(look) { measurer.measure(look.inFonts("0"), look.textStyle).size.width }
    val markColumn = if (model.hasOrdinaryMarks) rowPx else 0
    val foldColumn = density.foldColumnWidthPx(model, look, rowPx)
    val gutterWidth = (
        density.numberColumnPx(look, rows.lineCount.toString().length, digitWidth) +
            markColumn + foldColumn + density.changeColumnPx(model, look)
        ).toFloat()
    state.textLeft = gutterWidth + with(density) { look.textInset.toPx() }
    state.gutterWidth = gutterWidth
    state.density = density.density
    state.caretWidthPx = with(density) { 1.5.dp.toPx() }
    val (minimapLeft, minimapRight) = density.minimapInsetsPx(look)
    state.originX = minimapLeft.toFloat()
    // Where long lines break, from the width the text has: the model is told after the frame,
    // and the frame after it draws the rows.
    val wrapColumns = wrapColumnsFor(
        look.wordWrap,
        viewportWidth - minimapLeft - minimapRight - state.textLeft.toInt(),
        digitWidth,
    )
    SideEffect { model.setWrap(wrapColumns, look.tabWidth) }
    // What the caret report and the waiting queries found is sent from a coroutine rather
    // than from inside the draw pass that found it.
    val scope = rememberCoroutineScope()
    val reportPlaces: () -> Unit = remember(state, scope) {
        { if (state.report()) scope.launch { state.callbacks.onOutput() } }
    }
    DisposableEffect(model, state) {
        onDispose { if (model.locator === state.locate) model.locator = null }
    }
    val menu = remember(state) { EditorMenuState() }
    val menuTarget = remember(state) { DrawnMenuTarget(state, focus) }

    // What the reader's edits queued is sent from here as well, on the composition thread.
    // The first of these, and the first focus state, are the editor being put on screen.
    val output = remember(scope) { FirstOutputLater(scope) }
    val focusOutput = remember(scope) { FirstOutputLater(scope) }
    SideEffect { output.send(callbacks) }
    // Scrolling redraws without recomposing, so the lines on screen are read from a flow.
    LaunchedEffect(rows, viewportHeight, rowPx, padTopPx) {
        snapshotFlow { vertical.offset }.collect { scroll ->
            if (viewportHeight > 0) {
                reportVisible(model, rows, scroll, viewportHeight, rowPx, padTopPx)
                model.reportGeometry(rowPx, scroll)
                callbacks.onOutput()
            }
        }
    }

    // The Host moved the selection or asked for a range to be brought into view.
    val hostSelection = model.hostSelection
    LaunchedEffect(hostSelection) {
        if (hostSelection == 0) return@LaunchedEffect
        state.composing = ""
        state.moved()
    }
    val reveal = model.reveal
    LaunchedEffect(reveal) {
        if (reveal == null) return@LaunchedEffect
        vertical.max = rows.totalPx(rowPx) + padTopPx + padBottomPx - viewportHeight
        scrollToReveal(RowMap.of(model), vertical, reveal, rowPx, viewportHeight, padTopPx)
        model.revealDone(reveal)
        callbacks.onOutput()
    }
    // An offset the Host asked for, once the view has a height to clamp it by.
    val scrollRequest = model.scrollRequest
    val measured = viewportHeight > 0
    LaunchedEffect(scrollRequest, measured) {
        if (scrollRequest == null || !measured) return@LaunchedEffect
        scrollToRequest(model, vertical, scrollRequest, rows.totalPx(rowPx) + padTopPx + padBottomPx, viewportHeight)
    }

    Box(
        modifier
            .boundedHeight(DEFAULT_EDITOR_HEIGHT)
            .editorMenuKey(menu, menuTarget)
            // Outside the box that takes presses, so the Host hears a press before the
            // caret moves for it.
            .then(callbacks.codePointer(state))
            .changeSemantics(model, look)
            .background(look.container)
            .clipToBounds()
            .onSizeChanged {
                viewportHeight = it.height
                viewportWidth = it.width
                state.viewportHeight = it.height
            },
    ) {
        Box(
            Modifier
                // The viewport's size, never the document's: the lines on screen are drawn at
                // their rows less the offset, and the extent is only a number.
                .fillMaxSize()
                .padding(
                    start = with(density) { minimapLeft.toDp() },
                    end = with(density) { minimapRight.toDp() },
                )
                .editorEdgeWheel(vertical.edges, vertical = true)
                .scrollable(vertical.scrollable, Orientation.Vertical)
                .editorWheelGate()
                .onGloballyPositioned {
                    state.coordinates = it
                    hover.coordinates = it
                    reportPlaces()
                }
                .drawnTextInput(state)
                .focusRequester(focus)
                .onFocusChanged {
                    focused = it.isFocused
                    model.focusChanged(it.isFocused)
                    focusOutput.send(callbacks)
                }
                .focusable()
                .editorMenuPress(menu, menuTarget) { it.x >= state.gutterWidth }
                .onKeyEvent { event ->
                    // A modifier key pressed or let go while the pointer rests is a rest
                    // again, with the keys now held.
                    hover.modifiersChanged(event.modifierBits())
                    // A key that moved the caret or changed the text brings the caret's row
                    // into view; one that did neither leaves the view where the reader put it.
                    val selection = model.selection
                    val revision = model.contentRevision
                    drawnKey(event, state).also {
                        if (model.selection != selection || model.contentRevision != revision) state.followCaretMove()
                    }
                }
                .pointerInput(state) {
                    // A selection dragged past the top or bottom edge keeps scrolling each
                    // frame while the button is held there, faster the further past it is.
                    var dragging = false
                    var pointer = Offset.Zero
                    var autoScroll: Job? = null
                    fun pastEdge(): Float = when {
                        pointer.y < 0f -> pointer.y
                        pointer.y > state.viewportHeight -> pointer.y - state.viewportHeight
                        else -> 0f
                    }
                    fun startAutoScroll() {
                        if (autoScroll?.isActive == true) return
                        autoScroll = scope.launch {
                            while (dragging && pastEdge() != 0f) {
                                withFrameNanos { }
                                val past = pastEdge()
                                if (!dragging || past == 0f) break
                                val step = (abs(past) / 4f).roundToInt().coerceIn(1, rowPx * 4)
                                val before = vertical.offset
                                vertical.scrollTo(before + if (past > 0f) step else -step)
                                val (position, _) = state.positionAt(pointer)
                                if (position != model.selection.caret) {
                                    model.selection = CodeSelection(model.selection.anchor, position)
                                    state.moved()
                                }
                                // At the end of the document there is nothing more to scroll.
                                if (vertical.offset == before) break
                            }
                        }
                    }
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: continue
                            when (event.type) {
                                PointerEventType.Press -> {
                                    focus.requestFocus()
                                    // A press the Host took is not the editor's: the caret stays.
                                    if (change.isConsumed) continue
                                    val (position, onLens) = state.positionAt(change.position)
                                    if (change.position.x < gutterWidth) {
                                        pressGutter(
                                            model,
                                            rows,
                                            change.position,
                                            state.docOffset,
                                            rowPx,
                                            gutterWidth.toInt(),
                                            markColumn,
                                            foldColumn,
                                        )
                                        callbacks.onOutput()
                                    } else if (onLens) {
                                        val lens = model.lensesByLine().firstOrNull { it.first == position.line }?.second?.firstOrNull()
                                        if (lens != null) {
                                            model.activate(lens)
                                            callbacks.onOutput()
                                        }
                                    } else if (event.keyboardModifiers.isAltPressed) {
                                        // Alt and a press adds a caret there and leaves the
                                        // others where they are.
                                        state.composing = ""
                                        model.addCaret(position)
                                        state.moved()
                                    } else {
                                        state.composing = ""
                                        val anchor = if (event.keyboardModifiers.isShiftPressed) model.selection.anchor else position
                                        model.selection = CodeSelection(anchor, position)
                                        // A press puts the caret in one place: the other selections go.
                                        model.dropSecondary()
                                        model.dismissGhostText()
                                        state.moved()
                                        dragging = true
                                    }
                                    change.consume()
                                }
                                PointerEventType.Move, PointerEventType.Enter -> {
                                    val (position, onLens) = state.positionAt(change.position)
                                    if (dragging && change.pressed) {
                                        pointer = change.position
                                        model.selection = CodeSelection(model.selection.anchor, position)
                                        state.moved()
                                        if (pastEdge() != 0f) startAutoScroll()
                                    } else {
                                        hover.place(change.position, density.density)
                                        hover.moved(model, if (onLens) null else position, event.keyboardModifiers.bits())
                                    }
                                }
                                PointerEventType.Release -> {
                                    dragging = false
                                    autoScroll?.cancel()
                                }
                                PointerEventType.Exit -> {
                                    hover.place(change.position, density.density)
                                    hover.left(event.keyboardModifiers.bits())
                                }
                                else -> {}
                            }
                        }
                    }
                }
                .drawBehind {
                    state.moves
                    state.composing
                    model.secondaryRevision
                    // The document starts the top padding down, so it is drawn that much lower.
                    val scroll = vertical.offset - padTopPx
                    translate(top = -scroll.toFloat()) {
                        drawLines(state, rows, scroll, viewportHeight, gutterWidth, markColumn, foldColumn, focused)
                    }
                    reportPlaces()
                },
        )
        if (look.minimapSide != null) {
            Minimap(
                model,
                rows,
                look,
                vertical,
                viewportHeight,
                rowPx,
                Modifier
                    .align(if (look.minimapSide == MinimapSide.Left) Alignment.TopStart else Alignment.TopEnd)
                    .scrollable(vertical.scrollable, Orientation.Vertical)
                    .editorWheelGate(),
                padTopPx,
                padBottomPx,
            )
        }
        platformEditorMenu?.invoke(menu)
        SnippetChoices(model, look, { state.caretInEditor() }) {
            state.moved()
            callbacks.onOutput()
        }
    }
}

/** Every visible row: the current line, the selection, the text, the marks and the gutter. */
private fun DrawScope.drawLines(
    state: DrawnState,
    rows: RowMap,
    scroll: Int,
    viewportHeight: Int,
    gutterWidth: Float,
    markColumn: Int,
    foldColumn: Int,
    focused: Boolean,
) {
    val model = state.model
    val look = state.look
    val rowPx = state.rowPx.toFloat()
    val first = rows.lineAtPx(scroll.coerceAtLeast(0), state.rowPx)
    val last = min(rows.lineCount - 1, rows.lineAtPx(scroll + viewportHeight + state.rowPx, state.rowPx))
    val selection = model.selection
    drawRect(look.gutter, Offset(0f, scroll.toFloat()), Size(gutterWidth, viewportHeight.toFloat()))
    if (look.lineNumbers && look.gutterDivider.alpha > 0f) {
        val width = look.gutterDividerWidth.toPx()
        drawRect(look.gutterDivider, Offset(gutterWidth - width, scroll.toFloat()), Size(width, viewportHeight.toFloat()))
    }
    val lenses = model.lensesByLine().toMap()
    val changeColumn = changeColumnPx(model, look)
    for (line in first..last) {
        if (rows.isHidden(line)) continue
        val view = state.view(line)
        val top = rows.textTopPx(line, state.rowPx).toFloat()
        val lineRows = view.rows
        // A stretch of the laid-out line, from [from] to [to], on each row it falls on, as the
        // row's top and the stretch's left and right edges measured from the row's own start.
        fun eachRow(from: Float, to: Float, block: (Float, Float, Float) -> Unit) {
            for (row in 0 until lineRows) {
                val start = view.rowX(row)
                val end = if (row < lineRows - 1) view.rowX(row + 1) else Float.MAX_VALUE
                val left = max(from, start)
                val right = min(to, end)
                if (right > left) block(top + row * rowPx, left - start, right - start)
            }
        }
        if (line == selection.caret.line && selection.collapsed && look.currentLine.alpha > 0f) {
            drawRect(look.currentLine, Offset(gutterWidth, top), Size(size.width - gutterWidth, rowPx * lineRows))
        }
        // The band carried across the gutter, up to its divider, under the number and marks.
        if (line == selection.caret.line && selection.collapsed && look.currentLineGutter != Color.Unspecified) {
            drawRect(look.currentLineGutter, Offset(0f, top), Size(gutterWidth - gutterDividerPx(look), rowPx * lineRows))
        }
        // A line background across the text's whole width, then the stronger tint of a range
        // background over its characters, both behind the selection and the text.
        if (model.backgroundsPresent) {
            model.lineBackgroundAt(line)?.color?.let(look.lineBackground)
                ?.takeIf { it != Color.Unspecified && it.alpha > 0f }
                ?.let { drawRect(it, Offset(gutterWidth, top), Size(size.width - gutterWidth, rowPx * lineRows)) }
            for (decoration in model.decorations) {
                if (decoration.kind != DecorationKind.RangeBackground) continue
                if (line < decoration.start.line || line > decoration.end.line) continue
                val color = look.rangeBackground(decoration.color ?: continue)
                if (color == Color.Unspecified || color.alpha == 0f) continue
                val from = if (line == decoration.start.line) view.charX(decoration.start.column) else 0f
                val to = if (line == decoration.end.line) view.caretX(decoration.end.column) else view.layout.size.width.toFloat()
                eachRow(from, to) { y, left, right -> drawRect(color, Offset(state.textLeft + left, y), Size(right - left, rowPx)) }
            }
        }
        lenses[line]?.let { row ->
            val label = state.measurer!!.measure(look.inFonts(row.joinToString("  |  ") { it.text }), state.style.copy(color = look.lens))
            drawText(label, topLeft = Offset(state.textLeft, top - rowPx))
        }
        for (other in model.secondary) {
            if (line < other.start.line || line > other.end.line) continue
            if (other.collapsed) {
                if (focused) {
                    val row = view.rowOf(other.caret.column)
                    val x = state.textLeft + view.caretX(other.caret.column) - view.rowX(row)
                    drawRect(look.cursor, Offset(x, top + row * rowPx), Size(1.5.dp.toPx(), rowPx))
                }
                continue
            }
            val from = if (line == other.start.line) view.charX(other.start.column) else 0f
            val to = if (line == other.end.line) view.caretX(other.end.column) else view.layout.size.width.toFloat() + rowPx / 3
            eachRow(from, to) { y, left, right -> drawRect(look.selection, Offset(state.textLeft + left, y), Size(right - left, rowPx)) }
        }
        if (!selection.collapsed && line >= selection.start.line && line <= selection.end.line) {
            val from = if (line == selection.start.line) view.charX(selection.start.column) else 0f
            val to = if (line == selection.end.line) view.caretX(selection.end.column) else view.layout.size.width.toFloat() + rowPx / 3
            eachRow(from, to) { y, left, right -> drawRect(look.selection, Offset(state.textLeft + left, y), Size(right - left, rowPx)) }
        }
        if (lineRows == 1) {
            drawText(view.layout, topLeft = Offset(state.textLeft, top + (rowPx - view.layout.size.height) / 2))
        } else {
            // The line laid out once and drawn on each of its rows, moved left by where the row
            // starts and cut to the row.
            for (row in 0 until lineRows) {
                val y = top + row * rowPx
                clipRect(state.textLeft, y, size.width, y + rowPx) {
                    drawText(view.layout, topLeft = Offset(state.textLeft - view.rowX(row), y + (rowPx - view.layout.size.height) / 2))
                }
            }
        }
        for (decoration in model.decorations) {
            if (decoration.kind != DecorationKind.Underline) continue
            if (line < decoration.start.line || line > decoration.end.line) continue
            val from = if (line == decoration.start.line) view.charX(decoration.start.column) else 0f
            var to = if (line == decoration.end.line) view.caretX(decoration.end.column) else view.layout.size.width.toFloat()
            if (to - from < rowPx / 2) to = from + rowPx / 2
            val (color, shape) = look.underline(decoration)
            val stroke = look.underlineWidth.toPx()
            eachRow(from, to) { y, left, right ->
                drawUnderline(shape, color, state.textLeft + left, state.textLeft + right, y + rowPx - stroke * 1.5f, stroke)
            }
        }
        if (focused && line == selection.caret.line) {
            // After whatever is being composed, which is drawn in front of the caret column.
            val column = selection.caret.column.coerceIn(0, view.caretAt.size - 1)
            val shown = view.caretAt[column] + state.composing.length
            val row = view.rowOf(column, state.caretAtRowEnd)
            val x = state.textLeft + view.layout.getHorizontalPosition(shown, true) - view.rowX(row)
            drawRect(look.cursor, Offset(x, top + row * rowPx), Size(1.5.dp.toPx(), rowPx))
        }
        val divider = gutterDividerPx(look)
        if (look.lineNumbers) {
            val number = state.measurer!!.measure(
                look.inFonts((line + 1).toString()),
                state.style.copy(
                    color = if (line == selection.caret.line) look.currentLineNumber else look.lineNumber,
                    fontFeatureSettings = look.lineNumberFeatures,
                ),
            )
            val padding = look.gutterPadding.toPx() + divider + foldColumn + changeColumn
            drawText(number, topLeft = Offset(gutterWidth - padding - number.size.width, top + (rowPx - number.size.height) / 2))
        }
        drawGutterAdornments(
            model,
            line,
            top,
            state.rowPx,
            markColumn,
            gutterWidth - divider - foldColumn,
            foldColumn,
            changeColumn,
            state.measurer!!,
            state.style,
            look,
        )
    }
    // The view zones after the lines on screen: room that is not text, its text dimmed.
    for (index in 0 until rows.zoneCount) {
        val line = rows.zoneLine(index)
        // A zone above the first line is on screen with the first line.
        if (max(line, 0) < first || line > last) continue
        val text = rows.zoneText(index).substringBefore('\n')
        if (text.isEmpty()) continue
        val top = rows.zoneTopPx(index, state.rowPx).toFloat()
        val label = state.measurer!!.measure(look.inFonts(text), state.style.copy(color = look.lens), softWrap = false)
        drawText(label, topLeft = Offset(state.textLeft, top + (rowPx - label.size.height) / 2))
    }
}

/** The keys the drawn editor answers. Typed characters arrive here the way they reach a text field on the desktop. */
private fun drawnKey(event: KeyEvent, state: DrawnState): Boolean {
    // The Host hears the key first, and a key it takes is not the editor's.
    if (state.callbacks.onKeyPreview(event, state.composing.isNotEmpty())) return true
    // While an input method composes, its keys are its own.
    if (state.composing.isNotEmpty()) return false
    val model = state.model
    val look = state.look
    val callbacks = state.callbacks
    val command = if (look.commandIsMeta) event.isMetaPressed else event.isCtrlPressed
    if (event.type == KeyEventType.Unknown) {
        // A typed character carries no key code: Compose reports it as an Unknown event with its code point.
        val codePoint = event.utf16CodePoint
        if (command || codePoint <= 0 || Character.isISOControl(codePoint) || !Character.isValidCodePoint(codePoint)) return false
        state.replaceSelection(String(Character.toChars(codePoint)), EditOrigin.Typing)
        return true
    }
    if (event.type != KeyEventType.KeyDown) return false
    val document = model.document
    val selection = model.selection
    val shift = event.isShiftPressed
    fun move(to: CodePosition) {
        model.selection = CodeSelection(if (shift) selection.anchor else to, to)
        // The other carets move the same way.
        caretMove(event.key)?.let { model.moveSecondary(it, shift) }
        model.dismissGhostText()
        state.moved()
    }
    val caret = selection.caret
    when {
        // A snippet's list of choices, its stops, and Escape out of each in turn, as in the
        // field path.
        model.snippetChoices != null && (event.key == Key.DirectionUp || event.key == Key.DirectionDown) -> {
            model.moveChoice(if (event.key == Key.DirectionDown) 1 else -1)
        }
        model.snippetChoices != null && (event.key == Key.Enter || event.key == Key.NumPadEnter) -> {
            model.pickChoice(model.choiceIndex)
            state.moved()
            callbacks.onOutput()
        }
        event.key == Key.Tab && !command && model.snippetActive -> {
            if (shift) model.previousSnippetStop() else model.nextSnippetStop()
            state.moved()
            callbacks.onOutput()
        }
        event.key == Key.Escape && (model.closeChoices() || model.endSnippet() || model.dropSecondary()) -> {
            state.moved()
            callbacks.onOutput()
        }
        command && event.key == Key.S -> {
            callbacks.onSave()
        }
        command && event.key == Key.Z && !shift -> {
            model.undo()
            state.moved()
            callbacks.onOutput()
        }
        (command && event.key == Key.Z && shift) || (!look.commandIsMeta && event.isCtrlPressed && event.key == Key.Y) -> {
            model.redo()
            state.moved()
            callbacks.onOutput()
        }
        command && event.key == Key.A -> {
            model.selection = CodeSelection(CodePosition.Zero, document.end)
            model.dropSecondary()
            state.moved()
        }
        // The next place the selected text is, as another selection.
        command && event.key == Key.D && !shift && !event.isAltPressed -> {
            model.addNextMatch()
            state.moved()
        }
        // A caret on the line above or below the others.
        command && event.isAltPressed && (event.key == Key.DirectionUp || event.key == Key.DirectionDown) -> {
            model.addCaretVertically(down = event.key == Key.DirectionDown)
            state.moved()
        }
        command && (event.key == Key.C || event.key == Key.X) -> {
            if (selection.collapsed) return true
            state.clipboard.setText(AnnotatedString(document.textBetween(selection.start, selection.end)))
            if (event.key == Key.X) state.replaceSelection("", EditOrigin.Reader)
        }
        command && event.key == Key.V -> {
            val pasted = runCatching { state.clipboard.getText()?.text }.getOrNull() ?: return true
            state.replaceSelection(pasted, EditOrigin.Reader)
        }
        event.key == Key.DirectionLeft -> move(
            when {
                !shift && !selection.collapsed -> selection.start
                caret.column > 0 -> {
                    val line = document.line(caret.line)
                    val step = if (caret.column >= 2 && line[caret.column - 1].isLowSurrogate()) 2 else 1
                    CodePosition(caret.line, caret.column - step)
                }
                caret.line > 0 -> CodePosition(caret.line - 1, document.line(caret.line - 1).length)
                else -> caret
            },
        )
        event.key == Key.DirectionRight -> move(
            when {
                !shift && !selection.collapsed -> selection.end
                caret.column < document.line(caret.line).length -> {
                    val line = document.line(caret.line)
                    val step = if (line[caret.column].isHighSurrogate() && caret.column + 1 < line.length) 2 else 1
                    CodePosition(caret.line, caret.column + step)
                }
                caret.line < document.lineCount - 1 -> CodePosition(caret.line + 1, 0)
                else -> caret
            },
        )
        // Up and Down follow the rows a long line is drawn on, keeping the caret's distance
        // from the row's left edge.
        event.key == Key.DirectionUp || event.key == Key.DirectionDown -> {
            val down = event.key == Key.DirectionDown
            val view = state.view(caret.line)
            val row = view.rowOf(caret.column, state.caretAtRowEnd)
            val x = view.caretX(caret.column) - view.rowX(row)
            var targetLine = caret.line
            var targetRow = row + if (down) 1 else -1
            if (targetRow < 0 || targetRow >= view.rows) {
                val line = model.nearestVisible((caret.line + if (down) 1 else -1).coerceIn(0, document.lineCount - 1), down)
                if (line == caret.line) {
                    targetRow = row
                } else {
                    targetLine = line
                    targetRow = if (down) 0 else state.view(line).rows - 1
                }
            }
            val targetView = state.view(targetLine)
            var target = CodePosition(targetLine, targetView.columnOnRow(targetRow, x))
            if (!document.isValid(target)) target = CodePosition(targetLine, target.column - 1)
            move(target)
            // Past the end of a row that is not the last, the caret stays at the end of it.
            state.caretAtRowEnd = targetRow < targetView.rows - 1 && target.column == targetView.rowEnd(targetRow)
        }
        event.key == Key.PageUp || event.key == Key.PageDown -> {
            val step = when (event.key) {
                Key.DirectionUp -> -1
                Key.DirectionDown -> 1
                Key.PageUp -> -PAGE_LINES
                else -> PAGE_LINES
            }
            val line = model.nearestVisible((caret.line + step).coerceIn(0, document.lineCount - 1), step > 0)
            val x = state.view(caret.line).caretX(caret.column)
            var target = CodePosition(line, state.view(line).column(x))
            if (!document.isValid(target)) target = CodePosition(line, target.column - 1)
            move(target)
        }
        // Home and End go to the ends of the row the caret is on.
        event.key == Key.MoveHome -> {
            val view = state.view(caret.line)
            move(CodePosition(caret.line, view.rowStart(view.rowOf(caret.column, state.caretAtRowEnd))))
        }
        event.key == Key.MoveEnd -> {
            val view = state.view(caret.line)
            val row = view.rowOf(caret.column, state.caretAtRowEnd)
            move(CodePosition(caret.line, view.rowEnd(row)))
            state.caretAtRowEnd = row < view.rows - 1
        }
        (event.key == Key.Backspace || event.key == Key.Delete) && model.secondary.isNotEmpty() -> {
            // At every selection: a selection goes, and at a caret the character on that side.
            val backspace = event.key == Key.Backspace
            if (model.editAtSelections("", if (backspace) 1 else 0, if (backspace) 0 else 1)) {
                state.moved()
                callbacks.onOutput()
            }
        }
        event.key == Key.Backspace || event.key == Key.Delete -> {
            if (selection.collapsed) {
                val target = if (event.key == Key.Backspace) {
                    when {
                        caret.column > 0 -> {
                            val line = document.line(caret.line)
                            val step = if (caret.column >= 2 && line[caret.column - 1].isLowSurrogate()) 2 else 1
                            CodePosition(caret.line, caret.column - step)
                        }
                        caret.line > 0 -> CodePosition(caret.line - 1, document.line(caret.line - 1).length)
                        else -> return true
                    }
                } else {
                    when {
                        caret.column < document.line(caret.line).length -> {
                            val line = document.line(caret.line)
                            val step = if (line[caret.column].isHighSurrogate() && caret.column + 1 < line.length) 2 else 1
                            CodePosition(caret.line, caret.column + step)
                        }
                        caret.line < document.lineCount - 1 -> CodePosition(caret.line + 1, 0)
                        else -> return true
                    }
                }
                model.selection = CodeSelection(caret, target)
            }
            state.replaceSelection("", EditOrigin.Reader)
        }
        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
            val line = document.line(caret.line)
            val indent = line.takeWhile { it == ' ' || it == '\t' }.take(caret.column)
            state.replaceSelection("\n$indent", EditOrigin.Reader)
        }
        event.key == Key.Tab && !shift && !command -> {
            val ghost = model.ghostText
            if (ghost != null && selection.collapsed && caret == ghost.start) {
                model.acceptGhostText()
                state.moved()
                callbacks.onOutput()
            } else {
                val indent = if (!look.insertSpaces) {
                    "\t"
                } else {
                    " ".repeat(look.tabWidth - caret.column % look.tabWidth)
                }
                state.replaceSelection(indent, EditOrigin.Reader)
            }
        }
        event.key == Key.Escape -> {
            if (model.ghostText == null) return false
            model.dismissGhostText()
        }
        // The press of a key that types a character is the editor's too, though the
        // character itself arrives as an event of its own. Left unconsumed, the press would
        // bubble to a key handler around the editor, which would hear a letter the editor
        // typed. Any other key the editor has no use for goes on to that handler.
        else -> return !command && typesCharacter(event.utf16CodePoint)
    }
    return true
}

private const val PAGE_LINES = 30
