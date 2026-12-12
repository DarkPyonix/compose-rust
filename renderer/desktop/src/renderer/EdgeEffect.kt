package dev.darkpyonix.composerust.foundation

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import dev.darkpyonix.composerust.design.EdgeEffectKind
import dev.darkpyonix.composerust.design.HostPlatform
import dev.darkpyonix.composerust.design.LocalDesignTheme
import dev.darkpyonix.composerust.protocol.EdgeEffect
import dev.darkpyonix.composerust.protocol.MotionRole
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.role
import dev.darkpyonix.composerust.ui.node.platformReducedMotion
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * How far content pulled [pull] px past the end of a viewport [viewport] px long is drawn
 * from its place, in px and with the pull's sign.
 *
 * The further the pull, the less each pixel of it moves the content, and the content never
 * moves further than the viewport is long.
 */
internal fun rubberBandOffset(pull: Float, viewport: Float): Float {
    if (viewport <= 0f || pull == 0f) return 0f
    return sign(pull) * (1f - 1f / (abs(pull) * 0.55f / viewport + 1f)) * viewport
}

/** How much content pulled [pull] px past the end of a viewport [viewport] px long is stretched. */
internal fun stretchScale(pull: Float, viewport: Float): Float =
    if (viewport <= 0f) 1f else 1f + min(abs(pull) / viewport, 1f) * 0.1f

/** How stiff the spring is that carries a fling past the end and back. */
private const val OVERSHOOT_STIFFNESS = 200f

/**
 * What a scroll container shows while it is pulled past its end, and until it has gone back.
 *
 * The scroll is offered to the container first, with everything nested scrolling does around
 * it. Only what is left over reaches here, so an application that takes the pull for itself
 * leaves nothing to show. What is left moves the effect only while a finger is on the input:
 * a touch drag or a trackpad's pan. A mouse wheel never does.
 *
 * The effect changes what is drawn and nothing else. The container's scroll position stays
 * inside its range throughout, which is what the Host is told.
 */
