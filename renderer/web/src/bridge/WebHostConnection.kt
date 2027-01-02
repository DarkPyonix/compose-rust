@file:OptIn(kotlin.wasm.unsafe.UnsafeWasmMemoryApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.activeFramePhases
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.LoopMode
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.protocol.ProtocolException
import dev.darkpyonix.composerust.protocol.MeasureRecords
import dev.darkpyonix.composerust.runtime.HostConnection
import dev.darkpyonix.composerust.runtime.RendererMeasure
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.withScopedMemoryAllocator
import kotlinx.coroutines.await

/**
 * The Host as seen from the browser.
 *
 * Both modules read and write one `WebAssembly.Memory`, so a batch is decoded where the
 * Host wrote it and no byte of it is copied. What crosses is the address and the length,
 * as a wasm call with no JavaScript on it: each `host*` function is a wasm import bound to
 * the generated trampoline, which calls the Host's export through a table slot. The table
 * is what lets this module be instantiated before the Host, which imports its memory,
 * exists; the slots are filled once it does.
 *
 * Every call runs on the frame loop's thread and returns on the same call stack, and one
 * event costs two calls: `dispatchEvent` and the `releaseBatch` that follows it.
 *
 * Steady state allocates nothing. The event buffer and the batch record belong to the Host,
 * because `kotlin.wasm.unsafe` only hands out addresses that are valid inside the scope that
 * asked for them, and the view over the Host's half of the memory is made once and remade
 * only when the arena outgrows it.
 *
 * The event buffer starts as the 4 KiB one in the block the Host lent at startup. An event
 * that does not fit, a pasted document or a large answer from the browser's storage, is
 * encoded into a larger buffer the Host lends on request, and that one is kept, so only the
 * event that outgrew the buffer allocates.
 */
class WebHostConnection private constructor(block: Int) : HostConnection {
    /** Where a call reports what it did. Little-endian, like everything on the wire. */
    private val out: ByteBuffer =
        ByteBuffer.wrapPointer(pointerAt(block), BATCH_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    /** Where one event is encoded before the call that carries it. */
    private val events: GrowingEventBuffer<LentBuffer> = lentEventBuffer(
        first = block + EVENT_BUFFER_OFFSET,
        lend = { bytes -> hostLendEventBuffer(bytes) },
        view = { address, bytes ->
            ByteBuffer.wrapPointer(pointerAt(address), bytes).order(ByteOrder.LITTLE_ENDIAN)
        },
    )

    private val outAddress = block

    /**
     * The address of the record a call reports into, for the test that times a call.
     *
     * `ReleaseBatch` is the cheapest real boundary function there is, which makes it the one
     * to time, and timing it needs the address it takes.
     */
    internal val outAddressForMeasurement: Int get() = outAddress

    /** A view over the Host's half of the memory, and how far it reaches. */
    private var region: ByteBuffer? = null
    private var regionEnd = 0

    override fun init(onMutation: (Mutation) -> Unit) {
        // The page owns the loop here, which is what the handshake has to say before the
        // Host decides whether to run one.
        val length = Protocol.handshake(events.cleared(), LoopMode.Platform)
        checkStatus(hostInit(events.backing.address, length, outAddress), "init")
        readBatch(onMutation)
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long {
        // An event too large for every buffer the Host would lend is refused here, before
        // anything is sent, rather than cut short.
        val length = events.encode(event)
        checkStatus(hostDispatchEvent(events.backing.address, length, outAddress), "dispatch_event", event)
        val result = out.getLong(BATCH_RESULT_OFFSET)
        readBatch(onMutation)
        return result
    }

    /** [dispatchEvent] for a nested scroll step, encoded from its fields with no event object. */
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
        onMutation: (Mutation) -> Unit,
    ): Long {
        val length = events.encodeNestedScroll(
            nodeId, handlerId, phase, source, pointerType, availableX, availableY, consumedX, consumedY,
        )
        checkStatus(hostDispatchEvent(events.backing.address, length, outAddress), "dispatch_event")
        val result = out.getLong(BATCH_RESULT_OFFSET)
        readBatch(onMutation)
        return result
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
        // Passed whole: the call is wasm to wasm, so a Long crosses as an i64.
        checkStatus(hostRenderFrame(frameTimeNanos, outAddress), "render_frame")
        readBatch(onMutation)
    }

    override fun shutdown() {
        hostShutdown()
        region = null
        regionEnd = 0
    }

    /**
     * Decodes in place, then releases on the same call stack, always.
     *
     * The batch points into an arena the Host reuses, so it is only valid until the call
     * that produced it returns. Keeping it, or putting it on a queue, reads memory the next
     * frame has already written over.
     */
    private fun readBatch(onMutation: (Mutation) -> Unit) {
        try {
            val length = out.getInt(BATCH_LENGTH_OFFSET)
            if (length <= 0) return
            val address = out.getInt(BATCH_ADDRESS_OFFSET)
            if (address < RUST_REGION_BASE) {
                throw HostCallException(
                    "the Host reported a batch at $address, which is below the region at " +
                        "$RUST_REGION_BASE that belongs to it. Either the Host was linked " +
                        "without --global-base, or the two allocators sharing this memory " +
                        "have grown into each other.",
                )
            }
            val view = regionView(address + length)
            view.clear()
            view.position(address - RUST_REGION_BASE)
            view.limit(address - RUST_REGION_BASE + length)
            Protocol.decode(view, onMutation)
        } finally {
            hostReleaseBatch(outAddress)
        }
    }

    /**
     * The view the batch is read through, covering at least up to `end`.
     *
     * Remade when the arena has grown past what the last one reached, which happens while
     * the tree is settling and then stops. Rounded up to whole pages so that growing by a
     * record does not remake it.
     */
    private fun regionView(end: Int): ByteBuffer {
        val cached = region
        if (cached != null && end <= regionEnd) return cached
        val needed = end - RUST_REGION_BASE
        val length = (needed + PAGE_BYTES - 1) / PAGE_BYTES * PAGE_BYTES
        val created = ByteBuffer.wrapPointer(pointerAt(RUST_REGION_BASE), length)
            .order(ByteOrder.LITTLE_ENDIAN)
        region = created
        regionEnd = RUST_REGION_BASE + length
        return created
    }

    private fun checkStatus(status: Int, operation: String, event: HostEvent? = null) {
        // Every Host call is checked the moment it returns, before its batch is decoded:
        // that is where host time ends and apply time begins.
        if (FRAME_PHASES) activeFramePhases?.hostReturned()
        if (status != STATUS_OK) {
            // Which event the Host refused, as the desktop and Android connections say. A
            // bare status says a call failed and leaves the one question that locates it
            // unanswered: a refused report printed only "dispatch_event returned -1", with
            // what it reported lost.
            val about = event?.let { " for $it" } ?: ""
            throw HostCallException("compose_rust_host_$operation returned $status$about")
        }
    }

    companion object {
        /**
         * Installs the Host on this module's memory and takes the block it lends back.
         *
         * Null when there is no Host on this page, which is how the renderer is served on
         * its own while the other side is not being built. The caller draws its development
         * host instead.
         *
         * Called once, from `main`: it is the first moment at which both halves exist, and
         * the Host's `web_start` registers the application's root component on the way.
         *
         * It suspends while the browser instantiates the Host. A browser will not
         * instantiate a module over 8MB synchronously on its main thread, and a Host that
         * carries an HTML engine is larger than that. Only start-up waits: once this
         * returns, every call is a wasm call through the trampoline again.
         */
        suspend fun install(): WebHostConnection? {
            requireSeparateRegions()
            val block = installHost().await<JsNumber>().toInt()
            if (block < RUST_REGION_BASE) return null
            return WebHostConnection(block)
        }

        /**
         * Checks that this module's allocator is on its own side of the line.
         *
         * Two allocators hand out addresses in one memory. If they overlap, nothing traps:
         * the Host writes a batch over something Compose was using, or the other way round,
         * and the screen is quietly wrong. The check costs one allocation at startup and is
         * the only place the overlap can be caught before it has happened.
         */
        private fun requireSeparateRegions() {
            val address = withScopedMemoryAllocator { allocator ->
                allocator.allocate(PROBE_BYTES).address
            }
            if (address >= RUST_REGION_BASE.toUInt()) {
                throw HostCallException(
                    "this module's allocator handed out address $address, which is inside " +
                        "the region at $RUST_REGION_BASE that the Host was linked into. " +
                        "The two would write over each other, so no boundary call is made.",
                )
            }
        }

        /**
         * Answers a measure call over the Host's two buffers, where they lie in the shared
         * memory. Both have to be in the Host's region: an address below it is this
         * module's own allocator's, and reading or writing there would not crash, it would
         * corrupt something.
         */
        internal fun measureAt(requests: Int, length: Int, count: Int, results: Int): Int {
            if (requests < RUST_REGION_BASE || results < RUST_REGION_BASE || length < 0 || count < 0 ||
                count > Int.MAX_VALUE / MeasureRecords.RESULT_LENGTH
            ) {
                return MeasureRecords.CALL_UNREADABLE
            }
            return RendererMeasure.measure(
                ByteBuffer.wrapPointer(pointerAt(requests), length),
                count,
                ByteBuffer.wrapPointer(pointerAt(results), count * MeasureRecords.RESULT_LENGTH),
            )
        }

        /**
         * The event buffer a connection encodes into: [first] until an event does not fit,
         * then whatever the Host lends through [lend], doubling up to [maxBytes], which is
         * [EVENT_BUFFER_MAX_BYTES] for every real connection.
         *
         * The Host keeps a buffer it lent until the next request, so the grown one is kept
         * here too and steady state asks for nothing. A refusal, an answer of zero or of an
         * address below the Host's region, refuses the event with the encoder's own
         * [ProtocolException] and leaves the buffer as it was, so the next event still has
         * somewhere to go. [view] names the memory at an address, which only the real
         * connection can do; a test hands it memory of its own.
         */
        internal fun lentEventBuffer(
            first: Int,
            lend: (Int) -> Int,
            view: (address: Int, bytes: Int) -> ByteBuffer,
            maxBytes: Int = EVENT_BUFFER_MAX_BYTES,
        ): GrowingEventBuffer<LentBuffer> = GrowingEventBuffer(
            EVENT_BUFFER_BYTES,
            maxBytes,
            allocate = { bytes ->
                if (bytes <= EVENT_BUFFER_BYTES) {
                    LentBuffer(first, bytes)
                } else {
                    val address = lend(bytes)
                    if (address < RUST_REGION_BASE) {
                        throw ProtocolException(
                            "the Host would not lend an event buffer of $bytes bytes " +
                                "(it answered $address), so the event is not sent",
                            0,
                        )
                    }
                    LentBuffer(address, bytes)
                }
            },
            view = { lent -> view(lent.address, lent.bytes) },
        )

        /**
         * Names an address in the shared memory.
         *
         * `Pointer`'s constructor is internal to the standard library, so an address the
         * allocator did not hand out cannot be named directly. The way in is arithmetic
         * from one it did: `plus` is unsigned, so it reaches below the allocation as well as
         * above it. The anchor is only ever used as a base, never read or written, so it
         * does not matter that its scope has closed by then.
         */
        private fun pointerAt(address: Int): Pointer =
            withScopedMemoryAllocator { allocator ->
                val anchor = allocator.allocate(PROBE_BYTES)
                anchor + (address.toUInt() - anchor.address)
            }

        private const val STATUS_OK = 0
        private const val PAGE_BYTES = 65536
        private const val PROBE_BYTES = 4
    }
}

/** An event buffer the Host lent: where it starts in the shared memory, and how long it is. */
internal class LentBuffer(val address: Int, val bytes: Int)

/** A boundary call that returned a non-zero status. Reported, never fatal. */
class HostCallException(message: String) : RuntimeException(message)

/** What the generated measure export calls. See [WebHostConnection.measureAt]. */
internal fun measureInSharedMemory(requests: Int, length: Int, count: Int, results: Int): Int =
    try {
        WebHostConnection.measureAt(requests, length, count, results)
    } catch (error: Throwable) {
        MeasureRecords.CALL_UNREADABLE
    }
