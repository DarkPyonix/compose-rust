package dev.darkpyonix.composerust.runtime

import dev.darkpyonix.composerust.foundation.leavingOverlays
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import dev.darkpyonix.composerust.foundation.behindModal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.snapshots.MutableSnapshot
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.protocol.ReducedMotion
import dev.darkpyonix.composerust.protocol.SystemColorScheme
import dev.darkpyonix.composerust.ui.node.platformReducedMotionSetting
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import dev.darkpyonix.composerust.design.NavigationPresentation
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.darkpyonix.composerust.foundation.HostMessages
import dev.darkpyonix.composerust.foundation.navigationFor
import dev.darkpyonix.composerust.foundation.pointerBackButton
import dev.darkpyonix.composerust.foundation.recordsBackdrop
import dev.darkpyonix.composerust.foundation.systemChrome
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.WindowSizeClass
import dev.darkpyonix.composerust.ui.platform.FrameRequestSource
import dev.darkpyonix.composerust.ui.platform.FrameRequests
import dev.darkpyonix.composerust.ui.platform.LocalFrameRequests
import dev.darkpyonix.composerust.ui.platform.serveFrameRequests
import androidx.compose.ui.platform.LocalWindowInfo
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import androidx.compose.runtime.SideEffect
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.SlotRole
import dev.darkpyonix.composerust.protocol.WidgetKind
import dev.darkpyonix.composerust.design.CaptionSide
import dev.darkpyonix.composerust.design.LocalDesignTheme
import dev.darkpyonix.composerust.design.LocalReduceTransparency
import dev.darkpyonix.composerust.design.detectHostPlatform
import dev.darkpyonix.composerust.design.platformCaption
import dev.darkpyonix.composerust.design.ResolvedTheme
import dev.darkpyonix.composerust.design.themeFontChains
import dev.darkpyonix.composerust.design.themeFonts
import dev.darkpyonix.composerust.design.themeOf
import dev.darkpyonix.composerust.protocol.MaterialRole
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.NodeTable
import dev.darkpyonix.composerust.ui.node.RenderNode
import dev.darkpyonix.composerust.ui.node.platformFallbackFamilies
import dev.darkpyonix.composerust.ui.node.platformWindowMaterial
import dev.darkpyonix.composerust.ui.node.TableError
import java.lang.InterruptedException
import java.lang.System
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.foundation.isSystemInDarkTheme
import dev.darkpyonix.composerust.design.HostPlatform

/**
 * The press a `WindowDrag(false)` node saw, as pointer id and uptime. Two fields rather than
 * a pair, so marking a press allocates nothing.
 */
internal class WindowDragExclusion {
    var downId: Long = -1L
    var downUptime: Long = -1L
    fun mark(id: Long, uptime: Long) { downId = id; downUptime = uptime }
    fun clear() { downId = -1L; downUptime = -1L }
    fun isMarked(id: Long, uptime: Long): Boolean = downId == id && downUptime == uptime
}
internal val LocalWindowDragExclusion = staticCompositionLocalOf<WindowDragExclusion?> { null }

/**
 * Sends one event to the Host and reports whether the Host consumed it.
 *
 * Consumption is the same model as the web's `preventDefault()` and Compose's
 * `PointerInputChange.consume()`: the handler marks the event, and the boundary returns that
 * mark in `MutationBatch.result`. The Renderer treats a non-zero result as "consumed", so a
 * Host that always returns 0 simply never consumes. It is what lets Enter in a multiline
 * field submit without also inserting a newline.
 */
fun interface EventDispatcher {
    fun dispatch(event: HostEvent): Boolean

    /**
     * Sends one event and hands back the whole of the Host's answer, for an event whose answer
     * is more than consumed or not: a nested scroll step answers with what it took, two
     * `Float`s in the one `Long`. A dispatcher that only knows consumed answers 1 or 0.
     */
    fun dispatchForResult(event: HostEvent): Long = if (dispatch(event)) 1L else 0L

    /**
     * [dispatchForResult] for a `NestedScroll` event given as its fields. A scroll sends one
     * to each subscribed node several times a frame, and the input path allocates nothing, so
     * a dispatcher that can hand the fields on overrides this and builds no event object.
     */
    fun dispatchNestedScroll(
        nodeId: Int,
        handlerId: Long,
        phase: NestedScrollPhase,
        source: NestedScrollSource,
        pointerType: NestedScrollPointer,
        availableX: Float,
        availableY: Float,
        consumedX: Float,
        consumedY: Float,
    ): Long = dispatchForResult(
        HostEvent.NestedScroll(nodeId, handlerId, phase, source, pointerType, availableX, availableY, consumedX, consumedY),
    )
}

/**
 * Owns the interpreted tree and the boundary calls for one Host.
 *
 * The calls are synchronous and on this thread: there is no queue between the two sides, and
 * a batch is consumed inside the call that produced it.
 *
 * Every batch is applied inside a single mutable snapshot, applied once the batch is in, so the
 * intermediate states of a batch are never drawn. The snapshot is taken when the batch's first
 * mutation arrives, so a call the Host answers with nothing opens none.
 */
class ComposeRustHost(private val connection: HostConnection) : EventDispatcher {
    /**
     * The windows that can serve the clipboard and file operations, oldest first. The last one
     * serves (ComposeRustTree); every window of a multi-window application is one.
     */
    internal val clipboardServers = ArrayList<ClipboardServer>()

    val table: NodeTable = NodeTable()

    val roots: List<Int> get() = table.roots

    /**
     * The frame source this Host was started against, and how many requests it had counted
     * just before. The frame loop counts from here rather than from when it began listening.
     */
    internal var startedWith: FrameRequestSource? = null
        private set
    internal var requestsBeforeStart: Long = 0L
        private set

    /**
     * Called once a batch has been applied and its errors reported, on the thread the Host
     * runs on. The window manager of a multi-window application hangs here to open,
     * close and update platform windows from the nodes the batch changed. Null for every
     * other application, which is what keeps a single window's path as it was.
     */
    internal var afterBatch: (() -> Unit)? = null

    fun start() = start(FrameRequests.global)

    internal fun start(frames: FrameRequestSource) {
        startedWith = frames
        requestsBeforeStart = frames.counter.value
        applyTransaction { apply -> connection.init(apply) }
        // After the first batch, so the first thing the Host hears is a press that started
        // the application, if one did, and then what the platform says about permission.
        table.notifications.attach(this)
        table.fileDialogs.attach(this)
        table.clipboardReads.attach(this)
        table.fileCalls.attach(this)
        table.storage.attach(this)
    }

    /** Dispatches synchronously and returns the Host's consumption result. */
    override fun dispatch(event: HostEvent): Boolean = dispatchForResult(event) != 0L

    /** Dispatches synchronously and returns the whole of the Host's result. */
    override fun dispatchForResult(event: HostEvent): Long {
        // A report goes the way the errors found in a batch go, best effort, so a Host that
        // refuses it leaves the report itself to be printed. Sent like any other event, a
        // refused report became a second, empty error: "dispatch_event returned -1", with
        // the missing picture or the font it was about lost. The Rust Host refuses every
        // report, so each picture Android could not decode cost its real message.
        if (event is HostEvent.ProtocolError) {
            report(event)
            return 0L
        }
        // A platform view gives the focus back as its node goes, and that is always said: the
        // Host was told the view has it, and accepts this from a node it has removed.
        val isFocusGivenBack = event is HostEvent.NativeViewFocus && !event.focused
        if (!isFocusGivenBack && isForGoneNode(event.nodeId, event.handlerId)) return 0L
        // A plain local: `applyTransaction` is inlined, so the call below writes it directly
        // rather than through a captured, heap-allocated reference.
        var result = 0L
        applyTransaction { apply -> result = connection.dispatchEvent(event, apply) }
        return result
    }

    override fun dispatchNestedScroll(
        nodeId: Int,
        handlerId: Long,
        phase: NestedScrollPhase,
        source: NestedScrollSource,
        pointerType: NestedScrollPointer,
        availableX: Float,
        availableY: Float,
        consumedX: Float,
        consumedY: Float,
    ): Long {
        if (isForGoneNode(nodeId, handlerId)) return 0L
        var result = 0L
        applyTransaction { apply ->
            result = connection.dispatchNestedScroll(
                nodeId, handlerId, phase, source, pointerType,
                availableX, availableY, consumedX, consumedY, apply,
            )
        }
        return result
    }

    /**
     * Whether an event is for a handler of a node the Host has removed.
     *
     * A batch takes a node out at once, and what is on screen for it goes with the next
     * composition. In between it can still lose the focus, see a key or a pointer go up, or
     * be pressed. Its handler went with the node, so the Host refuses such an event, and the
     * refusal was printed as an error of an application that did nothing wrong. An event with
     * no handler is an answer the Host asked for by other means, and is always sent.
     */
    private fun isForGoneNode(nodeId: Int, handlerId: Long): Boolean =
        handlerId != 0L && nodeId != NodeTable.ROOT_ID && !table.holds(nodeId)

    /**
     * Throws the interpreted tree away and asks the Host for the whole of it again.
     *
     * For a Renderer that cannot keep its node table across whatever just happened to it.
     * It costs the application's state, because the Host keeps no shadow of the tree it
     * has already sent and answers by building the application from nothing, so a Renderer
     * that can keep its table should keep it instead. The Android host does.
     */
    fun resync() {
        table.clear()
        applyTransaction { apply ->
            connection.dispatchEvent(
                HostEvent.Resync(nodeId = NodeTable.ROOT_ID, handlerId = 0),
                apply,
            )
        }
    }

    /** Called once per frame after a Host worker asked for one. */
    fun renderFrame(frameTimeNanos: Long) {
        // What the notification centre heard since the last frame goes first. A press or an
        // answer from the platform asks for a frame for exactly this, because the frame is
        // where the UI thread, and so the Host, can be reached from any other thread.
        table.notifications.drain()
        table.fileDialogs.drain()
        table.clipboardReads.drain()
        table.fileCalls.drain()
        table.storage.drain()
        // A power mode a platform heard about on another thread, which asked for this frame
        // so it is told on the Host's thread.
        powerModeChanges?.invoke()?.let(::reportPowerMode)
        // Fonts the last frame found letters for and has no bytes of. Asked here and not
        // where the letter was found, inside a composition or a measure call, because the
        // Host answers each with a batch that registers the font. The text set in it is
        // composed again when it arrives.
        table.assets.drainWanted(askForAsset)
        applyTransaction { apply -> connection.renderFrame(frameTimeNanos, apply) }
    }

