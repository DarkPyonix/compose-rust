package dev.darkpyonix.composerust.test

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.darkpyonix.composerust.protocol.FileDelivery
import dev.darkpyonix.composerust.protocol.FileDialogKind
import dev.darkpyonix.composerust.protocol.FileOp
import dev.darkpyonix.composerust.protocol.FormatOp
import dev.darkpyonix.composerust.protocol.IoStatus
import dev.darkpyonix.composerust.protocol.FileDialogStatus
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.ProtocolException
import dev.darkpyonix.composerust.protocol.SyntaxSpanRecord
import dev.darkpyonix.composerust.protocol.Severity
import dev.darkpyonix.composerust.protocol.WebViewWire
import dev.darkpyonix.composerust.protocol.HoverPhase
import dev.darkpyonix.composerust.protocol.DecorationRecord
import dev.darkpyonix.composerust.protocol.DecorationKind
import dev.darkpyonix.composerust.protocol.DrawCommands
import dev.darkpyonix.composerust.protocol.CodeEditorRecords
import dev.darkpyonix.composerust.protocol.FoldRecord
import dev.darkpyonix.composerust.protocol.GutterDecorationKind
import dev.darkpyonix.composerust.protocol.GutterDecorationRecord
import dev.darkpyonix.composerust.protocol.RevealAlign
import dev.darkpyonix.composerust.protocol.MessageDuration
import dev.darkpyonix.composerust.protocol.MessageHorizontal
import dev.darkpyonix.composerust.protocol.MessageVertical
import dev.darkpyonix.composerust.protocol.NotificationImportance
import dev.darkpyonix.composerust.protocol.NotificationPermission
import dev.darkpyonix.composerust.protocol.NotificationPresentation
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.MotionRole
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.OverlayTokens
import dev.darkpyonix.composerust.protocol.ScrollWire
import dev.darkpyonix.composerust.protocol.BatchBytes
import dev.darkpyonix.composerust.protocol.StorageOp
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PaletteEntry
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.TextAlign
import dev.darkpyonix.composerust.protocol.SpanRecords
import dev.darkpyonix.composerust.protocol.TextSpanRecord
import dev.darkpyonix.composerust.protocol.ShapeRole
import dev.darkpyonix.composerust.protocol.SpaceRole
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import dev.darkpyonix.composerust.ui.node.nodeTestTag

/**
 * Keeps the interpreter in lockstep with the Rust Host: the checked-in vectors are the bytes
 * both sides are tested against.
 *
 * The reference batch deliberately addresses nodes it never creates, so it doubles as the
 * crash-isolation check: every bad record becomes a `ProtocolError` event rather than
 * taking the process down.
 */
@OptIn(ExperimentalTestApi::class)
class ProtocolVectorsTest {

    @Test
    fun pr4_checked_in_mutation_vector_is_interpreted_without_crashing() = runComposeUiTest {
        val mutations = decodeVector("mutations.bin")
        assertTrue(mutations.isNotEmpty(), "the vector must contain records")

        val connection = FakeHostConnection(mutations)
        lateinit var host: ComposeRustHost
        // Timed, because this test has hung on CI where it takes seconds here, and a bare
        // waitForIdle() that never returns tells you only that a minute went by. Knowing
        // which of the two phases ate it is the difference between a slow machine and a
        // composition that never settles.
        val started = System.nanoTime()
        setContent { host = rememberComposeRustHost(connection) ; ComposeRustContent(host) }
        val composed = System.nanoTime()
        waitForIdle()
        val idle = System.nanoTime()
        println(
            "vector interpreted: setContent ${(composed - started) / 1_000_000}ms, " +
                "waitForIdle ${(idle - composed) / 1_000_000}ms, " +
                "${mutations.size} records",
        )

        val root = host.table.node(1)
        assertEquals(WidgetKind.Box, root?.widget)
        onNodeWithTag(nodeTestTag(1)).assertIsDisplayed()

        val errors = connection.events.filterIsInstance<HostEvent.ProtocolError>()
        // A record is unhonourable when it names a node the vector never created, and the
        // asset records because the vector's asset is a four byte stand-in rather than a
        // real picture: it cannot be read, so it is never registered and cannot be
        // released either.
        val created = mutations.filterIsInstance<Mutation.Create>().map { it.nodeId }.toSet()
        val badRecords = mutations.count { mutation ->
            when (mutation) {
                // The vector's picture icon names an id nothing registers, so drawing it is
                // reported once.
                is Mutation.SetProp -> mutation.nodeId !in created ||
                    mutation.property == PropertyKind.IconAsset
                is Mutation.SetModifier -> mutation.nodeId !in created
                is Mutation.Insert -> mutation.nodeId !in created
                is Mutation.Move -> mutation.nodeId !in created
                is Mutation.Remove -> mutation.nodeId !in created
                is Mutation.SetText -> mutation.nodeId !in created
                is Mutation.AppendText -> mutation.nodeId !in created
                // The theme applies to the tree, not to a node, so it is never a bad record.
                is Mutation.SetTheme -> false
                is Mutation.SetOverlayTokens -> false
                // Nor does the window: it is about the frame around the tree.
                is Mutation.SetWindow -> false
                // A window's theme and bringing one forward name a node the vector created.
                is Mutation.SetWindowTheme -> mutation.nodeId !in created
                is Mutation.FocusWindow -> mutation.nodeId !in created
                is Mutation.RequestFocus -> mutation.nodeId !in created && mutation.nodeId != 0
                is Mutation.Create -> false
                is Mutation.RegisterAsset -> true
                // One has no address and the other no length, so both are refused unread.
                is Mutation.RegisterStaticFont -> true
                is Mutation.ReleaseAsset -> true
                // A message names no node, so there is no node for it to have got wrong.
                is Mutation.ShowMessage -> false
                // Nor does a notification: it is outside the window altogether.
                is Mutation.PostNotification -> false
                is Mutation.WithdrawNotification -> false
                is Mutation.RequestNotificationPermission -> false
                // The vector's dialog is on the implicit root window, which always exists.
                is Mutation.ShowFileDialog -> false
                // The clipboard is the platform's, not a node's.
                is Mutation.SetClipboardText -> false
                is Mutation.ReadClipboard -> false
                // A file operation names a handle, not a node, and is answered, not reported.
                is Mutation.FileCall -> false
                is Mutation.ReleaseFileHandle -> false
                // Storage is the application's, not a node's.
                is Mutation.StorageCall -> false
                // A scroll request names the container it asks.
                is Mutation.ScrollTo -> mutation.nodeId !in created
                is Mutation.ScrollIntoView -> mutation.nodeId !in created
                // The vector's platform view node exists, but no window on this renderer has
                // a place for a platform view, so both are refused as unsupported.
                is Mutation.AttachNativeView -> true
                is Mutation.FocusNativeView -> true
                is Mutation.EditCode -> mutation.nodeId !in created
                is Mutation.SetSelection -> mutation.nodeId !in created
                is Mutation.RevealRange -> mutation.nodeId !in created
                is Mutation.SetFolded -> mutation.nodeId !in created
                is Mutation.SetScrollOffset -> mutation.nodeId !in created
                is Mutation.QueryPositionRect -> mutation.nodeId !in created
                is Mutation.EditCodeGroup -> mutation.nodeId !in created
                is Mutation.InsertSnippet -> mutation.nodeId !in created
                is Mutation.SetSelections -> mutation.nodeId !in created
                // The vector's rich text field exists and turned `RichText` on first.
                is Mutation.FormatText -> mutation.nodeId !in created
                is Mutation.SetRichText -> mutation.nodeId !in created
                // An animation is played on a node, so one that names a node the vector
                // never created is reported once the batch is in.
                is Mutation.StartAnimation -> mutation.animation.nodeId !in created
                // A control for a key nothing plays under is left alone, not reported.
                is Mutation.ControlAnimation -> false
                // A media command is for a player, so one naming a node the vector never
                // created is reported.
                is Mutation.MediaAction -> mutation.nodeId !in created
                // The vector's web commands name its WebView node. No page is made under the
                // test, so an inline one waits for a page rather than being reported. One that
                // carries its body by asset names an asset the vector never registers, and
                // that is reported.
                is Mutation.WebViewAction -> mutation.nodeId !in created
                is Mutation.WebPostMessage -> mutation.nodeId !in created || mutation.assetId != null
                is Mutation.WebEvaluateJavascript -> mutation.nodeId !in created || mutation.assetId != null
                is Mutation.WebAnswerResource -> mutation.nodeId !in created ||
                    mutation.flags and WebViewWire.ANSWER_ASSET != 0
                is Mutation.WebFailResource -> mutation.nodeId !in created
            }
        }
        // A Canvas reports each command it cannot draw once, for the list it ends up with.
        // The vector's list keeps the retired tag 6 record, which is one such command.
        val drawProblems = mutations.filterIsInstance<Mutation.SetProp>()
            .filter { it.nodeId in created && it.property == PropertyKind.Commands }
            .associateBy { it.nodeId }
            .values
            .sumOf { set ->
                val bytes = (set.value as? PropertyValue.Bytes)?.value ?: return@sumOf 0
                ArrayList<String>().also { DrawCommands.decode(bytes, it) }.size
            }
        assertEquals(
            badRecords + drawProblems,
            errors.size,
            "every unknown-node record must be reported, and nothing else: " +
                errors.map { it.message },
        )
    }

    /**
     * The one record in the vector that is not about a node: both sides have to agree on
     * its two string references, its duration and the handler id behind its action.
     */
    @Test
    fun fr21_the_message_record_in_the_vector_decodes_to_the_same_values() {
        val messages = decodeVector("mutations.bin").filterIsInstance<Mutation.ShowMessage>()
        assertEquals(
            listOf(
                Mutation.ShowMessage(
                    handlerId = 77L,
                    text = "삭제했습니다",
                    action = "Undo",
                    duration = MessageDuration.Long,
                ),
                Mutation.ShowMessage(
                    handlerId = 0L,
                    text = "복사했습니다",
                    action = "",
                    duration = MessageDuration.Short,
                    vertical = MessageVertical.Bottom,
                    horizontal = MessageHorizontal.Center,
                    offsetDp = 96f,
                    windowId = 7,
                ),
            ),
            messages,
        )
    }

