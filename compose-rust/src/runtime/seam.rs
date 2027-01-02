//! The seam between the boundary and whatever builds the tree.
//!
//! The boundary entry points, the batch arena, the theme and window records, assets,
//! messages, notifications, streaming appends and the frame request all belong to this
//! crate and behave the same whatever authoring model produced the tree. What differs is
//! how a tree is built and changed: a Dioxus `VirtualDom` diffs one, a recomposition
//! runtime re-runs the scopes that read a changed state. That part is a [`Runtime`].
//!
//! An application registers one with [`LaunchBuilder::launch_runtime`], and every
//! `compose_rust_host_*` call is answered by a [`Host`] that drives it. Nothing about
//! the boundary changes with the runtime: the same five entry points, the same records,
//! the same batch.
//!
//! [`LaunchBuilder::launch_runtime`]: crate::LaunchBuilder::launch_runtime
//! [`Host`]: crate::Host

use crate::protocol::{BatchEncoder, HostEvent, Mutation, ProtocolError};
use crate::schema::{AssetKind, MessageDuration, MessagePlacement, Selection, Theme, Window};
use std::task::{Context, Poll};

/// One batch, written by the runtime and by the Host into the same arena.
///
/// The Host opens it with [`Batch::begin`], writes the records that are its own (the theme,
/// the window, assets, messages, notifications, streamed tails) and has the runtime write
/// the tree's records between them, then closes it with [`Batch::finish`]. The bytes that
/// come back are what the boundary hands the Renderer.
///
/// A runtime has no fallible way to report a bad record from the middle of a diff, so
/// [`Batch::fail`] keeps the error and `finish` returns it in place of the batch.
pub struct Batch {
    encoder: BatchEncoder,
    error: Option<ProtocolError>,
    /// Where a grouped edit is encoded before it is copied into the arena. Kept, so a warm
    /// batch encodes one without allocating.
    edit_group: Vec<u8>,
}

impl Default for Batch {
    fn default() -> Self {
        Self::new()
    }
}

impl Batch {
    /// Sized so that an ordinary screen's batches never grow it: once warm, writing a
    /// frame allocates nothing.
    pub fn new() -> Self {
        Self {
            encoder: BatchEncoder::with_capacity(16 * 1024, 4 * 1024, 256),
            error: None,
            edit_group: Vec::new(),
        }
    }

    /// The batch arena, so a Renderer that reads Host memory through a mapped view can be
    /// handed one.
    pub fn arena(&self) -> (*const u8, usize) {
        self.encoder.arena()
    }

    /// Starts a new batch, discarding the previous one and any error it carried.
    pub fn begin(&mut self) {
        self.encoder.clear();
        self.error = None;
    }

    /// Closes the batch and returns its bytes, or the first error written into it.
    pub fn finish(&mut self) -> Result<&[u8], ProtocolError> {
        if let Some(error) = self.error.take() {
            return Err(error);
        }
        self.encoder.finish()
    }

    /// Writes one record. After an error nothing more is written: the batch is already
    /// going to be refused.
    pub fn write(&mut self, mutation: Mutation<'_>) {
        if self.error.is_none() {
            if let Err(error) = self.encoder.encode(&mutation) {
                self.error = Some(error);
            }
        }
    }

    /// Records an error found while building the batch. `finish` returns it.
    pub fn fail(&mut self, error: ProtocolError) {
        self.error = Some(error);
    }

    /// The root theme record. Written once per rebuild, never per frame.
    pub fn set_theme(&mut self, theme: Theme) {
        self.write(Mutation::SetTheme(theme));
        if let Some(overlay) = theme.overlay {
            self.write(Mutation::SetOverlayTokens(*overlay));
        }
    }

    /// Sets application-level overlay theme tokens for Dialog, Menu, Dropdown and Sheet.
    pub fn set_overlay_tokens(&mut self, tokens: crate::schema::OverlayTokens) {
        self.write(Mutation::SetOverlayTokens(tokens));
    }

    /// The root window record. Written once per rebuild, never per frame.
    pub fn set_window(&mut self, window: Window) {
        self.write(Mutation::SetWindow(window));
    }

    pub fn set_text_node(&mut self, node_id: u32, text: &str, selection: Option<Selection>) {
        self.write(Mutation::SetText {
            node_id,
            text,
            selection,
        });
    }