    /**
     * Plays one frame of the animations the Host handed over, and hands the Host the events
     * they asked for. Called inside a frame, on the thread the Host was started on.
     */
    internal fun tickAnimations(frameTimeNanos: Long, theme: dev.darkpyonix.composerust.design.ResolvedTheme) {
        table.animations.tick(frameTimeNanos, theme, dispatchEach)
    }

    /** The last system appearance told to the Host, or null before the first report. */
    private var reportedScheme: SystemColorScheme? = null

    /**
     * Tells the Host whether the system appearance is dark, the first time and then only
     * when it changes.
     *
     * The value is kept here, on the Host, rather than in a window's composition: every
     * window of an application reads the same system setting, and each one reporting it
     * would tell the Host the same thing once per window. Kept per window, it would also
     * be told again whenever a window's content was composed afresh.
     */
    internal fun reportSystemScheme(dark: Boolean) {
        val scheme = if (dark) SystemColorScheme.Dark else SystemColorScheme.Light
        if (reportedScheme == scheme) return
        reportedScheme = scheme
        dispatch(HostEvent.ColorSchemeChanged(nodeId = 0, handlerId = 0, scheme = scheme))
    }

    /**
     * Where a platform that hears of a power mode change on another thread leaves it: read
     * at the start of each frame, on the Host's thread, and null when nothing is waiting.
     * The platform asks for a frame when it leaves one. Platforms that hear on the Host's
     * thread call [reportPowerMode] directly and leave this unset.
     */
    var powerModeChanges: (() -> PowerMode?)? = null

    /** The last power mode told to the Host, or null before the first report. */
    private var reportedPowerMode: PowerMode? = null

    /**
     * Tells the Host whether the platform is saving power, the first time and then only when
     * it changes. Each platform calls it once before the first frame, with `Unknown` where it
     * has no such setting to read, and again from the platform's own change notification.
     *
     * The renderer slows nothing down on its own account: what to defer is the
     * application's choice, made on the Host.
     */
    fun reportPowerMode(mode: PowerMode) {
        if (reportedPowerMode == mode) return
        reportedPowerMode = mode
        dispatch(HostEvent.PowerModeChanged(nodeId = 0, handlerId = 0, mode = mode))
    }

    /** Whether the Host was last told the UI is running. It starts running. */
    private var lifecycleRunning = true

    /**
     * Tells the Host the UI stopped (`running = false`) or came back, only when that changes.
     *
     * Stopped means drawing really stops: Android's `onStop`, iOS entering the background, a
     * web page being hidden. Being inactive while still visible is not a stop. The Host
     * starts out running, so a platform that starts in the foreground says nothing.
     */
    fun reportLifecycle(running: Boolean) {
        if (lifecycleRunning == running) return
        lifecycleRunning = running
        dispatch(
            if (running) {
                HostEvent.LifecycleStart(nodeId = 0, handlerId = 0)
            } else {
                HostEvent.LifecycleStop(nodeId = 0, handlerId = 0)
            },
        )
    }

    fun shutdown() {
        table.notifications.shutdown()
        table.fileDialogs.shutdown()
        table.clipboardReads.shutdown()
        table.fileCalls.shutdown()
        table.storage.shutdown()
        connection.shutdown()
        globalWrites.dispose()
    }

    /**
     * What one batch collects until it is over: the snapshot its mutations go into, once the
     * first arrives, and the errors and editor events to hand the Host after it.
     *
     * Kept and reused rather than made per call, because every event and every frame is a
     * batch and steady state allocates nothing. One per depth: the Host is handed the errors
     * and editor events after the batch, and each of those calls can be a batch of its own
     * (an editor event always is; a report may be answered with another dispatch). The
     * nested batch takes the next slot, so it never clears or adds to the list the outer one
     * is still walking.
     */
    private class Transaction {
        var snapshot: MutableSnapshot? = null
        val errors = ArrayList<TableError>()
        val events = ArrayList<HostEvent>()
    }

    private val transactions = ArrayList<Transaction>()

    /** How many batches are open on this thread's stack, the innermost being `transactions[depth - 1]`. */
    private var depth = 0

    /**
     * Whether a state was written outside any snapshot while a batch was open. Such a write
     * is the batch's own, and a batch that opens no snapshot announces it as it ends.
     *
     * A write that was pending before the batch began is not: it belongs to whoever made it,
     * and Compose announces it with the frame. A scroll container writes its position
     * between the two phases of every nested scroll step, so announcing those from here
     * advanced the global snapshot once per input, which built about a kilobyte each time.
     */
    private var wroteDuringBatch = false

    private val globalWrites = Snapshot.registerGlobalWriteObserver { if (depth > 0) wroteDuringBatch = true }

    /**
     * What a batch's mutations are handed to. One object for the Host's lifetime: a lambda
     * written at each call site would be a new one per call, since it captures this Host.
     */
    private val applyMutation: (Mutation) -> Unit = { mutation -> applyInTransaction(mutation) }

    /** What a report's answer is handed to. Each mutation is its own transaction, as before. */
    private val applyReported: (Mutation) -> Unit = { mutation ->
        Snapshot.withMutableSnapshot { table.apply(mutation) }
    }

    private val askForAsset: (Int) -> Unit = { assetId ->
        dispatch(HostEvent.AssetWanted(nodeId = 0, handlerId = 0, assetId = assetId))
    }

    private val dispatchEach: (HostEvent) -> Unit = { event -> dispatch(event) }

    /**
     * Runs one boundary call as a batch.
     *
     * Inline so that the call written at each site, and whatever it captures (the event, the
     * frame time, the local the result goes into), is compiled into the caller instead of
     * becoming an object per call.
     */
    private inline fun applyTransaction(call: ((Mutation) -> Unit) -> Unit) {
        val transaction = beginTransaction()
        // Host time runs from here until the batch it returns starts to be decoded, which a
        // connection says with hostReturned, and apply from there until the batch's snapshot
        // is applied. A connection that does not say so is taken to have returned at its first
        // mutation, or at the end of the call when it sent none.
        val phases = if (FRAME_PHASES) activeFramePhases else null
        if (FRAME_PHASES) phases?.begin(FramePhase.Host)
        try {
            try {
                try {
                    call(applyMutation)
                } catch (error: Throwable) {
                    // A malformed batch must not take the process down: it becomes a
                    // reported protocol error instead.
                    if (error is InterruptedException) throw error
                    transaction.errors += TableError(PROTOCOL_DECODE_ERROR, error.describe())
                }
                if (FRAME_PHASES) phases?.hostReturned()
                commit(transaction)
            } finally {
                if (FRAME_PHASES) phases?.end(FramePhase.Apply)
                transaction.snapshot?.dispose()
                transaction.snapshot = null
            }
            finish(transaction)
        } finally {
            transaction.errors.clear()
            transaction.events.clear()
            depth--
        }
    }

    private fun beginTransaction(): Transaction {
        if (depth == transactions.size) transactions.add(Transaction())
        return transactions[depth++]
    }

    /**
     * One mutation of the innermost open batch, applied inside its snapshot.
     *
     * The snapshot is taken here, on the first mutation, and not before the call: most events
     * are answered with no mutation at all (a pointer move nobody consumed, a nested scroll
     * step), and taking and applying a snapshot for them costs several objects each time.
     *
     * Each mutation enters the snapshot on its own, with `enter`, because a snapshot opened
     * here has to stay current until the Host's call returns, and the only stable way to
     * hold one open across that call is to enter it around each piece of work done in it.
     * `enter` is inline and allocates nothing; between two mutations the Host is decoding,
     * which reads no snapshot state.
     */
    private fun applyInTransaction(mutation: Mutation) {
        if (FRAME_PHASES) activeFramePhases?.let { it.hostReturned(); it.countMutations(1) }
        val transaction = transactions[depth - 1]
        val snapshot = transaction.snapshot
            ?: Snapshot.takeMutableSnapshot().also { transaction.snapshot = it }
        snapshot.enter { table.apply(mutation) }
    }

    /**
     * Collects what the batch left behind and applies its snapshot, if it opened one.
     *
     * The drains run inside the snapshot when there is one, as they did when every batch had
     * one: a batch may start an animation before the record it plays on, and what the drain
     * decides about it belongs to the same transaction. With no mutation there is nothing new
     * for them to find, and they run against the global state.
     */
    private fun commit(transaction: Transaction) {
        val snapshot = transaction.snapshot
        if (snapshot == null) {
            drain(transaction)
            // A state written outside a snapshot while the batch was open is announced
            // here, as applying the batch's snapshot would have announced it. A batch that
            // wrote nothing builds nothing, which is every call in steady state.
            if (wroteDuringBatch) {
                wroteDuringBatch = false
                Snapshot.sendApplyNotifications()
            }
            return
        }
        snapshot.enter { drain(transaction) }
        // Applying the snapshot announces the global writes too.
        wroteDuringBatch = false
        snapshot.apply().check()
    }

    private fun drain(transaction: Transaction) {
        table.drainErrors(transaction.errors)
        table.drainEvents(transaction.events)
    }

    private fun finish(transaction: Transaction) {
        // Reported after the transaction so the Host is never re-entered mid-batch.
        //
        // A Host is free to reject the report itself: nothing promises that reporting an
        // error succeeds, and the Rust Host answers a `ProtocolError` event with a
        // protocol-error status because no handler owns it. Letting that failure out of here
        // would turn a reported error into a crashed composition, which is the outcome the
        // report exists to prevent, so the report is best effort and the original error is
        // what gets printed.
        //
        // By index, not with an iterator, which would be an object per batch.
        val errors = transaction.errors
        var index = 0
        while (index < errors.size) {
            val error = errors[index++]
            report(
                HostEvent.ProtocolError(
                    nodeId = NodeTable.ROOT_ID,
                    handlerId = 0,
                    code = error.code,
                    message = error.message,
                ),
            )
        }
        // What a code editor did with an edit the batch asked of it: the change it made, or
        // the refusal. After the batch for the same reason as the errors above, and each in
        // its own call, because the Host answers each one with a batch of its own.
        val events = transaction.events
        index = 0
        while (index < events.size) dispatch(events[index++])
        afterBatch?.invoke()
    }

