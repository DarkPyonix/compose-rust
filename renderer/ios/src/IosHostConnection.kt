package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.runtime.FRAME_PHASES
import dev.darkpyonix.composerust.runtime.activeFramePhases
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.runtime.HostConnection

/**
 * The real Host boundary on iOS. The counterpart of `NativeHostConnection`.
 *
 * Same five `compose_rust_host_*` functions, same `MutationBatch` record, same rule that a
 * batch is decoded and released inside the call that produced it. Two things differ from the
 * desktop renderer, both consequences of Kotlin/Native rather than GraalVM:
 *
 * - The Host's symbols are found by name on the running image instead of GraalVM's
 *   `@CFunction`. Kotlin/Native can only declare a C function through cinterop, which needs a
 *   `.def` file and a header at build time; the renderer is a static library linked into a
 *   Host executable that does not exist yet when this compiles. `dlsym(RTLD_NOW image, name)`
 *   resolves against whatever finally links it, which is the same late binding the macOS
 *   build gets from `-undefined dynamic_lookup`. The lookup happens once, not per call.
 *   Linux is the exception: an ELF executable exports nothing it was not asked to, so the
 *   static archive there refers to the Host's functions at link time instead, through a
 *   cinterop definition generated from the boundary schema.
 * - Foreign memory is read through `CPointer`, not `Pointer`.
 */
class IosHostConnection : HostConnection {
    // Pinned for each call, so it is a plain array the Host reads in place. It grows when
    // one event is larger than it, and only that event allocates.
    private val events = GrowingEventBuffer(
        GrowingEventBuffer.INITIAL_BYTES,
        GrowingEventBuffer.MAX_BYTES,
        allocate = { bytes -> ByteArray(bytes) },
        view = { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) },
    )

    override fun init(onMutation: (Mutation) -> Unit) {
        val length = Protocol.handshake(events.cleared())
        events.backing.usePinned { pinned ->
            memScoped {
                val batch = allocArray<ByteVar>(BATCH_BYTES)
                checkStatus(
                    HostSymbols.init(pinned.addressOf(0), length.toUInt(), batch),
                    "init",
                )
                readBatch(batch, onMutation)
            }
        }
    }

    override fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long =
        sendEncoded(events.encode(event), event, onMutation)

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
        return sendEncoded(length, null, onMutation)
    }

    /** Sends the event already encoded in `events`, `length` bytes of it. [event] names it in an error. */
    private fun sendEncoded(length: Int, event: HostEvent?, onMutation: (Mutation) -> Unit): Long {
        var result = 0L
        events.backing.usePinned { pinned ->
            memScoped {
                val batch = allocArray<ByteVar>(BATCH_BYTES)
                checkStatus(
                    HostSymbols.dispatchEvent(pinned.addressOf(0), length.toUInt(), batch),
                    "dispatch_event",
                    event,
                )
                result = batch.resultField()
                readBatch(batch, onMutation)
            }
        }
        return result
    }

    override fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit) {
        memScoped {
            val batch = allocArray<ByteVar>(BATCH_BYTES)
            checkStatus(
                HostSymbols.renderFrame(frameTimeNanos.toULong(), batch),
                "render_frame",
            )
            readBatch(batch, onMutation)
        }
    }

    override fun shutdown() = HostSymbols.shutdown()

    /**
     * Decodes in place, then releases on the same call stack, always.
     *
     * The batch points into an arena the Host reuses, so it is only valid until the call
     * that produced it returns. Holding on to it, or queueing it, reads freed memory.
     */
    private fun readBatch(batch: CPointer<ByteVar>, onMutation: (Mutation) -> Unit) {
        try {
            val pointer = batch.reinterpret<CPointerVar<ByteVar>>()[0]
            val length = (batch + LENGTH_OFFSET)!!.reinterpret<UIntVar>()[0].toInt()
            if (pointer != null && length > 0) {
                Protocol.decode(ByteBuffer.wrapPointer(pointer, length), onMutation)
            }
        } finally {
            HostSymbols.releaseBatch(batch)
        }
    }

    private fun CPointer<ByteVar>.resultField(): Long =
        (this + RESULT_OFFSET)!!.reinterpret<LongVar>()[0]

    private fun checkStatus(status: Int, operation: String, event: HostEvent? = null) {
        // Every Host call is checked the moment it returns, before its batch is decoded:
        // that is where host time ends and apply time begins.
        if (FRAME_PHASES) activeFramePhases?.hostReturned()
        if (status != STATUS_OK) {
            throw HostCallException(refusedHostCallMessage(operation, status, event))
        }
    }

    private companion object {
        const val STATUS_OK = 0
        const val BATCH_BYTES = 24
        const val LENGTH_OFFSET = 8L
        const val RESULT_OFFSET = 16L
    }
}