    /**
     * The three notification records, decoded from the bytes the Host wrote: six string
     * references and two enums, one string reference, and a header with nothing after it.
     */
    @Test
    fun fr36_the_notification_records_in_the_vector_decode_to_the_same_values() {
        val notifications = decodeVector("mutations.bin").filter {
            it is Mutation.PostNotification ||
                it is Mutation.WithdrawNotification ||
                it is Mutation.RequestNotificationPermission
        }
        assertEquals(
            listOf(
                Mutation.PostNotification(
                    key = "session/7",
                    title = "세션이 끝났습니다",
                    body = "테스트 214개 통과",
                    channel = "세션",
                    action1 = "열기",
                    action2 = "",
                    importance = NotificationImportance.Urgent,
                    presentation = NotificationPresentation.WhenInactive,
                ),
                Mutation.WithdrawNotification("session/7"),
                Mutation.RequestNotificationPermission,
            ),
            notifications,
        )
    }

    /** A lazy list's request and an item's index, as the Host reads and writes them. */
    @Test
    fun fr8_range_records_round_trip_through_the_protocol_vectors() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(64)
        val length = Protocol.encodeEvent(
            HostEvent.RangeRequested(nodeId = 10, handlerId = 16, start = 100, count = 20, firstVisible = 104, focused = 3),
            out,
        )
        assertEquals(32, length)
        assertEquals(bytes.copyOfRange(162, 194).toList(), out.array().copyOf(length).toList())