    /**
     * Hands one protocol error to the Host, and prints it when the Host will not take it.
     *
     * Never inside a batch's transaction, so the Host is never re-entered mid-batch.
     */
    private fun report(event: HostEvent.ProtocolError) {
        try {
            connection.dispatchEvent(event, applyReported)
            // The answer is no batch of [applyTransaction], which would do this as it ends.
            Snapshot.withMutableSnapshot { table.applyWaitingCodeLists() }
        } catch (refused: Throwable) {
            if (refused is InterruptedException) throw refused
            onProtocolError(TableError(event.code, event.message))
        }
    }

    private companion object {
        const val PROTOCOL_DECODE_ERROR = 100
    }
}

/**
 * Where a protocol error goes when the Host will not take the report.
 *
 * Tests replace it to assert on what was reported; production leaves it printing.
 */
internal var onProtocolError: (TableError) -> Unit = { error ->
    System.err.println("compose-rust protocol error ${error.code}: ${error.message}")
}

/**
 * What to say about a failure, all the way down.
 *
 * The cause as well as the throwable, because some of them say nothing on their own. A
 * class whose initialiser failed reports "There was an error during file or class
 * initialization" and keeps which class and why in its cause, and a reader given only the
 * first line has been told that something went wrong and nothing else. That message was
 * printed twice a second by a window that came up black, and finding what it meant took
 * a debugger and an address arithmetic.
 */
private fun Throwable.describe(): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < CAUSE_DEPTH) {
        val name = current::class.qualifiedName ?: current::class.simpleName ?: "error"
        val said = current.message
        parts += if (said.isNullOrBlank()) name else "$name: $said"
        current = current.cause
        depth++
    }
    return parts.joinToString(", caused by ")
}

/** How far down a cause chain is worth printing before it is noise. */
private const val CAUSE_DEPTH = 6

/** Creates a Host bound to the composition's lifetime. */
@Composable
fun rememberComposeRustHost(connection: HostConnection): ComposeRustHost {
    val host = remember(connection) { ComposeRustHost(connection) }
    DisposableEffect(host) {
        host.start()
        onDispose { host.shutdown() }
    }
    return host
}

/**
 * The same, for a Host that was already started outside composition.
 *
 * The platform layer starts one before it builds the window, because what the window
 * should look like is in the first batch and a window cannot be told after it exists: its
 * decoration is fixed when it is created. Starting it again here would be the Host's
 * second init, which the boundary answers with an error rather than a tree.
 */
@Composable
fun rememberStartedComposeRustHost(host: ComposeRustHost): ComposeRustHost {
    DisposableEffect(host) { onDispose { host.shutdown() } }
    return host
}

/**
 * The content of one real window: [ComposeRustContent] filling the whole window.
 *
 * What [ComposeRustContent] measures is what the Host is told the window's size is, and a
 * Compose root wraps its content unless asked to fill. A window whose tree is one line of
 * text would then report one line of text. Every platform window draws through this, so
 * none of them can forget the fill; a caller embedding the content in a larger Compose
 * layout calls [ComposeRustContent] and sizes it itself.
 */
@Composable
fun WindowContent(
    host: ComposeRustHost,
    modifier: Modifier = Modifier,
    caption: WindowCaption = WindowCaption.None,
    windowNodeId: Int = 0,
) {
    ComposeRustContent(host, Modifier.fillMaxSize().then(modifier), caption, windowNodeId)
}

/**
 * Draws the Host's tree and runs the frame loop.
 *
 * Frame requests coming from Host worker threads coalesce into at most one `render_frame`
 * per frame, inside `withFrameNanos`.
 *
 * Drawn at the window's zoom. A desktop window holds its [Zoom] and has already given its
 * scene the Density it makes; inside a platform's own Compose host there is none, so one is
 * made here, takes the system's text size from the font scale the host already carries, and
 * is applied around the content.
 */
@Composable
fun ComposeRustContent(
    host: ComposeRustHost,
    modifier: Modifier = Modifier,
    caption: WindowCaption = WindowCaption.None,
    /**
     * The `Window` node whose content this draws, for one window of a multi-window application,
     * or 0 for the one window of a single window application. A window of the first
     * kind draws the children of its node, and the process serves the Host's frame requests once
     * for all of them (the window manager's `awaitFrame`), not once per window.
     */
    windowNodeId: Int = 0,
) {
    if (windowNodeId != 0) {
        CompositionLocalProvider(LocalWindowNodeId provides windowNodeId) {
            ComposeRustContent(host, modifier, caption)
        }
        return
    }
    val provided = LocalZoom.current
    if (provided != null) {
        ZoomReporter(host, provided)
        DensityReporter(host)
        ComposeRustTree(host, modifier, caption)
        return
    }
    val base = LocalDensity.current
    val zoom = remember { Zoom(store = platformZoomLevelStore()) }
    SideEffect { zoom.followOs(base.fontScale) }
    val apple = remember {
        (hostPlatformOverride ?: detectHostPlatform()).let {
            it == HostPlatform.Ios || it == HostPlatform.MacOs
        }
    }
    CompositionLocalProvider(
        LocalDensity provides zoomedDensity(base.density, zoom.app, base.fontScale),
        LocalZoom provides zoom,
        LocalDisplayScale provides base.density,
    ) {
        ZoomReporter(host, zoom)
        DensityReporter(host)
        // `onKeyEvent` rather than the preview: it runs after everything inside has had the
        // key, so a key the application consumed never reaches it.
        ComposeRustTree(
            host,
            modifier.onKeyEvent { event ->
                zoom.takeShortcut(composeZoomShortcut(event, apple), consumedByApplication = false)
            },
            caption,
        )
    }
}

/**
 * How a theme reaches the assets the application registered, made once for a Host.
 *
 * Three lookups written where the theme is resolved were three new objects on every pass,
 * and the theme holding one of them was a new theme with them. Each still reads the cache
 * when it is called, so an asset registered later is found by whoever asks next.
 */
private class ThemeAssets(assets: dev.darkpyonix.composerust.ui.node.AssetCache) {
    val fontOf: (Int) -> androidx.compose.ui.text.font.FontFamily? =
        { asset -> (assets.asset(asset) as? Asset.Font)?.family }
    val chainOf: (Int) -> dev.darkpyonix.composerust.ui.node.FontChain? =
        // A single face is a chain of one only where the renderer carries fallback faces
        // of its own: that chain is what sends a letter the face lacks to them.
        { asset ->
            (assets.asset(asset) as? Asset.Font)?.let { font ->
                if (platformFallbackFamilies.isEmpty()) font.chain else font.letters
            }
        }
    val brushOf: (Int) -> androidx.compose.ui.graphics.Brush? =
        { asset -> (assets.asset(asset) as? Asset.Brush)?.brush }
}

/**
 * Whether the content below serves the Host's frame requests itself. True for a single window,
 * which has always done so; a multi-window renderer provides false and serves them once for
 * every window.
 */
internal val LocalServesFrames = staticCompositionLocalOf { true }

/** What a window's content draws: the roots of the tree for window 0, else the children of `Window` node [windowNodeId]. */
internal fun NodeTable.rootsOf(windowNodeId: Int): List<Int> =
    if (windowNodeId == 0) roots else node(windowNodeId)?.children ?: emptyList()