private typealias BufferCall =
    CFunction<(CPointer<ByteVar>?, UInt, CPointer<ByteVar>?) -> Int>
private typealias FrameCall = CFunction<(ULong, CPointer<ByteVar>?) -> Int>
private typealias BatchCall = CFunction<(CPointer<ByteVar>?) -> Unit>
private typealias VoidCall = CFunction<() -> Unit>

/**
 * The Host's exports, resolved once from the image this library was linked into.
 *
 * A missing symbol is a link-time mistake on the Host side, so it fails loudly and early
 * rather than at the first event.
 */
private object HostSymbols {
    private val initFn = lookup<BufferCall>("compose_rust_host_init")
    private val dispatchEventFn = lookup<BufferCall>("compose_rust_host_dispatch_event")
    private val renderFrameFn = lookup<FrameCall>("compose_rust_host_render_frame")
    private val releaseBatchFn = lookup<BatchCall>("compose_rust_host_release_batch")
    private val shutdownFn = lookup<VoidCall>("compose_rust_host_shutdown")

    fun init(handshake: CPointer<ByteVar>?, length: UInt, out: CPointer<ByteVar>?): Int =
        initFn(handshake, length, out)

    fun dispatchEvent(event: CPointer<ByteVar>?, length: UInt, out: CPointer<ByteVar>?): Int =
        dispatchEventFn(event, length, out)

    fun renderFrame(frameTimeNanos: ULong, out: CPointer<ByteVar>?): Int =
        renderFrameFn(frameTimeNanos, out)

    fun releaseBatch(batch: CPointer<ByteVar>?) = releaseBatchFn(batch)

    fun shutdown() = shutdownFn()

    // The link's answer first, where there is one: on Linux the Host is in the same
    // executable and the static archive refers to it by name (see LinkedHostFunctions.kt).
    // The lookup is the answer everywhere else, and the fallback where no Host was linked.
    private fun <T : CFunction<*>> lookup(name: String): CPointer<T> =
        (linkedHostFunction(name) ?: hostSymbol(name))?.reinterpret()
            ?: throw HostCallException(
                "$name is not in this image. The renderer reaches the Host's functions " +
                    "by name, so the Host executable has to define all five of " +
                    "compose_rust_host_init, _dispatch_event, _render_frame, " +
                    "_release_batch and _shutdown. On Linux the link resolves them, so a " +
                    "missing one means the Host was not linked into this executable. On " +
                    "Apple platforms they are looked up at startup, and if they are present " +
                    "but not found they are missing from the exported symbols: build the " +
                    "Host with -Wl,-export_dynamic.",
            )
}

/**
 * What a refused boundary call says. It names the event a refused `dispatch_event` carried,
 * its kind, node and handler: a bare status says only that some call failed, and an
 * application that sees two of them at its first frame cannot tell which event to look at.
 */
internal fun refusedHostCallMessage(operation: String, status: Int, event: HostEvent?): String {
    val about = event?.let { " for $it" } ?: ""
    return "compose_rust_host_$operation returned $status$about"
}