internal class HostEdgeEffect(
    private val kind: EdgeEffectKind,
    private val vertical: Boolean,
    private val canScroll: () -> Boolean,
    /** How the content goes back, or null when it goes back in no time at all. */
    private val returnSpec: () -> AnimationSpec<Float>?,
) : OverscrollEffect {
    /** How far past the end the container is pulled, in px. Positive is past its start. */
    private var pull by mutableFloatStateOf(0f)
    private var viewport = 0f
    private var wheel = false

    /** Counts the gestures, so a return that a new gesture overtook stops moving the pull. */
    private var gesture = 0

    private fun along(offset: Offset): Float = if (vertical) offset.y else offset.x
    private fun along(velocity: Velocity): Float = if (vertical) velocity.y else velocity.x
    private fun onAxis(value: Float): Offset = if (vertical) Offset(0f, value) else Offset(value, 0f)

    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
        val asked = along(delta)
        // A scroll back towards the content undoes the pull before the content moves.
        var released = 0f
        if (pull != 0f && asked != 0f && sign(asked) != sign(pull)) {
            released = if (abs(asked) >= abs(pull)) -pull else asked
            pull += released
        }
        val rest = delta - onAxis(released)
        val consumed = performScroll(rest)
        val left = along(rest - consumed)
        var taken = 0f
        if (left != 0f && source == NestedScrollSource.UserInput && !wheel && canScroll()) {
            pull += left
            taken = left
        }
        return consumed + onAxis(released + taken)
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        if (pull != 0f) {
            // Let go while pulled. The container has nowhere to fling to, but it is still
            // told the gesture ended, and then the content goes back.
            performFling(Velocity.Zero)
            val spec = returnSpec()
            if (spec == null) pull = 0f else move(pull, 0f, spec)
            return
        }
        val consumed = performFling(velocity)
        val left = along(velocity - consumed)
        if (abs(left) < 1f || wheel || !canScroll() || returnSpec() == null) return
        // A fling that reached the end goes past it with the speed it had left and comes
        // back. Critically damped, so it comes back once and does not swing.
        move(0f, 0f, spring(dampingRatio = 1f, stiffness = OVERSHOOT_STIFFNESS), velocity = left)
    }

    /** Moves the pull, until it arrives or the next gesture takes it over. */
    private suspend fun move(from: Float, to: Float, spec: AnimationSpec<Float>, velocity: Float = 0f) {
        val mine = gesture
        try {
            animate(from, to, initialVelocity = velocity, animationSpec = spec) { value, _ ->
                if (gesture != mine) throw CancellationException("a new gesture holds the content")
                pull = value
            }
        } catch (overtaken: CancellationException) {
            // Only the next gesture ends it here. Anything else that cancels the fling has
            // to keep cancelling it.
            if (gesture == mine) throw overtaken
        }
    }

    override val isInProgress: Boolean get() = pull != 0f

    override val node: DelegatableNode = EffectNode()

    private inner class EffectNode : Modifier.Node(), LayoutModifierNode, PointerInputModifierNode {
        override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
            val placeable = measurable.measure(constraints)
            viewport = (if (vertical) placeable.height else placeable.width).toFloat()
            return layout(placeable.width, placeable.height) {
                // Read inside the layer, so a pull redraws and measures nothing again.
                placeable.placeWithLayer(0, 0) {
                    val by = pull
                    when (kind) {
                        EdgeEffectKind.RubberBand -> {
                            val moved = rubberBandOffset(by, viewport)
                            if (vertical) translationY = moved else translationX = moved
                        }
                        EdgeEffectKind.Stretch -> {
                            val scale = stretchScale(by, viewport)
                            // From the edge that is pulled: the start for a positive pull.
                            val pivot = if (by >= 0f) 0f else 1f
                            if (vertical) {
                                transformOrigin = TransformOrigin(0.5f, pivot)
                                scaleY = scale
                            } else {
                                transformOrigin = TransformOrigin(pivot, 0.5f)
                                scaleX = scale
                            }
                        }
                        EdgeEffectKind.None -> Unit
                    }
                }
            }
        }

        // Seen on the way down, before the scroll it causes: which input is scrolling.
        override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
            if (pass != PointerEventPass.Initial) return
            when (pointerEvent.type) {
                PointerEventType.Scroll -> wheel = true
                PointerEventType.Press, PointerEventType.PanStart -> {
                    wheel = false
                    gesture++
                }
                PointerEventType.PanMove -> wheel = false
                else -> Unit
            }
        }

        override fun onCancelPointerInput() = Unit
    }
}

/**
 * The edge effect of the scroll container [node] draws, or null for none.
 *
 * Which effect is the design system's answer. The application can only turn it off, with
 * `EdgeEffect.None` on the container. Where the platform's own Compose already draws the
 * effect the design system names (Android's stretch for Material, iOS's rubber band for
 * Cupertino), that one is used, because it is the platform's and not a copy of it.
 */
@Composable
internal fun rememberHostEdgeEffect(
    node: Node,
    vertical: Boolean,
    canScroll: () -> Boolean,
): OverscrollEffect? {
    val theme = LocalDesignTheme.current
    val off = node.role(PropertyKind.EdgeEffect, EdgeEffect.entries.toTypedArray()) == EdgeEffect.None
    val kind = if (off) EdgeEffectKind.None else theme.rules.edgeEffect(theme)
    val platforms = (kind == EdgeEffectKind.Stretch && theme.platform == HostPlatform.Android) ||
        (kind == EdgeEffectKind.RubberBand && theme.platform == HostPlatform.Ios)
    val platformEffect = rememberOverscrollEffect()
    val scrolls by rememberUpdatedState(canScroll)
    val motion by rememberUpdatedState(theme.rules.motion)
    val own = remember(kind, vertical) {
        if (kind == EdgeEffectKind.None) {
            null
        } else {
            HostEdgeEffect(kind, vertical, { scrolls() }) {
                // Asked when the content is let go, so the setting that holds then decides.
                if (platformReducedMotion()) {
                    null
                } else {
                    tween(motion.millis(MotionRole.Standard), easing = motion.easing(MotionRole.Standard))
                }
            }
        }
    }
    return when {
        kind == EdgeEffectKind.None -> null
        platforms -> platformEffect
        else -> own
    }
}