    /// Copies one asset into the batch. The bytes ride behind the records, and the
    /// Renderer takes its own copy inside the call that carries them.
    pub fn register_asset(&mut self, asset_id: u32, kind: AssetKind, bytes: &[u8]) {
        self.write(Mutation::RegisterAsset {
            asset_id,
            kind,
            bytes,
        });
    }

    /// Names a font file that is part of the program by where it is. Nothing is copied.
    pub fn register_static_font(&mut self, asset_id: u32, font: crate::asset::StaticBytes) {
        self.write(Mutation::RegisterStaticFont { asset_id, font });
    }

    pub fn release_asset(&mut self, asset_id: u32) {
        self.write(Mutation::ReleaseAsset { asset_id });
    }

    /// Writes one transient message into the batch.
    ///
    /// It names no node, because a message is not in the tree: it is a sentence with a
    /// lifetime, and that lifetime belongs to the Renderer.
    pub fn show_message(
        &mut self,
        handler_id: u64,
        text: &str,
        action: &str,
        duration: MessageDuration,
    ) {
        self.show_placed_message(handler_id, text, action, duration, None, None);
    }

    /// Writes one transient message that names where it is drawn: along which edge and at
    /// which end of it, and how far from that edge in dp. `None` for either leaves it to
    /// the design system, which is what [`Batch::show_message`] does for both.
    pub fn show_placed_message(
        &mut self,
        handler_id: u64,
        text: &str,
        action: &str,
        duration: MessageDuration,
        placement: Option<MessagePlacement>,
        offset_dp: Option<f32>,
    ) {
        self.show_window_message(handler_id, text, action, duration, placement, offset_dp, 0);
    }

    /// Writes one transient message for the `Window` node `window_id`, or for the main
    /// window when it is 0, which is what [`Batch::show_placed_message`] writes.
    #[allow(clippy::too_many_arguments)]
    pub fn show_window_message(
        &mut self,
        handler_id: u64,
        text: &str,
        action: &str,
        duration: MessageDuration,
        placement: Option<MessagePlacement>,
        offset_dp: Option<f32>,
        window_id: u32,
    ) {
        self.write(Mutation::ShowMessage {
            handler_id,
            text,
            action,
            duration,
            placement,
            offset_dp,
            window_id,
        });
    }

    /// Writes one notification command into the batch.
    ///
    /// Like a message it names no node: what it asks for happens outside the window, and
    /// the Renderer is the side that owns the platform it happens on.
    pub(crate) fn notification(&mut self, command: &crate::notification::NotificationCommand) {
        use crate::notification::NotificationCommand;
        match command {
            NotificationCommand::Post(notification) => {
                self.write(Mutation::PostNotification {
                    key: &notification.key,
                    title: &notification.title,
                    body: &notification.body,
                    channel: &notification.channel,
                    action_1: &notification.actions[0],
                    action_2: &notification.actions[1],
                    importance: notification.importance,
                    presentation: notification.presentation,
                });
            }
            NotificationCommand::Withdraw(key) => {
                self.write(Mutation::WithdrawNotification { key });
            }
            NotificationCommand::RequestPermission => {
                self.write(Mutation::RequestNotificationPermission);
            }
        }
    }

    /// Writes one clipboard write. It names no node: the clipboard is the platform's.
    pub fn set_clipboard_text(&mut self, text: &str) {
        self.write(Mutation::SetClipboardText { text });
    }

    /// Writes one clipboard read request. It names no node either.
    pub fn read_clipboard(&mut self, request: u32) {
        self.write(Mutation::ReadClipboard { request });
    }

    /// Writes one operation on a file the Renderer holds a handle for.
    pub(crate) fn file_call(&mut self, call: &crate::picked_file::Call) {
        self.write(Mutation::FileCall {
            request: call.request,
            op: call.op,
            create: call.create,
            handle: call.handle,
            name: &call.name,
            data: &call.data,
        });
    }

    /// Writes one storage operation for the Renderer to carry out. It names no node either.
    pub(crate) fn storage_call(&mut self, call: &crate::storage::RendererCall) {
        self.write(Mutation::StorageCall {
            request: call.request,
            op: call.op,
            store: &call.store,
            key: &call.key,
            data: &call.data,
        });
    }

    /// Lets the Renderer go of a file handle nothing on this side names any more.
    pub(crate) fn release_file_handle(&mut self, handle: u32) {
        self.write(Mutation::ReleaseFileHandle { handle });
    }