@Composable
private fun ComposeRustTree(
    host: ComposeRustHost,
    modifier: Modifier,
    caption: WindowCaption,
) {
    val frames = LocalFrameRequests.current
    val servesFrames = LocalServesFrames.current
    // The `Window` node this scene draws, or 0 for the one window of a single window
    // application. A window of a multi-window application draws its own node and nothing
    // else, and does not serve the Host's frame requests: the platform layer has one driver
    // for the whole process (`serveWindowFrames`), because the Host is asked once per frame
    // however many windows there are.
    val windowNodeId = LocalWindowNodeId.current
    val pageRoots = if (windowNodeId == 0) host.roots else host.table.node(windowNodeId)?.children?.toList().orEmpty()
    val focusManager = LocalFocusManager.current
    val clearFocusRevision = host.table.focusClearRevision
    LaunchedEffect(clearFocusRevision) {
        if (clearFocusRevision > 0L) focusManager.clearFocus()
    }
    // The recorder this composition's frames go to, and that the Host connection, the measure
    // entry point and the window report to while it is composed.
    val phaseRecorder = if (FRAME_PHASES) LocalFramePhaseRecorder.current else null
    if (FRAME_PHASES) SideEffect { activeFramePhases = phaseRecorder }
    LaunchedEffect(host, frames, windowNodeId, servesFrames) {
        if (windowNodeId != 0 || !servesFrames) return@LaunchedEffect
        // Counted from the Host's start, not from the moment this loop began listening. The
        // platform starts the Host before there is a window, and work the Host schedules in
        // its first render (an effect, a task spawned at startup) asks for a frame right then.
        // Counted from now, that request looked already served, and the work waited for some
        // unrelated event to be drawn; in a window where none came, it waited for ever.
        serveFrameRequests(
            frames.counter,
            awaitFrame = { onFrame ->
                val recorder = if (FRAME_PHASES) phaseRecorder else null
                if (FRAME_PHASES && recorder != null) {
                    // The tick is where a frame starts for a window that does not mark its own.
                    withFrameNanos { nanos ->
                        recorder.tick(windowNodeId)
                        onFrame(nanos)
                    }
                } else {
                    withFrameNanos { onFrame(it) }
                }
            },
            serve = host::renderFrame,
            alreadyServed = if (host.startedWith === frames) host.requestsBeforeStart else frames.counter.value,
        )
    }
    // A notification centre answers on a thread of its own, and the way from any thread to
    // this one is a frame request. The centre asks through the same source this loop serves.
    SideEffect { host.table.notifications.wake = frames::request }
    // A file dialog's answer arrives the same way, from whichever thread the platform uses.
    SideEffect { host.table.fileDialogs.wake = frames::request }
    // A clipboard read is answered at the top of the frame it asks for.
    SideEffect { host.table.clipboardReads.wake = frames::request }
    // A file operation is answered at the top of the frame it asks for, like a clipboard read.
    SideEffect { host.table.fileCalls.wake = frames::request }
    // A storage answer from the browser is delivered at the top of the frame it asks for.
    SideEffect { host.table.storage.wake = frames::request }
    // A font the Host has not sent is asked for at the top of the frame after the one that
    // found a letter for it.
    SideEffect { host.table.assets.wake = frames::request }
    // A picture a decoder answers for after its registration returned (the browser's AVIF
    // decoder) and could not read is reported when the answer comes.
    SideEffect {
        host.table.assets.lateError = { error ->
            host.dispatch(
                HostEvent.ProtocolError(
                    nodeId = NodeTable.ROOT_ID,
                    handlerId = 0,
                    code = error.code,
                    message = error.message,
                ),
            )
        }
    }
    // The clipboard the Host's copies go to is the one this composition sees. Every window
    // shares the system's clipboard, so one window serves it: the one that opened last, and
    // when it goes, the one before it. A window of several draws its own node
    // (windowNodeId != 0) and serves like the one window of a single window application.
    @Suppress("DEPRECATION")
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    // The suspending clipboard, which is the only one a browser can read, and the scope its
    // reads run in: the composition's own, so they run on the UI thread.
    val composeClipboard = androidx.compose.ui.platform.LocalClipboard.current
    val clipboardScope = androidx.compose.runtime.rememberCoroutineScope()
    val clipboardServer = remember(host) { ClipboardServer() }
    clipboardServer.install = {
        host.table.clipboard.sink = dev.darkpyonix.composerust.ui.platform.ClipboardSink { text ->
            @Suppress("DEPRECATION")
            clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(text))
        }
        host.table.clipboardReads.launcher = { read ->
            clipboardScope.launch(block = { read() })
        }
        // File operations suspend on the same scope, on the UI thread.
        host.table.fileCalls.launcher = { operation ->
            clipboardScope.launch(block = { operation() })
        }
        host.table.clipboardReads.source = dev.darkpyonix.composerust.ui.platform.ClipboardSource {
            // A platform with a suspending read uses it. Elsewhere the clipboard manager
            // answers at once, which every other target supports.
            val platformRead = dev.darkpyonix.composerust.ui.platform.ClipboardReads.platform
            if (platformRead != null) {
                platformRead(composeClipboard)
            } else {
                @Suppress("DEPRECATION")
                clipboardManager.getText()?.text
            }
        }
    }
    DisposableEffect(host, clipboardServer) {
        host.clipboardServers += clipboardServer
        clipboardServer.install()
        onDispose {
            val serving = host.clipboardServers.lastOrNull() === clipboardServer
            host.clipboardServers -= clipboardServer
            if (serving) {
                // What this window's scope was running never finishes: answered now, once.
                host.table.clipboardReads.detach()
                host.table.fileCalls.detach()
                host.clipboardServers.lastOrNull()?.install?.invoke()
            }
        }
    }
    // A recomposition hands the serving window's newest clipboard and scope over.
    SideEffect { if (host.clipboardServers.lastOrNull() === clipboardServer) clipboardServer.install() }
    // Whether the window is the one in use decides whether a notification that asked to be
    // shown only when it is not is shown at all, and coming back to the window is when a
    // permission changed in the system's settings is looked for.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    // One window of several does not report: its scene knows only itself, and the last to say
    // would win. The platform layer reports for the application, from the window that is key.
    if (windowNodeId == 0) SideEffect { host.table.notifications.windowFocusChanged(windowFocused) }
    // The theme is resolved once here, and every node reads it from the CompositionLocal. A `SetTheme` is therefore one record on the wire and one
    // invalidation in Compose, not a SetProp per node.
    val platform = remember { hostPlatformOverride ?: detectHostPlatform() }
    // Compose's isSystemInDarkTheme() reads the setting once on the desktop and never
    // notices it change, so a window there keeps its original colours while the rest of
    // the screen switches. The desktop installs an observer that does follow the system;
    // where nobody installs one, Compose's own answer is correct and is used.
    val observedDark = LocalSystemDarkObserver.current?.invoke() ?: isSystemInDarkTheme()
    val systemDark = systemDarkOverride ?: observedDark
    // The window's size is measured here, where the root content is, and reported to
    // the Host when either class changes, or for a window that asked for it, when the
    // size changes by a whole dp. onSizeChanged already fires only when the measured size
    // differs, and the reporter drops everything else, so a drag across one class costs
    // a window that did not ask no boundary calls.
    val reporter = remember(host, windowNodeId) { WindowSizeReporter(windowNodeId) }
    val density = LocalDensity.current
    val zoom = LocalZoom.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val layoutDirection = LocalLayoutDirection.current
    // Where a node the Host already sent is measured when it asks. It composes nothing
    // until it is asked, and what it composes is never placed.
    val station = remember(host) { MeasuringStation { nodeId -> MeasuredNode(nodeId, host.table) } }
    DisposableEffect(host) { onDispose { RendererMeasure.uninstall(host.table) } }
    // The same measurement answers three questions. The Host is told when the class
    // changes so a component can choose what to put on the screen; the widgets that
    // change shape with the window read it from the CompositionLocal, because they are
    // drawn on this side and a round trip to ask would cost a boundary call, a
    // VirtualDom pass and a rebuilt subtree for a layout this side can already reach;
    // and the design system asks it, because a system is allowed to answer differently
    // in a desktop window than on a phone.
    val sizeClassState = remember(host) { mutableStateOf(WindowSizeClass.Compact) }
    var sizeClass by sizeClassState
    var measuredSize by remember(host, windowNodeId) { mutableStateOf<androidx.compose.ui.unit.IntSize?>(null) }
    // What the report carries besides the size, as the last composition left it. Read by
    // the layout callback below, which runs after that composition's effects.
    val reportInputs = remember(host, windowNodeId) { WindowReportInputs() }
    val measured = Modifier.onSizeChanged { size ->
        with(density) { sizeClass = windowSizeClassOf(size.width.toDp().value) }
        measuredSize = size
    }.onGloballyPositioned { coordinates ->
        // The Host is told in the frame that measured the window, as it is told an
        // observed node's size. Waiting for the recomposition the write above schedules
        // means waiting for a second frame, and a window that draws only when asked
        // (macOS) can go a long time without one while the Host lays its page out for
        // a 0x0, compact window. The reporter drops a repeat, so the effect below,
        // which still reports a change of the safe area, sends nothing twice, and a
        // window that only moved says nothing.
        //
        // From here and not from onSizeChanged, which runs inside the measure pass. The
        // Host answers a size by laying its page out again before the call returns, and
        // asks this side to measure the nodes on that page. Measuring a node is a layout
        // of its own, and Compose refuses to start one while another is running
        // ("performMeasureAndLayout called during measure layout"), so every such node
        // came back unmeasured on every resize. This callback runs once the pass that
        // measured the window is over, before the frame is drawn.
        val size = coordinates.size
        with(density) {
            reporter.report(size.width.toDp().value, size.height.toDp().value, host, reportInputs.safeArea, reportInputs.everyDp)
        }
    }
    // Whether anything in this window asked to be made of a material when it opened.
    // The desktop window decides once at creation whether to stand up a platform backdrop,
    // so latching the answer here keeps the theme and page fill in agreement with the window
    // even if a material node is mounted after the first frame.
    val asked = remember(host, windowNodeId) { host.table.asksForWindowMaterial(pageRoots) }
    // The theme is the same object until something it is made from changes. Every node
    // reads it, so a theme made again on each pass through here composed the whole tree
    // again whenever this function ran: on every change of window class, which is one
    // frame of a drag of the window's edge, and that frame took several times the others.
    //
    // What it is made from is read on every pass and compared, not read inside the
    // remembered block: a font that arrives after the theme that names it has to be seen,
    // and a read that only happens when the block runs is forgotten the first time it
    // does not. The window's class is not one of the inputs. The theme asks for it where
    // an answer depends on it, and only what asked follows it.
    val themeAssets = remember(host) { ThemeAssets(host.table.assets) }
    val themeRecord = host.table.themeFor(windowNodeId)
    val themeFonts = themeFonts(themeRecord, themeAssets.fontOf)
    val themeFontChains = themeFontChains(themeRecord, themeAssets.chainOf)
    val windowBackdrop = asked && LocalWindowShowsDesktop.current
    // Asked only of an application that brought a palette, which is the only thing a high
    // contrast mode changes here.
    val highContrast = themeRecord?.palette?.isNotEmpty() == true &&
        dev.darkpyonix.composerust.ui.node.platformHighContrast()
    val overlayTokens = host.table.overlayTokens
    val theme = remember(
        themeAssets, themeRecord, platform, systemDark, sizeClassState, themeFonts,
        themeFontChains, windowBackdrop, highContrast, overlayTokens,
    ) {
        themeOf(
            themeRecord,
            platform,
            systemDark,
            sizeClass = { sizeClassState.value },
            fonts = themeFonts,
            chains = themeFontChains,
            brushOf = themeAssets.brushOf,
            windowBackdrop = windowBackdrop,
            highContrast = { highContrast },
            overlay = overlayTokens,
        )
    }
    // The animations the Host handed over are played here, on this side's frame clock, and
    // the Host is not called while they play unless one asked for events. The loop waits
    // for frames only while something is waiting to start or still running, so a screen
    // that has stopped moving asks for no frames at all.
    val currentTheme by rememberUpdatedState(theme)
    LaunchedEffect(host) {
        snapshotFlow { host.table.animations.generation.intValue }.collect {
            while (host.table.animations.needsFrames()) {
                withFrameNanos { frame -> host.tickAnimations(frame, currentTheme) }
            }
        }
    }
    // Moves and wheel travel are held between frames and sent once at the start of the next
    // one, so a pointer that reports faster than the screen draws runs the Host once a frame.
    // The loop waits for frames only while something is held.
    LaunchedEffect(host) {
        snapshotFlow { host.table.pointers.pendingGeneration.intValue }.collect {
            while (host.table.pointers.hasPending) {
                withFrameNanos { host.table.pointers.flush() }
            }
        }
    }
    // A scroll container the Host listens to reports where it is the same way: once at the
    // start of the frame after it moved, for the place it has reached by then.
    LaunchedEffect(host) {
        snapshotFlow { host.table.scrolls.pendingGeneration.intValue }.collect {
            while (host.table.scrolls.hasPending) {
                withFrameNanos { host.table.scrolls.flush { event -> host.dispatch(event) } }
            }
        }
    }
    // Whether the platform asks for reduced motion, told to the Host once and again when it
    // changes. Asked again when the window comes back into use, which is when a setting
    // changed in the system's preferences can have changed. The Host decides what to do
    // with it, as a page does with a media query; nothing here holds an animation still.
    val reducedMotion = remember(windowFocused) { platformReducedMotionSetting() }
    val reportedMotion = remember(host) { arrayOfNulls<ReducedMotion>(1) }
    SideEffect {
        if (reportedMotion[0] != reducedMotion) {
            reportedMotion[0] = reducedMotion
            host.dispatch(HostEvent.ReducedMotionChanged(nodeId = 0, handlerId = 0, state = reducedMotion))
        }
    }
    // Whether the system is light or dark, told to the Host before the first frame and then
    // on every change, whatever the theme asks for. The theme's own colours already follow
    // the system here without the Host; this is for what the Host draws itself, such as an
    // HTML page answering `prefers-color-scheme`. In a SideEffect, so it is sent on the
    // thread the Host runs on, after a composition that read the new value.
    SideEffect { host.reportSystemScheme(systemDark) }
    // The answer goes back to the Host, which asked a question it cannot answer itself:
    // an adaptive theme names no system, and the one that ends up running is worked out
    // here where the platform is. Only when it changes, the way a size class is reported.
    //
    // SideEffect rather than LaunchedEffect, and this is not a detail. A boundary call is
    // a direct call on the thread the Host was started on, and that thread is the one
    // composition is applied on. A coroutine effect runs on the toolkit's event thread
    // instead, where the Host has no state at all: the call came back refused, with the
    // status that means it was made in the wrong place.
    // What a measure call is answered with: this composition's density, fonts and design
    // system, made again whenever any of them changes. Installed here, on the thread the
    // composition runs on, which is the thread the Host calls back in on.
    SideEffect {
        RendererMeasure.install(
            MeasureContext(host.table, theme, density, layoutDirection, fontFamilyResolver, station, zoom),
        )
    }
    val reported = remember { arrayOfNulls<DesignSystem>(1) }
    SideEffect {
        if (reported[0] != theme.system) {
            reported[0] = theme.system
            host.dispatch(
                HostEvent.DesignSystemResolved(nodeId = 0, handlerId = 0, system = theme.system),
            )
        }
    }
    // A tree that opens with a bar, a picture or a colour of its own makes that the
    // window's caption, so the strip the window buttons sit in belongs to it rather than
    // to the page underneath it. Otherwise the page keeps it and the content starts below
    // the buttons.
    // The strips a phone's system draws in. Zero on a desktop, where a title bar is the
    // caption above instead. The keyboard is not one of them: it is reported on its own
    // below, because the page stops above it but nothing grows into it.
    val measuredBars = with(LocalDensity.current) {
        val safe = WindowInsets.safeDrawing.exclude(WindowInsets.ime)
        SystemBars(top = safe.getTop(this).toDp(), bottom = safe.getBottom(this).toDp())
    }
    val safeBars = systemBarsOverride ?: measuredBars
    // How much of the window's bottom the on-screen keyboard covers. The window is not
    // panned for it (the platform layer asks for that), so this is where the page is
    // told: it ends above the keyboard, the bar at the top stays where it is, and the
    // focused field is brought into view inside the page that is left.
    val keyboard = platformKeyboardInset().coerceAtLeast(0.dp)
    // While the keyboard is up the gesture strip is under it, so nothing above the
    // keyboard leaves room for it.
    val bars = if (keyboard > 0.dp) safeBars.copy(bottom = 0.dp) else safeBars
    // A rail or a sidebar that runs to the top of the window takes the caption the same
    // way a bar does: the window buttons sit on its surface and the page beside it starts
    // its own content clear of them. Leaving the page to take the strip instead drew a band
    // of page colour across the whole window above the sidebar, which is the leftover
    // title bar this exists to avoid.
    // Asked of the navigation the page opens with, so a compact window gets what that
    // navigation chose rather than what its design system would have answered.
    val openingNavigation = host.table.openingNavigation(pageRoots)
    val navigation = theme.navigationFor(openingNavigation, sizeClass)
    // A navigation that is not on the screen at all has no strip to take the top with,
    // and the page under it starts below the window buttons like any other page.
    val stripTakesTheTop = navigation.carriesCaption &&
        navigation.presentation != NavigationPresentation.Bar &&
        navigation.presentation != NavigationPresentation.Hidden &&
        openingNavigation != null
    val barIsCaption = !caption.fullSize && (caption.height > 0.dp || bars.top > 0.dp) &&
        (host.table.opensWithABar(pageRoots) || stripTakesTheTop)
    // A navigation showing a bar along the bottom grows into the bottom strip, so the page
    // must not stop short of it as well. The same question the navigation itself asks,
    // asked here because the page is laid out before anything inside it.
    val navigationTakesTheBottom = bars.bottom > 0.dp &&
        navigation.presentation == NavigationPresentation.Bar &&
        openingNavigation != null
    val (pageTop, pageBottom) = pageInsets(
        caption,
        bars,
        barIsCaption,
        navigationTakesTheBottom,
        keyboard,
        islandOpensThePage = !barIsCaption && host.table.opensWithAnIsland(pageRoots),
    )
    // The clock and the gesture bar are drawn by the system over what this window drew, so
    // they follow the theme that was resolved rather than the device's setting. A light
    // application on a device in dark mode otherwise gets white icons on its own white
    // bar.
    LaunchedEffect(theme.dark) { systemChrome?.setDarkIcons(!theme.dark) }
    // The operating system's buttons in this theme's colours, never the design system's own
    // shape: the application lays its bar out around what is drawn here, and on Windows the
    // native hit test answers for the same three cells.
    val captionStyle = remember(theme) { platformCaption(theme) }
    // The bottom is the system's strip at the bottom edge, measured where the top strip is
    // and with the keyboard left out, so it is the navigation bar or the home indicator
    // whether or not a keyboard is up. A desktop window has no such strip and sends 0.
    val safeBottom = safeBars.bottom.value
    // The top is the system's strip at the top edge, a status bar or a notch, and where the
    // window has a caption of its own, that as well.
    val safeTop = safeBars.top.value
    val safeArea = if (caption.height <= 0.dp) WindowSafeArea(top = safeTop, bottom = safeBottom) else {
        val width = if (LocalWindowActions.current == null) caption.buttonsWidth else
            captionStyle.buttonWidth * 3 + captionStyle.spacing * 2 + captionStyle.edgePadding * 2
        val atStart = if (LocalWindowActions.current == null) caption.buttonsAtStart else
            captionStyle.side == CaptionSide.Start
        WindowSafeArea(caption.height.value + safeTop, if (atStart) width.value else 0f, if (atStart) 0f else width.value, safeBottom)
    }
    // Read through a derived state so a recomposition does not repeat the map lookup (which
    // boxes the node id) and the read only runs again when the property itself changes.
    // The implicit root window (id 0) opts in through its SetWindow settings and any other
    // window through its node property; the table answers for both.
    val reportEveryDp = remember(host, windowNodeId) {
        derivedStateOf { host.table.reportSizeFor(windowNodeId) }
    }.value
    // What decides whether the Host is told: both classes, and for a window that asked for
    // every whole-dp change, the size rounded to whole dp as well. It is read here, in the
    // composition, through a derived state, so a layout pass that changes it recomposes
    // this scope once and reaches the effect below, and a layout pass that does not change
    // it (a drag inside one class for a window that did not opt in) recomposes nothing.
    // Reading the size only inside the effect would subscribe to nothing, and a window
    // whose report depends on anything but the width class would never be told.
    // Recomposition runs at most once a frame, so several layout passes in one frame are
    // one report.
    @Suppress("UNUSED_VARIABLE")
    val reportKey = remember(host, windowNodeId, density, reportEveryDp) {
        derivedStateOf {
            val size = measuredSize ?: return@derivedStateOf -1L
            with(density) { windowReportKey(size.width.toDp().value, size.height.toDp().value, reportEveryDp) }
        }
    }.value
    SideEffect {
        reportInputs.safeArea = safeArea
        reportInputs.everyDp = reportEveryDp
        measuredSize?.let { size ->
            with(density) { reporter.report(size.width.toDp().value, size.height.toDp().value, host, safeArea, reportEveryDp) }
        }
    }
    // How much room the buttons take and at which end. The macOS system's own are at the
    // leading edge and the renderer's are at the trailing edge, as wide as the operating
    // system's buttons are, so the bar cannot assume either.
    // The bar is given the strip above it as well as the caption's own height. The two
    // are not the same shape: window buttons sit on the bar's row and a status bar sits
    // above it, so they are handed over separately.
    val strip = caption.copy(insetTop = bars.top)
    val barCaption = when {
        !barIsCaption -> WindowCaption.None
        LocalWindowActions.current == null -> strip
        else -> strip.copy(
            buttonsWidth = captionStyle.buttonWidth * 3 +
                captionStyle.spacing * 2 +
                captionStyle.edgePadding * 2,
            buttonsAtStart = captionStyle.side == CaptionSide.Start,
        )
    }
    // The window's collapsible split panes, so the platform's sidebar command reaches one
    // wherever focus is. Heard on the way back up from the focused node, so a text field
    // that wants the key keeps it.
    val sidebarShortcuts = remember(host) { dev.darkpyonix.composerust.foundation.SidebarShortcuts() }
    val overlayFocusStack = remember(host, windowNodeId) { dev.darkpyonix.composerust.foundation.OverlayFocusStack() }
    // Who in this window hears a request to go back, and what becomes of one nobody consumed.
    // The page as the overlays over it see it, recorded only while one of them blurs it.
    val pageBackdrop = dev.darkpyonix.composerust.foundation.rememberBackdropSource()
    val backRequests = remember(host, windowNodeId) {
        dev.darkpyonix.composerust.foundation.BackRequests(host.table, windowNodeId, host)
    }
    val dragWindow = LocalWindowDrag.current
    val dragExclusion = remember { WindowDragExclusion() }
    // The platform views of this window, and the surfaces drawn above them.
    val nativeViews = dev.darkpyonix.composerust.foundation.rememberNativeViews(host.table, windowNodeId, host)
    val dragStrip = if (caption.fullSize && caption.height > 0.dp) Modifier.pointerInput(caption.height, dragWindow) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            if (!down.isConsumed && !dragExclusion.isMarked(down.id.value, down.uptimeMillis) && down.position.y < caption.height.toPx()) {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || !change.pressed) break
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        change.consume()
                        dragWindow()
                        break
                    }
                }
            }
        }
    } else Modifier
    // The overlays of this window that have closed and are fading out over its content.
    val leavingOverlays = dev.darkpyonix.composerust.foundation.rememberLeavingOverlays()
    CompositionLocalProvider(
        dev.darkpyonix.composerust.foundation.LocalSidebarShortcuts provides sidebarShortcuts,
        dev.darkpyonix.composerust.foundation.LocalLeavingOverlays provides leavingOverlays,
        dev.darkpyonix.composerust.foundation.LocalOverlayFocusStack provides overlayFocusStack,
        dev.darkpyonix.composerust.foundation.LocalNativeViews provides nativeViews,
        dev.darkpyonix.composerust.foundation.LocalWindowBackdrop provides pageBackdrop,
        LocalWindowDragExclusion provides dragExclusion,
        LocalDesignTheme provides theme,
        LocalReduceTransparency provides reduceTransparency,
        LocalWindowCaption provides barCaption,
        LocalWindowCornerRadius provides caption.cornerRadius,
        LocalStripTakesTheTop provides (barIsCaption && stripTakesTheTop),
        LocalSystemBars provides bars,
    ) {
        // The background fills the whole window and the inset is applied inside it. Putting
        // the inset outside instead leaves the window's own background showing through the
        // strip the title bar used to occupy, which reads as a leftover title bar rather
        // than as content extending underneath one.
        // Told once, and again only when the answer changes. A window that never asks is
        // never told, and comes up on exactly the path it did before any of this existed.
        val drawnMenuPresenter =
            dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter.current as?
                dev.darkpyonix.composerust.foundation.DrawnOsMenuPresenter
        SideEffect {
            platformWindowMaterial(asked)
            drawnMenuPresenter?.theme = theme
        }
        // The platform's back closes the topmost overlay, as Escape does. With none open it
        // goes to the nodes that asked to hear it, and where none of them consumed it, on to
        // the platform. A window with no overlay open and no such node does not claim back
        // at all, so the system can show what it will do before the gesture ends. Where no
        // platform installs a back hook this does nothing.
        dev.darkpyonix.composerust.foundation.platformBackHandler(
            overlayFocusStack.hasOpen || (backRequests.hasListener && !backRequests.passing),
        ) {
            if (!overlayFocusStack.handleBack()) backRequests.platformBack()
        }
        dev.darkpyonix.composerust.foundation.PassUnhandledBack(backRequests)
        CompositionLocalProvider(LocalWindowSizeClass provides sizeClass) {
            Box(
                modifier
                    .holdForFonts(host.table.assets)
                    .leavingOverlays(leavingOverlays)
                    .then(measured)
                    .then(dragStrip)
                    .onKeyEvent { event ->
                        // Escape is heard here on the way back up from the focused node, so a
                        // control that used it, and a key handler that consumed it, kept it.
                        overlayFocusStack.handleEscape(event) ||
                            backRequests.handleEscape(event) ||
                            sidebarShortcuts.handle(event, platform)
                    }
                    .pointerBackButton(backRequests)
                    .background(host.table.windowFill(pageRoots, theme, hasWindowBackdrop = windowBackdrop)),
            ) {
                // While a modal overlay is up, the page behind it leaves the accessibility
                // tree, app bars and navigation included: the overlay is its own root, so it
                // is not under this box. A node of the page with the modal bit hides only
                // what is outside it, node by node, so the page stays.
                Box(
                    Modifier
                        .padding(top = pageTop, bottom = pageBottom)
                        .recordsBackdrop(pageBackdrop, 0)
                        .behindModal(overlayFocusStack.hidesPage),
                ) {
                    // Beside the roots, under the same locals, so a node measured here is
                    // measured as the page lays it out. It takes no room.
                    MeasuringStationLayout(station)
                    (if (windowNodeId == 0) host.roots else listOf(windowNodeId)).forEach { rootId ->
                        androidx.compose.runtime.key(rootId) {
                            RenderNode(rootId, host.table, host)
                        }
                    }
                }
                // The window's own buttons, over everything, because the caption strip is
                // the window's and whatever the Host drew runs underneath it. Nothing is
                // drawn where the platform draws its own: macOS keeps the system's
                // traffic lights, and the platform layer provides no actions there.
                if (caption.height > 0.dp) {
                    WindowButtons(
                        style = captionStyle,
                        modifier = Modifier
                            .align(
                                if (captionStyle.side == CaptionSide.Start) {
                                    Alignment.TopStart
                                } else {
                                    Alignment.TopEnd
                                },
                            )
                            .height(caption.height),
                    )
                }
                // Over the content rather than in it: a message is not part of the tree,
                // and it covers whatever it has to for as long as it is up.
                // A message the application placed stays out of the strips nothing should
                // be drawn under: the caption and a status bar along the top, a gesture
                // bar or the keyboard along the bottom.
                // Each window draws its own line, so a message is said in the window the Host
                // named and nowhere else.
                HostMessages(
                    host.table.messageLine(windowNodeId),
                    host.table.insets,
                    host,
                    theme,
                    dev.darkpyonix.composerust.foundation.MessageSafeArea(
                        top = (caption.height + bars.top).coerceAtLeast(0.dp),
                        bottom = maxOf(keyboard, bars.bottom).coerceAtLeast(0.dp),
                        pageTop = pageTop,
                        topBar = host.table.openingTopBar(pageRoots) ?: 0,
                    ),
                )
            }
        }
    }
}

