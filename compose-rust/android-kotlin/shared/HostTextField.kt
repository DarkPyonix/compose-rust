package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.isEditable
import androidx.compose.ui.semantics.password
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import dev.darkpyonix.composerust.ui.node.RichRequest
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.TextFieldValue
import dev.darkpyonix.composerust.ui.node.FontChain
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TYPE_ROLE_NONE
import dev.darkpyonix.composerust.protocol.FontRefRecords
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.launch
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.design.FieldStyle
import dev.darkpyonix.composerust.design.forHeight
import dev.darkpyonix.composerust.design.FieldUnderline
import dev.darkpyonix.composerust.design.LocalDesignTheme
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.paintProp
import dev.darkpyonix.composerust.ui.floatProp
import dev.darkpyonix.composerust.ui.letterSpacingProp
import dev.darkpyonix.composerust.ui.MultiLineText
import dev.darkpyonix.composerust.ui.role
import dev.darkpyonix.composerust.protocol.WordBreak
import dev.darkpyonix.composerust.ui.textStyle
import dev.darkpyonix.composerust.ui.resolvedShape
import dev.darkpyonix.composerust.ui.cornerCurve
import dev.darkpyonix.composerust.ui.withCornerCurve
import dev.darkpyonix.composerust.ui.node.HostText
import dev.darkpyonix.composerust.design.LocalGlassDepth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.Dp
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier

/**
 * The uncontrolled TextField.
 *
 * The editing value and the IME composition live in `remember` and never round-trip through
 * the Host. The Host learns about edits through coalesced `TextChanged` and through the
 * commit events `TextSubmitted` and `FocusLost`; it changes the value only with `SetText`,
 * which is held back while a composition is in progress.
 *
 * A Host `on_key_down` handler is offered the key first and its result decides consumption;
 * `TextSubmitted` remains for a field that only declares `on_submit`.
 *
 * Key events are never dispatched while composing: Enter during a Korean composition means
 * "commit the composition", not "submit".
 *
 * A field with an `on_paste` handler asks it before every paste, however the paste was
 * asked for, and inserts nothing when the handler consumes the request ([PasteGuard]).
 */
/**
 * Added to every text field's modifiers by a platform whose window puts up the text menu
 * itself, so that Compose's own does not come up beside it. Nothing everywhere else.
 */
var platformTextMenuModifier: Modifier = Modifier