    /// Writes one request to scroll the container `node_id` to an offset in physical
    /// pixels. An axis left `None` is not touched; a request that names neither axis is
    /// refused when the batch is finished.
    ///
    /// A request, not a command: the Renderer owns the position. It keeps the offset
    /// inside what the content allows, ignores the request while the user is dragging or
    /// flinging, and says where the container ended up in `ScrollChanged`.
    pub fn scroll_to(&mut self, node_id: u32, request: crate::schema::ScrollTo) {
        use crate::schema::scroll_to_flags as flag;
        let mut flags = 0;
        if request.animate {
            flags |= flag::ANIMATE;
        }
        if request.x_px.is_some() {
            flags |= flag::X;
        }
        if request.y_px.is_some() {
            flags |= flag::Y;
        }
        let x_px = request.x_px.unwrap_or(0.0);
        let y_px = request.y_px.unwrap_or(0.0);
        if flags & (flag::X | flag::Y) == 0 || !x_px.is_finite() || !y_px.is_finite() {
            // The Renderer would refuse it with a protocol error after the batch had
            // crossed. Refusing it here names the mistake where it was made.
            self.fail(ProtocolError::InvalidValueKind(0));
            return;
        }
        self.write(Mutation::ScrollTo {
            node_id,
            item: request.item,
            flags,
            x_px,
            y_px,
        });
    }

    /// Writes one request to bring a rectangle into view in the container `node_id`. One
    /// request moves one container: to show something inside nested containers, write one
    /// for each of them, innermost first.
    pub fn scroll_into_view(&mut self, node_id: u32, request: crate::schema::ScrollIntoView) {
        use crate::schema::{ScrollTarget, scroll_into_view_flags, scroll_target_kind};
        let (target_kind, target, rect) = match request.target {
            ScrollTarget::Content(rect) => (scroll_target_kind::CONTENT, 0, rect),
            ScrollTarget::Node(node, rect) => (scroll_target_kind::NODE, node, rect),
            ScrollTarget::Item(item, rect) => (scroll_target_kind::ITEM, item, rect),
        };
        let numbers = [rect.x_px, rect.y_px, rect.width_px, rect.height_px];
        if numbers.iter().any(|value| !value.is_finite())
            || rect.width_px < 0.0
            || rect.height_px < 0.0
        {
            self.fail(ProtocolError::InvalidValueKind(0));
            return;
        }
        self.write(Mutation::ScrollIntoView {
            node_id,
            target,
            target_kind,
            align_x: request.align_x as u16,
            align_y: request.align_y as u16,
            flags: if request.animate {
                scroll_into_view_flags::ANIMATE
            } else {
                0
            },
            rect,
        });
    }

    /// Writes one request to put the platform view `handle` in the place of the
    /// `NativeView` node `node_id`. A view the node already had is taken out first, and
    /// `NativeHandle::NONE` takes the node's view out and puts nothing in.
    ///
    /// The view stays the caller's. The Renderer places, clips and focuses it and never
    /// destroys it; once a batch that took it out has been applied, the caller destroys it.
    /// Make the view against the handle `NativeViewParent` reported for the node's window.
    pub fn attach_native_view(&mut self, node_id: u32, handle: crate::schema::NativeHandle) {
        self.write(Mutation::AttachNativeView { node_id, handle });
    }

    /// Writes one request to give keyboard focus to the platform view of the `NativeView`
    /// node `node_id` (`focus` true), or to hand it back to the scene (false). What the
    /// focus did is reported to the node's focus handler.
    pub fn focus_native_view(&mut self, node_id: u32, focus: bool) {
        self.write(Mutation::FocusNativeView { node_id, focus });
    }

    /// Writes one command to the media player of the `VideoPlayer` or `AudioPlayer` node
    /// `node_id`: play, pause, go to `position_ms` from the start (`Seek`), or move by
    /// `position_ms` from where it is (`SeekBy`, negative going back). `position_ms` is not
    /// written for `Play` and `Pause`. What the player did is reported to the node's state
    /// handler.
    pub fn media_action(&mut self, node_id: u32, op: crate::schema::MediaOp, position_ms: i64) {
        self.write(Mutation::MediaAction {
            node_id,
            op,
            position_ms,
        });
    }

    /// Writes one request to the page of the `WebView` node `node_id`: reload, stop, go
    /// back or forward, or zoom to `value` (read only by `WebViewOp::SetZoom`).
    #[cfg(feature = "webview")]
    pub fn web_view_action(&mut self, node_id: u32, op: crate::schema::WebViewOp, value: f32) {
        self.write(Mutation::WebViewAction { node_id, op, value });
    }

