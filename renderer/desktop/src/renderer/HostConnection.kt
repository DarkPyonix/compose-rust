package dev.darkpyonix.composerust.runtime

import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.NestedScrollPhase
import dev.darkpyonix.composerust.protocol.NestedScrollPointer
import dev.darkpyonix.composerust.protocol.NestedScrollSource

/**
 * Synchronous, same-thread view of the Host.
 *
 * Every call runs on the Renderer UI thread and returns on the same call stack: the batch a
 * call produces is handed to `onMutation` before the call returns, and is released by the
 * implementation immediately afterwards. There is no queue between the two sides.
 */
interface HostConnection {
    /** Performs the handshake and streams the initial tree batch. */
    fun init(onMutation: (Mutation) -> Unit)

    /**
     * Dispatches one event and streams the resulting diff batch.
     *
     * @return the handler's synchronous result. Non-zero means "consumed".
     */
    fun dispatchEvent(event: HostEvent, onMutation: (Mutation) -> Unit): Long

    /**
     * Dispatches one `NestedScroll` event given as its fields, the way [dispatchEvent] does.
     *
     * A scroll sends a step to every subscribed node several times a frame, and the input path
     * allocates nothing, so a connection that encodes the event itself overrides this and
     * builds no event object. The default builds one and sends it, which suits a connection
     * that keeps what it is sent.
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
        onMutation: (Mutation) -> Unit,
    ): Long = dispatchEvent(
        HostEvent.NestedScroll(nodeId, handlerId, phase, source, pointerType, availableX, availableY, consumedX, consumedY),
        onMutation,
    )

    /** Applies state changes scheduled by Host workers before the current frame. */
    fun renderFrame(frameTimeNanos: Long, onMutation: (Mutation) -> Unit)

    fun shutdown()
}