/**
 * Overrides the platform's dark mode reading, for tests and for the dev harness.
 *
 * `ColorScheme.FollowSystem` reads the platform; nothing else consults this.
 */
var systemDarkOverride: Boolean? = null

/**
 * Overrides the strips the system draws in at the top and the bottom of the window, for
 * tests: a desktop test window has none, and what a phone's status bar and gesture bar do
 * to the page has to be checked somewhere.
 */
var systemBarsOverride: SystemBars? = null

/**
 * Overrides which platform this is, for tests and for the dev harness.
 *
 * A design system is allowed to answer differently on two platforms that draw the same
 * language, so a test about one of those answers has to be able to say which platform it
 * means. Without this it gets the machine the test happens to be running on, which for a
 * test about a phone's tab bar is whatever laptop is in front of you.
 */
var hostPlatformOverride: HostPlatform? = null

/**
 * How to find out whether the system is in dark mode, when the platform knows better than
 * Compose does.
 *
 * Installed by the platform at startup. The desktop installs a poller, because Compose's
 * own reading there is taken once and never revisited. iOS and Android leave it null,
 * where Compose observes the change itself and a second mechanism would be noise.
 *
 * It lives here rather than in the desktop module because this file is compiled for every
 * target: the iOS renderer symlinks it, and Skiko, which the desktop observer reads, does
 * not exist on Kotlin/Native.
 *
 * It is a CompositionLocal rather than a global, and that is not a matter of taste. The
 * desktop observer polls in a loop that never finishes, which is correct in a window and
 * fatal under a test clock: a composition with a coroutine forever waiting on a delay never
 * goes idle, so waitForIdle spins until the test times out. As a global, one composition
 * installing it silently did that to every composition created afterwards in the same
 * process, including tests that had nothing to do with it.
 */