    /// Writes one JSON text for the page's bridge of the `WebView` node `node_id`. An inline
    /// text too long for one record fails the batch with `LengthOverflow`; check it first
    /// with [`crate::protocol::web_text_command_len`] and register a longer one as a `Bytes`
    /// asset, which [`crate::web_view`] does for an application.
    #[cfg(feature = "webview")]
    pub fn web_post_message(&mut self, node_id: u32, json: crate::protocol::WebTextBody<'_>) {
        self.write(Mutation::WebPostMessage { node_id, json });
    }

    /// Writes one script to run in the page of the `WebView` node `node_id`, answered once
    /// by a `WebScriptResult` carrying `request_id`. A longer script than one record holds
    /// goes as a `Bytes` asset, as for [`web_post_message`](Self::web_post_message).
    #[cfg(feature = "webview")]
    pub fn web_evaluate_javascript(
        &mut self,
        node_id: u32,
        request_id: u32,
        script: crate::protocol::WebTextBody<'_>,
    ) {
        self.write(Mutation::WebEvaluateJavascript {
            node_id,
            request_id,
            script,
        });
    }

    /// Writes the answer to the page's request `request_id`. `headers` is
    /// `name\0value\0` pairs. A body longer than fits in one record has to be registered
    /// as an asset and named instead; [`crate::web_view`] does that for an application.
    #[cfg(feature = "webview")]
    pub fn web_answer_resource(
        &mut self,
        node_id: u32,
        request_id: u32,
        status: u16,
        head: crate::protocol::WebAnswerHead<'_>,
        body: crate::protocol::WebResourceBody<'_>,
    ) {
        self.write(Mutation::WebAnswerResource {
            node_id,
            request_id,
            status,
            head,
            body,
        });
    }

    /// Writes that the page's request `request_id` ends as a network error.
    #[cfg(feature = "webview")]
    pub fn web_fail_resource(&mut self, node_id: u32, request_id: u32) {
        self.write(Mutation::WebFailResource {
            node_id,
            request_id,
        });
    }

    /// Writes one file dialog request. Like a notification it names no node: the dialog is
    /// not in the tree, and `window` only says which window it is modal for.
    pub(crate) fn file_dialog(&mut self, request: &crate::file_dialog::Request) {
        self.write(Mutation::ShowFileDialog {
            request: request.id,
            window: request.window,
            kind: request.kind,
            default_filter: request.default_filter,
            title: &request.title,
            directory: &request.directory,
            name: &request.name,
            filters: &request.filters,
        });
    }

    /// Writes one edit the application asked of a code editor: replace `range` of the
    /// document as it stood at `base_version` with `text`. The Renderer moves it past what
    /// the reader typed since, or refuses it and reports `request_id` back.
    pub fn edit_code(
        &mut self,
        node_id: u32,
        request_id: u32,
        base_version: u32,
        range: crate::code::CodeRange,
        text: &str,
    ) {
        self.write(Mutation::EditCode {
            node_id,
            request_id,
            base_version,
            start_line: range.start.line,
            start_column: range.start.column,
            end_line: range.end.line,
            end_column: range.end.column,
            text,
        });
    }

    /// Writes one grouped edit the application asked of a code editor: replace every range
    /// in `edits` with its text, all of them or none.
    ///
    /// Every range is in the document as it stood at `base_version`, so an edit never moves
    /// the ranges of the others, and the edits may be listed in any order. They must not
    /// overlap; two insertions at the same place go in in the order they are listed. Where
    /// the reader has typed since, the Renderer moves every range past what they typed, and
    /// refuses the whole group where any range meets it. It answers the group with exactly
    /// one `CodeEditGroupResult` carrying `request_id`, and the whole group undoes as one
    /// step. A group with no edits writes nothing at all.
    pub fn edit_group(
        &mut self,
        node_id: u32,
        request_id: u32,
        base_version: u32,
        edits: &[(crate::code::CodeRange, &str)],
    ) {
        if edits.is_empty() {
            return;
        }
        let mut blob = std::mem::take(&mut self.edit_group);
        blob.clear();
        match crate::code::encode_edit_group(edits, &mut blob) {
            Ok(()) => self.write(Mutation::EditCodeGroup {
                node_id,
                request_id,
                base_version,
                edits: &blob,
            }),
            Err(error) => self.fail(error),
        }
        if blob.capacity() > 64 * 1024 {
            blob.shrink_to(64 * 1024);
        }
        self.edit_group = blob;
    }