@Composable
internal fun HostTextField(
    node: Node,
    modifier: Modifier,
    dispatcher: EventDispatcher,
    assets: AssetCache? = null,
) {
    val nodeId = node.id
    var value by remember(nodeId) {
        mutableStateOf(TextFieldValue(node.text(PropertyKind.Text)))
    }
    var appliedHostRevision by remember(nodeId) { mutableStateOf(0L) }
    // A field with `RichText` on keeps its formatting here, beside its value, and moves it
    // with every edit. A plain field has none and pays nothing for it.
    val rich = node.rich
    val richModel = remember(nodeId, rich) { if (rich) RichTextModel(value.text) else null }
    var richLayout by remember(nodeId) { mutableStateOf<TextLayoutResult?>(null) }
    val richMapping = remember(nodeId) { RichMapping() }
    var focused by remember(nodeId) { mutableStateOf(false) }
    var reportedComposing by remember(nodeId) { mutableStateOf(false) }
    val focusRequester = remember(nodeId) { FocusRequester() }
    val overlayFocusStack = LocalOverlayFocusStack.current

    // A masked field draws a mask character for each character, refuses copy and cut, and
    // is a password field to assistive technology. Its value is still the typed one, and
    // that is what the Host is told. Turning it on or off redraws the same field: the value
    // and the caret are this node's state and stay.
    val obscured = node.flag(PropertyKind.TextFieldObscured, default = false)
    // A masked field is one line even when it was asked for many: a password has no line
    // breaks, and Enter in it submits.
    val multiline = node.flag(PropertyKind.Multiline, default = false) && !obscured
    // A bare field draws none of the design system's frame. It sits inside a box that
    // already drew one, and a second frame inside the first reads as a field in a field.
    val bare = node.flag(PropertyKind.Bare, default = false)
    val enabled = node.flag(PropertyKind.Enabled, default = true)
    val inputKind = (node.property(PropertyKind.TextFieldInputKind) as? PropertyValue.Integer)?.value
    val keyboardType = textFieldKeyboardType(inputKind, obscured)
    // The decimal separator a Decimal field takes, the one the system's language writes.
    val decimalSeparator = decimalSeparatorFor(androidx.compose.ui.text.intl.Locale.current.toLanguageTag())
    val changeHandler = node.handler(PropertyKind.OnValueChange)
    val submitHandler = node.handler(PropertyKind.OnSubmit)
    val keyDownHandler = node.handler(PropertyKind.OnKeyDown)
    val keyUpHandler = node.handler(PropertyKind.OnKeyUp)
    val focusGainedHandler = node.handler(PropertyKind.OnFocusGained)
    val focusLostHandler = node.handler(PropertyKind.OnFocusLost)
    val compositionHandler = node.handler(PropertyKind.OnCompositionChange)
    val pasteHandler = node.handler(PropertyKind.OnPaste)
    val pasteGuard = remember(nodeId) { PasteGuard() }
    val placeholder = node.text(PropertyKind.Placeholder)
    val hostText = node.hostText
    val focusRequest = node.focusRequestRevision
    val composing = value.composition != null
    // The field takes its type role and its colours from the design system, the same way a
    // Text does.
    val theme = LocalDesignTheme.current
    // A field with no role names its own fonts, as a `Text` with no role does; a field with
    // a role is set in the theme's font for it, which may be a stack. Either way the letters
    // the first family lacks are set in the next family of the chain that has them.
    //
    // The list is resolved again when what its ids name changes (a font registered, released,
    // or registered again under the same id), and a font it names that is not there is
    // reported, as a `Text` reports it.
    val fontBlob = node.bytes(PropertyKind.Font)
    val noRole = (node.property(PropertyKind.TypeRole) as? PropertyValue.Integer)?.value ==
        TYPE_ROLE_NONE.toLong()
    val fontRefs = remember(fontBlob) { fontBlob?.let(FontRefRecords::decodeBlob) }
    val fontAssets = if (noRole && fontRefs != null && assets != null) fontListAssets(fontRefs, assets) else null
    val ownFonts = remember(noRole, fontRefs, fontAssets) {
        if (!noRole || fontRefs == null || assets == null) null else resolveFontList(fontRefs, assets)
    }
    val ownChain = ownFonts?.chain
    ownFonts?.problem?.let { problem ->
        ReportRuns(node.id, "text field fonts on node ${node.id}: $problem", dispatcher)
    }
    // A font list on a field with a role is thrown away, and the Host is told so: on
    // screen it would only be letters in a face nobody asked for.
    if (fontBlob != null &&
        (node.property(PropertyKind.TypeRole) as? PropertyValue.Integer)?.value != TYPE_ROLE_NONE.toLong()
    ) {
        ReportRuns(
            node.id,
            "text field fonts on node ${node.id}: a font list sent for a field with a type role is ignored: " +
                "a field with a role is set in the theme's font for it. Send the type role None for a field set in its own fonts",
            dispatcher,
        )
    }
    val roleStyle = node.textStyle(theme)
    // A field with no role that names its letter spacing is tracked by its face as a `Text`
    // with no role is, so a value typed into it is as wide as the same words drawn beside
    // it. One that names none is spaced by the design system's token, which on the Apple
    // design systems already carries SF's tracking, so it is left as it is.
    val ownSpacing = node.letterSpacingProp() != null
    val fontStyle = if (ownChain != null) {
        roleStyle.copy(
            fontFamily = ownChain.primary,
            letterSpacing = trackedLetterSpacing(roleStyle, ownChain.primary).takeIf { ownSpacing }
                ?: roleStyle.letterSpacing,
        )
    } else {
        roleStyle
    }
    // The node's OpenType features, for the typed text and the placeholder alike, which
    // are both set in this style. They follow whatever the style already asks for, so a
    // tag both name takes the node's value. The string was made when the property arrived.
    val features = node.fontFeatures
    val textStyle = if (features == null) {
        fontStyle
    } else {
        fontStyle.copy(fontFeatureSettings = appendFontFeatures(fontStyle.fontFeatureSettings, features))
    }
    val chain = ownChain ?: theme.chainFor(textStyle.fontFamily)
    // The typed text set at its face's optical size, as a `Text` of the same size is, so a
    // value is as wide in the field as beside it. After the chain is found: the chain is
    // known by the family the style asked for, not by the face at one size.
    val typedStyle = remember(textStyle) { opticalStyle(textStyle) }
    // Where the typed text and the placeholder may break, as a `Text` breaks: the same
    // invisible characters, put in by the visual transformation so the value the field holds
    // and reports is only what was typed.
    //
    // `OverflowWrap` is taken and needs nothing more here. A token too long for its line is
    // broken inside by the line breaker under every mode, and a field never says its text's
    // narrowest width: it is as wide as it is laid out, so there is no token width for a
    // parent to size it by. The tokens that fit keep the mode's breaks, which is all
    // `Anywhere` asks of them.
    val breakMode = fieldBreakMode(node.role(PropertyKind.WordBreak, WordBreak.entries.toTypedArray()))
    val masked = remember { PasswordVisualTransformation() }
    val fieldText = remember(chain, breakMode) {
        if (chain == null && breakMode == BreakMode.Normal) {
            VisualTransformation.None
        } else {
            FieldTextTransformation(chain, breakMode)
        }
    }
    val brokenPlaceholder = remember(placeholder, breakMode) { breakText(placeholder, breakMode).text }

    // A Host SetText is applied only once the composition has finished: replacing the text
    // mid-composition would destroy the syllable being assembled.
    LaunchedEffect(hostText, composing) {
        if (hostText != null && hostText.revision != appliedHostRevision && !composing) {
            // A number field keeps only what it takes, from the Host as from the keyboard.
            val next = filterFieldValue(
                TextFieldValue(hostText.text, selection = hostText.selection(hostText.text)),
                inputKind,
                decimalSeparator,
            )
            richModel?.edit(next.text)
            value = next
            appliedHostRevision = hostText.revision
        }
    }

    LaunchedEffect(focusRequest) {
        if (focusRequest > 0L) focusRequester.requestFocus()
    }

    val applyValueChange: (TextFieldValue) -> Unit = { offered ->
        // What a number field does not take is dropped once it is committed: typed, pasted
        // or confirmed by an input method. Text still being composed is left alone, because
        // taking characters out of a composition breaks it. When nothing it takes was added,
        // the text is what it was and no TextChanged follows.
        val next = if (offered.composition == null) filterFieldValue(offered, inputKind, decimalSeparator) else offered
        val nowComposing = next.composition != null
        if (richModel != null) {
            if (next.text != value.text) {
                richModel.edit(next.text)
            } else if (next.selection != value.selection) {
                richModel.selectionMoved()
            }
        }
        value = next
        if (nowComposing != reportedComposing) {
            reportedComposing = nowComposing
            if (compositionHandler != null) {
                dispatcher.dispatch(
                    HostEvent.CompositionChanged(nodeId, compositionHandler, nowComposing),
                )
            }
        }
    }
    hostTextFieldValueHook?.invoke(applyValueChange)

    // What the Host asked of a rich field, taken in the order it was asked. A command that
    // arrives during an input method composition waits for the composition to be committed,
    // as a `SetText` does: formatting the syllable being assembled would end it.
    if (richModel != null) {
        val richRequests = node.richRevision
        LaunchedEffect(richModel, richRequests, composing) {
            if (composing) return@LaunchedEffect
            for (request in node.takePendingRich()) {
                when (request) {
                    is RichRequest.Format ->
                        richModel.format(request.op, request.value, request.paint, value.selection)
                    is RichRequest.Load -> {
                        // Checked when it arrived, so this read succeeds.
                        val document = RichTextModel.decode(request.text, request.characters, request.paragraphs)
                            .getOrNull() ?: continue
                        richModel.load(document)
                        val length = document.text.length
                        val selection = if (request.selectionStart == -1 && request.selectionEnd == -1) {
                            TextRange(value.selection.start.coerceIn(0, length), value.selection.end.coerceIn(0, length))
                        } else {
                            TextRange(request.selectionStart.coerceIn(0, length), request.selectionEnd.coerceIn(0, length))
                        }
                        value = TextFieldValue(document.text, selection = selection)
                    }
                }
            }
        }
        RichTextEvents(
            nodeId = nodeId,
            model = richModel,
            selection = { value.selection },
            formatHandler = node.onTextFormat,
            documentHandler = node.onRichTextChanged,
            dispatcher = dispatcher,
        )
    }
    val richRevision = richModel?.revision
    val visualText = if (richModel == null) {
        fieldText
    } else {
        remember(richModel, richRevision, theme, fieldText) {
            RichFieldTransformation(richStyles(richModel, theme), fieldText, richMapping)
        }
    }
    val markerMeasurer = rememberTextMeasurer(cacheSize = 8)

    // Change notification, at most one a frame.
    //
    // An edit is told to the Host on the next frame, carrying the latest text, so keys that
    // arrive within one frame cost it one event and a key is never held back by a timer: the
    // line that echoes what was typed follows the key by a frame. The last text is always
    // sent, because the frame that follows an edit sends whatever the field holds then, and
    // a later edit starts another. The Host is told what the field now shows; it never sends
    // the value back, so the composition cannot be reset by the round trip.
    if (changeHandler != null) {
        LaunchedEffect(nodeId, changeHandler) {
            var lastSent = value.text
            var latest = lastSent
            var sending: Job? = null
            coroutineScope {
                snapshotFlow { value.text }.collect { text ->
                    latest = text
                    if (text == lastSent || sending?.isActive == true) return@collect
                    sending = launch {
                        do {
                            // Sent from inside the frame callback, not after it. Resuming
                            // from withFrameNanos goes back through the scene's dispatcher,
                            // which on the desktop windows runs what is waiting at the start
                            // of the next frame, so the send and the recomposition that
                            // follows it each cost a frame. In the callback the Host's batch
                            // is applied before this frame is composed and drawn.
                            withFrameNanos {
                                lastSent = latest
                                dispatcher.dispatch(HostEvent.TextChanged(nodeId, changeHandler, lastSent))
                            }
                        } while (latest != lastSent)
                    }
                }
            }
        }
    }

    val heldKeys = remember { HeldKeys() }
    val inputModifier = modifier
        .then(platformTextMenuModifier)
        .focusRequester(focusRequester)
        .onFocusChanged { state ->
            overlayFocusStack.noteFocused(focusRequester, state.isFocused)
            if (!focused && state.isFocused && focusGainedHandler != null) {
                dispatcher.dispatch(HostEvent.FocusGained(nodeId, focusGainedHandler))
            }
            if (focused && !state.isFocused && focusLostHandler != null) {
                dispatcher.dispatch(HostEvent.FocusLost(nodeId, focusLostHandler))
            }
            focused = state.isFocused
        }
        // Preview is required because this intercepts Enter before the editor inserts a
        // newline; the Host's synchronous result decides whether it is consumed.
        //
        // `value.composition` is read here rather than from the `composing` snapshot above so
        // the state is the one that exists at the moment the key arrives: that read is the
        // guard that keeps Enter away from Rust during a Korean composition.
        .onPreviewKeyEvent { event ->
            // A clipboard read the field made to learn whether to offer Paste is followed by
            // no paste, and a key is the next thing that changes the text. A paste shortcut
            // reads the clipboard again after this, as the paste itself.
            pasteGuard.disarm()
            val composingNow = value.composition != null
            if (composingNow && event.type == KeyEventType.KeyDown &&
                (event.key == Key.Escape || event.key == Key.Back)
            ) {
                applyValueChange(value.copy(composition = null))
                true
            } else {
                // The key-down handler sees every event first, key-ups included, so the held
                // keys it tracks can tell a repeat from a first press.
                val consumedByHandler = keyDownHandler != null &&
                    dispatchKeyDown(nodeId, keyDownHandler, event, composingNow, dispatcher, heldKeys)
                if (consumedByHandler) {
                    true
                } else if (obscured && isCopyOrCutShortcut(event)) {
                    // Taken after the Host's key handler has seen it, so the app still gets
                    // the press and its held keys stay paired, but before the text field
                    // does: what a masked field holds does not leave it through the clipboard.
                    true
                } else if (keyUpHandler != null && isDispatchableKeyUp(event, composingNow)) {
                    dispatchKeyUp(nodeId, keyUpHandler, event, composingNow, dispatcher)
                } else if (!isEnterKeyDown(event, composingNow)) {
                    false
                } else if (!shouldSubmitOnEnter(
                        composing = composingNow,
                        multiline = multiline,
                        shiftPressed = event.isShiftPressed,
                        hasSubmitHandler = submitHandler != null,
                    )
                ) {
                    false
                } else {
                    dispatcher.dispatch(HostEvent.TextSubmitted(nodeId, submitHandler!!, value.text))
                }
            }
        }

    // The frame is the design system's, not the Host's: a fill, a line, room inside, and
    // whatever each of them changes when the caret arrives. Focus is read here rather than
    // reported, so none of that transition crosses the boundary.
    val frame = theme.rules.field(theme).forHeight(multiline, theme).let { style ->
        // On glass the field may take the glass as its fill, where the system says so.
        val onGlass = style.containerOnGlass
        if (onGlass != null && LocalGlassDepth.current > 0) {
            // And no line either, in neither state. A field whose fill is the surface it
            // sits in is that surface, so a ring drawn round it when the caret arrives is
            // a second field drawn inside the first: in the composer it came up as a blue
            // capsule inside the glass capsule, round the words and not round the bar.
            // What says the caret is there is the caret.
            style.copy(
                container = onGlass,
                containerFocused = onGlass,
                border = Color.Transparent,
                borderFocused = Color.Transparent,
                borderWidth = 0.dp,
                borderWidthFocused = 0.dp,
            )
        } else {
            style
        }
    }

    val fillsHeight = node.modifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.FillMaxHeight ||
            it is dev.darkpyonix.composerust.protocol.Modifier.Height ||
            it is dev.darkpyonix.composerust.protocol.Modifier.Size
    }
    val setsOwnHeight = node.modifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.FillMaxHeight ||
            it is dev.darkpyonix.composerust.protocol.Modifier.Height ||
            it is dev.darkpyonix.composerust.protocol.Modifier.Size ||
            it is dev.darkpyonix.composerust.protocol.Modifier.RequiredSize
    }

    // What the node named for itself replaces what the design system would have drawn
    // The system's frame is the default for a field that said nothing, and a field
    // that named a fill, a line, a corner or room inside is drawn as it asked: the same rule
    // a Card already follows.
    val ownFill = node.setsOwnBackground()
    val ownLine = node.modifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.Border ||
            it is dev.darkpyonix.composerust.protocol.Modifier.BorderEach
    }
    val ownShape = node.modifiers.any {
        it is dev.darkpyonix.composerust.protocol.Modifier.Shape ||
            it is dev.darkpyonix.composerust.protocol.Modifier.ShapeRole ||
            it is dev.darkpyonix.composerust.protocol.Modifier.CornerEach
    }
    val frameShape = if (ownShape) node.modifiers.resolvedShape(theme) else frame.shape.withCornerCurve(node.modifiers.cornerCurve())
    val caretColor = node.paintProp(PropertyKind.CaretColor)?.let { theme.color(it) } ?: frame.cursor

    val readOnly = node.flag(PropertyKind.ReadOnly, default = false)

    // The clipboard the field reads its pastes from. Wrapped only for a field with a paste
    // handler, so a field without one reads the clipboard it always did.
    val outerClipboard = LocalClipboard.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val fieldClipboard = if (pasteHandler == null) {
        outerClipboard
    } else {
        remember(pasteGuard, outerClipboard, clipboardManager) {
            pasteGuard.clipboard(outerClipboard) {
                // A platform whose clipboard can only be read by waiting (the browser) has
                // a manager that answers nothing, and a read of its own.
                val read = dev.darkpyonix.composerust.ui.platform.ClipboardReads.platform
                if (read != null) {
                    read(outerClipboard)
                } else {
                    @Suppress("DEPRECATION")
                    clipboardManager.getText()?.text
                }
            }
        }
    }
    if (pasteHandler != null && focused) {
        DisposableEffect(pasteGuard) {
            ArrivingPaste.focus(pasteGuard)
            onDispose { ArrivingPaste.leave(pasteGuard) }
        }
    }
    val onValueChange: (TextFieldValue) -> Unit = if (pasteHandler == null) {
        applyValueChange
    } else {
        { next -> if (pasteGuard.allows(value, next, nodeId, pasteHandler, dispatcher)) applyValueChange(next) }
    }

    // The text field's semantics node takes its password flag from the transformation it is
    // created with and never updates it: it compares each new flag against a stored one that
    // is never written. A field that stopped masking would go on telling assistive technology
    // it is a password field. So turning masking on or off builds the field afresh. The value
    // and the caret are held above, in `value`, and stay; focus is given back if it had it.
    val focusedWhenBuilt = focused
    LaunchedEffect(obscured) {
        if (focusedWhenBuilt) focusRequester.requestFocus()
    }
    key(obscured) {
        CompositionLocalProvider(LocalClipboard provides fieldClipboard) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = (if (readOnly) inputModifier.semantics { isEditable = false } else inputModifier)
                // A field of many lines is a text area to a reader.
                .then(if (multiline) Modifier.semantics { this[MultiLineText] = true } else Modifier)
                // Said here as well as by the masking itself, so a reader hears a password
                // field whatever the text field infers.
                .then(if (obscured) Modifier.semantics { password() } else Modifier),
            enabled = enabled,
            readOnly = readOnly,
            singleLine = !multiline,
            textStyle = typedStyle,
            // Masking replaces the rich-text transformation, so a masked field shows no spans.
            visualTransformation = if (obscured) masked else visualText,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            onTextLayout = { if (richModel != null) richLayout = it },
            cursorBrush = SolidColor(caretColor),
            decorationBox = { inner ->
                Box(
                    Modifier
                        // The whole of the room it was given, not the width of what is typed
                        // in it. A field that wraps its own text leaves the rest of the space
                        // it was laid out in belonging to nothing: the composer was a bar you
                        // could only put the caret in by hitting the words.
                        .fillMaxWidth()
                        .let { if (fillsHeight) it.fillMaxHeight() else it }
                        .let {
                            if (setsOwnHeight || bare) it else it.defaultMinSize(minHeight = frame.minHeight)
                        }
                        // A bare field clips only to a corner the node named itself. Its scrolled
                        // text needs no clip of its own: the text field already draws only inside
                        // its bounds, scrolled or not.
                        .let { if (bare && !ownShape) it else it.clip(frameShape) }
                        .let {
                            if (ownFill || bare) {
                                it
                            } else {
                                it.background(if (focused) frame.containerFocused else frame.container)
                            }
                        }
                        .let { if (ownLine || bare) it else it.fieldBorder(frame.copy(shape = frameShape), focused) }
                        .let { if (ownLine || ownFill || bare) it else it.fieldUnderline(frame.underline, focused) }
                        .padding(
                            if (bare) {
                                node.contentPadding(theme, 0.dp, 0.dp)
                            } else {
                                node.contentPadding(theme, frame.horizontalPadding, frame.verticalPadding)
                            },
                        ),
                    // Single-line fields centre their text vertically in whatever height they are
                    // given (including bare fields inside a taller search pill or composer); multiline
                    // fields start at the top.
                    contentAlignment = if (multiline) Alignment.TopStart else Alignment.CenterStart,
                ) {
                    if (value.text.isEmpty() && placeholder.isNotEmpty()) {
                        val placeholderColor = node.paintProp(PropertyKind.PlaceholderColor)?.let { theme.color(it) }
                            ?: theme.color(ColorRole.OnSurfaceVariant).copy(alpha = PLACEHOLDER_ALPHA)
                        // A single-line field has one line to show a placeholder on, so a longer
                        // one ends in an ellipsis there rather than wrapping onto lines the field
                        // clips away. A multiline field has room for it to wrap.
                        ThemedText(
                            brokenPlaceholder,
                            style = textStyle.copy(
                                color = placeholderColor,
                            ),
                            maxLines = if (multiline) Int.MAX_VALUE else 1,
                            overflow = if (multiline) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                    }
                    if (richModel == null) {
                        inner()
                    } else {
                        // The markers are drawn in the same box as the text, and a field of many
                        // lines scrolls that box as a whole, so they move with the lines they mark.
                        val marked = Modifier.richMarkers(
                            richModel,
                            { richLayout },
                            richMapping,
                            markerMeasurer,
                            textStyle,
                            theme,
                        )
                        Box(if (multiline) Modifier.verticalScroll(rememberScrollState()) else Modifier) {
                            Box(marked) { inner() }
                        }
                    }
                }
            },
        )
        }
    }
}