val LocalSystemDarkObserver = staticCompositionLocalOf<(@Composable () -> Boolean)?> { null }

/**
 * The strip at the top of a window that belongs to the window rather than to the
 * application: on macOS the transparent title bar the close, minimise and zoom buttons
 * sit in, and on the platforms where the renderer draws the caption itself, the band it
 * draws it in.
 *
 * Content is allowed to run underneath it, which is the whole point of modern window
 * chrome, but a widget placed where the buttons are would leave both unusable. So
 * whatever owns the top of the window steps its own content clear of the strip while
 * still painting across it.
 *
 * The Host never sees these numbers and cannot set them. A safe area is a fact about the
 * window, not a decision the application makes.
 */
@androidx.compose.runtime.Immutable
data class WindowCaption(
    /** How tall the strip is. */
    val height: Dp = 0.dp,
    /** How much room the window buttons take at the end they sit at. */
    val buttonsWidth: Dp = 0.dp,
    /**
     * Which end that is.
     *
     * The platform's own buttons are at the leading edge, because the one platform that
     * keeps its own puts them there. Buttons the renderer draws sit wherever the running
     * design system puts them, which is the trailing edge for five of the seven, and a
     * bar that reserved room at the wrong end would push its title away from the buttons
     * and then draw them over its other end.
     */
    val buttonsAtStart: Boolean = true,
    /**
     * A strip directly above the bar that the bar's surface covers and its content starts
     * below.
     *
     * A phone's status bar, which is a different shape of problem from [height]: window
     * buttons share the bar's row and a clock does not, so a bar that treated the two the
     * same would draw its title through the time.
     */
    val insetTop: Dp = 0.dp,
    /**
     * How round the system made the window's corners, or zero where it does not say.
     *
     * Read from the window rather than written into a design system: macOS gives a window
     * with a toolbar a larger radius than one without, and changes both between releases.
     * A strip laid along the window's edge cuts its own corner concentric with this one.
     */
    val cornerRadius: Dp = 0.dp,
    val fullSize: Boolean = false,
    /**
     * How tall a plain title bar, one without a toolbar, would be in this window, or null
     * when [height] already is that.
     *
     * A page whose content is an HTML island starts here, the way a browser starts a page
     * under its title bar. A unified toolbar's caption is taller, and an island below it
     * starts well under where the same HTML starts in a browser, with a blank band above.
     * Only the window knows this number, so a window that does not report it leaves it
     * null and the island takes [height] like any other page.
     */
    val plainHeight: Dp? = null,
) {
    companion object {
        /** No strip to avoid: a system title bar, or a platform without one. */
        val None = WindowCaption()
    }
}