    /// Writes one request to put a code editor's selection between two places in the
    /// document as it stood at `base_version`. The Renderer moves both ends past what the
    /// reader typed since and drops the request, with a protocol error, where an end is not
    /// a place in the document.
    pub fn set_selection(
        &mut self,
        node_id: u32,
        base_version: u32,
        anchor: crate::code::Position,
        active: crate::code::Position,
    ) {
        self.write(Mutation::SetSelection {
            node_id,
            base_version,
            anchor_line: anchor.line,
            anchor_column: anchor.column,
            active_line: active.line,
            active_column: active.column,
        });
    }

    /// Writes one request to scroll a code editor until `range`, as the document stood at
    /// `base_version`, is on screen. A range inside a folded stretch unfolds it.
    pub fn reveal_range(
        &mut self,
        node_id: u32,
        base_version: u32,
        range: crate::code::CodeRange,
        align: crate::schema::RevealAlign,
    ) {
        self.write(Mutation::RevealRange {
            node_id,
            base_version,
            start_line: range.start.line,
            start_column: range.start.column,
            end_line: range.end.line,
            end_column: range.end.column,
            align,
        });
    }

    /// Writes one request to fold or unfold the stretch of a code editor that starts on
    /// `start_line`.
    pub fn set_folded(&mut self, node_id: u32, start_line: u32, collapsed: bool) {
        self.write(Mutation::SetFolded {
            node_id,
            start_line,
            collapsed,
        });
    }

    /// Writes one request to scroll a code editor so that `offset_px` physical pixels of its
    /// document are above the top of its view. The offset is the unit `CodeScrolled`
    /// reports, so what one editor reported can be given to another to keep the two level.
    /// The Renderer keeps it inside what the document allows.
    pub fn set_scroll_offset(&mut self, node_id: u32, offset_px: f64) {
        self.write(Mutation::SetScrollOffset { node_id, offset_px });
    }

    /// Writes one question to a code editor: where would a caret at `position` be drawn.
    /// `request` is the number [`crate::code::position_query`] gave the callback that waits
    /// for the answer. The Renderer answers it exactly once, with a rectangle in the
    /// window's dp, or with none where the position is not on screen.
    pub fn query_position_rect(
        &mut self,
        node_id: u32,
        request: u32,
        position: crate::code::Position,
    ) {
        self.write(Mutation::QueryPositionRect {
            node_id,
            request,
            line: position.line,
            column: position.column,
        });
    }

    /// Writes one request to set every selection of a code editor, each an anchor and an
    /// active end in the document as it stood at `base_version`, the first the primary one.
    /// The Renderer moves every end past what the reader typed since, and drops the request,
    /// with a protocol error, where an end is not a place in the document or the list is
    /// empty. Typing, deleting and pasting then happen at every selection as one step, and
    /// Escape goes back to the primary one.
    pub fn set_selections(
        &mut self,
        node_id: u32,
        base_version: u32,
        selections: &[(crate::code::Position, crate::code::Position)],
    ) {
        let mut blob = std::mem::take(&mut self.edit_group);
        blob.clear();
        crate::code::encode_selections(selections, &mut blob);
        self.write(Mutation::SetSelections {
            node_id,
            base_version,
            selections: &blob,
        });
        self.edit_group = blob;
    }

    /// Writes one formatting command for the selection of the rich text field `node_id`.
    /// With nothing selected a character style or a colour sets what the next letter takes;
    /// the paragraph commands apply to every paragraph the selection touches.
    pub fn format_text(&mut self, node_id: u32, format: crate::rich_text::Format) {
        let (op, value, paint) = format.to_command();
        self.write(Mutation::FormatText {
            node_id,
            op,
            value,
            paint,
        });
    }

    /// Writes one request to replace the document of the rich text field `node_id`. A
    /// document that does not hold together (see [`crate::rich_text::RichDocument::validate`])
    /// fails the batch, as any record the encoder refuses does, so check it first where
    /// the document comes from outside.
    pub fn set_rich_text(
        &mut self,
        node_id: u32,
        document: &crate::rich_text::RichDocument,
        selection: Option<Selection>,
    ) {
        let characters = document.encode_characters();
        let paragraphs = document.encode_paragraphs();
        self.write(Mutation::SetRichText {
            node_id,
            text: &document.text,
            characters: &characters,
            paragraphs: &paragraphs,
            selection,
        });
    }