/**
 * How much of the strength of the secondary ink a placeholder is set in.
 *
 * Quieter than secondary ink, because a placeholder is not text. At the full strength the
 * word in an empty composer read as something already typed, and the field beside it that
 * held a real label was set in exactly the same colour, so nothing said which of the two
 * was going to be replaced the moment you started typing.
 */
private const val PLACEHOLDER_ALPHA = 0.55f

/**
 * The soft keyboard a field asks for, from its input kind tag: 0 Text, 1 Number, 2 Decimal,
 * 3 Phone, 4 Email, 5 Uri. Absent, or a tag this renderer does not know, is Text. A masked
 * field asks for the password keyboard whatever its kind, which turns off suggestions and
 * learning on the platforms that have them.
 *
 * It is a hint and not a filter: the field takes whatever a hardware keyboard or a paste
 * gives it, because filtering inside an input method composition breaks the composition.
 */
internal fun textFieldKeyboardType(tag: Long?, obscured: Boolean): KeyboardType = when {
    obscured -> KeyboardType.Password
    tag == 1L -> KeyboardType.Number
    tag == 2L -> KeyboardType.Decimal
    tag == 3L -> KeyboardType.Phone
    tag == 4L -> KeyboardType.Email
    tag == 5L -> KeyboardType.Uri
    else -> KeyboardType.Text
}