/**
 * The caption the top app bar has to lay itself out around.
 *
 * Zero unless the Host's tree opens with a bar. Anything else keeps the caption on the
 * page, and a bar buried deeper in the tree is not at the top of the window, so stepping
 * its content down by the height of a strip it is nowhere near would only push it out of
 * line with everything beside it.
 */
val LocalWindowCaption = staticCompositionLocalOf { WindowCaption.None }

/**
 * How round the system made the window's corners, or zero where it does not say.
 *
 * Separate from [LocalWindowCaption], which only a bar opening the tree receives: a
 * sidebar beside that bar still stands inside the same window corner.
 */
val LocalWindowCornerRadius = staticCompositionLocalOf { 0.dp }

/**
 * Whether a rail or a sidebar at the root of the tree runs to the top of the window and
 * carries the caption on its own surface.
 *
 * Separate from [LocalWindowCaption], which a bar opening the tree also receives. A strip
 * that stepped its destinations down by the caption whenever one was handed out would
 * step them down under a bar that had already taken it, and leave a blank band beside it.
 */
val LocalStripTakesTheTop = staticCompositionLocalOf { false }

/** The child of a frame that fills [slot], if the application filled it. */
private fun NodeTable.slotChild(node: Node, slot: SlotRole): Int? =
    node.children.firstOrNull { childId ->
        val child = node(childId) ?: return@firstOrNull false
        child.widget == WidgetKind.ScaffoldSlot &&
            (child.property(PropertyKind.Slot) as? PropertyValue.Integer)?.value?.toInt() ==
            slot.ordinal + 1
    }

/**
 * The top app bar the page opens with, followed the way [opensWithABar] follows it, or null
 * when the first thing the tree draws is anything else.
 *
 * A message the application placed along the top keeps clear of this bar and of no other:
 * a bar further down the page is part of the page, not chrome across the top of it.
 */
internal fun NodeTable.openingTopBar(roots: List<Int>): Int? {
    var id = roots.firstOrNull() ?: return null
    repeat(BAR_SEARCH_DEPTH) {
        val node = node(id) ?: return null
        when (node.widget) {
            WidgetKind.TopAppBar -> return id
            WidgetKind.Column, WidgetKind.Box -> id = node.children.firstOrNull() ?: return null
            WidgetKind.Scaffold -> id = slotChild(node, SlotRole.TopBar) ?: return null
            WidgetKind.ScaffoldSlot -> id = node.children.firstOrNull() ?: return null
            else -> return null
        }
    }
    return null
}

/**
 * What a window drawing [roots] is called: the title the application [declared] for it, or
 * the title of the `TopAppBar` its content opens with, or an empty text where there is neither.
 *
 * The bar draws its own title, so a window that names itself nowhere else would be listed
 * without a name, by Mission Control, the window menu and the taskbar alike.
 */
internal fun NodeTable.windowTitle(declared: String, roots: List<Int>): String = declared.ifEmpty {
    openingTopBar(roots)?.let { node(it)?.text(PropertyKind.Text) }.orEmpty()
}

/** The title of the one window of a single window application (see [NodeTable.windowTitle]). */
internal fun ComposeRustHost.windowTitle(): String =
    table.windowTitle(table.window?.title.orEmpty(), table.roots).ifEmpty { UNNAMED_WINDOW }

/**
 * Hands [setTitle] the window's [title], now and whenever it changes. Read as a snapshot, so
 * a new title does not recompose the window's content.
 */
@Composable
internal fun FollowWindowTitle(title: () -> String, setTitle: (String) -> Unit) {
    LaunchedEffect(Unit) { snapshotFlow(title).collect { setTitle(it) } }
}

/** What a window is listed as when neither the application nor its bar names it. */
internal const val UNNAMED_WINDOW = "compose-rust"

/**
 * True when the first thing the tree draws is an HTML island, followed through the same
 * wrappers [opensWithABar] follows.
 *
 * Such a page is a web page, and it starts under a plain title bar the way a browser
 * starts one, rather than under a taller toolbar caption.
 */
internal fun NodeTable.opensWithAnIsland(roots: List<Int>): Boolean {
    var id = roots.firstOrNull() ?: return false
    repeat(BAR_SEARCH_DEPTH) {
        val node = node(id) ?: return false
        when (node.widget) {
            WidgetKind.AbsoluteBox -> return true
            WidgetKind.Column, WidgetKind.Box -> id = node.children.firstOrNull() ?: return false
            WidgetKind.Scaffold -> id = slotChild(node, SlotRole.Content) ?: return false
            WidgetKind.ScaffoldSlot -> id = node.children.firstOrNull() ?: return false
            else -> return false
        }
    }
    return false
}

/**
 * True when the first thing the tree draws is a top app bar.
 *
 * Only the leading edge is followed, and only through the layouts that are wrappers
 * rather than things on screen: an application writes `Column { TopAppBar { } ... }`, and
 * the column is not something the reader sees. A bar reached any other way is not the top
 * of the window.
 */
internal fun NodeTable.opensWithABar(roots: List<Int>): Boolean {
    var id = roots.firstOrNull() ?: return false
    repeat(BAR_SEARCH_DEPTH) {
        val node = node(id) ?: return false
        when (node.widget) {
            WidgetKind.TopAppBar -> return true
            // A picture at the top of the window is the same case as a bar: it is what
            // the reader sees across the top, and leaving a strip of page colour above it
            // reads as a title bar nobody asked for.
            WidgetKind.Image -> return true
            // A Column stacks its children, so its first child is the top of the window.
            // A Box stacks them front to back, and a bar drawn first is chrome the rest
            // of the screen scrolls under, which is the same thing here.
            //
            // A wrapper is passed through whether or not it paints a background. Its
            // colour is the page's, and the page is exactly what should start below the
            // window buttons rather than run under them; what it holds decides instead.
            WidgetKind.Column, WidgetKind.Box -> id = node.children.firstOrNull() ?: return false
            // A frame names its parts, so the top of the window is the slot that says it
            // is the top bar rather than whichever child happens to come first. Following
            // the order instead would hand the caption to the destinations on a screen
            // that filled the bottom slot and not the top one.
            WidgetKind.Scaffold -> id = slotChild(node, SlotRole.TopBar) ?: return false
            WidgetKind.ScaffoldSlot -> id = node.children.firstOrNull() ?: return false
            // Nothing else takes it. A shell that paints itself, a Navigation holding a
            // whole page for instance, is the page rather than a strip across the top of
            // it, and handing it the caption puts its first line of text under the window
            // buttons. What its colour should do is fill the window, which is a separate
            // question answered by windowFill below.
            else -> return false
        }
    }
    return false
}

/**
 * True when a navigation holding the whole page is what the tree opens with.
 *
 * The one that owns the window, rather than one nested inside part of a screen. Only that
 * one draws a bar along the bottom edge of the window, and only that bar should grow into
 * the strip the system's gesture bar sits in: a nested one has content below it and would
 * leave a gap in the middle of the screen.
 */
internal fun NodeTable.opensWithANavigation(roots: List<Int>): Boolean =
    openingNavigation(roots) != null

/** The navigation [opensWithANavigation] finds, or null where the page opens with none. */
internal fun NodeTable.openingNavigation(roots: List<Int>): Node? {
    var id = roots.firstOrNull() ?: return null
    repeat(BAR_SEARCH_DEPTH) {
        val node = node(id) ?: return null
        when (node.widget) {
            WidgetKind.Navigation -> return node
            // The same wrappers the search above passes through, for the same reason:
            // they are not things the reader sees.
            WidgetKind.Column, WidgetKind.Box -> id = node.children.firstOrNull() ?: return null
            // A frame's destinations are whatever fills its bottom slot, and the frame
            // owns the page around them, which is what this question is really asking.
            WidgetKind.Scaffold -> id = slotChild(node, SlotRole.BottomBar) ?: return null
            WidgetKind.ScaffoldSlot -> id = node.children.firstOrNull() ?: return null
            else -> return null
        }
    }
    return null
}

/**
 * The colour the whole window is painted, before the content is laid out inside it.
 *
 * None of it where the window has a material behind it ([hasWindowBackdrop]). That material
 * is the page, and painting one over it is painting over the thing that was asked for: a
 * page at three quarters opacity left four percent of the backdrop showing, which reads as a
 * flat dark rectangle. What the screen declared is still drawn, as glass over the window.
 *
 * The root's own fill where it named one, and the theme's background where it did not.
 * Painting the theme's background regardless leaves an application that holds its own
 * palette with a page in its colour and a strip along the top in the design system's,
 * which reads as a leftover title bar. This is the rule a container already follows, that
 * the fill the application named wins, applied to the window.
 */
internal fun NodeTable.windowFill(
    roots: List<Int>,
    theme: ResolvedTheme,
    hasWindowBackdrop: Boolean = false,
): Color {
    val named = paintAtTheTopOfTheWindow(roots)
    val fill = named?.let(theme::color) ?: theme.color(ColorRole.Background)
    return if (hasWindowBackdrop) Color.Transparent else fill
}