        assertEquals(
            listOf(Mutation.SetProp(30, PropertyKind.ItemIndex, PropertyValue.Integer(104))),
            decodeVector("mutations.bin").filterIsInstance<Mutation.SetProp>()
                .filter { it.property == PropertyKind.ItemIndex },
        )
    }

    /** The two notification events encode to the bytes the Host decodes. */
    @Test
    fun fr36_the_notification_events_encode_to_the_vector_bytes() {
        val bytes = vectorFile("events.bin").readBytes()
        val activated = ByteBuffer.allocate(64)
        val length = Protocol.encodeEvent(
            HostEvent.NotificationActivated(nodeId = 0, handlerId = 0, action = 1, key = "session/7"),
            activated,
        )
        assertEquals(37, length)
        assertEquals(bytes.copyOfRange(266, 303).toList(), activated.array().copyOf(length).toList())

        val changed = ByteBuffer.allocate(32)
        val changedLength = Protocol.encodeEvent(
            HostEvent.NotificationPermissionChanged(
                nodeId = 0,
                handlerId = 0,
                state = NotificationPermission.Denied,
            ),
            changed,
        )
        assertEquals(20, changedLength)
        assertEquals(bytes.copyOfRange(303, 323).toList(), changed.array().copyOf(changedLength).toList())
    }

    /** The clipboard write, read from the bytes the Host wrote: one string reference. */
    @Test
    fun fr73_set_clipboard_text_round_trips() {
        assertEquals(
            listOf(Mutation.SetClipboardText("초대 링크")),
            decodeVector("mutations.bin").filterIsInstance<Mutation.SetClipboardText>(),
        )
    }

    /**
     * The clipboard read and its answer, read from and encoded to the bytes the Host wrote:
     * one word, then three words and a string reference.
     */
    @Test
    fun fr78_clipboard_read_records_in_the_vector_round_trip() {
        assertEquals(
            listOf(Mutation.ReadClipboard(9)),
            decodeVector("mutations.bin").filterIsInstance<Mutation.ReadClipboard>(),
        )

        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(128)
        val length = Protocol.encodeEvent(
            HostEvent.ClipboardText(
                nodeId = 0,
                handlerId = 0,
                request = 9,
                status = 1,
                length = 15,
                text = "한글\n줄 🙂",
            ),
            out,
        )
        assertEquals(51, length)
        assertEquals(bytes.copyOfRange(1070, 1070 + 51).toList(), out.array().copyOf(length).toList())
    }

    /** The wrapping row and its five layout properties, decoded from the bytes the Host wrote. */
    @Test
    fun fr76_the_flow_row_records_in_the_vector_decode_to_the_same_values() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(21, WidgetKind.FlowRow) in mutations)
        assertEquals(
            listOf(
                Mutation.SetProp(21, PropertyKind.HorizontalSpacing, PropertyValue.Float(8f)),
                Mutation.SetProp(21, PropertyKind.VerticalSpacing, PropertyValue.Float(12f)),
                Mutation.SetProp(21, PropertyKind.HorizontalAlignment, PropertyValue.Integer(2)),
                Mutation.SetProp(21, PropertyKind.VerticalAlignment, PropertyValue.Integer(3)),
                Mutation.SetProp(21, PropertyKind.MaxItemsInEachRow, PropertyValue.Integer(3)),
            ),
            mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 21 },
        )
    }

    /**
     * The width a split pane stacks below decodes to the float the Host wrote, under the tag
     * after the split pane's `Collapsible`.
     */
    @Test
    fun fr15_2_12_collapse_below_round_trips() {
        assertEquals(
            listOf(Mutation.SetProp(2, PropertyKind.CollapseBelow, PropertyValue.Float(720.5f))),
            decodeVector("mutations.bin").filterIsInstance<Mutation.SetProp>()
                .filter { it.property == PropertyKind.CollapseBelow },
        )
    }

    /** The two physical alignments decode to the tags the Host wrote, `Left` 5 and `Right` 6. */
    @Test
    fun fr13_physical_text_align_round_trips() {
        val aligns = decodeVector("mutations.bin").filterIsInstance<Mutation.SetProp>()
            .filter { it.property == PropertyKind.TextAlign }
        assertEquals(
            listOf(
                Mutation.SetProp(2, PropertyKind.TextAlign, PropertyValue.Integer(TextAlign.Left.ordinal + 1L)),
                Mutation.SetProp(2, PropertyKind.TextAlign, PropertyValue.Integer(TextAlign.Right.ordinal + 1L)),
            ),
            aligns,
        )
        assertEquals(listOf(5L, 6L), aligns.map { (it.value as PropertyValue.Integer).value })
    }

    /**
     * The storage request and both events, read from and encoded to the bytes the Host
     * wrote: a request, an operation and three references; two words and a reference to the
     * bytes; and one string reference.
     */
    @Test
    fun fr79_storage_records_round_trip_and_unknown_enums_are_errors() {
        val value = "1\t0\t할 일\u0000".encodeToByteArray()
        assertEquals(
            listOf(
                Mutation.StorageCall(
                    request = 11,
                    op = StorageOp.Write,
                    store = "dev.darkpyonix.composerust.samples.todo",
                    key = "tasks.tsv",
                    data = BatchBytes.of(value),
                ),
            ),
            decodeVector("mutations.bin").filterIsInstance<Mutation.StorageCall>(),
        )

        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(256)
        val answer = HostEvent.IoAnswer(
            nodeId = 0,
            handlerId = 0,
            request = 11,
            status = IoStatus.Ok,
            data = byteArrayOf(0xea.toByte(), 0xb0.toByte(), 0x92.toByte(), 0, 0xff.toByte()),
        )
        val answerLength = Protocol.encodeEvent(answer, out)
        assertEquals(37, answerLength)
        assertEquals(bytes.copyOfRange(1121, 1121 + 37).toList(), out.array().copyOf(answerLength).toList())
        assertTrue("length=5" in answer.toString(), "the answer prints its length, not its bytes")

        out.clear()
        val locationLength = Protocol.encodeEvent(
            HostEvent.StorageLocation(
                nodeId = 0,
                handlerId = 0,
                text = "/data/user/0/dev.darkpyonix.composerust.samples.todo/files",
            ),
            out,
        )
        assertEquals(82, locationLength)
        assertEquals(bytes.copyOfRange(1265, 1265 + 82).toList(), out.array().copyOf(locationLength).toList())

        // An operation this side does not know is a record the two sides disagree on, which
        // the decoder refuses instead of guessing.
        val batch = vectorFile("mutations.bin").readBytes()
        val view = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)
        val recordsLength = view.getInt(4)
        var offset = 12
        var patched = false
        while (offset < recordsLength) {
            val tag = view.getShort(offset).toInt()
            val length = view.getShort(offset + 2).toInt()
            if (tag == 32) {
                view.putShort(offset + 8, 9.toShort())
                patched = true
            }
            offset += length
        }
        assertTrue(patched, "the vector holds a storage request")
        val failure = runCatching {
            Protocol.decode(ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)) { }
        }.exceptionOrNull()
        assertTrue(failure is ProtocolException, "an unknown operation is a protocol error, got $failure")
    }

    /**
     * The two scroll requests and the scroll report, read from and encoded to the bytes the
     * Host wrote: a node, an item, a flags word and two doubles; a node, a target, four
     * half words and four doubles; and an item, a flags word and six doubles.
     */
    @Test
    fun fr80_scroll_records_round_trip_through_the_protocol_vectors() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(Mutation.ScrollTo(10, 3, ScrollWire.TO_ANIMATE or ScrollWire.TO_Y, 0.0, 120.5)),
            mutations.filterIsInstance<Mutation.ScrollTo>(),
        )
        assertEquals(
            listOf(
                Mutation.ScrollIntoView(
                    nodeId = 10,
                    target = 12,
                    targetKind = ScrollWire.TARGET_NODE,
                    alignX = ScrollWire.ALIGN_KEEP,
                    alignY = ScrollWire.ALIGN_NEAREST,
                    flags = ScrollWire.INTO_VIEW_ANIMATE,
                    rectXPx = 0.0,
                    rectYPx = 8.0,
                    rectWidthPx = 40.0,
                    rectHeightPx = 24.5,
                ),
            ),
            mutations.filterIsInstance<Mutation.ScrollIntoView>(),
        )

        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(128)
        val length = Protocol.encodeEvent(
            HostEvent.ScrollChanged(
                nodeId = 10,
                handlerId = 21,
                item = 3,
                flags = ScrollWire.CHANGED_SETTLED or ScrollWire.CHANGED_CAN_SCROLL_BACKWARD,
                xPx = 0.0,
                yPx = 700.5,
                maxXPx = 0.0,
                maxYPx = -1.0,
                viewportWidthPx = 320.0,
                viewportHeightPx = 300.0,
            ),
            out,
        )
        assertEquals(72, length)
        assertEquals(bytes.copyOfRange(1347, 1347 + 72).toList(), out.array().copyOf(length).toList())
    }

    /**
     * The platform view commands and events, read from and encoded to the bytes the Host
     * wrote: a node, two reserved words and a `u64` handle at offset 16; a node, a focus word
     * and a reserved word; a `u64` handle, a kind, a reserved half word and a scale; and a
     * focus word and its padding.
     */
    @Test
    fun fr81_native_view_records_round_trip_through_the_protocol_vectors() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(Mutation.AttachNativeView(nodeId = 25, handle = 0x0000_7f8a_1234_5670L)),
            mutations.filterIsInstance<Mutation.AttachNativeView>(),
        )
        assertEquals(
            listOf(Mutation.FocusNativeView(nodeId = 25, focus = true)),
            mutations.filterIsInstance<Mutation.FocusNativeView>(),
        )
        assertTrue(Mutation.Create(25, WidgetKind.NativeView) in mutations)
        assertTrue(Mutation.SetProp(25, PropertyKind.NativeVisible, PropertyValue.Bool(false)) in mutations)
        assertTrue(Mutation.SetProp(25, PropertyKind.OnNativeViewFocus, PropertyValue.Integer(301L)) in mutations)

        val bytes = vectorFile("events.bin").readBytes()
        assertEquals(1839 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size, "the two rich text events, the font request, the back request, the files-left event, the nested scroll, the three media events, the web view block and the power mode report follow the two platform view events")
        val out = ByteBuffer.allocate(64)
        val parentLength = Protocol.encodeEvent(
            HostEvent.NativeViewParent(
                nodeId = 20,
                handlerId = 0L,
                handle = 0x0000_6000_0abc_def0L,
                kind = dev.darkpyonix.composerust.protocol.NativeViewWire.PARENT_APPKIT,
                scale = 2.0f,
            ),
            out,
        )
        assertEquals(32, parentLength)
        assertEquals(bytes.copyOfRange(1807, 1807 + 32).toList(), out.array().copyOf(parentLength).toList())
        out.clear()
        val focusLength = Protocol.encodeEvent(HostEvent.NativeViewFocus(nodeId = 25, handlerId = 301L, focused = true), out)
        assertEquals(24, focusLength)
        assertEquals(bytes.copyOfRange(1839, 1839 + 24).toList(), out.array().copyOf(focusLength).toList())
    }

    /**
     * The back request and the handler property it is sent for, against the bytes the Host
     * wrote: the header and one source word, 20 bytes, after every older event.
     */
    @Test
    fun fr91_back_requested_round_trips() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.SetProp(1, PropertyKind.OnBackRequested, PropertyValue.Integer(302L)) in mutations)
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(
            HostEvent.BackRequested(1, 302L, dev.darkpyonix.composerust.protocol.BackSource.EdgeSwipe),
            out,
        )
        assertEquals(20, length)
        assertEquals(bytes.copyOfRange(2090, 2110).toList(), out.array().copyOf(length).toList())
        assertEquals(70, out.getShort(0).toInt())
        // Each source is its own word.
        val words = dev.darkpyonix.composerust.protocol.BackSource.entries.map { source ->
            val one = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            Protocol.encodeEvent(HostEvent.BackRequested(1, 302L, source), one)
            source.name to one.getInt(16)
        }
        assertEquals(listOf("SystemBack" to 1, "Escape" to 2, "PointerBack" to 3, "EdgeSwipe" to 4), words)
    }

    /**
     * Files that left a drop target without a drop, against the bytes the Host wrote: the
     * header alone, 16 bytes under tag 72, after every older event. The handler property
     * reads back from its tag.
     */
    @Test
    fun fr27_files_left_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.FilesLeft(19, 303L), out)
        assertEquals(16, length)
        assertEquals(72, out.getShort(0).toInt())
        // Before the nested scroll, the media events, the web view block and the power mode report.
        val at = 2110
        assertEquals(at + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
        assertEquals(bytes.copyOfRange(at, at + 16).toList(), out.array().copyOf(length).toList())

        // A SetProp of the handler, written by hand: the record header, the node, the
        // property tag 230 and an integer value holding the handler id.
        val record = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        record.putShort(2) // SetProp, 24 bytes with its header
        record.putShort(24)
        record.putInt(19)
        record.putShort(230)
        record.putShort(3) // an integer value
        record.putLong(303L)
        record.putInt(0)
        val envelope = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        envelope.putShort(0)
        envelope.putShort(12)
        envelope.putInt(36) // the records end 36 bytes in, the envelope included
        envelope.putInt(1)
        envelope.put(record.array())
        val decoded = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(envelope.array()).order(ByteOrder.LITTLE_ENDIAN), decoded::add)
        assertEquals(
            listOf<Mutation>(Mutation.SetProp(19, PropertyKind.OnFilesLeft, PropertyValue.Integer(303L))),
            decoded,
        )
    }

    /** A font named by its address keeps all 64 bits of it, and the decoder does not look there. */
    @Test
    fun pr4_static_font_records_decode_from_the_protocol_vectors() {
        assertEquals(
            listOf(
                Mutation.RegisterStaticFont(assetId = 10, address = 0L, length = 0x12345),
                Mutation.RegisterStaticFont(assetId = 11, address = 0x0102030405060708L, length = 0),
            ),
            decodeVector("mutations.bin").filterIsInstance<Mutation.RegisterStaticFont>(),
        )
    }

    /**
     * The nested scroll and the two properties of its subscription, against the bytes the
     * Host wrote: the header, three words and four floats, 44 bytes, after every older event.
     */
    @Test
    fun fr80_nested_scroll_records_round_trip_through_the_protocol_vectors() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(
                Mutation.SetProp(1, PropertyKind.OnNestedScroll, PropertyValue.Integer(116L)),
                Mutation.SetProp(1, PropertyKind.NestedScrollKinds, PropertyValue.Integer(19L)),
            ),
            // The media players' 19 records come after them (two creations, fourteen
            // properties and three commands), then two fonts named by address, and the web
            // view's 31 after those, and a list item's index.
            mutations.dropLast(19 + 2 + 31 + 1).takeLast(2),
            "the two properties come after every older record, and the media records follow",
        )
        val bytes = vectorFile("events.bin").readBytes()
        assertEquals(2126 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(
            HostEvent.NestedScroll(
                nodeId = 1,
                handlerId = 116L,
                phase = dev.darkpyonix.composerust.protocol.NestedScrollPhase.PostScroll,
                source = dev.darkpyonix.composerust.protocol.NestedScrollSource.Drag,
                pointerType = dev.darkpyonix.composerust.protocol.NestedScrollPointer.Touch,
                availableX = -1.25f,
                availableY = 37.5f,
                consumedX = 0.5f,
                consumedY = 12.5f,
            ),
            out,
        )
        assertEquals(44, length)
        assertEquals(bytes.copyOfRange(2126, 2170).toList(), out.array().copyOf(length).toList())
        assertEquals(15, out.getShort(0).toInt())
        // Each name is its own word, the numbers the Host reads.
        val phases = dev.darkpyonix.composerust.protocol.NestedScrollPhase.entries.map { phase ->
            val one = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            Protocol.encodeEvent(
                HostEvent.NestedScroll(
                    1, 116L, phase,
                    dev.darkpyonix.composerust.protocol.NestedScrollSource.Wheel,
                    dev.darkpyonix.composerust.protocol.NestedScrollPointer.None,
                    0f, 0f, 0f, 0f,
                ),
                one,
            )
            phase.name to one.getInt(16)
        }
        assertEquals(
            listOf("PreScroll" to 1, "PostScroll" to 2, "PreFling" to 3, "PostFling" to 4, "Settled" to 5),
            phases,
        )
        val pointers = dev.darkpyonix.composerust.protocol.NestedScrollPointer.entries.map { pointer ->
            val one = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            Protocol.encodeEvent(
                HostEvent.NestedScroll(
                    1, 116L,
                    dev.darkpyonix.composerust.protocol.NestedScrollPhase.Settled,
                    dev.darkpyonix.composerust.protocol.NestedScrollSource.Fling,
                    pointer,
                    0f, 0f, 0f, 0f,
                ),
                one,
            )
            pointer.name to (one.getInt(20) to one.getInt(24))
        }
        assertEquals(
            listOf("None" to (3 to 0), "Mouse" to (3 to 1), "Touch" to (3 to 2), "Pen" to (3 to 3), "Trackpad" to (3 to 4)),
            pointers,
        )
    }

    /**
     * The power mode report and the bytes the Host wrote: the header and one mode word, 20
     * bytes under tag 85, after every older event. Each mode is its own word.
     */
    @Test
    fun fr93_power_mode_event_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(
            HostEvent.PowerModeChanged(0, 0, dev.darkpyonix.composerust.protocol.PowerMode.Low),
            out,
        )
        assertEquals(20, length)
        // Only the paste request's 47 bytes and the image error's 43 follow it.
        assertEquals(2858 + 20 + 47 + 43, bytes.size)
        assertEquals(bytes.copyOfRange(2858, 2878).toList(), out.array().copyOf(length).toList())
        assertEquals(85, out.getShort(0).toInt())
        val words = dev.darkpyonix.composerust.protocol.PowerMode.entries.map { mode ->
            val one = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            Protocol.encodeEvent(HostEvent.PowerModeChanged(0, 0, mode), one)
            mode.name to one.getInt(16)
        }
        assertEquals(listOf("Normal" to 1, "Low" to 2, "Unknown" to 3), words)
    }

    /**
     * An image's refused picture, against the bytes the Host wrote: 28 bytes under tag 90 (the
     * header, the code and the text's reference) and the text, the last record.
     */
    @Test
    fun fr16_image_error_record_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(
            HostEvent.ImageError(2, 305L, dev.darkpyonix.composerust.protocol.ImageErrorCode.TooLarge, "too many pixels"),
            out,
        )
        assertEquals(43, length)
        assertEquals(90, out.getShort(0).toInt())
        assertEquals(2925 + 43, bytes.size)
        assertEquals(bytes.copyOfRange(2925, 2968).toList(), out.array().copyOf(length).toList())
    }

    /**
     * A paste a text field asks about, against the bytes the Host wrote: 32 bytes under tag
     * 73 (the header, the status, the length and the text's reference) and the text. The
     * handler property reads back from its tag, 232.
     */
    @Test
    fun fr78_paste_requested_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val text = "한글\n줄 🙂"
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.PasteRequested(8, 304L, 1, 15, text), out)
        assertEquals(47, length)
        assertEquals(73, out.getShort(0).toInt())
        assertEquals(32, out.getShort(2).toInt())
        val at = 2878
        assertEquals(at + 47 + 43, bytes.size)
        assertEquals(bytes.copyOfRange(at, at + 47).toList(), out.array().copyOf(length).toList())
        // What the user copied is never in a log line that prints the event.
        assertTrue("한글" !in HostEvent.PasteRequested(8, 304L, 1, 15, text).toString())

        val record = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        record.putShort(2) // SetProp, 24 bytes with its header
        record.putShort(24)
        record.putInt(8)
        record.putShort(232)
        record.putShort(3) // an integer value
        record.putLong(304L)
        record.putInt(0)
        val envelope = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        envelope.putShort(0)
        envelope.putShort(12)
        envelope.putInt(36) // the records end 36 bytes in, the envelope included
        envelope.putInt(1)
        envelope.put(record.array())
        val decoded = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(envelope.array()).order(ByteOrder.LITTLE_ENDIAN), decoded::add)
        assertEquals(
            listOf<Mutation>(Mutation.SetProp(8, PropertyKind.OnPaste, PropertyValue.Integer(304L))),
            decoded,
        )
    }

    /** A sheet's resting heights and whether a pull closes it, read from the bytes the Host wrote. */
    @Test
    fun fr21_3_4_sheet_detents_round_trip() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(27, WidgetKind.Sheet) in mutations)
        assertTrue(Mutation.SetProp(27, PropertyKind.SheetDetents, PropertyValue.Integer(3L)) in mutations)
        assertTrue(Mutation.SetProp(27, PropertyKind.SheetDragToDismiss, PropertyValue.Bool(false)) in mutations)
    }

    /** The application's own blur, read from the bytes the Host wrote: two floats in one word and a paint. */
    @Test
    fun fr23_3_1_backdrop_round_trips() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(
            Mutation.SetModifier(26, 0, ProtocolModifier.Backdrop(20f, 1.8f, Paint.Literal(0x66ffffff))) in mutations,
            "${mutations.filterIsInstance<Mutation.SetModifier>().filter { it.nodeId == 26 }}",
        )
    }

    /** A platform view record whose reserved words are set, or whose focus word is not 0 or 1, is a protocol error. */
    @Test
    fun fr81_native_view_records_that_cannot_be_read_are_protocol_errors() {
        val batch = vectorFile("mutations.bin").readBytes()
        val view = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)
        // The envelope's length word counts the envelope too.
        val recordsLength = view.getInt(4)
        fun recordAt(tag: Int): Int {
            var offset = 12
            while (offset < recordsLength) {
                if (view.getShort(offset).toInt() == tag) return offset
                offset += view.getShort(offset + 2).toInt()
            }
            error("no record with tag $tag in the vector")
        }
        val attach = recordAt(37)
        val focus = recordAt(38)
        assertEquals(24, view.getShort(attach + 2).toInt())
        assertEquals(16, view.getShort(focus + 2).toInt())
        for ((offset, value) in listOf(attach + 8 to 1, attach + 12 to 1, focus + 8 to 2, focus + 12 to 1)) {
            val bad = batch.copyOf()
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            val failure = runCatching {
                Protocol.decode(ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN)) { }
            }.exceptionOrNull()
            assertTrue(failure is ProtocolException, "a word of $value at $offset was read, got $failure")
        }
    }

    /**
     * The file dialog request and its result, read from and encoded to the bytes the Host
     * wrote: four string references, a kind and a default filter, and three words and a
     * string reference.
     */
    @Test
    fun fr72_the_file_dialog_records_in_the_vector_round_trip() {
        assertEquals(
            listOf(
                Mutation.ShowFileDialog(
                    request = 7,
                    window = 0,
                    kind = FileDialogKind.OpenFiles,
                    defaultFilter = 1,
                    title = "파일 고르기",
                    directory = "/home/한글",
                    name = "보고서.txt",
                    filters = "이미지\u0000png,jpg\u0000문서\u0000pdf,txt",
                ),
            ),
            decodeVector("mutations.bin").filterIsInstance<Mutation.ShowFileDialog>(),
        )

        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(128)
        val length = Protocol.encodeEvent(
            HostEvent.FileDialogResult(
                nodeId = 0,
                handlerId = 0,
                request = 7,
                status = FileDialogStatus.Chosen,
                filter = 1,
                paths = "/Users/한글/문서.txt\u0000/tmp/a b.png",
            ),
            out,
        )
        assertEquals(73, length)
        assertEquals(bytes.copyOfRange(997, 997 + 73).toList(), out.array().copyOf(length).toList())
    }

    /** A kind the Renderer does not know is a decode error, which the host reports instead of crashing. */
    @Test
    fun fr72_an_unknown_file_dialog_kind_is_a_protocol_error() {
        val bytes = vectorFile("mutations.bin").readBytes()
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val recordsLength = view.getInt(4)
        var offset = 12
        var patched = false
        while (offset < recordsLength) {
            val tag = view.getShort(offset).toInt()
            val length = view.getShort(offset + 2).toInt()
            if (tag == 26) {
                for (unknown in listOf(0, 6, 9)) {
                    view.putShort(offset + 12, unknown.toShort())
                    val failure = runCatching {
                        Protocol.decode(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)) { }
                    }.exceptionOrNull()
                    assertTrue(failure is ProtocolException, "kind $unknown decoded instead of being refused: $failure")
                }
                patched = true
            }
            offset += length
        }
        assertTrue(patched, "the vector carries a file dialog request")
    }

    /**
     * The overlay tokens record with the transient message's fields appended: every field
     * the Rust encoder wrote reads back as the same value, the older ones where they always
     * were and the message's shadow, corner, colours, line, padding and type after the scrim.
     */
    @Test
    fun fr74_toast_elevation_token_round_trips_through_the_protocol_vectors() {
        assertEquals(
            listOf(
                Mutation.SetOverlayTokens(
                    OverlayTokens(
                        sheetCornerRadius = 24,
                        dialogCornerRadius = 16,
                        popupCornerRadius = 12,
                        sheetElevation = 8,
                        popupElevation = 4,
                        dialogElevation = 6,
                        sheetPadding = 20,
                        dialogPadding = 18,
                        popupPadding = 10,
                        scrim = 0x8000_0000L,
                        toastElevation = 7,
                        toastCornerRadius = 14,
                        toastContainerLight = 0xFF1C1B19L,
                        toastContainerDark = 0xFFF0EEE9L,
                        toastContentLight = 0xFFFFFFFFL,
                        toastContentDark = 0xFF151514L,
                        toastBorderWidth = 0,
                        toastPaddingHorizontal = 16,
                        toastPaddingVertical = 10,
                        toastFontSize = 13,
                        toastLineHeight = 20,
                    ),
                ),
            ),
            decodeVector("mutations.bin").filterIsInstance<Mutation.SetOverlayTokens>(),
        )
    }

    /** The icon drawn from a picture in its own colour names the picture by its own property. */
    @Test
    fun fr16_icon_asset_round_trips() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(23, WidgetKind.Icon) in mutations)
        assertEquals(
            listOf(Mutation.SetProp(23, PropertyKind.IconAsset, PropertyValue.Integer(9L))),
            mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 23 },
        )
    }

    /**
     * The text node's three font features, read from the bytes the Host wrote: tabular
     * figures on, ligatures off, and a character variant whose value is wider than a byte.
     */
    @Test
    fun fr83_font_feature_settings_round_trips() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(22, WidgetKind.Text) in mutations)
        val props = mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 22 }
        assertEquals(listOf(PropertyKind.FontFeatureSettings), props.map { it.property })
        val bytes = (props.single().value as PropertyValue.Bytes).value
        val expected = "tnum".encodeToByteArray() + byteArrayOf(1, 0, 0, 0) +
            "liga".encodeToByteArray() + byteArrayOf(0, 0, 0, 0) +
            "cv01".encodeToByteArray() + byteArrayOf(2, 1, 0, 0)
        assertEquals(expected.toList(), bytes.toList())
        val errors = mutableListOf<String>()
        assertEquals(
            "tnum 1, liga 0, cv01 258",
            dev.darkpyonix.composerust.foundation.fontFeatureSettings(bytes, errors::add),
        )
        assertEquals(emptyList(), errors)
    }

    /**
     * The font features two runs of a text name for themselves, read from the table the
     * Host laid out: tabular figures on the second run, and on the fifth ligatures off and
     * a stylistic set whose value is wider than a byte.
     */
    @Test
    fun fr88_span_font_features_encode_decode_round_trip() {
        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(24, WidgetKind.Text) in mutations)
        val props = mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 24 }
        // The text and its five runs come first, so the runs the table names are runs it has.
        assertEquals(
            listOf(PropertyKind.Text, PropertyKind.Spans, PropertyKind.SpanFontFeatures, PropertyKind.SpanMetrics),
            props.map { it.property },
        )
        val bytes = (props.single { it.property == PropertyKind.SpanFontFeatures }.value as PropertyValue.Bytes).value
        fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        val expected = word(2) +
            word(1) + word(28) + word(1) +
            word(4) + word(36) + word(2) +
            "tnum".encodeToByteArray() + byteArrayOf(1, 0, 0, 0) +
            "liga".encodeToByteArray() + byteArrayOf(0, 0, 0, 0) +
            "ss01".encodeToByteArray() + byteArrayOf(2, 3, 0, 0)
        assertEquals(expected.toList(), bytes.toList())
        val errors = mutableListOf<String>()
        val decoded = dev.darkpyonix.composerust.protocol.SpanFontFeatureRecords.decodeBlob(bytes, errors::add)
        assertEquals(listOf(1, 4), decoded?.keys?.toList())
        assertEquals(
            mapOf(1 to "tnum 1", 4 to "liga 0, ss01 770"),
            dev.darkpyonix.composerust.foundation.spanFontFeatureSettings(bytes, errors::add),
        )
        assertEquals(emptyList(), errors)
    }

    /**
     * The Rust encoder wrote one `MinTouchTarget { size: 44.0 }` on node 13. Found by its
     * kind, because records appended later follow it.
     */
    @Test
    fun fr55_min_touch_target_grows_the_hit_area_only_round_trips() {
        val targets = decodeVector("mutations.bin").filter { mutation ->
            mutation is Mutation.SetModifier && mutation.modifier is ProtocolModifier.MinTouchTarget
        }
        assertEquals(listOf<Mutation>(Mutation.SetModifier(13, 0, ProtocolModifier.MinTouchTarget(44f))), targets)
    }

    /**
     * The Rust encoder wrote one `CornerCurve { smoothing: 0.6 }` on node 8; this side reads
     * the same value. Found by its kind, because records appended later follow it.
     */
    @Test
    fun fr50_corner_curve_round_trips() {
        val curves = decodeVector("mutations.bin").filter { mutation ->
            mutation is Mutation.SetModifier && mutation.modifier is ProtocolModifier.CornerCurve
        }
        assertEquals(listOf<Mutation>(Mutation.SetModifier(8, 9, ProtocolModifier.CornerCurve(0.6f))), curves)
    }

    /**
     * The web's file records: the operation and the release in the batch decode to what the
     * Host wrote, and the two answers encode to the bytes the Host decodes. An operation this
     * side does not know is refused, never guessed at.
     */
    @Test
    fun fr72_web_file_records_round_trip() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(
                Mutation.FileCall(
                    request = 0x8000_0011.toInt(),
                    op = FileOp.Write,
                    create = false,
                    handle = 3,
                    name = "",
                    data = byteArrayOf(0x00, 0xff.toByte(), 0x7f, 0x80.toByte()),
                ),
                Mutation.FileCall(
                    request = 0x8000_0012.toInt(),
                    op = FileOp.Child,
                    create = true,
                    handle = 4,
                    name = "새 문서.txt",
                    data = ByteArray(0),
                ),
            ),
            mutations.filterIsInstance<Mutation.FileCall>(),
        )
        assertEquals(listOf(Mutation.ReleaseFileHandle(3)), mutations.filterIsInstance<Mutation.ReleaseFileHandle>())

        val events = vectorFile("events.bin").readBytes()
        fun encoded(event: HostEvent): ByteArray {
            val out = ByteBuffer.allocate(256)
            val length = Protocol.encodeEvent(event, out)
            return out.array().copyOf(length)
        }
        val answer = encoded(
            HostEvent.IoAnswer(0, 0, 0x8000_0011.toInt(), IoStatus.Ok, byteArrayOf(0x00, 0xff.toByte(), 0x7f, 0x80.toByte())),
        )
        assertEquals(36, answer.size)
        assertEquals(events.copyOfRange(1158, 1158 + 36).toList(), answer.toList())
        val handles = encoded(
            HostEvent.FileHandles(0, 0, 7, FileDialogStatus.Chosen, 1, FileDelivery.Handle, 3, "문서.txt\u0000사진", "fd"),
        )
        assertEquals(71, handles.size)
        assertEquals(events.copyOfRange(1194, 1194 + 71).toList(), handles.toList())

        // An operation outside the four, and a create flag that is neither 0 nor 1.
        for ((at, values) in listOf(8 to listOf(0, 5, 9), 10 to listOf(2, 7))) {
            val bytes = vectorFile("mutations.bin").readBytes()
            val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val recordsLength = view.getInt(4)
            var offset = 12
            var patched = false
            while (offset < recordsLength) {
                val tag = view.getShort(offset).toInt()
                val length = view.getShort(offset + 2).toInt()
                if (tag == 33 && !patched) {
                    for (value in values) {
                        view.putShort(offset + at, value.toShort())
                        val failure = runCatching {
                            Protocol.decode(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)) { }
                        }.exceptionOrNull()
                        assertTrue(failure is ProtocolException, "$value at $at decoded instead of being refused: $failure")
                    }
                    patched = true
                }
                offset += length
            }
            assertTrue(patched, "the vector carries a file operation")
        }
    }

    @Test
    fun fr10_every_modifier_variant_in_the_vector_round_trips() {
        val modifiers = decodeVector("mutations.bin")
            .filterIsInstance<Mutation.SetModifier>()
            .map { it.modifier }
        assertEquals(
            listOf(
                ProtocolModifier.Empty,
                ProtocolModifier.Padding(16f),
                ProtocolModifier.FillMaxWidth,
                ProtocolModifier.FillMaxHeight,
                ProtocolModifier.Width(120f),
                ProtocolModifier.Height(48f),
                ProtocolModifier.Size(20f, 30f),
                ProtocolModifier.Background(Paint.Literal(0xFF112233.toInt())),
                ProtocolModifier.Clickable(42L),
                ProtocolModifier.Background(Paint.Role(ColorRole.Surface)),
                ProtocolModifier.PaddingRole(SpaceRole.Md),
                ProtocolModifier.PaddingEach(1f, 2f, 3f, 4f),
                ProtocolModifier.Weight(0.5f),
                ProtocolModifier.Shape(4f, 8f, 12f, 16f),
                ProtocolModifier.ShapeRole(ShapeRole.Large),
                ProtocolModifier.Border(2f, Paint.Role(ColorRole.Outline)),
                ProtocolModifier.Elevation(6f),
                ProtocolModifier.ObserveSize(9, false),
                ProtocolModifier.ObserveSize(9, true),
                ProtocolModifier.Offset(12.5f, -4f),
                ProtocolModifier.RequiredSize(320f, 180f),
                ProtocolModifier.BorderEach(
                    1f, 2f, 3f, 4f,
                    Paint.Literal(0xFF112233.toInt()),
                    Paint.Role(ColorRole.Outline),
                    Paint.Literal(0x80445566.toInt()),
                    Paint.Role(ColorRole.Primary),
                ),
                ProtocolModifier.CornerEach(4f, 8f, 12f, 16f),
                ProtocolModifier.Shadow(0f, 2f, 6f, -1f, Paint.Literal(0x40000000)),
                ProtocolModifier.Clip(true),
                ProtocolModifier.Alpha(0.5f),
                ProtocolModifier.Transform(0.75f, 0.5f, -0.25f, 1.25f, 12f, -6f, 0.5f, 0.25f),
                ProtocolModifier.MatchParentSize,
                ProtocolModifier.Overlay(Paint.Literal(0x1F000000)),
                ProtocolModifier.MinTouchTarget(44f),
                ProtocolModifier.CornerCurve(0.6f),
                ProtocolModifier.Backdrop(20f, 1.8f, Paint.Literal(0x66FFFFFF)),
                ProtocolModifier.Mask(brush = 9, flags = 515, sizeWidth = 64f, sizeHeight = 32f, posX = 4f, posY = 2f),
                ProtocolModifier.SizeMotion(
                    role = MotionRole.Emphasized,
                    durationMs = 240f,
                    timing = 2,
                    flags = 1,
                    curveA = 0.2f,
                    curveB = 0.1f,
                    curveC = 0.4f,
                    curveD = 1.5f,
                ),
            ),
            modifiers,
        )
    }

    /**
     * The HTML elements in the vector: the box that places its children where the Host put
     * them, and its seven modifiers, two of which are longer than the 28 bytes every older
     * modifier record has. Both decoders have to agree on the length each tag fixes.
     */
    @Test
    fun fr42_the_html_element_records_in_the_vector_decode_to_the_same_values() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            Mutation.Create(8, WidgetKind.AbsoluteBox),
            mutations.filterIsInstance<Mutation.Create>().single { it.nodeId == 8 },
        )
        val onBox = mutations.filterIsInstance<Mutation.SetModifier>().filter { it.nodeId == 8 }
        assertEquals((0..9).toList(), onBox.map { it.index })

        // The record lengths, read from the bytes rather than from the decoder: 28 for a
        // value of two words, 36 for the shadow's three and 60 for the border's six.
        val bytes = ByteBuffer.wrap(vectorFile("mutations.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val recordsLength = bytes.getInt(4)
        val lengths = mutableMapOf<Int, Int>()
        var offset = 12
        while (offset < recordsLength) {
            val tag = bytes.getShort(offset).toInt()
            val length = bytes.getShort(offset + 2).toInt()
            if (tag == 3 && bytes.getInt(offset + 4) == 8) {
                lengths[bytes.getShort(offset + 10).toInt()] = length
            }
            offset += length
        }
        assertEquals(
            mapOf(19 to 28, 20 to 28, 21 to 60, 22 to 28, 23 to 36, 24 to 28, 25 to 28, 26 to 44, 31 to 28, 35 to 28),
            lengths,
        )
    }

    /**
     * A modifier record whose length is not the one its tag fixes is refused, whichever way
     * it is wrong: a border cut down to 28 bytes, and a padding grown to 36.
     */
    @Test
    fun fr42_a_modifier_record_of_the_wrong_length_is_a_protocol_error() {
        for ((modifierTag, length) in listOf(21 to 28, 23 to 28, 1 to 36)) {
            val batch = ByteBuffer.allocate(12 + length).order(ByteOrder.LITTLE_ENDIAN)
            batch.putShort(0).putShort(12).putInt(12 + length).putInt(1)
            batch.putShort(3).putShort(length.toShort()).putInt(1).putShort(0).putShort(modifierTag.toShort())
            batch.position(0)
            val failure = runCatching { Protocol.decode(batch) { } }.exceptionOrNull()
            assertTrue(
                failure is dev.darkpyonix.composerust.protocol.ProtocolException,
                "a $length byte record for modifier $modifierTag decoded instead of being refused: $failure",
            )
        }
    }

    /**
     * The animations in the vector: one per property, a transform for each function kind
     * and one of three functions, and a control record, read from the bytes the Host wrote.
     */
    @Test
    fun fr41_the_animation_records_in_the_vector_decode_to_the_same_values() {
        val mutations = decodeVector("mutations.bin")
        val animations = mutations.filterIsInstance<Mutation.StartAnimation>().map { it.animation }
        assertEquals(12, animations.size)
        // The border colour came after every record that was there before it, and a spring
        // and a 3D matrix after that.
        val border = animations[animations.size - 3]
        assertEquals(dev.darkpyonix.composerust.protocol.AnimatedProperty.BorderColor, border.property)
        assertEquals(
            dev.darkpyonix.composerust.protocol.KeyframeValue.PaintValue(
                dev.darkpyonix.composerust.protocol.Paint.Literal(0xFF336699.toInt()),
            ),
            border.keyframes.last().value,
        )
        val alpha = animations.first()
        assertEquals(dev.darkpyonix.composerust.protocol.AnimatedProperty.Alpha, alpha.property)
        assertEquals(dev.darkpyonix.composerust.protocol.PlaybackDirection.Alternate, alpha.direction)
        assertEquals(dev.darkpyonix.composerust.protocol.FillMode.Both, alpha.fill)
        assertEquals(-250f, alpha.delayMs)
        assertEquals(2.5f, alpha.iterations)
        assertEquals(2 or 8, alpha.events)
        assertEquals(
            listOf(
                dev.darkpyonix.composerust.protocol.Keyframe(
                    0f,
                    dev.darkpyonix.composerust.protocol.Timing.CubicBezier(0.25f, 0.1f, 0.25f, 1f),
                    true,
                    dev.darkpyonix.composerust.protocol.KeyframeValue.Alpha(0f),
                ),
                dev.darkpyonix.composerust.protocol.Keyframe(
                    0.6f,
                    dev.darkpyonix.composerust.protocol.Timing.Steps(4, dev.darkpyonix.composerust.protocol.StepPosition.JumpBoth),
                    false,
                    dev.darkpyonix.composerust.protocol.KeyframeValue.Alpha(1f),
                ),
                dev.darkpyonix.composerust.protocol.Keyframe(
                    1f,
                    dev.darkpyonix.composerust.protocol.Timing.Linear,
                    false,
                    dev.darkpyonix.composerust.protocol.KeyframeValue.Alpha(1f),
                ),
            ),
            alpha.keyframes,
        )
        val kinds = animations.drop(3).take(6).map { animation ->
            (animation.keyframes.last().value as dev.darkpyonix.composerust.protocol.KeyframeValue.Transform)
                .functions.map { it.kind }
        }
        assertEquals(
            listOf(
                listOf(dev.darkpyonix.composerust.protocol.TransformFunctionKind.Translate),
                listOf(dev.darkpyonix.composerust.protocol.TransformFunctionKind.Rotate),
                listOf(dev.darkpyonix.composerust.protocol.TransformFunctionKind.Scale),
                listOf(dev.darkpyonix.composerust.protocol.TransformFunctionKind.Skew),
                listOf(dev.darkpyonix.composerust.protocol.TransformFunctionKind.Matrix),
                listOf(
                    dev.darkpyonix.composerust.protocol.TransformFunctionKind.Rotate,
                    dev.darkpyonix.composerust.protocol.TransformFunctionKind.Translate,
                    dev.darkpyonix.composerust.protocol.TransformFunctionKind.Scale,
                ),
            ),
            kinds,
        )
        assertEquals(
            Mutation.ControlAnimation(
                8, 1,
                dev.darkpyonix.composerust.protocol.AnimatedProperty.Alpha, 0,
                dev.darkpyonix.composerust.protocol.AnimationControl.Pause, 1_500_000_000L,
            ),
            mutations.filterIsInstance<Mutation.ControlAnimation>().single(),
        )
    }

    /**
     * The spring segment the vector carries: timing kind 4 with its stiffness and damping
     * ratio, read from the bytes the Host wrote, after every older record.
     */
    @Test
    fun fr41_spring_timing_round_trips() {
        val animations = decodeVector("mutations.bin").filterIsInstance<Mutation.StartAnimation>().map { it.animation }
        val spring = animations[animations.size - 2]
        assertEquals(dev.darkpyonix.composerust.protocol.AnimatedProperty.Alpha, spring.property)
        assertEquals(11, spring.animationId)
        assertEquals(364f, spring.durationMs)
        assertEquals(
            listOf(
                dev.darkpyonix.composerust.protocol.Keyframe(
                    0f,
                    dev.darkpyonix.composerust.protocol.Timing.Spring(1500f, 0.5f),
                    false,
                    dev.darkpyonix.composerust.protocol.KeyframeValue.Alpha(0f),
                ),
                dev.darkpyonix.composerust.protocol.Keyframe(
                    1f,
                    dev.darkpyonix.composerust.protocol.Timing.Linear,
                    false,
                    dev.darkpyonix.composerust.protocol.KeyframeValue.Alpha(1f),
                ),
            ),
            spring.keyframes,
        )
    }

    /**
     * The 3D matrix animation the vector ends its animations with: property 6, no origin of
     * its own, and sixteen column-major values in each keyframe, read from the Host's bytes.
     */
    @Test
    fun fr41_2_1_transform3d_animation_round_trips() {
        val animations = decodeVector("mutations.bin").filterIsInstance<Mutation.StartAnimation>().map { it.animation }
        val matrix = animations.last()
        assertEquals(dev.darkpyonix.composerust.protocol.AnimatedProperty.Transform3D, matrix.property)
        assertEquals(12, matrix.animationId)
        assertEquals(0f, matrix.originX)
        assertEquals(0f, matrix.originY)
        assertEquals(null, matrix.interpolation)
        assertEquals(
            dev.darkpyonix.composerust.protocol.KeyframeValue.Matrix3D(
                floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f),
            ),
            matrix.keyframes.first().value,
        )
        assertEquals(
            dev.darkpyonix.composerust.protocol.KeyframeValue.Matrix3D(
                floatArrayOf(0.75f, 0f, -0.5f, 0.00125f, 0f, 1f, 0f, 0f, 0.5f, 0f, 0.75f, -0.0025f, 12f, -6f, 3f, 1f),
            ),
            matrix.keyframes.last().value,
        )
    }

    /** Where each `StartAnimation` record in the mutation vector starts, in order. */
    private fun animationRecordOffsets(batch: ByteArray): List<Int> {
        val view = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)
        val recordsLength = view.getInt(4)
        val offsets = mutableListOf<Int>()
        var offset = 12
        while (offset < recordsLength) {
            if (view.getShort(offset).toInt() == 18) offsets += offset
            offset += view.getShort(offset + 2).toInt()
        }
        return offsets
    }

    private fun assertRefused(batch: ByteArray, what: String, patch: (ByteBuffer) -> Unit) {
        val bad = batch.copyOf()
        patch(ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN))
        val failure = runCatching {
            Protocol.decode(ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN)) { }
        }.exceptionOrNull()
        assertTrue(failure is ProtocolException, "$what was read, got $failure")
    }

    /**
     * The vector's spring with a stiffness or damping ratio that is not a finite positive
     * number, or with anything in the numbers and the step position it does not use, is
     * refused the way the Host refuses it.
     */
    @Test
    fun fr41_spring_with_invalid_parameters_is_a_protocol_error() {
        val batch = vectorFile("mutations.bin").readBytes()
        val spring = animationRecordOffsets(batch).let { it[it.size - 2] }
        val keyframe = spring + 52
        assertEquals(4, batch[keyframe + 4].toInt(), "the vector's spring is timing kind 4")
        for (stiffness in listOf(0f, -1500f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertRefused(batch, "stiffness $stiffness") { it.putFloat(keyframe + 8, stiffness) }
        }
        for (damping in listOf(0f, -0.5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertRefused(batch, "damping ratio $damping") { it.putFloat(keyframe + 12, damping) }
        }
        assertRefused(batch, "a third number") { it.putFloat(keyframe + 16, 0.5f) }
        assertRefused(batch, "a fourth number") { it.putFloat(keyframe + 20, 0.5f) }
        assertRefused(batch, "a step position") { it.put(keyframe + 5, 2.toByte()) }
    }

    /**
     * The vector's 3D matrix animation with a value that is not a number, or with an origin
     * of its own, is refused the way the Host refuses it.
     */
    @Test
    fun fr41_2_1_a_transform3d_record_that_cannot_be_played_is_a_protocol_error() {
        val batch = vectorFile("mutations.bin").readBytes()
        val matrix = animationRecordOffsets(batch).last()
        assertEquals(6, batch[matrix + 12].toInt(), "the vector's last animation is property 6")
        // The second keyframe's value: after the head, one 88 byte keyframe and a keyframe head.
        val value = matrix + 52 + 88 + 24
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            for (cell in listOf(0, 3, 11, 15)) {
                assertRefused(batch, "$bad in cell $cell") { it.putFloat(value + 4 * cell, bad) }
            }
        }
        assertRefused(batch, "an origin x") { it.putFloat(matrix + 40, 0.5f) }
        assertRefused(batch, "an origin y") { it.putFloat(matrix + 44, 0.5f) }
    }

    /** The animation event and the motion setting encode to the bytes the Host decodes. */
    @Test
    fun fr41_the_animation_events_encode_to_the_vector_bytes() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(64)
        val length = Protocol.encodeEvent(
            HostEvent.AnimationEvent(
                nodeId = 8,
                handlerId = 0,
                animationId = 7,
                kind = dev.darkpyonix.composerust.protocol.AnimationEventKind.End,
                property = dev.darkpyonix.composerust.protocol.AnimatedProperty.Transform,
                slot = 2,
                iteration = 3,
                elapsedMs = 3000f,
                timeNanos = 123_456_789_012L,
            ),
            out,
        )
        assertEquals(40, length)
        assertEquals(bytes.copyOfRange(515, 555).toList(), out.array().copyOf(length).toList())
        val motion = ByteBuffer.allocate(32)
        val motionLength = Protocol.encodeEvent(
            HostEvent.ReducedMotionChanged(0, 0, dev.darkpyonix.composerust.protocol.ReducedMotion.On),
            motion,
        )
        assertEquals(20, motionLength)
        assertEquals(bytes.copyOfRange(555, 575).toList(), motion.array().copyOf(motionLength).toList())
    }

    /**
     * The system appearance report encodes to the 20 bytes the Host decodes: the header,
     * then the scheme as one word, 0 for light and 1 for dark. It is the vector's last record.
     */
    @Test
    fun fr44_color_scheme_event_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(
            HostEvent.ColorSchemeChanged(0, 0, dev.darkpyonix.composerust.protocol.SystemColorScheme.Dark),
            out,
        )
        assertEquals(20, length)
        assertEquals(bytes.copyOfRange(1691, 1711).toList(), out.array().copyOf(length).toList())
        assertEquals(1787 + 20 + 32 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
        val light = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(
            20,
            Protocol.encodeEvent(
                HostEvent.ColorSchemeChanged(0, 0, dev.darkpyonix.composerust.protocol.SystemColorScheme.Light),
                light,
            ),
        )
        assertEquals(52, light.getShort(0).toInt())
        assertEquals(0, light.getInt(16))
        assertEquals(1, out.getInt(16))
    }

    /**
     * The density report encodes to the 20 bytes the Host decodes: the header, then the
     * scale as one `f32`. It is the vector's last record, under event tag 53.
     */
    @Test
    fun fr43_density_event_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.DensityChanged(0, 0, 2f), out)
        assertEquals(20, length)
        assertEquals(1787 + 20 + 32 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
        assertEquals(bytes.copyOfRange(1787, 1807).toList(), out.array().copyOf(length).toList())
        assertEquals(53, out.getShort(0).toInt())
        assertEquals(20, out.getShort(2).toInt())
        assertEquals(0, out.getInt(4))
        assertEquals(0L, out.getLong(8))
        assertEquals(2f, out.getFloat(16))
        val window = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(20, Protocol.encodeEvent(HostEvent.DensityChanged(20, 0, 1.25f), window))
        assertEquals(20, window.getInt(4))
        assertEquals(1.25f, window.getFloat(16))
    }

    /**
     * A `LazyAsset` font candidate decodes as it was written, kind 4 with its id, and the
     * request for its bytes encodes to the 20 bytes the Host decodes: the header, then the
     * id. It is the vector's last record, under event tag 71.
     */
    @Test
    fun fr10_lazy_asset_font_ref_round_trips() {
        val list = listOf(
            dev.darkpyonix.composerust.protocol.FontRef.Asset(3),
            dev.darkpyonix.composerust.protocol.FontRef.LazyAsset(9),
        )
        val blob = fontBlob(list)
        assertEquals(4, ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN).getInt(16), "the second record's kind")
        assertEquals(list, dev.darkpyonix.composerust.protocol.FontRefRecords.decodeBlob(blob))

        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.AssetWanted(0, 0L, 42), out)
        assertEquals(20, length)
        assertEquals(1787 + 20 + 32 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
        // After the two rich text events, and before the back request.
        assertEquals(bytes.copyOfRange(2070, 2090).toList(), out.array().copyOf(length).toList())
        assertEquals(71, out.getShort(0).toInt())
        assertEquals(20, out.getShort(2).toInt())
        assertEquals(0, out.getInt(4))
        assertEquals(0L, out.getLong(8))
        assertEquals(42, out.getInt(16))
    }

    /** The pointer event encodes to the 72 bytes the Host decodes. */
    @Test
    fun fr46_the_pointer_event_encodes_to_the_vector_bytes() {
        val bytes = vectorFile("events.bin").readBytes()
        val out = ByteBuffer.allocate(96)
        val length = Protocol.encodeEvent(
            HostEvent.Pointer(
                nodeId = 13,
                handlerId = 23,
                kind = dev.darkpyonix.composerust.protocol.PointerKind.Down,
                pointerId = 1,
                pointerType = dev.darkpyonix.composerust.protocol.PointerType.Mouse,
                x = 12.5f,
                y = -3f,
                buttons = 9,
                button = 8,
                modifiers = 5,
                clickCount = 2,
                deltaX = 0f,
                deltaY = 0f,
                deltaMode = dev.darkpyonix.composerust.protocol.WheelDeltaMode.Pixel,
                timestampNanos = 987_654_321_000L,
            ),
            out,
        )
        assertEquals(72, length)
        assertEquals(bytes.copyOfRange(575, 647).toList(), out.array().copyOf(length).toList())
    }

    /** The theme record carries the palette behind it, and both sides read the same entries. */
    @Test
    fun fr14_10_the_theme_in_the_vector_carries_its_palette() {
        val theme = decodeVector("mutations.bin").filterIsInstance<Mutation.SetTheme>().single().theme
        assertEquals(
            listOf(
                PaletteEntry(ColorRole.Primary, dark = false, argb = 0xFFE8590C.toInt()),
                PaletteEntry(ColorRole.Primary, dark = true, argb = 0xFFFF8A4C.toInt()),
                PaletteEntry(ColorRole.SyntaxKeyword, dark = false, argb = 0x80112233.toInt()),
            ),
            theme.palette,
        )
        assertEquals(emptyList(), theme.paletteProblems)
    }

    /** The text runs in the vector are 36 byte records with a colour and a background each. */
    @Test
    fun fr26_the_runs_in_the_vector_decode_to_the_same_values() {
        val runs = decodeVector("mutations.bin")
            .filterIsInstance<Mutation.SetProp>()
            .single { it.property == PropertyKind.Spans && it.nodeId == 2 }
            .value as PropertyValue.Bytes
        val records = SpanRecords.decode(runs.value)
        assertEquals(
            listOf(
                TextSpanRecord(
                    start = 0,
                    length = 4,
                    typeRole = null,
                    color = Paint.Role(ColorRole.SyntaxKeyword),
                    background = Paint.Role(ColorRole.DiffAddedEmphasis),
                    bold = true,
                    italic = false,
                    underline = false,
                    strikethrough = false,
                    handlerId = 0L,
                ),
                TextSpanRecord(
                    start = 5,
                    length = 2,
                    typeRole = null,
                    color = null,
                    background = Paint.Literal(0xFF445566.toInt()),
                    bold = false,
                    italic = false,
                    underline = false,
                    strikethrough = false,
                    handlerId = 0L,
                ),
            ),
            records,
        )
    }

    /** A split pane's one property of its own crosses as the boolean it is. */
    @Test
    fun fr15_2_12_collapsible_in_the_vector_decodes_to_the_same_value() {
        val collapsible = decodeVector("mutations.bin")
            .filterIsInstance<Mutation.SetProp>()
            .single { it.property == PropertyKind.Collapsible }
        assertEquals(Mutation.SetProp(2, PropertyKind.Collapsible, PropertyValue.Bool(true)), collapsible)
    }

    /**
     * The code editor in the vector: the edit record, and the decoration and colour run
     * records inside its two blobs, read at the offsets the Rust schema gives them.
     */
    @Test
    fun fr38_the_code_editor_records_in_the_vector_decode_to_the_same_values() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(Mutation.EditCode(12, 7, 0, 1, 8, 1, 8, "mut ")),
            mutations.filterIsInstance<Mutation.EditCode>(),
        )
        val props = mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 12 }
        assertEquals(WidgetKind.CodeEditor, mutations.filterIsInstance<Mutation.Create>().single { it.nodeId == 12 }.widget)
        val errors = mutableListOf<String>()
        val decorations = CodeEditorRecords.decodeDecorations(
            (props.single { it.property == PropertyKind.Decorations }.value as PropertyValue.Bytes).value,
            errors::add,
        )
        assertEquals(
            listOf(
                DecorationRecord(0, DecorationKind.Underline, Severity.Warning, ColorRole.Error, 1, 8, 1, 9, 0L, ""),
                DecorationRecord(0, DecorationKind.CodeLens, null, null, 0, 0, 0, 0, 41L, "Run"),
                DecorationRecord(0, DecorationKind.HoverAnchor, null, null, 0, 3, 0, 7, 42L, ""),
                DecorationRecord(0, DecorationKind.GhostText, null, null, 2, 1, 2, 1, 43L, " // end"),
                DecorationRecord(0, DecorationKind.LineBackground, null, ColorRole.DiffAdded, 1, 0, 2, 0, 0L, ""),
                DecorationRecord(0, DecorationKind.RangeBackground, null, ColorRole.DiffAdded, 1, 8, 1, 9, 0L, ""),
                DecorationRecord(0, DecorationKind.AfterLine, null, ColorRole.OnSurfaceVariant, 1, 0, 1, 0, 0L, "You, 2 days ago"),
            ),
            decorations,
        )
        val spans = CodeEditorRecords.decodeSyntaxSpans(
            (props.single { it.property == PropertyKind.SyntaxSpans }.value as PropertyValue.Bytes).value,
            errors::add,
        )
        assertEquals(
            listOf(
                SyntaxSpanRecord(0, 0, 0, 0, 2, Paint.Role(ColorRole.Primary), 0),
                SyntaxSpanRecord(0, 1, 12, 1, 16, Paint.Role(ColorRole.Tertiary), 0),
            ),
            spans,
        )
        assertEquals(emptyList<String>(), errors)
    }

    /** The five code editor events encode here to the bytes the Rust Host decodes. */
    @Test
    fun fr38_the_code_editor_events_encode_to_the_vector_bytes() {
        val bytes = vectorFile("events.bin").readBytes()
        fun encoded(event: HostEvent): ByteArray {
            val buffer = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
            val length = Protocol.encodeEvent(event, buffer)
            return buffer.array().copyOf(length)
        }
        val expected = listOf(
            323 to HostEvent.CodeChanged(12, 18L, 1, 1, 8, 1, 8, "mut "),
            371 to HostEvent.CodeEditRejected(12, 19L, 7, 0, 2, 1, 8, 1, 9),
            415 to HostEvent.CodeHovered(12, 20L, 42L, 0, 4, HoverPhase.Rest, 4, 312.5f, 96.25f),
            467 to HostEvent.CodeSaveRequested(12, 21L, 2),
            491 to HostEvent.DecorationActivated(12, 22L, 41L),
            647 to HostEvent.SelectionChanged(12, 23L, 2, 1, 12, 0, 3),
            683 to HostEvent.VisibleRangeChanged(12, 24L, 2, 0, 3),
            711 to HostEvent.EditorFocusChanged(12, 25L, true),
            735 to HostEvent.FoldChanged(12, 26L, 0, true),
            759 to HostEvent.CompositionChanged(12, 27L, true),
            // The row height and the scroll offset, after everything that was here before.
            1419 to HostEvent.CodeMetrics(12, 28L, 40.0),
            1443 to HostEvent.CodeScrolled(12, 29L, 1234.5),
            // Where the caret is drawn and the answer to the position query, after them.
            1491 to HostEvent.CaretRect(12, 30L, 1, 8, 120.5f, 64.25f, 2f, 20f),
            1531 to HostEvent.PositionRect(12, 0L, 17, true, 88.75f, 64.25f, 2f, 20f),
            // A Cmd-click over the second line, with the place in the text under it.
            1571 to HostEvent.CodePointer(
                12, 31L, dev.darkpyonix.composerust.protocol.PointerKind.Down, 1,
                dev.darkpyonix.composerust.protocol.PointerType.Mouse, 96.5f, 30.25f, 1, 1, 8, 1, 0f, 0f,
                dev.darkpyonix.composerust.protocol.WheelDeltaMode.Pixel, 123_456_789_000L, 1, 13,
            ),
            // What became of the grouped edit in the mutation vector: both edits went in.
            1655 to HostEvent.CodeEditGroupResult(
                12, 32L, 8, dev.darkpyonix.composerust.protocol.EditGroupStatus.Applied, 1, 3, 2,
            ),
            // Every selection of the editor, a caret last and a selection made backwards in
            // the middle, the four numbers of each behind the record.
            1711 to HostEvent.SelectionsChanged(12, 33L, 4, intArrayOf(0, 3, 0, 7, 1, 12, 1, 8, 2, 0, 2, 0)),
        )
        for ((offset, event) in expected) {
            val wire = encoded(event)
            assertTrue(
                wire.contentEquals(bytes.copyOfRange(offset, offset + wire.size)),
                "$event at $offset",
            )
        }
        // The platform view events follow the density report, two records of 32 and 24 bytes.
        assertEquals(1787 + 20 + 32 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
    }

    /**
     * A node's size motion settling encodes here to the bytes the Rust Host decodes: the
     * header, then the settled width and height as `f32` in dp. The handler property it
     * is sent for reads back from its tag.
     */
    @Test
    fun fr24_motion_finished_round_trips() {
        val bytes = vectorFile("events.bin").readBytes()
        val buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val length = Protocol.encodeEvent(HostEvent.MotionFinished(14, 30L, 240.5f, 0f), buffer)
        assertEquals(24, length)
        assertTrue(buffer.array().copyOf(length).contentEquals(bytes.copyOfRange(1467, 1491)))
        assertEquals(1787 + 20 + 32 + 24 + 36 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)

        // A SetProp of the handler, written by hand: the record header, the node, the
        // property tag 193 and an integer value holding the handler id.
        val record = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        record.putShort(2) // SetProp, 24 bytes with its header
        record.putShort(24)
        record.putInt(14)
        record.putShort(193)
        record.putShort(3) // an integer value
        record.putLong(30L)
        record.putInt(0)
        val envelope = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        envelope.putShort(0)
        envelope.putShort(12)
        envelope.putInt(36) // the records end 36 bytes in, the envelope included
        envelope.putInt(1)
        envelope.put(record.array())
        val decoded = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(envelope.array()).order(ByteOrder.LITTLE_ENDIAN), decoded::add)
        assertEquals(
            listOf<Mutation>(Mutation.SetProp(14, PropertyKind.OnMotionFinished, PropertyValue.Integer(30L))),
            decoded,
        )
    }

    /**
     * The code editor's later additions in the vector: the three commands, and the fold and
     * gutter records inside their blobs, read at the offsets the Rust schema gives them.
     */
    @Test
    fun fr38_the_editor_selection_fold_and_gutter_records_decode_to_the_same_values() {
        val mutations = decodeVector("mutations.bin")
        assertEquals(
            listOf(Mutation.SetSelection(12, 0, 1, 12, 0, 3)),
            mutations.filterIsInstance<Mutation.SetSelection>(),
        )
        assertEquals(
            listOf(Mutation.RevealRange(12, 1, 1, 12, 1, 16, RevealAlign.Center)),
            mutations.filterIsInstance<Mutation.RevealRange>(),
        )
        assertEquals(
            listOf(Mutation.SetFolded(12, 0, true)),
            mutations.filterIsInstance<Mutation.SetFolded>(),
        )
        assertEquals(
            listOf(Mutation.QueryPositionRect(12, 17, 1, 8)),
            mutations.filterIsInstance<Mutation.QueryPositionRect>(),
        )
        assertEquals(
            listOf(Mutation.SetScrollOffset(12, 1234.5)),
            mutations.filterIsInstance<Mutation.SetScrollOffset>(),
        )
        val props = mutations.filterIsInstance<Mutation.SetProp>().filter { it.nodeId == 12 }
        val errors = mutableListOf<String>()
        // The grouped edit: its head, then its two edits back to front as the Rust side
        // listed them, the emoji replaced by another surrogate pair.
        val group = mutations.filterIsInstance<Mutation.EditCodeGroup>().single()
        assertEquals(listOf(12, 8, 1), listOf(group.nodeId, group.requestId, group.baseVersion))
        assertEquals(null, group.malformed)
        assertEquals(
            listOf(
                dev.darkpyonix.composerust.protocol.CodeEditRecord(1, 17, 1, 19, "\uD83C\uDF89"),
                dev.darkpyonix.composerust.protocol.CodeEditRecord(0, 0, 0, 2, "pub fn"),
            ),
            CodeEditorRecords.decodeEditGroup(group.edits, errors::add),
        )
        assertEquals(
            PropertyValue.Integer(32L),
            props.single { it.property == PropertyKind.OnEditGroupResult }.value,
        )
        // Three selections, the second made backwards.
        val selections = mutations.filterIsInstance<Mutation.SetSelections>().single()
        assertEquals(listOf(12, 1), listOf(selections.nodeId, selections.baseVersion))
        val words = ByteBuffer.wrap(selections.selections).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(
            listOf(0, 3, 0, 7, 1, 12, 1, 8, 2, 0, 2, 0),
            (0 until selections.selections.size / 4).map { words.getInt(it * 4) },
        )
        // The snippet over the closing brace, every character of it as the Rust side wrote it.
        assertEquals(
            listOf(Mutation.InsertSnippet(12, 3, 2, 0, 2, 1, "} // \${1:name} = \${1:name}, \${2|\uD55C,\uD83D\uDE00|} \\\$5\$0")),
            mutations.filterIsInstance<Mutation.InsertSnippet>(),
        )
        // Word wrap at forty columns or the edge of the view, whichever comes first.
        assertEquals(
            PropertyValue.Integer((dev.darkpyonix.composerust.protocol.WordWrapMode.Bounded.ordinal + 1).toLong() or (40L shl 16)),
            props.single { it.property == PropertyKind.WordWrap }.value,
        )
        // The minimap on the right, and two view zones: the first with text that is not
        // ASCII, the second half a row high.
        assertEquals(
            PropertyValue.Integer((dev.darkpyonix.composerust.protocol.MinimapSide.Right.ordinal + 1).toLong()),
            props.single { it.property == PropertyKind.Minimap }.value,
        )
        assertEquals(
            listOf(
                dev.darkpyonix.composerust.protocol.ViewZoneRecord(0, 2f, "\u2212 2\uC904"),
                dev.darkpyonix.composerust.protocol.ViewZoneRecord(1, 0.5f, ""),
            ),
            CodeEditorRecords.decodeViewZones(
                (props.single { it.property == PropertyKind.ViewZones }.value as PropertyValue.Bytes).value,
                errors::add,
            ),
        )
        assertEquals(
            listOf(FoldRecord(0, 0, 2, false), FoldRecord(0, 1, 3, true)),
            CodeEditorRecords.decodeFolds(
                (props.single { it.property == PropertyKind.Folds }.value as PropertyValue.Bytes).value,
                errors::add,
            ),
        )
        assertEquals(
            listOf(
                GutterDecorationRecord(0, 0, GutterDecorationKind.Dot, null, 51L, 0),
                GutterDecorationRecord(0, 1, GutterDecorationKind.Bar, ColorRole.Tertiary, 0L, 0),
                GutterDecorationRecord(0, 2, GutterDecorationKind.Glyph, null, 52L, 0x1F41B),
            ),
            CodeEditorRecords.decodeGutterDecorations(
                (props.single { it.property == PropertyKind.GutterDecorations }.value as PropertyValue.Bytes).value,
                errors::add,
            ),
        )
        assertEquals(emptyList<String>(), errors)
    }

    /**
     * The rich text records in the vectors: a field that turned `RichText` on, two formatting
     * commands and a document with a selection, then the formatting at a selection and the
     * document back. The text is Korean and the runs are in bytes, so a reader that counts
     * characters, or reads a record at the wrong length, reads other numbers.
     */
    @Test
    fun fr26_1_the_rich_text_records_in_the_vectors_match_the_rust_bytes() {
        val text = "\uC81C\uBAA9\n\uAD75\uAC8C \uBCF4\uD1B5\n\uD56D\uBAA9"
        assertEquals(27, text.toByteArray(Charsets.UTF_8).size)
        val literal = (2L shl 32) or 0xFFCC3300L
        val characters = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN).also { buffer ->
            for ((start, flags, paint) in listOf(Triple(7, 1, 0L), Triple(14, 2, literal), Triple(21, 12, 0L))) {
                buffer.putInt(start).putInt(6).putInt(flags).putLong(paint).putInt(0)
            }
        }.array()
        val paragraphs = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).also { buffer ->
            // Title; then a quoted, indented numbered subheading.
            buffer.putInt(0).putShort(2).putShort(0).putShort(0).putShort(0).putInt(0)
            buffer.putInt(21).putShort(4).putShort(3).putShort(2).putShort(1).putInt(0)
        }.array()

        val mutations = decodeVector("mutations.bin")
        assertTrue(Mutation.Create(26, WidgetKind.TextField) in mutations)
        assertTrue(Mutation.SetProp(26, PropertyKind.RichText, PropertyValue.Bool(true)) in mutations)
        assertTrue(Mutation.SetProp(26, PropertyKind.OnTextFormat, PropertyValue.Integer(34L)) in mutations)
        assertTrue(Mutation.SetProp(26, PropertyKind.OnRichTextChanged, PropertyValue.Integer(35L)) in mutations)
        assertEquals(
            listOf(
                Mutation.FormatText(26, FormatOp.Bold, 2, null),
                Mutation.FormatText(26, FormatOp.Color, 0, Paint.Literal(0xFF3366CC.toInt())),
            ),
            mutations.filterIsInstance<Mutation.FormatText>(),
        )
        assertEquals(
            listOf(Mutation.SetRichText(26, text, characters, paragraphs, 7, 13)),
            mutations.filterIsInstance<Mutation.SetRichText>(),
        )

        val bytes = vectorFile("events.bin").readBytes()
        fun encoded(event: HostEvent): ByteArray {
            val out = ByteBuffer.allocate(256)
            val length = Protocol.encodeEvent(event, out)
            return out.array().copyOf(length)
        }
        // Bold on all of it, italic on part, strikethrough on all; a Heading in a numbered
        // list indented twice and quoted in part; the colour all of it shares.
        val format = encoded(HostEvent.TextFormatAtSelection(26, 34L, 1 or (2 shl 2) or (1 shl 6), 3, 3, 2, 2, literal))
        assertEquals(36, format.size)
        assertEquals(bytes.copyOfRange(1863, 1899).toList(), format.toList())
        val document = encoded(HostEvent.RichTextChanged(26, 35L, text, characters, paragraphs))
        assertEquals(171, document.size)
        assertEquals(bytes.copyOfRange(1899, 1899 + 171).toList(), document.toList())
        assertEquals(1899 + 171 + 20 + 20 + 16 + 44 + 40 + 40 + 40 + 568 + 20 + 47 + 43, bytes.size)
    }

    /**
     * The field's own model reads the vector's `SetRichText` and writes back the same runs
     * and paragraphs, byte for byte, as the `RichTextChanged` the Host reads: what the Host
     * saved comes back from the field as it was.
     */
    @Test
    fun fr26_1_the_field_model_writes_back_the_vector_document_byte_for_byte() {
        val load = decodeVector("mutations.bin").filterIsInstance<Mutation.SetRichText>().single()
        val document = dev.darkpyonix.composerust.foundation.RichTextModel
            .decode(load.text, load.characters, load.paragraphs)
            .getOrThrow()
        val model = dev.darkpyonix.composerust.foundation.RichTextModel()
        model.load(document)
        assertEquals(load.text, model.text)
        assertEquals(load.characters.toList(), model.encodeCharacters().toList())
        assertEquals(load.paragraphs.toList(), model.encodeParagraphs().toList())
    }

    private fun decodeVector(name: String): List<Mutation> {
        val bytes = vectorFile(name).readBytes()
        val mutations = mutableListOf<Mutation>()
        Protocol.decode(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), mutations::add)
        return mutations
    }

    private fun vectorFile(name: String): File {
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            val candidate = File(directory, "compose-rust/tests/vectors/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        error("protocol vector $name not found above ${System.getProperty("user.dir")}")
    }
}