/**
 * [text] with only what a field of input kind [tag] takes. A Number field (1) takes the
 * digits 0 to 9 and one `-` at the very start; a Decimal field (2) takes as well the first
 * [decimalSeparator]. Every other kind takes everything.
 */
internal fun acceptedText(text: String, tag: Long?, decimalSeparator: Char): String {
    if (tag != 1L && tag != 2L) return text
    val kept = StringBuilder(text.length)
    var separatorSeen = false
    for (c in text) {
        when {
            c in '0'..'9' -> kept.append(c)
            c == '-' && kept.isEmpty() -> kept.append(c)
            tag == 2L && c == decimalSeparator && !separatorSeen -> {
                separatorSeen = true
                kept.append(c)
            }
        }
    }
    return kept.toString()
}

/**
 * [value] with only what a field of input kind [tag] takes, the selection moved to the same
 * characters it was beside. [value] itself when everything in it is taken.
 */
internal fun filterFieldValue(value: TextFieldValue, tag: Long?, decimalSeparator: Char): TextFieldValue {
    val kept = acceptedText(value.text, tag, decimalSeparator)
    if (kept == value.text) return value
    // The scan is left to right, so what is kept of a prefix is the start of what is kept.
    fun map(offset: Int) = acceptedText(value.text.substring(0, offset.coerceIn(0, value.text.length)), tag, decimalSeparator).length
    return TextFieldValue(kept, TextRange(map(value.selection.start), map(value.selection.end)))
}