    /// Writes one request to replace `range` of a code editor's document, as it stood at
    /// `base_version`, with `snippet`, and to open its tab stops.
    ///
    /// The snippet is in the subset of VS Code's syntax the editor reads: `$1`,
    /// `${1:placeholder}`, `${1|one,two|}`, `$0`, and `\$` for a dollar sign
    /// ([`crate::code::escape_snippet_text`] escapes plain text). The caret selects the first
    /// stop; Tab and Shift+Tab move between the stops, the places with the same number change
    /// together, and a stop with choices opens a list. The session ends at `$0`, on Escape, or
    /// when the caret leaves the snippet. The text it leaves arrives as ordinary changes and
    /// undoes as one step. Where the reader has typed over the range since `base_version`,
    /// the Renderer drops the request with a protocol error.
    pub fn insert_snippet(
        &mut self,
        node_id: u32,
        base_version: u32,
        range: crate::code::CodeRange,
        snippet: &str,
    ) {
        self.write(Mutation::InsertSnippet {
            node_id,
            base_version,
            start_line: range.start.line,
            start_column: range.start.column,
            end_line: range.end.line,
            end_column: range.end.column,
            snippet,
        });
    }

    /// Appends the streamed tail to a Text node without resending its whole value.
    pub fn append_text_node(&mut self, node_id: u32, text: &str) {
        self.write(Mutation::AppendText { node_id, text });
    }

    /// Requests input focus for `node_id`, or clears focus when `node_id` is 0.
    pub fn request_focus(&mut self, node_id: u32) {
        self.write(Mutation::RequestFocus { node_id });
    }
}

/// What builds and changes the tree, seen from the boundary.
///
/// The Host owns everything that is not the tree and calls in here for the rest. Every
/// method runs on the Renderer's UI thread, inside a boundary call, between a
/// [`Batch::begin`] and a [`Batch::finish`] the Host makes on [`Runtime::batch_mut`], so a
/// runtime writes its records and returns; it never opens or closes a batch itself.
pub trait Runtime {
    /// The batch this runtime writes the tree's records into. The Host writes its own
    /// records into the same one, before and after the runtime's.
    fn batch(&self) -> &Batch;

    fn batch_mut(&mut self) -> &mut Batch;

    /// Writes the whole tree. Called once on a fresh runtime, which is also what a resync
    /// gets: the Host makes a new runtime and rebuilds it.
    fn rebuild(&mut self);

    /// Writes whatever changed since the last call: state a worker wrote, a scope that a
    /// size class or a design system woke, the consequences of an event.
    ///
    /// `frame_time_nanos` is the time of the frame the Renderer is serving, when this call
    /// is serving one, and `None` when it answers an event. A runtime whose animations and
    /// timers run on the frame clock reads it here; one that has no clock of its own
    /// ignores it.
    fn render(&mut self, frame_time_nanos: Option<u64>);

    /// Runs the handler an event names, and nothing else: the Host renders afterwards.
    ///
    /// Returns the value the boundary hands back as the call's result, which is how a key
    /// handler says it consumed the key. An event naming a handler or a node this runtime
    /// does not have is an error, and so is a payload that no handler can receive.
    fn handle_event(&mut self, event: &HostEvent<'_>) -> Result<i64, ProtocolError>;

    /// The application's name for a node it asked to have measured, if it asked.
    fn size_token(&self, node_id: u32) -> Option<u32> {
        let _ = node_id;
        None
    }

    /// Whether `node_id` is a `Window` node. A window's size and zoom reports name
    /// it, and nothing else, so a runtime without windows has none.
    fn is_window(&self, node_id: u32) -> bool {
        let _ = node_id;
        false
    }

    /// Whether the runtime has work waiting that a frame should run. A runtime that is
    /// woken by something outside a boundary call (a timer, a task it spawned) wakes the
    /// context's waker, and the Host turns that into a frame request.
    fn poll_work(&mut self, context: &mut Context<'_>) -> Poll<()> {
        let _ = context;
        Poll::Pending
    }

    /// Runs code the application handed to the Host, a message's action for one, inside
    /// whatever context this runtime's state writes need.
    fn run_in_context(&mut self, action: &mut dyn FnMut()) {
        action();
    }
}