/**
 * The colour of whatever reaches the top of the window, or null where nothing named one.
 *
 * The root is asked first and then the leading edge below it, because the thing that fills
 * a window is not always the root: an application writes a frame and puts a page in it, so
 * what paints is a step or two down and nothing above it names a colour at all. Reading
 * only the root left the strip above the page in the design system's background while the
 * page under it was the application's own, which is the leftover title bar this section
 * exists to avoid.
 */
private fun NodeTable.paintAtTheTopOfTheWindow(roots: List<Int>): Paint? {
    var id = roots.firstOrNull() ?: return null
    var atTheRoot = true
    repeat(BAR_SEARCH_DEPTH) {
        val node = node(id) ?: return null
        // Read live: a new background colour is written without composing the node again.
        val painted = node.modifiers.indices.firstNotNullOfOrNull { index ->
            (node.modifiers.live(index) as? ProtocolModifier.Background)?.paint
        }
        when (node.widget) {
            // Chrome, not the window. A bar or a picture takes the caption and paints that
            // strip itself, so lending the window its colour would paint every screen that
            // opens with one in the chrome's colour.
            WidgetKind.TopAppBar, WidgetKind.Image -> return null
            // A shell holds the whole page, so the colour it paints is the colour the
            // window is.
            WidgetKind.Navigation -> return painted
            // A frame paints nothing itself and names its parts, so the window's colour is
            // the content's rather than the bar's.
            WidgetKind.Scaffold -> {
                painted?.let { return it }
                atTheRoot = false
                id = slotChild(node, SlotRole.Content) ?: return null
            }
            WidgetKind.ScaffoldSlot -> {
                painted?.let { return it }
                atTheRoot = false
                id = node.children.firstOrNull() ?: return null
            }
            // The same wrappers the caption search passes through, and for the same
            // reason: they are not things the reader sees. Their own colour counts only at
            // the root, where it is the page's; deeper down a painted Column is a card or
            // a bubble, and painting the window in a bubble's colour hides the rounding
            // that makes it one.
            WidgetKind.Column, WidgetKind.Box -> {
                if (atTheRoot && painted != null) return painted
                atTheRoot = false
                id = node.children.firstOrNull() ?: return null
            }
            else -> return if (atTheRoot) painted else null
        }
    }
    return null
}

/**
 * Whether anything under [roots] asked to be made of a material.
 *
 * Anything, not the page. A window that shows what is behind it is not a window that is
 * see-through all over: no application on this platform is. A sidebar is vibrant and the
 * page beside it is not, and that is decided where the material is drawn rather than
 * here. What is decided here is only whether the window is stood up in a form that has
 * anything behind it to show, which is a property of the window and has to be settled
 * before it opens.
 *
 * A page that paints itself still covers what is behind it, exactly as it always did.
 */
internal fun NodeTable.asksForWindowMaterial(roots: List<Int>): Boolean {
    // Most applications have no material at all, and those never walk their tree.
    if (!asksForMaterial) return false
    // Walked from the window's own roots: with several windows open, glass in one of them
    // says nothing about the others. Asked once as a window opens, so the walk is not in
    // any frame, and unobserved, so a later change of the tree does not ask it again.
    return Snapshot.withoutReadObservation {
        val left = ArrayList(roots)
        var found = false
        while (!found && left.isNotEmpty()) {
            val node = node(left.removeAt(left.lastIndex)) ?: continue
            found = node.modifiers.any { it is ProtocolModifier.Material }
            left.addAll(node.children)
        }
        found
    }
}

/**
 * True inside a window that really has the desktop behind it for a translucent page to reveal.
 *
 * Given by whoever opened the window, from the window it got, and false everywhere else. It is
 * a fact about one window: the same renderer opens windows with a material behind them and
 * windows without, and only the window knows which it is.
 *
 * What a wrong yes costs is the whole look of the window. Chrome becomes the recipe meant
 * to sit on the desktop, a tint at 0.18 with a rim, and the page gradient is made
 * translucent so the desktop can reach it. With nothing behind either, a window in light
 * mode comes up with a grey page and a grey sidebar: nothing transparent, everything drawn
 * as though it were.
 */
val LocalWindowShowsDesktop = staticCompositionLocalOf { false }

/**
 * How many wrappers deep the search for that bar goes.
 *
 * Deep enough for the layouts an application really writes around a bar, shallow enough
 * that a tree which simply does not have one costs a handful of lookups per frame rather
 * than a walk.
 */
private const val BAR_SEARCH_DEPTH = 4

/**
 * Whether the reader has asked the system for reduced transparency.
 *
 * Every glass surface draws its opaque fallback instead when this is true, and the blur
 * pass that fed it disappears with it, so the setting removes the cost as well as the
 * look.
 *
 * It is read once, from `DXC_REDUCE_TRANSPARENCY` in the environment or the
 * `dev.darkpyonix.composerust.reduceTransparency` system property, either of which counts as set when
 * it is anything other than "0" or "false". A platform that can query the accessibility
 * setting directly assigns to this at startup instead; a platform that cannot leaves the
 * reader with a way to say so, which is better than no way at all.
 */
var reduceTransparency: Boolean by mutableStateOf(
    run {
        val raw = System.getenv("DXC_REDUCE_TRANSPARENCY")
            ?: System.getProperty("dev.darkpyonix.composerust.reduceTransparency")
            ?: return@run false
        !raw.equals("0", ignoreCase = true) && !raw.equals("false", ignoreCase = true)
    },
)

/**
 * The strips of the window the system draws its own things in.
 *
 * A phone's status bar and its navigation bar, and the home indicator on the platforms
 * that have one. Zero on a desktop, where the window is the whole of what the application
 * draws in and a title bar is the [WindowCaption] above instead.
 *
 * This is deliberately not applied as padding around everything. An application that stops
 * short of both strips leaves the system's own background showing through them, which is
 * the grey band under a phone's gesture bar that no other application on the device has.
 * The window's fill is drawn edge to edge and then these are handed to whichever part of
 * the tree should grow into them.
 */
data class SystemBars(val top: Dp = 0.dp, val bottom: Dp = 0.dp) {
    companion object {
        /** A window with nothing over it. */
        val None = SystemBars()
    }
}

/** What the bottom strip is, for the part of the tree that grows into it. */
val LocalSystemBars = staticCompositionLocalOf { SystemBars.None }

/**
 * How far the page has to start and stop short of the edges of the window.
 *
 * Whatever a strip is given to is not the page's concern, which is what the two booleans
 * say. A bar that opens the tree takes the top strip and paints its own surface behind the
 * status bar, the way every application on a phone does. A navigation showing a bar along
 * the bottom takes the bottom strip for the same reason. What is left over is the page's,
 * because content running under a clock or a gesture bar is unreadable.
 *
 * The keyboard is the one thing nothing grows into. While it is up the page ends at its top
 * edge, whatever took the bottom strip before, so the field being typed into and everything
 * below it on the page are above the keyboard rather than under it. The top is not touched:
 * the bar there stays where it was.
 */
internal fun pageInsets(
    caption: WindowCaption,
    bars: SystemBars,
    barTakesTheTop: Boolean,
    navigationTakesTheBottom: Boolean,
    keyboard: Dp = 0.dp,
    islandOpensThePage: Boolean = false,
): Pair<Dp, Dp> {
    // Never below nothing, whatever a platform measured. This is a padding, and a negative
    // one does not draw oddly: it throws, from inside composition, and takes the window
    // with it.
    // An HTML island starts under a plain title bar, as the same page does in a browser.
    val strip = if (islandOpensThePage) caption.plainHeight ?: caption.height else caption.height
    val top = if (caption.fullSize || barTakesTheTop) 0.dp else (strip + bars.top).coerceAtLeast(0.dp)
    val bottom = when {
        keyboard > 0.dp -> maxOf(keyboard, bars.bottom)
        navigationTakesTheBottom -> 0.dp
        else -> bars.bottom
    }
    return top to bottom
}

/**
 * How much of the window's bottom edge the on-screen keyboard covers, as the platform
 * reports it. Zero where there is no on-screen keyboard.
 *
 * The window is the one it is read in: the page reads it for the application's window, and
 * a sheet or a dialog reads it again inside its own (see `overlayKeyboardInset`).
 *
 * A hook so a test can put a keyboard on a desktop window, which has none.
 */
var platformKeyboardInset: @Composable () -> Dp = {
    with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
}

/** One window's way of serving the clipboard and file operations: [install] wires them to it. */
internal class ClipboardServer {
    var install: () -> Unit = {}
}

/** The longest a window keeps its picture for a font none of whose faces has arrived: long enough for the Host's next batch, short enough that a font that never comes cannot freeze the window. */
internal const val FONT_HOLD_MILLIS = 300L

/**
 * Keeps the picture drawn last while a text waits for a font it has no face of, at most
 * [FONT_HOLD_MILLIS] counted in frames from the first one that waited.
 *
 * A theme can name a font whose bytes the Host sends only when a text first needs them. The
 * frame that finds the text has nothing to draw its letters in, and drawing it would show
 * boxes for the frames until the batch with the bytes comes back. So the window shows what
 * it showed before (nothing, for its first picture) and draws again when they arrive. Laying
 * out, events and the Host's frames go on meanwhile; only the picture waits. A font that
 * never comes ends the wait, and its letters are drawn as missing glyphs.
 */
@Composable
private fun Modifier.holdForFonts(assets: dev.darkpyonix.composerust.ui.node.AssetCache): Modifier {
    val waiting = assets.holdingFrame
    LaunchedEffect(assets, waiting) {
        if (!waiting) return@LaunchedEffect
        val start = withFrameNanos { it }
        var now = start
        while (now - start < FONT_HOLD_MILLIS * 1_000_000L) now = withFrameNanos { it }
        assets.endHold()
    }
    val picture = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val drawn = remember { BooleanArray(1) }
    return this.drawWithContent {
        if (!assets.holdingFrame) {
            picture.record { this@drawWithContent.drawContent() }
            drawn[0] = true
        }
        if (drawn[0]) drawLayer(picture)
    }
}