/**
 * The decimal separator the language [languageTag] (a BCP 47 tag such as `de-DE`) writes
 * numbers with: a comma for most of continental Europe and much of South America, a full
 * stop otherwise. The common case of each language, with the regions that differ from it.
 */
internal fun decimalSeparatorFor(languageTag: String): Char {
    val parts = languageTag.replace('_', '-').split('-')
    val language = parts.firstOrNull()?.lowercase().orEmpty()
    val region = parts.drop(1).firstOrNull { it.length == 2 || it.length == 3 && it.all(Char::isDigit) }?.uppercase()
    val stopRegions = STOP_REGIONS[language]
    if (region != null && stopRegions != null && region in stopRegions) return '.'
    return if (language in COMMA_LANGUAGES) ',' else '.'
}

private val COMMA_LANGUAGES = setOf(
    "af", "az", "be", "bg", "bs", "ca", "cs", "da", "de", "el", "es", "et", "eu", "fi", "fo",
    "fr", "gl", "hr", "hu", "hy", "id", "is", "it", "ka", "kk", "ky", "lt", "lv", "mk", "mn",
    "nb", "nl", "nn", "no", "pl", "pt", "ro", "ru", "sk", "sl", "sq", "sr", "sv", "tr", "uk",
    "uz", "vi",
)

// Regions where a language from the list above writes a full stop after all.
private val STOP_REGIONS = mapOf(
    "de" to setOf("CH", "LI"),
    "it" to setOf("CH"),
    "es" to setOf("MX", "US", "PR", "DO", "GT", "HN", "NI", "PA", "SV", "419"),
)

/**
 * Whether [event] is a key press that copies or cuts: Ctrl or Command with C or X, or a
 * keyboard's own Copy and Cut keys. Ctrl+Insert and Shift+Delete are left alone: Shift+Delete
 * deletes forward when nothing is selected; with a selection, Compose itself refuses to copy
 * or cut through a password transformation.
 */
internal fun isCopyOrCutShortcut(event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val command = event.isCtrlPressed || event.isMetaPressed
    return when (event.key) {
        Key.C, Key.X -> command
        Key.Copy, Key.Cut -> true
        else -> false
    }
}

/**
 * Test hook that receives the value-change callback of the mounted [HostTextField] so a test
 * can drive an IME composition transition directly through `TextFieldValue.composition`.
 */
internal var hostTextFieldValueHook: (((TextFieldValue) -> Unit) -> Unit)? = null

/** The box around a field, or nothing where the system draws none in this state. */
private fun Modifier.fieldBorder(style: FieldStyle, focused: Boolean): Modifier {
    val width = if (focused) style.borderWidthFocused else style.borderWidth
    if (width.value <= 0f) return this
    return border(width, if (focused) style.borderFocused else style.border, style.shape)
}

/**
 * The line along the bottom edge, drawn over the fill rather than behind it.
 *
 * It is a fill rather than a border because it is only one edge, and because the systems
 * that draw it want it square across the full width even where the corners above are
 * rounded.
 */
private fun Modifier.fieldUnderline(underline: FieldUnderline?, focused: Boolean): Modifier {
    if (underline == null) return this
    val width = if (focused) underline.focusedWidth else underline.width
    if (width.value <= 0f) return this
    val color = if (focused) underline.focusedColor else underline.color
    return drawBehind {
        val thickness = width.toPx()
        drawRect(
            color = color,
            topLeft = Offset(0f, size.height - thickness),
            size = Size(size.width, thickness),
        )
    }
}

private fun HostText.selection(text: String): TextRange {
    // u32::MAX in both fields means "no selection given"; the caret goes to the end.
    if (selectionStart == -1 && selectionEnd == -1) return TextRange(text.length)
    val start = selectionStart.coerceIn(0, text.length)
    val end = selectionEnd.coerceIn(0, text.length)
    return TextRange(start, end)
}

/**
 * Whether an Enter key press becomes a `TextSubmitted` event.
 *
 * While an IME composition is in progress Enter means "commit the composition", so nothing
 * is dispatched and the key is left to the editor. In a multiline field Shift+Enter is a
 * newline, never a submit.
 */
internal fun shouldSubmitOnEnter(
    composing: Boolean,
    multiline: Boolean,
    shiftPressed: Boolean,
    hasSubmitHandler: Boolean,
): Boolean = when {
    composing -> false
    !hasSubmitHandler -> false
    multiline && shiftPressed -> false
    else -> true
}

/** Where a field's lines may break, from its `WordBreak`. */
internal fun fieldBreakMode(wordBreak: WordBreak?): BreakMode =
    when (wordBreak) {
        WordBreak.KeepAll -> BreakMode.KeepAll
        WordBreak.BreakAll -> BreakMode.BreakAll
        WordBreak.Normal, null -> BreakMode.Normal
    }

/**
 * A field's text as it is drawn: with the invisible characters [mode] puts where a line may
 * or may not break, and with each letter the first family of [chain] lacks set in the next
 * family that has it, as a `Text` in the same font would be set.
 *
 * The characters it adds take no width and are never drawn, and the offset mapping steps
 * over them, so the caret, the selection and an input method's composition land where they
 * would without it. The value the field holds, and the one the Host is told, is only what
 * was typed.
 */
private class FieldTextTransformation(
    private val chain: FontChain?,
    private val mode: BreakMode,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val broken = breakText(text.text, mode)
        val spans = chain?.spans(broken.text).orEmpty()
        if (spans.isEmpty() && broken.text.length == text.length) return TransformedText(text, OffsetMapping.Identity)
        val styled = buildAnnotatedString {
            append(broken.text)
            for (span in text.spanStyles) {
                addStyle(span.item, broken.position(span.start), broken.position(span.end))
            }
            // A rich field's paragraph formats come through here too.
            for (span in text.paragraphStyles) {
                addStyle(span.item, broken.position(span.start), broken.position(span.end))
            }
            for (span in spans) addStyle(span.item, span.start, span.end)
        }
        val mapping = if (broken.text.length == text.length) {
            OffsetMapping.Identity
        } else {
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int): Int = broken.position(offset)

                override fun transformedToOriginal(offset: Int): Int = broken.original(offset)
            }
        }
        return TransformedText(styled, mapping)
    }

    override fun equals(other: Any?): Boolean =
        other is FieldTextTransformation && other.chain === chain && other.mode == mode

    override fun hashCode(): Int = 31 * (chain?.hashCode() ?: 0) + mode.hashCode()
}

internal fun Node.contentPadding(
    theme: ResolvedTheme,
    defaultHorizontal: Dp,
    defaultVertical: Dp,
): PaddingValues {
    val padEach = modifiers.filterIsInstance<ProtocolModifier.PaddingEach>().lastOrNull()
    if (padEach != null) {
        return PaddingValues(padEach.start.dp, padEach.top.dp, padEach.end.dp, padEach.bottom.dp)
    }
    val pad = modifiers.filterIsInstance<ProtocolModifier.Padding>().lastOrNull()
    if (pad != null) return PaddingValues(pad.value.dp)
    val padRole = modifiers.filterIsInstance<ProtocolModifier.PaddingRole>().lastOrNull()
    if (padRole != null) return PaddingValues(theme.space(padRole.role))
    return PaddingValues(horizontal = defaultHorizontal, vertical = defaultVertical)
}
